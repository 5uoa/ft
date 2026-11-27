//! 接收端：监听端口，每个连接一个线程；支持断点续传、重复文件跳过、整文件 SHA-256 校验后原子落盘。
//! 监听循环可被 cancel 标志随时停止（图形界面「停止监听」）。

use anyhow::{bail, Context, Result};
use std::fs::OpenOptions;
use std::io::{Read, Write};
use std::net::{TcpListener, TcpStream};
use std::path::Path;
use std::sync::atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering};
use std::sync::Arc;
use std::time::Duration;

use crate::events::{Event, Outcome, Sink, Stage};
use crate::proto::{self, Msg, PROTOCOL_VERSION};
use crate::util::{self, CHUNK_SIZE};

pub struct Options {
    pub listen: String,
    pub out: std::path::PathBuf,
    pub once: bool,
}

pub fn run(opt: Options, cancel: Arc<AtomicBool>, sink: &Sink) -> Result<()> {
    let result = run_inner(opt, &cancel, sink);
    let error = result.as_ref().err().map(|e| format!("{e:#}"));
    sink(Event::SessionEnd { error });
    result
}

fn run_inner(opt: Options, cancel: &AtomicBool, sink: &Sink) -> Result<()> {
    std::fs::create_dir_all(&opt.out)
        .with_context(|| format!("无法创建保存目录 {}", opt.out.display()))?;
    let listener = TcpListener::bind(&opt.listen)
        .with_context(|| format!("无法监听 {}", opt.listen))?;
    listener.set_nonblocking(true)?;
    let local = listener.local_addr()?;
    sink(Event::Listening {
        addr: local.to_string(),
    });
    sink(Event::Log(format!(
        "监听 {local}，保存到 {}",
        opt.out.display()
    )));

    // 让用户直接看到可分享给对端的地址（跨网络时通常是 Tailscale 100.x 地址）
    let port = local.port();
    if local.ip().is_unspecified() {
        let addrs = util::local_ipv4_addrs();
        if addrs.is_empty() {
            sink(Event::Log("未检测到可用的局域网/虚拟网络地址".to_string()));
        }
        for addr in addrs {
            sink(Event::Log(format!(
                "[地址] {}:{}（{}）",
                addr.ip, port, addr.label
            )));
        }
    } else if local.ip().is_loopback() {
        sink(Event::Log(
            "仅监听本机回环地址，其他设备无法连接".to_string(),
        ));
    }

    let failed = AtomicUsize::new(0);
    let cancelled = AtomicUsize::new(0);
    let next_id = AtomicU64::new(0);

    std::thread::scope(|scope| {
        loop {
            if cancel.load(Ordering::Relaxed) {
                break;
            }
            match listener.accept() {
                Ok((stream, _)) => {
                    // Windows 上 accept 出的连接会继承非阻塞属性，这里显式改回阻塞
                    if let Err(e) = stream.set_nonblocking(false) {
                        sink(Event::Log(format!("设置连接失败: {e}")));
                        continue;
                    }
                    let id = next_id.fetch_add(1, Ordering::Relaxed);
                    let out = &opt.out;
                    let failed = &failed;
                    let cancelled = &cancelled;
                    scope.spawn(move || {
                        if let Err(e) = handle(stream, out, id, sink, cancel) {
                            let msg = format!("{e:#}");
                            if cancel.load(Ordering::Relaxed) {
                                cancelled.fetch_add(1, Ordering::Relaxed);
                                sink(Event::Finished {
                                    id,
                                    outcome: Outcome::Cancelled,
                                });
                                sink(Event::Log(format!("[取消] {msg}")));
                            } else {
                                failed.fetch_add(1, Ordering::Relaxed);
                                sink(Event::Finished {
                                    id,
                                    outcome: Outcome::Failed(msg.clone()),
                                });
                                sink(Event::Log(format!("[失败] {msg}")));
                            }
                        }
                    });
                    if opt.once {
                        break;
                    }
                }
                Err(e) if e.kind() == std::io::ErrorKind::WouldBlock => {
                    std::thread::sleep(Duration::from_millis(60));
                }
                Err(e) => sink(Event::Log(format!("接受连接失败: {e}"))),
            }
        }
    });

    let nfail = failed.load(Ordering::Relaxed);
    let ncancel = cancelled.load(Ordering::Relaxed);
    if cancel.load(Ordering::Relaxed) {
        if ncancel > 0 {
            sink(Event::Log(format!("已停止监听，中断 {ncancel} 个连接")));
        } else {
            sink(Event::Log("已停止监听".to_string()));
        }
    }
    if nfail > 0 {
        bail!("{nfail} 个连接处理失败");
    }
    Ok(())
}

