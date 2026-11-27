//! 通用工具：分块常量、地址解析、SHA-256、路径安全校验、进度条样式。

use anyhow::{bail, Context, Result};
use indicatif::{MultiProgress, ProgressBar, ProgressStyle};
use sha2::{Digest, Sha256};
use std::fs::File;
use std::io::Read;
use std::net::{Ipv4Addr, SocketAddr, ToSocketAddrs};
use std::path::{Component, Path, PathBuf};

/// 单块明文大小（压缩按块独立进行，断点续传以明文偏移为准）
pub const CHUNK_SIZE: usize = 1024 * 1024;

pub fn resolve_addr(input: &str) -> Result<SocketAddr> {
    let mut addrs = input
        .to_socket_addrs()
        .with_context(|| format!("无法解析地址 {input}（格式应为 host:port）"))?;
    addrs
        .next()
        .ok_or_else(|| anyhow::anyhow!("无法解析地址 {input}"))
}

/// 计算整文件 SHA-256，每读入 n 字节回调一次，便于驱动进度条
pub fn sha256_file<F: FnMut(u64)>(path: &Path, mut on_bytes: F) -> Result<String> {
    let mut f = File::open(path).with_context(|| format!("无法打开 {}", path.display()))?;
    let mut hasher = Sha256::new();
    let mut buf = vec![0u8; CHUNK_SIZE];
    loop {
        let n = f.read(&mut buf)?;
        if n == 0 {
            break;
        }
        hasher.update(&buf[..n]);
        on_bytes(n as u64);
    }
    Ok(to_hex(&hasher.finalize()))
}

pub fn to_hex(bytes: &[u8]) -> String {
    let mut s = String::with_capacity(bytes.len() * 2);
    for b in bytes {
        s.push_str(&format!("{b:02x}"));
    }
    s
}

/// 接收端校验客户端提供的相对路径，拒绝绝对路径、盘符、`..` 等越权写法
pub fn sanitize_rel_path(raw: &str) -> Result<PathBuf> {
    if raw.trim().is_empty() {
        bail!("客户端提供了空路径");
    }
    let p = Path::new(raw);
    if p.is_absolute() {
        bail!("非法路径（绝对路径）: {raw}");
    }
    let mut out = PathBuf::new();
    for comp in p.components() {
        match comp {
            Component::Normal(part) => out.push(part),
            _ => bail!("非法路径（包含 . / .. / 盘符）: {raw}"),
        }
    }
    if out.as_os_str().is_empty() {
        bail!("非法路径: {raw}");
    }
    Ok(out)
}

pub fn human(n: u64) -> String {
    const UNITS: [&str; 5] = ["B", "KB", "MB", "GB", "TB"];
    let mut v = n as f64;
    let mut i = 0;
    while v >= 1024.0 && i < UNITS.len() - 1 {
        v /= 1024.0;
        i += 1;
    }
    if i == 0 {
        format!("{} {}", n, UNITS[0])
    } else {
        format!("{v:.2} {}", UNITS[i])
    }
}

/// 进度条消息里的路径截断，保留文末更易辨认的文件名部分
pub fn short(s: &str, max: usize) -> String {
    let chars: Vec<char> = s.chars().collect();
    if chars.len() <= max {
        return s.to_string();
    }
    let tail: String = chars[chars.len() - (max - 3)..].iter().collect();
    format!("...{tail}")
}

/// 与进度条共存地输出一行提示；输出被重定向（非 TTY）时同样可见
pub fn note(mp: &MultiProgress, msg: impl std::fmt::Display) {
    let msg = msg.to_string();
    mp.suspend(|| println!("{msg}"));
}

pub fn new_bar(mp: &MultiProgress, prefix: &str, name: &str, total: u64) -> ProgressBar {
    let bar = mp.add(ProgressBar::new(total));
    bar.set_style(
        ProgressStyle::with_template(
            "{spinner:.green} {prefix} {msg} [{bar:24}] {bytes}/{total_bytes} {bytes_per_sec} ETA {eta}",
        )
        .expect("进度条模板合法")
        .progress_chars("=> "),
    );
    bar.set_prefix(prefix.to_string());
    bar.set_message(short(name, 44));
    bar
}

/// 接收端把未完成数据写在 `<目标>.ftpart`，完成后原子改名
pub fn part_path_for(final_path: &Path) -> PathBuf {
    let mut s = final_path.as_os_str().to_os_string();
    s.push(".ftpart");
    PathBuf::from(s)
}

// ---------------------------------------------------------------- 本机地址

/// 可供其他设备连接的 IPv4 地址
pub struct LocalAddr {
    pub ip: Ipv4Addr,
    pub label: &'static str,
}

/// 枚举本机 IPv4 地址：优先 Tailscale（100.64.0.0/10），其次私网，最后公网。
/// 回环、链路本地（169.254.x.x）无法用于局域网/虚拟局域网互连，直接过滤。
pub fn local_ipv4_addrs() -> Vec<LocalAddr> {
    let mut out = Vec::new();
    if let Ok(ifaces) = if_addrs::get_if_addrs() {
        for iface in ifaces {
            if iface.is_loopback() || is_host_only_iface(&iface.name) {
                continue;
            }
            let if_addrs::IfAddr::V4(v4) = iface.addr else {
                continue;
            };
            let ip = v4.ip;
            if ip.is_loopback() || ip.is_link_local() || ip.is_unspecified() {
                continue;
            }
            out.push(LocalAddr {
                ip,
                label: addr_label(ip),
            });
        }
    }
    out.sort_by_key(|a| (addr_rank(a.ip), a.ip.octets()));
    out.dedup_by_key(|a| a.ip);
    out
}

/// Tailscale 使用 100.64.0.0/10（CGNAT 段）分配虚拟 IP
fn is_tailscale(ip: Ipv4Addr) -> bool {
    let [a, b, ..] = ip.octets();
    a == 100 && (64..=127).contains(&b)
}

/// WSL/Hyper-V、VMware NAT、VirtualBox Host-Only 等网卡只有本机可达，
/// 列出来会干扰选择，直接过滤。
fn is_host_only_iface(name: &str) -> bool {
    let name = name.to_ascii_lowercase();
    name.contains("vethernet")
        || name.starts_with("vmnet")
        || name.contains("virtualbox host-only")
        || name.contains("loopback")
}

fn addr_label(ip: Ipv4Addr) -> &'static str {
    if is_tailscale(ip) {
        "Tailscale"
    } else if ip.is_private() {
        "局域网/虚拟网络"
    } else {
        "公网"
    }
}

fn addr_rank(ip: Ipv4Addr) -> u8 {
    if is_tailscale(ip) {
        0
    } else if ip.is_private() {
        1
    } else {
        2
    }
}
