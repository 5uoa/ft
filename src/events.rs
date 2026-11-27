//! 传输事件层：发送/接收内核只对外抛事件，命令行进度条与图形界面各自消费。

use indicatif::{MultiProgress, ProgressBar};
use std::collections::HashMap;
use std::sync::{Arc, Mutex};

use crate::util;

/// 单个文件的处理阶段
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Stage {
    Queued,
    Hashing,
    Transferring,
    Verifying,
}

/// 单个文件的最终结果
#[derive(Clone, Debug)]
pub enum Outcome {
    Sent,
    Received,
    Skipped,
    Failed(String),
    Cancelled,
}

/// 内核向上抛出的全部事件
#[derive(Clone, Debug)]
pub enum Event {
    /// 接收端开始监听，携带实际绑定地址
    Listening { addr: String },
    /// 文件进入队列（发送端在启动时一次性抛出，接收端在收到 Hello 时抛出）
    Queued { id: u64, name: String, size: u64 },
    Stage { id: u64, stage: Stage },
    Progress { id: u64, done: u64, total: u64 },
    Finished { id: u64, outcome: Outcome },
    /// 一行人类可读日志
    Log(String),
    /// 本次会话结束；error 为最终错误（正常结束为 None）
    SessionEnd { error: Option<String> },
}

pub type Sink = Arc<dyn Fn(Event) + Send + Sync>;

struct BarSlot {
    name: String,
    size: u64,
    bar: Option<ProgressBar>,
}

/// 命令行用的事件接收器：每个文件一条进度条，日志经 MultiProgress 输出
pub fn cli_sink(mp: Arc<MultiProgress>, transfer_prefix: &'static str) -> Sink {
    let slots: Arc<Mutex<HashMap<u64, BarSlot>>> = Arc::new(Mutex::new(HashMap::new()));
    Arc::new(move |ev: Event| {
        let mut slots = slots.lock().expect("进度条表锁");
        match ev {
            Event::Queued { id, name, size } => {
                slots.insert(
                    id,
                    BarSlot {
                        name,
                        size,
                        bar: None,
                    },
                );
            }
            Event::Stage { id, stage } => {
                let Some(slot) = slots.get_mut(&id) else { return };
                let prefix = match stage {
                    Stage::Queued => return,
                    Stage::Hashing | Stage::Verifying => "hash",
                    Stage::Transferring => transfer_prefix,
                };
                match slot.bar.as_mut() {
                    Some(bar) => bar.set_prefix(prefix),
                    None => {
                        slot.bar = Some(util::new_bar(&mp, prefix, &slot.name, slot.size));
                    }
                }
            }
            Event::Progress { id, done, .. } => {
                if let Some(bar) = slots.get_mut(&id).and_then(|s| s.bar.as_mut()) {
                    bar.set_position(done);
                }
            }
            Event::Finished { id, outcome } => {
                if let Some(slot) = slots.remove(&id) {
                    if let Some(bar) = slot.bar {
                        match outcome {
                            Outcome::Sent | Outcome::Received | Outcome::Skipped => {
                                bar.finish_and_clear()
                            }
                            Outcome::Failed(_) => bar.abandon_with_message("失败"),
                            Outcome::Cancelled => bar.abandon_with_message("已取消"),
                        }
                    }
                }
            }
            Event::Log(msg) => util::note(&mp, msg),
            Event::Listening { .. } | Event::SessionEnd { .. } => {}
        }
    })
}
