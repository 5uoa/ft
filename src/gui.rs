//! 图形界面：基于 eframe/egui 的浅色桌面窗口，提供「发送」「接收」两个页签。
//! 命令行子命令保持不变，不加子命令时启动本界面。

use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc::{self, Receiver};
use std::sync::Arc;

use eframe::egui::{self, Align, Color32, Layout, RichText, Stroke};

use crate::events::{Event, Outcome, Sink, Stage};
use crate::util;
use crate::{receiver, sender};

const BG: Color32 = Color32::from_rgb(0xf5, 0xf6, 0xfa);
const CARD: Color32 = Color32::WHITE;
const BORDER: Color32 = Color32::from_rgb(0xe3, 0xe6, 0xee);
const PRIMARY: Color32 = Color32::from_rgb(0x50, 0x70, 0xdd);
const PRIMARY_SOFT: Color32 = Color32::from_rgb(0xea, 0xef, 0xfb);
const INK: Color32 = Color32::from_rgb(0x2b, 0x2f, 0x38);
const MUTED: Color32 = Color32::from_rgb(0x8a, 0x90, 0x9e);
const OK: Color32 = Color32::from_rgb(0x3f, 0xbe, 0x95);
const WARN: Color32 = Color32::from_rgb(0xff, 0x99, 0x4d);
const DANGER: Color32 = Color32::from_rgb(0xfb, 0x62, 0x8b);
const ACCENT: Color32 = Color32::from_rgb(0x0c, 0xa8, 0xdf);

#[derive(Clone, Copy, PartialEq, Eq)]
enum Tab {
    Send,
    Recv,
}

/// 一行文件明细
struct Row {
    id: u64,
    name: String,
    size: u64,
    total: u64,
    done: u64,
    stage: Stage,
    outcome: Option<Outcome>,
}

impl Row {
    fn new(id: u64, name: String, size: u64) -> Self {
        Self {
            id,
            name,
            size,
            total: size,
            done: 0,
            stage: Stage::Queued,
            outcome: None,
        }
    }
}

fn row_mut(rows: &mut [Row], id: u64) -> Option<&mut Row> {
    rows.iter_mut().find(|r| r.id == id)
}

fn summary_counts(rows: &[Row]) -> (usize, usize, usize, usize) {
    let mut ok = 0;
    let mut skipped = 0;
    let mut failed = 0;
    let mut cancelled = 0;
    for r in rows {
        match &r.outcome {
            Some(Outcome::Sent) | Some(Outcome::Received) => ok += 1,
            Some(Outcome::Skipped) => skipped += 1,
            Some(Outcome::Failed(_)) => failed += 1,
            Some(Outcome::Cancelled) => cancelled += 1,
            None => {}
        }
    }
    (ok, skipped, failed, cancelled)
}

// ---------------------------------------------------------------- 发送页

struct SendPage {
    srcs: Vec<PathBuf>,
    addr: String,
    jobs: usize,
    compress: bool,
    level: i32,
    running: bool,
    has_session: bool,
    rx: Option<Receiver<Event>>,
    cancel: Arc<AtomicBool>,
    rows: Vec<Row>,
    hint: Option<String>,
    error: Option<String>,
}

impl SendPage {
    fn new() -> Self {
        Self {
            srcs: Vec::new(),
            addr: "127.0.0.1:9000".to_string(),
            jobs: 4,
            compress: false,
            level: 3,
            running: false,
            has_session: false,
            rx: None,
            cancel: Arc::new(AtomicBool::new(false)),
            rows: Vec::new(),
            hint: None,
            error: None,
        }
    }