fn handle(
    mut stream: TcpStream,
    out_dir: &Path,
    id: u64,
    sink: &Sink,
    cancel: &AtomicBool,
) -> Result<()> {
    stream.set_nodelay(true).ok();
    let peer = stream
        .peer_addr()
        .map(|a| a.to_string())
        .unwrap_or_else(|_| "未知来源".into());

    let (v, wire, size, want_sha, compress) = match proto::read_msg(&mut stream)? {
        Msg::Hello {
            v,
            path,
            size,
            sha256,
            compress,
        } => (v, path, size, sha256, compress),
        other => bail!("客户端协议错误，期望 Hello，收到 {other:?}"),
    };

    if v != PROTOCOL_VERSION {
        let msg = format!("协议版本不匹配：客户端 {v}，服务端 {PROTOCOL_VERSION}");
        proto::write_msg(
            &mut stream,
            &Msg::Ack {
                ok: false,
                msg: msg.clone(),
            },
        )?;
        bail!("{msg}");
    }

    sink(Event::Queued {
        id,
        name: wire.clone(),
        size,
    });

    let rel = util::sanitize_rel_path(&wire)?;
    let final_path = out_dir.join(&rel);
    if let Some(parent) = final_path.parent() {
        std::fs::create_dir_all(parent)
            .with_context(|| format!("无法创建目录 {}", parent.display()))?;
    }
    let part_path = util::part_path_for(&final_path);

    // 目标已存在且校验一致：直接跳过，省一次全量传输
    if final_path.is_file() {
        let same_size = final_path
            .metadata()
            .map(|m| m.len() == size)
            .unwrap_or(false);
        if same_size {
            sink(Event::Stage {
                id,
                stage: Stage::Hashing,
            });
            let mut hashed = 0u64;
            let existing = util::sha256_file(&final_path, |n| {
                hashed += n;
                sink(Event::Progress {
                    id,
                    done: hashed,
                    total: size,
                });
            })?;
            if existing.eq_ignore_ascii_case(&want_sha) {
                std::fs::remove_file(&part_path).ok();
                proto::write_msg(
                    &mut stream,
                    &Msg::Plan {
                        offset: 0,
                        skip: true,
                    },
                )?;
                sink(Event::Log(format!(
                    "[跳过] {} 已存在相同文件，来自 {peer}",
                    rel.display()
                )));
                sink(Event::Finished {
                    id,
                    outcome: Outcome::Skipped,
                });
                return Ok(());
            }
        }
    }

    // 断点续传：以 .ftpart 现有长度作为偏移
    let mut offset = 0u64;
    if part_path.exists() {
        let len = part_path.metadata()?.len();
        if len > size {
            std::fs::remove_file(&part_path)?;
        } else {
            offset = len;
        }
    }
    if offset > 0 {
        sink(Event::Log(format!(
            "[续传] {} 从 {} 继续",
            rel.display(),
            util::human(offset)
        )));
    }

    proto::write_msg(&mut stream, &Msg::Plan { offset, skip: false })?;

    sink(Event::Stage {
        id,
        stage: Stage::Transferring,
    });
    sink(Event::Progress {
        id,
        done: offset,
        total: size,
    });
    receive_into(&mut stream, &part_path, size, offset, id, sink, cancel)?;

    sink(Event::Stage {
        id,
        stage: Stage::Verifying,
    });
    let mut verified = 0u64;
    let actual = util::sha256_file(&part_path, |n| {
        verified += n;
        sink(Event::Progress {
            id,
            done: verified,
            total: size,
        });
    })?;

    if !actual.eq_ignore_ascii_case(&want_sha) {
        std::fs::remove_file(&part_path).ok();
        proto::write_msg(
            &mut stream,
            &Msg::Ack {
                ok: false,
                msg: format!("SHA-256 不匹配（期望 {want_sha}，实际 {actual}）"),
            },
        )?;
        bail!("{} SHA-256 校验失败，已删除损坏的分片", rel.display());
    }

    // Windows 上目标存在时 rename 会失败，先移除
    if final_path.exists() {
        std::fs::remove_file(&final_path)
            .with_context(|| format!("无法覆盖已存在的 {}", final_path.display()))?;
    }
    std::fs::rename(&part_path, &final_path)
        .with_context(|| format!("无法完成落盘 {}", final_path.display()))?;

    proto::write_msg(
        &mut stream,
        &Msg::Ack {
            ok: true,
            msg: "ok".into(),
        },
    )?;

    sink(Event::Log(format!(
        "[完成] {}（{}{}）来自 {}",
        rel.display(),
        util::human(size),
        if compress { ", zstd" } else { "" },
        peer
    )));
    sink(Event::Finished {
        id,
        outcome: Outcome::Received,
    });
    Ok(())
}

/// 接收全部数据块并按偏移追加写入 .ftpart，返回最终字节数
fn receive_into(
    stream: &mut TcpStream,
    part_path: &Path,
    size: u64,
    offset: u64,
    id: u64,
    sink: &Sink,
    cancel: &AtomicBool,
) -> Result<u64> {
    let mut file = OpenOptions::new()
        .create(true)
        .append(true)
        .open(part_path)
        .with_context(|| format!("无法写入 {}", part_path.display()))?;
    let mut decompressor = zstd::bulk::Decompressor::new()?;

    let mut pos = offset;
    loop {
        if cancel.load(Ordering::Relaxed) {
            bail!("已取消");
        }
        match proto::read_msg(stream)? {
            Msg::Chunk {
                offset: chunk_offset,
                raw_len,
                comp_len,
                compressed,
            } => {
                if chunk_offset != pos {
                    bail!("数据块偏移不连续：期望 {pos}，收到 {chunk_offset}");
                }
                if raw_len as usize > CHUNK_SIZE || comp_len as usize > CHUNK_SIZE * 2 {
                    bail!("非法数据块长度：raw {raw_len}，comp {comp_len}");
                }
                let mut payload = vec![0u8; comp_len as usize];
                stream.read_exact(&mut payload).context("连接中断，数据未收完")?;

                let data = if compressed {
                    decompressor.decompress(&payload, raw_len as usize)?
                } else {
                    payload
                };
                if data.len() != raw_len as usize {
                    bail!("数据块解压后长度不符");
                }

                file.write_all(&data)?;
                pos += raw_len as u64;
                if pos > size {
                    bail!("收到超出声明大小 {size} 的数据");
                }
                sink(Event::Progress {
                    id,
                    done: pos,
                    total: size,
                });
            }
            Msg::Done => break,
            other => bail!("协议错误，期望 Chunk/Done，收到 {other:?}"),
        }
    }
    file.flush()?;

    if pos != size {
        bail!("数据不完整：收到 {pos} / {size} 字节（已保留分片，可续传）");
    }
    Ok(pos)
}
