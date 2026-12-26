//! 内核 umount 路径列表的持久化与重放。
//!
//! 内核的 `mount_list` 只存在内存里；模块重载后为空。这里保存用户在管理器
//! 里维护的挂载点列表，开机和 late-load 后重新下发给 `ADD_TRY_UMOUNT`。
//! 低层 `ksud kernel umount` 命令也走这里，所以命令和管理器看到的是同一份
//! 列表。

use anyhow::{Context, Result, ensure};
use serde::{Deserialize, Serialize};
use std::path::Path;

use crate::runtime_config;

const CONFIG_VERSION: u32 = 1;
const MAX_PATH_BYTES: usize = 255;

#[derive(Clone, Debug, Default, Deserialize, PartialEq, Eq, Serialize)]
pub struct Entry {
    pub path: String,
    #[serde(default)]
    pub flags: u32,
}

#[derive(Clone, Debug, Deserialize, Serialize)]
struct Config {
    version: u32,
    #[serde(default)]
    entries: Vec<Entry>,
}

impl Default for Config {
    fn default() -> Self {
        Self {
            version: CONFIG_VERSION,
            entries: Vec::new(),
        }
    }
}

fn config_path() -> std::path::PathBuf {
    runtime_config::umount_paths_config_path()
}

fn validate_path(path: &str) -> Result<()> {
    ensure!(
        path.starts_with('/') && path.len() <= MAX_PATH_BYTES,
        "路径必须是以 / 开头且不超过 {MAX_PATH_BYTES} 字节的挂载点"
    );
    ensure!(
        !path.contains('\0') && !path.contains('\r') && !path.contains('\n'),
        "路径不能包含控制字符"
    );
    Ok(())
}

fn load_config() -> Result<Config> {
    let path = config_path();
    let bytes = match std::fs::read(&path) {
        Ok(bytes) => bytes,
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => return Ok(Config::default()),
        Err(error) => return Err(error).context("读取 umount 路径配置失败"),
    };
    let config: Config = serde_json::from_slice(&bytes).context("解析 umount 路径配置失败")?;
    ensure!(
        config.version == CONFIG_VERSION,
        "不支持的 umount 路径配置版本 {}（期望 {CONFIG_VERSION}）",
        config.version
    );
    for entry in &config.entries {
        validate_path(&entry.path)?;
    }
    Ok(config)
}

fn save_config(entries: &[Entry]) -> Result<()> {
    let config = Config {
        version: CONFIG_VERSION,
        entries: entries.to_vec(),
    };
    let bytes = serde_json::to_vec_pretty(&config).context("序列化 umount 路径配置失败")?;
    runtime_config::atomic_write(&config_path(), &bytes).context("持久化 umount 路径配置失败")
}

/// 读取持久化列表，供管理器展示。
pub fn list_json() -> Result<String> {
    let config = load_config()?;
    serde_json::to_string_pretty(&config).context("序列化 umount 路径列表失败")
}

pub fn add(path: &str, flags: u32) -> Result<()> {
    validate_path(path)?;
    let mut config = load_config()?;

    // 先删后加，既让内核里的 flags 跟着更新，也让旧内核里残留的同名项不会
    // 让 add 返回 EEXIST。删除失败（本来就没有）可以忽略。
    let _ = crate::ksucalls::umount_list_del(path);
    crate::ksucalls::umount_list_add(path, flags)?;

    if let Some(entry) = config.entries.iter_mut().find(|entry| entry.path == path) {
        entry.flags = flags;
    } else {
        config.entries.push(Entry {
            path: path.to_string(),
            flags,
        });
    }
    save_config(&config.entries)
}

pub fn del(path: &str) -> Result<()> {
    validate_path(path)?;
    let mut config = load_config()?;
    // 内核列表可能因为重启/late-load 已经清空；删除不存在的项不影响持久化
    // 列表的清理，所以这里不把底层 -ENOENT 当作失败。
    let _ = crate::ksucalls::umount_list_del(path);
    config.entries.retain(|entry| entry.path != path);
    save_config(&config.entries)
}

pub fn wipe() -> Result<()> {
    crate::ksucalls::umount_list_wipe()?;
    save_config(&[])
}

/// 开机/late-load 后把保存的列表重新下发给内核。
pub fn replay_saved() -> Result<()> {
    let path = config_path();
    if !Path::new(&path).is_file() {
        return Ok(());
    }
    let config = load_config()?;
    crate::ksucalls::umount_list_wipe()?;

    let mut errors = Vec::new();
    for entry in &config.entries {
        if let Err(error) = crate::ksucalls::umount_list_add(&entry.path, entry.flags) {
            errors.push(format!("{}: {error:#}", entry.path));
        }
    }
    if errors.is_empty() {
        log::info!(
            "umount path list replayed ({} entries)",
            config.entries.len()
        );
        Ok(())
    } else {
        anyhow::bail!("重放 umount 路径失败: {}", errors.join("; "))
    }
}