    fn drain(&mut self) {
        let mut events = Vec::new();
        if let Some(rx) = &self.rx {
            while let Ok(ev) = rx.try_recv() {
                events.push(ev);
            }
        }
        for ev in events {
            match ev {
                Event::Queued { id, name, size } => self.rows.push(Row::new(id, name, size)),
                Event::Stage { id, stage } => {
                    if let Some(row) = row_mut(&mut self.rows, id) {
                        row.stage = stage;
                    }
                }
                Event::Progress { id, done, total } => {
                    if let Some(row) = row_mut(&mut self.rows, id) {
                        row.done = done;
                        row.total = total;
                    }
                }
                Event::Finished { id, outcome } => {
                    if let Some(row) = row_mut(&mut self.rows, id) {
                        if matches!(&outcome, Outcome::Sent | Outcome::Received) {
                            row.done = row.total;
                        }
                        row.outcome = Some(outcome);
                    }
                }
                Event::SessionEnd { error } => {
                    self.running = false;
                    self.error = error;
                    self.rx = None;
                }
                Event::Listening { .. } | Event::Log(_) => {}
            }
        }
    }

    fn status(&self) -> Option<(String, Color32)> {
        if self.running {
            let done = self.rows.iter().filter(|r| r.outcome.is_some()).count();
            return Some((
                format!("发送中…  已完成 {done} / {} 个文件", self.rows.len()),
                MUTED,
            ));
        }
        if let Some(hint) = &self.hint {
            return Some((hint.clone(), WARN));
        }
        if !self.has_session {
            return None;
        }
        if let Some(err) = &self.error {
            if err == "已取消" {
                return Some(("已取消".to_string(), WARN));
            }
            return Some((format!("错误：{err}"), DANGER));
        }
        let (ok, skipped, failed, cancelled) = summary_counts(&self.rows);
        let mut text = format!("完成：成功 {ok}，跳过 {skipped}，失败 {failed}");
        if cancelled > 0 {
            text.push_str(&format!("，取消 {cancelled}"));
        }
        Some((text, if failed > 0 { DANGER } else { OK }))
    }

    fn start(&mut self, ctx: egui::Context) {
        if self.srcs.is_empty() {
            self.hint = Some("请先选择要发送的文件或目录".to_string());
            return;
        }
        let to = self.addr.trim().to_string();
        if to.is_empty() {
            self.hint = Some("请填写接收地址（host:port）".to_string());
            return;
        }

        self.rows.clear();
        self.has_session = true;
        self.running = true;
        self.hint = None;
        self.error = None;
        self.cancel = Arc::new(AtomicBool::new(false));

        let (tx, rx) = mpsc::channel();
        self.rx = Some(rx);
        let cancel = self.cancel.clone();
        let srcs = self.srcs.clone();
        let opt = sender::Options {
            to,
            jobs: self.jobs,
            compress: self.compress,
            level: self.level,
        };
        let sink: Sink = Arc::new(move |ev| {
            let _ = tx.send(ev);
            ctx.request_repaint();
        });
        std::thread::spawn(move || {
            let _ = sender::run(srcs, opt, cancel, &sink);
        });
    }

