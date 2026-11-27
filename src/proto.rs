//! 线路协议：4 字节大端长度前缀 + JSON 控制帧，数据块紧随其控制帧之后以裸字节发送。

use anyhow::{bail, Context, Result};
use serde::{Deserialize, Serialize};
use std::io::{Read, Write};

pub const PROTOCOL_VERSION: u16 = 1;
/// 控制帧最大长度，防止恶意超大分配
const MAX_FRAME: u32 = 64 * 1024;

#[derive(Serialize, Deserialize, Debug)]
#[serde(tag = "t")]
pub enum Msg {
    /// 发送端 → 接收端：文件元信息
    Hello {
        v: u16,
        path: String,
        size: u64,
        sha256: String,
        compress: bool,
    },
    /// 接收端 → 发送端：从哪个偏移继续（0 表示从头），skip 表示目标已存在相同文件
    Plan { offset: u64, skip: bool },
    /// 发送端 → 接收端：数据块头，随后紧跟 comp_len 字节负载
    Chunk {
        offset: u64,
        raw_len: u32,
        comp_len: u32,
        compressed: bool,
    },
    /// 发送端 → 接收端：数据发送完毕
    Done,
    /// 接收端 → 发送端：整文件校验结果
    Ack { ok: bool, msg: String },
}

pub fn write_msg<W: Write>(w: &mut W, m: &Msg) -> Result<()> {
    let bytes = serde_json::to_vec(m)?;
    if bytes.len() as u32 > MAX_FRAME {
        bail!("控制帧过大: {} 字节", bytes.len());
    }
    w.write_all(&(bytes.len() as u32).to_be_bytes())?;
    w.write_all(&bytes)?;
    w.flush()?;
    Ok(())
}

pub fn read_msg<R: Read>(r: &mut R) -> Result<Msg> {
    let mut len = [0u8; 4];
    r.read_exact(&mut len).context("连接已断开")?;
    let len = u32::from_be_bytes(len);
    if len == 0 || len > MAX_FRAME {
        bail!("无效的控制帧长度: {len}");
    }
    let mut buf = vec![0u8; len as usize];
    r.read_exact(&mut buf).context("连接已断开")?;
    let msg = serde_json::from_slice(&buf).context("协议解析失败")?;
    Ok(msg)
}
