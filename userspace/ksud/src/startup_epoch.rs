//! Android 用户态启动代际（startup epoch）。
//!
//! 一次**内核**启动里可能发生多次 Android **用户态**启动 —— 越狱模式下的
//! 软重启（`stop` + 重新拉起 init）就是这种情况：`boot_id` 不变，但
//! zygote、system_server 全都换了一轮。
//!
//! 这件事对「本次开机已经做过某件危险操作」这类判断是致命的：
//! 只看 `boot_id` 会把软重启后的新一轮当成同一轮，于是该做的保护不生效；
//! 反过来若完全不看，又会在同一轮里重复执行。
//!
//! 所以这里维护一个 `(boot_id, generation)` 对：
//! - 冷启动：`boot_id` 变了 → 代际继续递增（不归零，避免与旧记录撞号）
//! - 软重启：显式调用 [`advance_soft_reboot`] → 同一 `boot_id` 下代际 +1
//!
//! 调用方拿 [`current_or_create`] 的结果做键，就能精确区分「这一轮用户态」。

use anyhow::{Context, Result, bail, ensure};
use serde::{Deserialize, Serialize};
use std::fs::{self, File, OpenOptions};
use std::io::Write;
use std::os::fd::AsRawFd;
use std::os::unix::fs::OpenOptionsExt;
use std::path::Path;
use std::sync::Mutex;
use std::sync::atomic::{AtomicI32, Ordering};

use crate::defs;

static OPERATION_LOCK: Mutex<Option<File>> = Mutex::new(None);
static OPERATION_LOCK_FD: AtomicI32 = AtomicI32::new(-1);

/// 一代用户态启动。
#[derive(Clone, Debug, Default, Deserialize, PartialEq, Eq, Serialize)]
#[serde(deny_unknown_fields)]
pub struct StartupEpoch {
    pub boot_id: String,
    pub generation: u64,
}

impl StartupEpoch {
    /// 适合直接拼进文件名或缓存键的形式。
    ///
    /// `boot_id` 带连字符，放进键里不影响可读性；代际跟在后面便于肉眼排查。
    #[must_use]
    pub fn key(&self) -> String {
        format!("{}#{}", self.boot_id, self.generation)
    }
}

fn state_path() -> &'static Path {
    Path::new(defs::STARTUP_EPOCH_PATH)
}

fn lock_path() -> &'static Path {
    Path::new(defs::STARTUP_EPOCH_LOCK)
}

fn current_boot_id() -> Result<String> {
    fs::read_to_string("/proc/sys/kernel/random/boot_id")
        .context("读取内核 boot id")
        .map(|value| value.trim().to_owned())
}

fn read(path: &Path) -> Result<Option<StartupEpoch>> {
    match fs::read(path) {
        Ok(bytes) => serde_json::from_slice(&bytes)
            .context("用户态启动代际文件损坏")
            .map(Some),
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => Ok(None),
        Err(error) => Err(error).context("读取用户态启动代际"),
    }
}

fn write(path: &Path, epoch: &StartupEpoch) -> Result<()> {
    let parent = path.parent().context("代际文件没有父目录")?;
    fs::create_dir_all(parent)?;
    // 先写临时文件再原子改名：中途断电不能留下半截 JSON，
    // 否则下次启动会读到「损坏」而拒绝继续，等于把用户卡死。
    let mut file = tempfile::NamedTempFile::new_in(parent)?;
    file.as_file()
        .set_permissions(std::os::unix::fs::PermissionsExt::from_mode(0o600))?;
    serde_json::to_writer(&mut file, epoch)?;
    file.write_all(b"\n")?;
    file.as_file().sync_all()?;
    file.persist(path).context("持久化用户态启动代际")?;
    File::open(parent)?.sync_all()?;
    Ok(())
}

fn lock(path: &Path) -> Result<File> {
    let parent = path.parent().context("代际锁没有父目录")?;
    fs::create_dir_all(parent)?;
    let file = OpenOptions::new()
        .read(true)
        .write(true)
        .create(true)
        .truncate(false)
        .mode(0o600)
        .open(path)?;
    // SAFETY: 描述符的所有权在 `file` 上，直到它被 drop。
    if unsafe { libc::flock(file.as_raw_fd(), libc::LOCK_EX) } != 0 {
        return Err(std::io::Error::last_os_error()).context("锁定用户态启动代际");
    }
    Ok(file)
}