    fn ui(&mut self, ui: &mut egui::Ui) {
        let ctx = ui.ctx().clone();

        card(ui, |ui| {
            ui.horizontal(|ui| {
                ui.label(muted("接收地址"));
                ui.add(
                    egui::TextEdit::singleline(&mut self.addr)
                        .desired_width(180.0)
                        .hint_text("192.168.1.10:9000"),
                );
                ui.add_space(16.0);
                ui.label(muted("并发连接"));
                ui.add(egui::DragValue::new(&mut self.jobs).range(1..=32));
                ui.add_space(16.0);
                ui.checkbox(&mut self.compress, "zstd 压缩");
                ui.add_enabled_ui(self.compress, |ui| {
                    ui.add_space(12.0);
                    ui.label(muted("级别"));
                    ui.add(egui::DragValue::new(&mut self.level).range(1..=19));
                });
            });
        });

        ui.add_space(8.0);

        card(ui, |ui| {
            ui.horizontal(|ui| {
                if ui.button("选择文件").clicked() {
                    if let Some(files) = rfd::FileDialog::new()
                        .set_title("选择要发送的文件")
                        .set_directory(picker_start_dir())
                        .pick_files()
                    {
                        for f in files {
                            if !self.srcs.contains(&f) {
                                self.srcs.push(f);
                            }
                        }
                    }
                }
                if ui.button("选择目录").clicked() {
                    if let Some(dir) = rfd::FileDialog::new()
                        .set_title("选择要发送的目录")
                        .set_directory(picker_start_dir())
                        .pick_folder()
                    {
                        if !self.srcs.contains(&dir) {
                            self.srcs.push(dir);
                        }
                    }
                }
                let can_clear = !self.running && (!self.srcs.is_empty() || self.has_session);
                if ui.add_enabled(can_clear, egui::Button::new("清空")).clicked() {
                    self.srcs.clear();
                    self.rows.clear();
                    self.has_session = false;
                    self.hint = None;
                    self.error = None;
                }
                ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                    if self.running {
                        if ui.add(danger_button("停止")).clicked() {
                            self.cancel.store(true, Ordering::Relaxed);
                        }
                    } else if ui.add(primary_button("开始发送")).clicked() {
                        self.start(ctx.clone());
                    }
                });
            });
            ui.add_space(4.0);
            if let Some((text, color)) = self.status() {
                ui.label(RichText::new(text).color(color).size(12.5));
            }
        });

        ui.add_space(10.0);
        self.list_ui(ui);
    }

    fn list_ui(&mut self, ui: &mut egui::Ui) {
        let show_rows = self.has_session;
        ui.horizontal(|ui| {
            ui.label(
                RichText::new(if show_rows { "传输明细" } else { "待发送内容" })
                    .size(13.0)
                    .strong(),
            );
            ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                let text = if show_rows {
                    format!("共 {} 个文件", self.rows.len())
                } else {
                    format!("共 {} 项", self.srcs.len())
                };
                ui.label(RichText::new(text).color(MUTED).size(11.5));
            });
        });
        ui.add_space(4.0);

        if show_rows {
            if self.rows.is_empty() {
                ui.horizontal(|ui| {
                    ui.spinner();
                    ui.label(muted("正在展开文件列表…"));
                });
            } else {
                list_card(ui, |ui| rows_ui(ui, &self.rows, true));
            }
            return;
        }

        if self.srcs.is_empty() {
            empty_hint(ui, "点击「选择文件」或「选择目录」添加要发送的内容");
            return;
        }

        list_card(ui, |ui| {
            let mut remove = None;
            egui::ScrollArea::vertical()
                .auto_shrink([false, false])
                .max_height(ui.available_height().max(60.0))
                .show(ui, |ui| {
                    let width = ui.available_width();
                    for (i, path) in self.srcs.iter().enumerate() {
                        ui.horizontal(|ui| {
                            let text = path.display().to_string();
                            ui.add_sized(
                                [(width - 64.0).max(80.0), 18.0],
                                egui::Label::new(RichText::new(&text).size(12.5))
                                    .truncate()
                                    .selectable(false),
                            )
                            .on_hover_text(&text);
                            if !self.running && ui.small_button("移除").clicked() {
                                remove = Some(i);
                            }
                        });
                    }
                });
            if let Some(i) = remove {
                self.srcs.remove(i);
            }
        });
    }
}

// ---------------------------------------------------------------- 接收页

struct RecvPage {
    listen: String,
    out: String,
    running: bool,
    has_session: bool,
    rx: Option<Receiver<Event>>,
    cancel: Arc<AtomicBool>,
    rows: Vec<Row>,
    listening: Option<String>,
    locals: Vec<util::LocalAddr>,
    hint: Option<String>,
    error: Option<String>,
}

impl RecvPage {
    fn new() -> Self {
        Self {
            listen: "0.0.0.0:9000".to_string(),
            out: default_out_dir(),
            running: false,
            has_session: false,
            rx: None,
            cancel: Arc::new(AtomicBool::new(false)),
            rows: Vec::new(),
            listening: None,
            locals: util::local_ipv4_addrs(),
            hint: None,
            error: None,
        }
    }

