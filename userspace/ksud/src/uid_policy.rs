//! UID 策略快照与变化通知。
//!
//! 内核在授权、profile、默认策略或管理器 appid 变化时推进 generation，
//! 并通过 event fd 唤醒等待者。这里提供只读快照和调试用的 event fd/watch。

use anyhow::{Context, Result};
use serde_json::{Value, json};
use std::os::fd::RawFd;

use crate::ksucalls;

fn snapshot_json_value(snapshot: &ksucalls::UidPolicySnapshot) -> Value {
    let entries: Vec<Value> = snapshot
        .entries
        .iter()
        .map(|entry| {
            json!({
                "uid": entry.uid,
                "allow_su": entry.allow_su != 0,
                "umount_modules": entry.umount_modules != 0,
            })
        })
        .collect();
    json!({
        "generation": snapshot.generation,
        "manager_appid": snapshot.manager_appid,
        "default_umount_modules": snapshot.default_umount_modules,
        "count": snapshot.entries.len(),
        "entries": entries,
    })
}

/// 打印当前 UID 策略快照 JSON。
pub fn snapshot() -> Result<String> {
    let snapshot = ksucalls::get_uid_policy_snapshot_all()?;
    serde_json::to_string_pretty(&snapshot_json_value(&snapshot)).context("序列化 UID 策略快照失败")
}

/// 打开一个 event fd 并打印 fd 号；进程退出后 fd 自动关闭。
pub fn event_fd(generation: u64) -> Result<String> {
    let fd = ksucalls::get_uid_policy_event_fd(generation)
        .context("打开 UID 策略 event fd 失败（内核可能不支持）")?;
    Ok(json!({"ok": true, "fd": fd}).to_string())
}

fn read_generation(fd: RawFd) -> Result<u64> {
    let mut bytes = [0u8; 8];
    loop {
        let read =
            unsafe { libc::read(fd, bytes.as_mut_ptr().cast::<libc::c_void>(), bytes.len()) };
        if read < 0 {
            let error = std::io::Error::last_os_error();
            if error.raw_os_error() == Some(libc::EINTR) {
                continue;
            }
            return Err(error).context("读取 UID 策略 event fd 失败");
        }
        if read == 0 {
            anyhow::bail!("UID 策略 event fd 已关闭");
        }
        if read as usize != bytes.len() {
            anyhow::bail!("UID 策略 event 长度异常: {read}");
        }
        return Ok(u64::from_ne_bytes(bytes));
    }
}

/// 阻塞等待 UID 策略 generation 变化，每次变化打印一行 JSON。
pub fn watch() -> Result<()> {
    let fd = ksucalls::get_uid_policy_event_fd(0)
        .context("打开 UID 策略 event fd 失败（内核可能不支持）")?;
    let mut poll_fd = libc::pollfd {
        fd,
        events: libc::POLLIN,
        revents: 0,
    };
    loop {
        poll_fd.revents = 0;
        let ready = unsafe { libc::poll(&raw mut poll_fd, 1, -1) };
        if ready < 0 {
            let error = std::io::Error::last_os_error();
            if error.raw_os_error() == Some(libc::EINTR) {
                continue;
            }
            return Err(error).context("等待 UID 策略变化失败");
        }
        if poll_fd.revents & (libc::POLLERR | libc::POLLHUP | libc::POLLNVAL) != 0 {
            anyhow::bail!("UID 策略 event fd 不可用: revents={:#x}", poll_fd.revents);
        }
        if poll_fd.revents & libc::POLLIN != 0 {
            let generation = read_generation(fd)?;
            println!("{}", json!({"generation": generation}));
            use std::io::Write;
            let _ = std::io::stdout().flush();
        }
    }
}