/// 取一个非阻塞的独占锁，用于「同一时刻只允许一个启动操作」。
///
/// 与 [`lock`] 的区别：拿不到锁时立即返回错误（带上调用方给的原因），
/// 而不是排队等待 —— 启动阶段排队等锁通常意味着前一次操作卡死了，
/// 这时更该让上层报错而不是一起挂住。
pub fn try_lock(path: &Path, busy: &str) -> Result<File> {
    let parent = path.parent().context("启动操作锁没有父目录")?;
    fs::create_dir_all(parent)?;
    let file = OpenOptions::new()
        .read(true)
        .write(true)
        .create(true)
        .truncate(false)
        .mode(0o600)
        .custom_flags(libc::O_CLOEXEC | libc::O_NOFOLLOW)
        .open(path)?;
    // SAFETY: 同上，描述符由 `file` 持有。
    if unsafe { libc::flock(file.as_raw_fd(), libc::LOCK_EX | libc::LOCK_NB) } != 0 {
        let error = std::io::Error::last_os_error();
        if error.kind() == std::io::ErrorKind::WouldBlock {
            bail!("{busy}");
        }
        return Err(error).context("锁定启动操作");
    }
    Ok(file)
}

/// 把操作锁留在最终守护进程里，并把 fd 发布出去，让嵌套的子进程能关掉自己
/// 继承来的那一份。
///
/// 不这么做的话：守护进程 fork 出的子进程会继承锁的 fd，即使守护进程退出，
/// 锁也不会释放 —— 下一次启动会被自己上一次的残留锁挡住。
pub fn retain_operation_lock(file: File) -> Result<()> {
    let fd = file.as_raw_fd();
    let mut retained = OPERATION_LOCK
        .lock()
        .map_err(|_| anyhow::anyhow!("启动操作锁状态已中毒"))?;
    ensure!(retained.is_none(), "启动操作锁已经被保留");
    *retained = Some(file);
    drop(retained);
    OPERATION_LOCK_FD.store(fd, Ordering::SeqCst);
    Ok(())
}

/// 子进程调用：关掉从父进程继承来的操作锁副本。
pub fn close_inherited_operation_lock() {
    let fd = OPERATION_LOCK_FD.swap(-1, Ordering::SeqCst);
    if fd >= 0 {
        // SAFETY: fd 是从父进程继承来的副本，最终守护进程在
        // `OPERATION_LOCK` 里保留着自己的那份。
        unsafe {
            libc::close(fd);
        }
    }
}

/// 只有「stop 成功」**且**「服务确实停了」才算一轮结束。
///
/// 只看 `stop` 的退出码不够：它可能在服务还没退干净时就返回。
pub fn stop_confirmed(stop_succeeded: bool, services_stopped: Option<bool>) -> bool {
    stop_succeeded && services_stopped == Some(true)
}

fn next_generation(current: u64) -> Result<u64> {
    current.checked_add(1).context("用户态启动代际溢出")
}

fn current_or_create_at(state: &Path, lock_file: &Path, boot_id: &str) -> Result<StartupEpoch> {
    let _lock = lock(lock_file)?;
    let epoch = match read(state)? {
        Some(epoch) if epoch.boot_id == boot_id && epoch.generation > 0 => epoch,
        Some(epoch) => StartupEpoch {
            boot_id: boot_id.to_owned(),
            generation: next_generation(epoch.generation)?,
        },
        None => StartupEpoch {
            boot_id: boot_id.to_owned(),
            generation: 1,
        },
    };
    if read(state)?.as_ref() != Some(&epoch) {
        write(state, &epoch)?;
    }
    Ok(epoch)
}