    fn drain(&mut self) {
        let mut events = Vec::new();
        if let Some(rx) = &self.rx {
            while let Ok(ev) = rx.try_recv() {
                events.push(ev);
            }
        }
        for ev in events {
            match ev {
                Event::Listening { addr } => self.listening = Some(addr),
                Event::Queued { id, name, size } => self.rows.push(Row::new(id, name, size)),
                Event::Stage { id, stage } => {
                    if let Some(row) = row_mut(&mut self.rows, id) {
                        row.stage = stage;
                    }
                }
                Event::Progress { id, done, total } => {
                    if let Some(row) = row_mut(&mut self.rows, id) {
                        row.done = done;
                        row.total = total;
                    }
                }
                Event::Finished { id, outcome } => {
                    if let Some(row) = row_mut(&mut self.rows, id) {
                        if matches!(&outcome, Outcome::Sent | Outcome::Received) {
                            row.done = row.total;
                        }
                        row.outcome = Some(outcome);
                    }
                }
                Event::SessionEnd { error } => {
                    self.running = false;
                    self.error = error;
                    self.rx = None;
                }
                Event::Log(_) => {}
            }
        }
    }

    fn status(&self) -> Option<(String, Color32)> {
        if self.running {
            let (ok, ..) = summary_counts(&self.rows);
            let text = match &self.listening {
                Some(addr) => format!("监听中 {addr}，已接收 {ok} 个文件"),
                None => "正在启动监听…".to_string(),
            };
            return Some((text, OK));
        }
        if let Some(hint) = &self.hint {
            return Some((hint.clone(), WARN));
        }
        if !self.has_session {
            return None;
        }
        if let Some(err) = &self.error {
            return Some((format!("错误：{err}"), DANGER));
        }
        let (ok, skipped, failed, _) = summary_counts(&self.rows);
        if self.rows.is_empty() {
            return Some(("已停止监听（本次未接收文件）".to_string(), MUTED));
        }
        Some((
            format!("已停止监听：成功 {ok}，跳过 {skipped}，失败 {failed}"),
            if failed > 0 { DANGER } else { OK },
        ))
    }

    fn start(&mut self, ctx: egui::Context) {
        let listen = self.listen.trim().to_string();
        let out = self.out.trim().to_string();
        if listen.is_empty() {
            self.hint = Some("请填写监听地址（如 0.0.0.0:9000）".to_string());
            return;
        }
        if out.is_empty() {
            self.hint = Some("请选择保存目录".to_string());
            return;
        }

        self.rows.clear();
        self.has_session = true;
        self.running = true;
        self.hint = None;
        self.error = None;
        self.listening = None;
        self.locals = util::local_ipv4_addrs();
        self.cancel = Arc::new(AtomicBool::new(false));

        let (tx, rx) = mpsc::channel();
        self.rx = Some(rx);
        let cancel = self.cancel.clone();
        let opt = receiver::Options {
            listen,
            out: PathBuf::from(out),
            once: false,
        };
        let sink: Sink = Arc::new(move |ev| {
            let _ = tx.send(ev);
            ctx.request_repaint();
        });
        std::thread::spawn(move || {
            let _ = receiver::run(opt, cancel, &sink);
        });
    }

