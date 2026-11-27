//! 发送端：展开文件列表 → 多线程并发建连 → 发送 Hello 协商偏移 → 分块（可选 zstd）发送 → 等待校验回执。

use anyhow::{bail, Context, Result};
use std::collections::VecDeque;
use std::fs::File;
use std::io::{Read, Seek, SeekFrom, Write};
use std::net::{SocketAddr, TcpStream};
use std::path::{Component, Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use walkdir::WalkDir;

use crate::events::{Event, Outcome, Sink, Stage};
use crate::proto::{self, Msg, PROTOCOL_VERSION};
use crate::util::{self, CHUNK_SIZE};

pub struct Options {
    pub to: String,
    pub jobs: usize,
    pub compress: bool,
    pub level: i32,
}

struct Entry {
    id: u64,
    wire: String,
    path: PathBuf,
    size: u64,
}

#[derive(Default)]
struct Stats {
    sent: AtomicU64,
    skipped: AtomicU64,
    failed: AtomicU64,
    cancelled: AtomicU64,
}

pub fn run(
    srcs: Vec<PathBuf>,
    opt: Options,
    cancel: Arc<AtomicBool>,
    sink: &Sink,
) -> Result<()> {
    let result = run_inner(srcs, opt, &cancel, sink);
    let error = result.as_ref().err().map(|e| format!("{e:#}"));
    sink(Event::SessionEnd { error });
    result
}

fn run_inner(
    srcs: Vec<PathBuf>,
    opt: Options,
    cancel: &AtomicBool,
    sink: &Sink,
) -> Result<()> {
    let mut files = collect_files(&srcs)?;
    if files.is_empty() {
        bail!("没有找到可发送的文件");
    }
    let addr = util::resolve_addr(&opt.to)?;
    let total = files.len();
    let jobs = opt.jobs.max(1).min(total);
    sink(Event::Log(format!(
        "目标 {addr}，共 {total} 个文件，并发 {jobs}"
    )));

    for (i, f) in files.iter_mut().enumerate() {
        f.id = i as u64;
    }
    for f in &files {
        sink(Event::Queued {
            id: f.id,
            name: f.wire.clone(),
            size: f.size,
        });
    }

    let queue = Mutex::new(VecDeque::from(files));
    let stats = Stats::default();
    let compress = opt.compress;
    let level = opt.level;

    std::thread::scope(|scope| {
        for _ in 0..jobs {
            let queue = &queue;
            let stats = &stats;
            scope.spawn(move || loop {
                // 锁只在取任务时持有，避免串行化传输
                if cancel.load(Ordering::Relaxed) {
                    break;
                }
                let next = { queue.lock().expect("任务队列锁").pop_front() };
                let Some(entry) = next else { break };

                match send_one(addr, &entry, compress, level, sink, cancel) {
                    Ok(outcome) => {
                        match &outcome {
                            Outcome::Sent => {
                                stats.sent.fetch_add(1, Ordering::Relaxed);
                                sink(Event::Log(format!(
                                    "[完成] {}（{}）",
                                    entry.wire,
                                    util::human(entry.size)
                                )));
                            }
                            Outcome::Skipped => {
                                stats.skipped.fetch_add(1, Ordering::Relaxed);
                                sink(Event::Log(format!(
                                    "[跳过] {}（接收端已有相同文件）",
                                    entry.wire
                                )));
                            }
                            _ => {}
                        }
                        sink(Event::Finished {
                            id: entry.id,
                            outcome,
                        });
                    }
                    Err(e) => {
                        let msg = format!("{e:#}");
                        if cancel.load(Ordering::Relaxed) {
                            stats.cancelled.fetch_add(1, Ordering::Relaxed);
                            sink(Event::Log(format!("[取消] {}", entry.wire)));
                            sink(Event::Finished {
                                id: entry.id,
                                outcome: Outcome::Cancelled,
                            });
                        } else {
                            stats.failed.fetch_add(1, Ordering::Relaxed);
                            sink(Event::Log(format!("[失败] {}: {msg}", entry.wire)));
                            sink(Event::Finished {
                                id: entry.id,
                                outcome: Outcome::Failed(msg),
                            });
                        }
                    }
                }
            });
        }
    });

    let sent = stats.sent.load(Ordering::Relaxed);
    let skipped = stats.skipped.load(Ordering::Relaxed);
    let failed = stats.failed.load(Ordering::Relaxed);
    let cancelled = stats.cancelled.load(Ordering::Relaxed);
    let mut summary = format!("完成：成功 {sent}，跳过 {skipped}，失败 {failed}");
    if cancelled > 0 {
        summary.push_str(&format!("，取消 {cancelled}"));
    }
    sink(Event::Log(summary));

    if cancelled > 0 {
        bail!("已取消");
    }
    if failed > 0 {
        bail!("{failed} 个文件发送失败");
    }
    Ok(())
}

fn send_one(
    addr: SocketAddr,
    entry: &Entry,
    compress: bool,
    level: i32,
    sink: &Sink,
    cancel: &AtomicBool,
) -> Result<Outcome> {
    // 先算整文件 SHA-256（续传时接收端据此做最终校验）
    sink(Event::Stage {
        id: entry.id,
        stage: Stage::Hashing,
    });
    let mut hashed = 0u64;
    let digest = util::sha256_file(&entry.path, |n| {
        hashed += n;
        sink(Event::Progress {
            id: entry.id,
            done: hashed,
            total: entry.size,
        });
    })?;
    if cancel.load(Ordering::Relaxed) {
        bail!("已取消");
    }

    let mut stream = TcpStream::connect(addr).with_context(|| format!("无法连接 {addr}"))?;
    stream.set_nodelay(true).ok();

    proto::write_msg(
        &mut stream,
        &Msg::Hello {
            v: PROTOCOL_VERSION,
            path: entry.wire.clone(),
            size: entry.size,
            sha256: digest,
            compress,
        },
    )?;

    let (offset, skip) = match proto::read_msg(&mut stream)? {
        Msg::Plan { offset, skip } => (offset, skip),
        Msg::Ack { ok: false, msg } => bail!("接收端拒绝接收: {msg}"),
        other => bail!("协议错误，期望 Plan，收到 {other:?}"),
    };
    if skip {
        return Ok(Outcome::Skipped);
    }
    if offset > entry.size {
        bail!(
            "接收端返回的续传偏移 {offset} 超出文件大小 {}",
            entry.size
        );
    }
    if offset > 0 {
        sink(Event::Log(format!(
            "[续传] {} 从 {} 继续",
            entry.wire,
            util::human(offset)
        )));
    }

    sink(Event::Stage {
        id: entry.id,
        stage: Stage::Transferring,
    });
    sink(Event::Progress {
        id: entry.id,
        done: offset,
        total: entry.size,
    });

    let mut file = File::open(&entry.path)?;
    if offset > 0 {
        file.seek(SeekFrom::Start(offset))?;
    }
    let mut compressor = if compress {
        Some(zstd::bulk::Compressor::new(level)?)
    } else {
        None
    };

    let mut buf = vec![0u8; CHUNK_SIZE];
    let mut pos = offset;
    while pos < entry.size {
        if cancel.load(Ordering::Relaxed) {
            bail!("已取消");
        }
        let want = std::cmp::min(CHUNK_SIZE as u64, entry.size - pos) as usize;
        file.read_exact(&mut buf[..want])?;

        let compressed_buf: Vec<u8>;
        let (payload, is_compressed): (&[u8], bool) = match compressor.as_mut() {
            Some(c) => {
                compressed_buf = c.compress(&buf[..want])?;
                (&compressed_buf, true)
            }
            None => (&buf[..want], false),
        };

        proto::write_msg(
            &mut stream,
            &Msg::Chunk {
                offset: pos,
                raw_len: want as u32,
                comp_len: payload.len() as u32,
                compressed: is_compressed,
            },
        )?;
        stream.write_all(payload)?;

        pos += want as u64;
        sink(Event::Progress {
            id: entry.id,
            done: pos,
            total: entry.size,
        });
    }

    proto::write_msg(&mut stream, &Msg::Done)?;
    stream.flush()?;

    match proto::read_msg(&mut stream)? {
        Msg::Ack { ok: true, .. } => Ok(Outcome::Sent),
        Msg::Ack { ok: false, msg } => bail!("接收端校验未通过: {msg}"),
        other => bail!("协议错误，期望 Ack，收到 {other:?}"),
    }
}

/// 把界面/命令行选择的路径展开为 (线路相对路径, 本地路径, 大小)；目录递归展开，跳过未完成的 .ftpart
fn collect_files(srcs: &[PathBuf]) -> Result<Vec<Entry>> {
    let mut out = Vec::new();
    for src in srcs {
        let meta =
            std::fs::metadata(src).with_context(|| format!("无法访问 {}", src.display()))?;
        if meta.is_file() {
            let name = src
                .file_name()
                .ok_or_else(|| anyhow::anyhow!("非法文件名: {}", src.display()))?;
            out.push(Entry {
                id: 0,
                wire: name.to_string_lossy().into_owned(),
                path: src.clone(),
                size: meta.len(),
            });
        } else if meta.is_dir() {
            // 目录整体发送，保留目录名作为顶层路径
            let base = src
                .file_name()
                .map(|s| s.to_string_lossy().into_owned())
                .or_else(|| {
                    std::fs::canonicalize(src)
                        .ok()
                        .and_then(|p| p.file_name().map(|s| s.to_string_lossy().into_owned()))
                })
                .ok_or_else(|| anyhow::anyhow!("请指定带名称的目录: {}", src.display()))?;

            for entry in WalkDir::new(src).follow_links(false) {
                let entry = entry.with_context(|| format!("遍历目录失败: {}", src.display()))?;
                if !entry.file_type().is_file() {
                    continue;
                }
                if entry.path().to_string_lossy().ends_with(".ftpart") {
                    continue;
                }
                let rel = entry.path().strip_prefix(src).with_context(|| {
                    format!("无法计算相对路径: {}", entry.path().display())
                })?;
                let size = entry
                    .metadata()
                    .with_context(|| format!("无法读取 {}", entry.path().display()))?
                    .len();
                out.push(Entry {
                    id: 0,
                    wire: join_wire(&base, rel),
                    path: entry.path().to_path_buf(),
                    size,
                });
            }
        } else {
            bail!("不支持的路径类型: {}", src.display());
        }
    }
    Ok(out)
}

fn join_wire(base: &str, rel: &Path) -> String {
    let mut parts = vec![base.to_string()];
    for comp in rel.components() {
        if let Component::Normal(s) = comp {
            parts.push(s.to_string_lossy().into_owned());
        }
    }
    parts.join("/")
}