fn advance_at(state: &Path, lock_file: &Path, boot_id: &str) -> Result<StartupEpoch> {
    let _lock = lock(lock_file)?;
    let previous = read(state)?.unwrap_or_else(|| StartupEpoch {
        boot_id: boot_id.to_owned(),
        generation: 0,
    });
    let epoch = StartupEpoch {
        boot_id: boot_id.to_owned(),
        generation: next_generation(previous.generation)?,
    };
    write(state, &epoch)?;
    Ok(epoch)
}

/// 当前这一轮用户态启动；没有记录就创建第一代。
pub fn current_or_create() -> Result<StartupEpoch> {
    let boot_id = current_boot_id()?;
    bail_if_empty(&boot_id)?;
    current_or_create_at(state_path(), lock_path(), &boot_id)
}

/// 软重启后推进一代。
///
/// 调用点必须是「已经确认服务停干净、即将重新拉起用户态」的那一刻，
/// 而不是软重启开始的时候 —— 中途失败的话，那一轮并没有真正结束。
pub fn advance_soft_reboot() -> Result<StartupEpoch> {
    let boot_id = current_boot_id()?;
    bail_if_empty(&boot_id)?;
    advance_at(state_path(), lock_path(), &boot_id)
}

fn bail_if_empty(boot_id: &str) -> Result<()> {
    if boot_id.is_empty() {
        bail!("内核 boot id 为空");
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn state_paths(dir: &tempfile::TempDir) -> (std::path::PathBuf, std::path::PathBuf) {
        (dir.path().join("epoch.json"), dir.path().join("epoch.lock"))
    }

    /// 冷启动与软重启必须拿到不同的代际，否则「本轮已做过」的判断会错。
    #[test]
    fn cold_boots_and_soft_reboots_get_distinct_generations() -> Result<()> {
        let dir = tempfile::tempdir()?;
        let (state, lock_file) = state_paths(&dir);
        let first = current_or_create_at(&state, &lock_file, "boot-a")?;
        assert_eq!(first.generation, 1);
        // 同一轮里反复取，必须拿到同一个值。
        assert_eq!(current_or_create_at(&state, &lock_file, "boot-a")?, first);
        let soft = advance_at(&state, &lock_file, "boot-a")?;
        assert_eq!(soft.generation, 2);
        assert_eq!(soft.boot_id, "boot-a");
        let cold = current_or_create_at(&state, &lock_file, "boot-b")?;
        assert_eq!(cold.generation, 3);
        assert_eq!(cold.boot_id, "boot-b");
        Ok(())
    }

    /// 文件损坏时必须报错，**不能**静默重置成第 1 代 ——
    /// 静默重置会让「本轮已做过」的保护在崩溃后失效。
    #[test]
    fn malformed_epoch_is_not_silently_reset() -> Result<()> {
        let dir = tempfile::tempdir()?;
        let (state, lock_file) = state_paths(&dir);
        fs::write(&state, "broken")?;
        assert!(current_or_create_at(&state, &lock_file, "boot-a").is_err());
        assert_eq!(fs::read_to_string(state)?, "broken");
        Ok(())
    }

    #[test]
    fn a_new_cycle_requires_a_confirmed_stop() {
        assert!(!stop_confirmed(false, None));
        assert!(!stop_confirmed(false, Some(true)));
        assert!(!stop_confirmed(true, None));
        assert!(!stop_confirmed(true, Some(false)));
        assert!(stop_confirmed(true, Some(true)));
    }

    #[test]
    fn an_operation_lock_excludes_a_second_owner() -> Result<()> {
        let dir = tempfile::tempdir()?;
        let path = dir.path().join("soft_reboot.lock");
        let first = try_lock(&path, "软重启已在进行")?;
        let error = try_lock(&path, "软重启已在进行").unwrap_err();
        assert!(error.to_string().contains("已在进行"));
        drop(first);
        try_lock(&path, "软重启已在进行")?;
        Ok(())
    }

    /// 键的形式要稳定，调用方靠它做缓存键。
    #[test]
    fn key_is_stable_and_distinguishes_generations() {
        let a = StartupEpoch {
            boot_id: "b1".into(),
            generation: 1,
        };
        let b = StartupEpoch {
            boot_id: "b1".into(),
            generation: 2,
        };
        assert_eq!(a.key(), "b1#1");
        assert_ne!(a.key(), b.key());
    }
}