    fn ui(&mut self, ui: &mut egui::Ui) {
        let ctx = ui.ctx().clone();

        card(ui, |ui| {
            ui.horizontal(|ui| {
                ui.label(muted("监听地址"));
                ui.add(
                    egui::TextEdit::singleline(&mut self.listen)
                        .desired_width(150.0)
                        .hint_text("0.0.0.0:9000"),
                );
                ui.add_space(16.0);
                ui.label(muted("保存目录"));
                let width = (ui.available_width() - 80.0).max(120.0);
                ui.add(
                    egui::TextEdit::singleline(&mut self.out).desired_width(width),
                );
                if ui.button("选择…").clicked() {
                    if let Some(dir) = rfd::FileDialog::new()
                        .set_title("选择保存目录")
                        .set_directory(picker_start_dir())
                        .pick_folder()
                    {
                        self.out = dir.display().to_string();
                    }
                }
            });
        });

        ui.add_space(8.0);

        // 可分享给发送端的地址：局域网、Tailscale / ZeroTier 等虚拟网络
        card(ui, |ui| {
            if listen_is_local_only(&self.listen) {
                ui.label(
                    RichText::new("当前仅监听本机回环地址，其他设备无法连接；建议监听 0.0.0.0")
                        .color(WARN)
                        .size(12.5),
                );
                return;
            }
            ui.horizontal_wrapped(|ui| {
                ui.label(muted("本机地址"));
                if self.locals.is_empty() {
                    ui.label(muted("未检测到可用的局域网/虚拟网络地址"));
                    return;
                }
                let port = listen_port(&self.listen);
                for addr in &self.locals {
                    let text = match port {
                        Some(port) => format!("{}:{}", addr.ip, port),
                        None => addr.ip.to_string(),
                    };
                    let label = format!("{text}（{}）", addr.label);
                    if ui
                        .add(
                            egui::Button::new(
                                RichText::new(label).color(PRIMARY).size(12.5),
                            )
                            .frame(false),
                        )
                        .on_hover_text("点击复制，发给对方")
                        .clicked()
                    {
                        ui.ctx().copy_text(text);
                    }
                }
            });
        });

        ui.add_space(8.0);

        card(ui, |ui| {
            ui.horizontal(|ui| {
                if self.running {
                    if ui.add(danger_button("停止监听")).clicked() {
                        self.cancel.store(true, Ordering::Relaxed);
                    }
                } else if ui.add(primary_button("开始监听")).clicked() {
                    self.start(ctx.clone());
                }
            });
            ui.add_space(4.0);
            if let Some((text, color)) = self.status() {
                ui.label(RichText::new(text).color(color).size(12.5));
            }
        });

        ui.add_space(10.0);

        ui.horizontal(|ui| {
            ui.label(RichText::new("接收明细").size(13.0).strong());
            ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                ui.label(
                    RichText::new(format!("共 {} 个文件", self.rows.len()))
                        .color(MUTED)
                        .size(11.5),
                );
            });
        });
        ui.add_space(4.0);

        if self.rows.is_empty() {
            if self.running {
                ui.horizontal(|ui| {
                    ui.spinner();
                    ui.label(muted("等待发送端连接…"));
                });
            } else {
                empty_hint(ui, "点击「开始监听」，等待发送端连接");
            }
        } else {
            list_card(ui, |ui| rows_ui(ui, &self.rows, false));
        }
    }
}

// ---------------------------------------------------------------- 应用

pub struct GuiApp {
    tab: Tab,
    send: SendPage,
    recv: RecvPage,
}

impl GuiApp {
    fn new(cc: &eframe::CreationContext<'_>) -> Self {
        install_fonts(&cc.egui_ctx);
        apply_style(&cc.egui_ctx);
        Self {
            tab: Tab::Send,
            send: SendPage::new(),
            recv: RecvPage::new(),
        }
    }

    fn header(&mut self, ui: &mut egui::Ui) {
        ui.horizontal(|ui| {
            ui.label(RichText::new("ft").color(PRIMARY).size(20.0).strong());
            ui.label(RichText::new("文件传输").color(INK).size(14.5));
            ui.add_space(20.0);
            ui.selectable_value(&mut self.tab, Tab::Send, RichText::new("发送").size(13.5));
            ui.selectable_value(&mut self.tab, Tab::Recv, RichText::new("接收").size(13.5));
            ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                ui.label(
                    RichText::new(concat!("v", env!("CARGO_PKG_VERSION")))
                        .color(MUTED)
                        .size(11.5),
                );
            });
        });
    }
}

