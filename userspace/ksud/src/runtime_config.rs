//! 内核运行时配置的持久化与重放。
//!
//! UTS 视图、网络隔离等配置只存在内核内存里，内核模块重载（硬重启、软重启、
//! late-load）后归零。管理器写配置时 ksud 把它落到 /data/adb/ksu，每次启动
//! 再重放一遍；否则用户会看到「硬重启再越狱后设置没了」。
//!
//! 这里只放两个模块共用的路径和原子写工具，具体 JSON 结构仍在 uts.rs /
//! netisolate.rs 中维护。

use anyhow::{Context, Result};
use std::fs;
use std::io::Write;
use std::os::unix::fs::PermissionsExt;
use std::path::{Path, PathBuf};

pub fn uts_config_path() -> PathBuf {
    Path::new(crate::defs::WORKING_DIR).join("uts_view.json")
}

pub fn netisolate_config_path() -> PathBuf {
    Path::new(crate::defs::WORKING_DIR).join("netisolate.json")
}

pub fn umount_paths_config_path() -> PathBuf {
    Path::new(crate::defs::WORKING_DIR).join("umount_paths.json")
}

pub fn version_spoof_config_path() -> PathBuf {
    Path::new(crate::defs::WORKING_DIR).join("version_spoof.json")
}

pub fn cpu_spoof_config_path() -> PathBuf {
    Path::new(crate::defs::WORKING_DIR).join("cpu_spoof.json")
}

/// 原子写配置文件：先写同目录临时文件并 fsync，再改名。
pub fn atomic_write(path: &Path, data: &[u8]) -> Result<()> {
    let parent = path.parent().context("配置路径没有父目录")?;
    fs::create_dir_all(parent)?;
    let mut file = tempfile::NamedTempFile::new_in(parent)?;
    file.as_file()
        .set_permissions(fs::Permissions::from_mode(0o600))?;
    file.write_all(data)?;
    file.write_all(b"\n")?;
    file.as_file().sync_all()?;
    file.persist(path).context("持久化内核运行时配置失败")?;
    if let Ok(dir) = fs::File::open(parent) {
        let _ = dir.sync_all();
    }
    Ok(())
}

/// 开机和 late-load 后调用：把 UTS / 网络隔离配置重新下发给内核。
///
/// 单个配置失败不影响另一个；调用方把返回的复合错误写进日志即可。
pub fn replay_all() -> Result<()> {
    let mut errors = Vec::new();
    if let Err(error) = crate::uts::replay_saved() {
        errors.push(format!("UTS: {error:#}"));
    }
    if let Err(error) = crate::netisolate::replay_saved() {
        errors.push(format!("netisolate: {error:#}"));
    }
    if let Err(error) = crate::umount_paths::replay_saved() {
        errors.push(format!("umount paths: {error:#}"));
    }
    if let Err(error) = crate::spoof::replay_saved() {
        errors.push(format!("version spoof: {error:#}"));
    }
    if errors.is_empty() {
        Ok(())
    } else {
        anyhow::bail!(errors.join("; "))
    }
}
