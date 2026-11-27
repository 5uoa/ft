//! 命令行入口：发送 / 接收 / 打开图形界面。

use clap::{Parser, Subcommand};
use indicatif::{MultiProgress, ProgressDrawTarget};
use std::path::PathBuf;
use std::sync::atomic::AtomicBool;
use std::sync::Arc;

use ft::events;
use ft::receiver;
use ft::sender;

#[derive(Parser)]
#[command(
    name = "ft",
    version,
    about = "跨平台文件收发工具：TCP 传输 / 断点续传 / SHA-256 校验 / zstd 压缩\n不带子命令时打开图形界面"
)]
struct Cli {
    #[command(subcommand)]
    cmd: Option<Cmd>,
}

#[derive(Subcommand)]
enum Cmd {
    /// 发送文件或目录（支持多个路径，目录会递归展开）
    Send {
        /// 文件或目录路径，可指定多个
        #[arg(required = true, value_name = "SRC")]
        src: Vec<PathBuf>,
        /// 接收端地址，例如 192.168.1.10:9000
        #[arg(long, value_name = "ADDR")]
        to: String,
        /// 并发连接数
        #[arg(short = 'j', long, default_value_t = 4, value_name = "N")]
        jobs: usize,
        /// 启用 zstd 分块压缩（适合文本、日志等可压缩数据）
        #[arg(short = 'c', long)]
        compress: bool,
        /// zstd 压缩级别（1-19，越大越省带宽但越耗 CPU）
        #[arg(long, default_value_t = 3, value_parser = clap::value_parser!(i32).range(1..=19))]
        level: i32,
    },
    /// 接收文件并保存到本地目录
    Recv {
        /// 监听地址
        #[arg(short, long, default_value = "0.0.0.0:9000", value_name = "ADDR")]
        listen: String,
        /// 保存目录（不存在会自动创建）
        #[arg(short, long, default_value = ".", value_name = "DIR")]
        out: PathBuf,
        /// 处理完一个连接后退出（适合脚本化/一次性传输）
        #[arg(long)]
        once: bool,
    },
    /// 打开图形界面
    Gui,
}

fn main() {
    enable_utf8_console();
    let cli = Cli::parse();

    let result: anyhow::Result<()> = match cli.cmd {
        None | Some(Cmd::Gui) => ft::gui::run().map_err(|e| anyhow::anyhow!("{e}")),
        Some(Cmd::Send {
            src,
            to,
            jobs,
            compress,
            level,
        }) => {
            let mp = Arc::new(MultiProgress::with_draw_target(ProgressDrawTarget::stdout()));
            let sink = events::cli_sink(mp, "send");
            sender::run(
                src,
                sender::Options {
                    to,
                    jobs,
                    compress,
                    level,
                },
                Arc::new(AtomicBool::new(false)),
                &sink,
            )
        }
        Some(Cmd::Recv {
            listen,
            out,
            once,
        }) => {
            let mp = Arc::new(MultiProgress::with_draw_target(ProgressDrawTarget::stdout()));
            let sink = events::cli_sink(mp, "recv");
            receiver::run(
                receiver::Options { listen, out, once },
                Arc::new(AtomicBool::new(false)),
                &sink,
            )
        }
    };

    if let Err(e) = result {
        eprintln!("错误: {e:#}");
        std::process::exit(1);
    }
}

/// Windows 老式控制台默认 GBK，切到 UTF-8 才能正确显示中文输出
#[cfg(windows)]
fn enable_utf8_console() {
    extern "system" {
        fn SetConsoleOutputCP(code_page: u32) -> i32;
        fn SetConsoleCP(code_page: u32) -> i32;
    }
    const CP_UTF8: u32 = 65001;
    unsafe {
        SetConsoleOutputCP(CP_UTF8);
        SetConsoleCP(CP_UTF8);
    }
}

#[cfg(not(windows))]
fn enable_utf8_console() {}