impl eframe::App for GuiApp {
    fn ui(&mut self, ui: &mut egui::Ui, _frame: &mut eframe::Frame) {
        self.send.drain();
        self.recv.drain();

        egui::Panel::top("header")
            .frame(
                egui::Frame::NONE
                    .fill(CARD)
                    .stroke(Stroke::new(1.0, BORDER))
                    .inner_margin(egui::Margin::symmetric(16, 9)),
            )
            .show(ui, |ui| self.header(ui));

        egui::CentralPanel::default()
            .frame(
                egui::Frame::NONE
                    .fill(BG)
                    .inner_margin(egui::Margin::symmetric(16, 12)),
            )
            .show(ui, |ui| match self.tab {
                Tab::Send => self.send.ui(ui),
                Tab::Recv => self.recv.ui(ui),
            });
    }
}

pub fn run() -> eframe::Result {
    let options = eframe::NativeOptions {
        viewport: egui::ViewportBuilder::default()
            .with_inner_size([1000.0, 700.0])
            .with_min_inner_size([820.0, 560.0])
            .with_title("ft 文件传输"),
        ..Default::default()
    };
    eframe::run_native(
        "ft 文件传输",
        options,
        Box::new(|cc| Ok(Box::new(GuiApp::new(cc)))),
    )
}

// ---------------------------------------------------------------- 样式与绘制

/// 接收页默认保存目录：优先用户「下载」目录，其次当前工作目录
fn default_out_dir() -> String {
    let home = std::env::var_os("USERPROFILE").or_else(|| std::env::var_os("HOME"));
    if let Some(home) = home {
        let downloads = PathBuf::from(home).join("Downloads");
        if downloads.is_dir() {
            return downloads.display().to_string();
        }
    }
    std::env::current_dir()
        .map(|p| p.display().to_string())
        .unwrap_or_else(|_| ".".to_string())
}

/// 文件选择框的默认起始目录：优先用户主目录
fn picker_start_dir() -> PathBuf {
    std::env::var_os("USERPROFILE")
        .or_else(|| std::env::var_os("HOME"))
        .map(PathBuf::from)
        .or_else(|| std::env::current_dir().ok())
        .unwrap_or_else(|| PathBuf::from("."))
}

/// 从监听地址中取出端口，用于拼接可分享地址
fn listen_port(addr: &str) -> Option<u16> {
    let addr = addr.trim();
    addr.rsplit_once(':')
        .and_then(|(_, port)| port.trim().parse().ok())
        .or_else(|| addr.parse().ok())
}

/// 是否只监听本机回环（此时其他设备无法连接）
fn listen_is_local_only(addr: &str) -> bool {
    let addr = addr.trim();
    let host = addr
        .rsplit_once(':')
        .map(|(host, _)| host)
        .unwrap_or(addr);
    host == "localhost" || host == "::1" || host == "[::1]" || host.starts_with("127.")
}

fn install_fonts(ctx: &egui::Context) {
    const CANDIDATES: &[&str] = &[
        "C:/Windows/Fonts/msyh.ttc",
        "C:/Windows/Fonts/msyhbd.ttc",
        "C:/Windows/Fonts/Deng.ttf",
        "C:/Windows/Fonts/simhei.ttf",
        "C:/Windows/Fonts/simsun.ttc",
        "/System/Library/Fonts/PingFang.ttc",
        "/System/Library/Fonts/Hiragino Sans GB.ttc",
        "/System/Library/Fonts/STHeiti Light.ttc",
        "/usr/share/fonts/opentype/noto/NotoSansCJK-Regular.ttc",
        "/usr/share/fonts/truetype/wqy/wqy-microhei.ttc",
    ];
    let Some((name, bytes)) = CANDIDATES.iter().find_map(|path| {
        std::fs::read(path).ok().map(|b| {
            let name = PathBuf::from(path)
                .file_name()
                .map(|s| s.to_string_lossy().into_owned())
                .unwrap_or_else(|| "cjk".to_string());
            (name, b)
        })
    }) else {
        return;
    };

    let mut fonts = egui::FontDefinitions::default();
    fonts
        .font_data
        .insert(name.clone(), Arc::new(egui::FontData::from_owned(bytes)));
    for family in [egui::FontFamily::Proportional, egui::FontFamily::Monospace] {
        fonts
            .families
            .entry(family)
            .or_default()
            .push(name.clone());
    }
    ctx.set_fonts(fonts);
}

fn apply_style(ctx: &egui::Context) {
    ctx.set_theme(egui::Theme::Light);
    ctx.style_mut_of(egui::Theme::Light, |style| {
        style.spacing.item_spacing = egui::vec2(8.0, 7.0);
        style.spacing.button_padding = egui::vec2(12.0, 5.0);
        style.spacing.interact_size = egui::vec2(40.0, 26.0);
        style.text_styles.insert(
            egui::TextStyle::Body,
            egui::FontId::new(13.5, egui::FontFamily::Proportional),
        );
        style.text_styles.insert(
            egui::TextStyle::Button,
            egui::FontId::new(13.5, egui::FontFamily::Proportional),
        );
        style.text_styles.insert(
            egui::TextStyle::Small,
            egui::FontId::new(11.5, egui::FontFamily::Proportional),
        );
        style.text_styles.insert(
            egui::TextStyle::Monospace,
            egui::FontId::new(12.5, egui::FontFamily::Monospace),
        );

        let mut visuals = egui::Visuals::light();
        visuals.panel_fill = BG;
        visuals.window_fill = CARD;
        visuals.extreme_bg_color = Color32::WHITE;
        visuals.faint_bg_color = Color32::from_rgb(0xf8, 0xf9, 0xfc);
        visuals.override_text_color = Some(INK);
        visuals.hyperlink_color = PRIMARY;
        visuals.selection.bg_fill = PRIMARY_SOFT;
        visuals.selection.stroke = Stroke::new(1.0, PRIMARY);

        let radius = egui::CornerRadius::same(6);
        for widget in [
            &mut visuals.widgets.inactive,
            &mut visuals.widgets.hovered,
            &mut visuals.widgets.active,
            &mut visuals.widgets.open,
        ] {
            widget.corner_radius = radius;
        }
        visuals.widgets.inactive.weak_bg_fill = CARD;
        visuals.widgets.inactive.bg_fill = Color32::from_rgb(0xf0, 0xf2, 0xf7);
        visuals.widgets.inactive.bg_stroke = Stroke::new(1.0, BORDER);
        visuals.widgets.hovered.weak_bg_fill = Color32::from_rgb(0xf5, 0xf8, 0xff);
        visuals.widgets.hovered.bg_fill = Color32::from_rgb(0xe9, 0xef, 0xfc);
        visuals.widgets.hovered.bg_stroke = Stroke::new(1.0, Color32::from_rgb(0x9a, 0xac, 0xe6));
        visuals.widgets.active.weak_bg_fill = Color32::from_rgb(0xe3, 0xeb, 0xfa);
        visuals.widgets.active.bg_fill = PRIMARY_SOFT;
        visuals.widgets.active.bg_stroke = Stroke::new(1.0, PRIMARY);
        visuals.widgets.noninteractive.bg_stroke = Stroke::new(1.0, BORDER);

        style.visuals = visuals;
    });
}

fn card<R>(ui: &mut egui::Ui, add: impl FnOnce(&mut egui::Ui) -> R) -> R {
    // 卡片统一撑满可用宽度，避免内容少的卡片宽度参差
    let width = (ui.available_width() - 24.0).max(80.0);
    egui::Frame::NONE
        .fill(CARD)
        .stroke(Stroke::new(1.0, BORDER))
        .corner_radius(egui::CornerRadius::same(8))
        .inner_margin(egui::Margin::symmetric(12, 10))
        .show(ui, |ui| {
            ui.set_min_width(width);
            add(ui)
        })
        .inner
}

fn list_card<R>(ui: &mut egui::Ui, add: impl FnOnce(&mut egui::Ui) -> R) -> R {
    let height = ui.available_height();
    egui::Frame::NONE
        .fill(CARD)
        .stroke(Stroke::new(1.0, BORDER))
        .corner_radius(egui::CornerRadius::same(8))
        .inner_margin(egui::Margin::symmetric(10, 8))
        .show(ui, |ui| {
            ui.set_min_height((height - 20.0).max(80.0));
            add(ui)
        })
        .inner
}

fn empty_hint(ui: &mut egui::Ui, text: &str) {
    list_card(ui, |ui| {
        ui.centered_and_justified(|ui| {
            ui.label(RichText::new(text).color(MUTED).size(13.0));
        });
    });
}

fn muted(text: &str) -> RichText {
    RichText::new(text).color(MUTED).size(12.5)
}

fn primary_button(text: &str) -> egui::Button<'static> {
    egui::Button::new(RichText::new(text).color(Color32::WHITE).size(13.5))
        .fill(PRIMARY)
        .min_size(egui::vec2(96.0, 26.0))
}

fn danger_button(text: &str) -> egui::Button<'static> {
    egui::Button::new(RichText::new(text).color(DANGER).size(13.5))
        .min_size(egui::vec2(96.0, 26.0))
}

fn rows_ui(ui: &mut egui::Ui, rows: &[Row], is_send: bool) {
    let width = ui.available_width();
    egui::ScrollArea::vertical()
        .auto_shrink([false, false])
        .max_height(ui.available_height().max(60.0))
        .show(ui, |ui| {
            for row in rows {
                row_ui(ui, row, width, is_send);
            }
        });
}

fn row_ui(ui: &mut egui::Ui, row: &Row, width: f32, is_send: bool) {
    let (label, color) = status_of(row, is_send);
    let fraction = if row.total > 0 {
        (row.done as f32 / row.total as f32).clamp(0.0, 1.0)
    } else {
        0.0
    };
    let size_width = 118.0;
    let name_width = (width * 0.38).clamp(140.0, 420.0);
    let bar_width = (width - name_width - 54.0 - size_width - 24.0).max(80.0);

    ui.horizontal(|ui| {
        let status = ui.add_sized(
            [54.0, 18.0],
            egui::Label::new(RichText::new(label).color(color).size(12.0)).selectable(false),
        );
        if let Some(Outcome::Failed(msg)) = &row.outcome {
            status.on_hover_text(msg);
        }
        ui.add_sized(
            [name_width, 18.0],
            egui::Label::new(RichText::new(&row.name).size(12.5))
                .truncate()
                .selectable(false),
        )
        .on_hover_text(&row.name);
        ui.add_sized(
            [bar_width, 10.0],
            egui::ProgressBar::new(fraction).fill(color).text(""),
        );
        ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
            ui.add_sized(
                [size_width, 18.0],
                egui::Label::new(RichText::new(size_text(row)).color(MUTED).size(11.5))
                    .selectable(false),
            );
        });
    });
}

fn size_text(row: &Row) -> String {
    if row.outcome.is_none() && row.done > 0 {
        format!("{} / {}", util::human(row.done), util::human(row.size))
    } else {
        util::human(row.size)
    }
}

fn status_of(row: &Row, is_send: bool) -> (&'static str, Color32) {
    if let Some(outcome) = &row.outcome {
        return match outcome {
            Outcome::Sent | Outcome::Received => ("完成", OK),
            Outcome::Skipped => ("已跳过", ACCENT),
            Outcome::Failed(_) => ("失败", DANGER),
            Outcome::Cancelled => ("已取消", MUTED),
        };
    }
    match row.stage {
        Stage::Queued => ("等待", MUTED),
        Stage::Hashing | Stage::Verifying => ("校验", PRIMARY),
        Stage::Transferring => {
            if is_send {
                ("发送", PRIMARY)
            } else {
                ("接收", PRIMARY)
            }
        }
    }
}
