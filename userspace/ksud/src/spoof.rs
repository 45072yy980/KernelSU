//! CPU 身份伪装与 KernelSU 版本/UAPI 伪装。
//!
//! CPU 伪装是内核内存里的即时改写，不持久化（重启/重载后恢复真实值）。
//! 版本伪装和按应用覆盖保存到 /data/adb/ksu，由 runtime_config 在开机/
//! late-load 后重放；按应用覆盖按包名和 appid 匹配。

use anyhow::{Context, Result, bail};
use serde::{Deserialize, Serialize};
use std::ffi::c_char;

use crate::ksu_uapi;
use crate::ksucalls;

const MAX_COMPAT_PACKAGE: usize = 255;

#[derive(Clone, Debug, Default, Serialize, Deserialize, PartialEq, Eq)]
pub struct VersionConfig {
    #[serde(default)]
    pub version: Option<u32>,
    #[serde(default)]
    pub uapi: Option<u32>,
    #[serde(default)]
    pub apps: Vec<AppCompat>,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize, PartialEq, Eq)]
pub struct AppCompat {
    pub appid: u32,
    pub package: String,
    #[serde(default)]
    pub version: u32,
    #[serde(default)]
    pub uapi: u32,
}

fn version_config_path() -> std::path::PathBuf {
    crate::runtime_config::version_spoof_config_path()
}

fn load_config() -> Result<VersionConfig> {
    let path = version_config_path();
    let bytes = match std::fs::read(&path) {
        Ok(bytes) => bytes,
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => {
            return Ok(VersionConfig::default());
        }
        Err(error) => return Err(error).context("读取版本伪装配置失败"),
    };
    serde_json::from_slice(&bytes).context("解析版本伪装配置失败")
}

fn save_config(config: &VersionConfig) -> Result<()> {
    let bytes = serde_json::to_vec_pretty(config).context("序列化版本伪装配置失败")?;
    crate::runtime_config::atomic_write(&version_config_path(), &bytes)
        .context("持久化版本伪装配置失败")
}

fn apply_global(config: &VersionConfig) -> Result<()> {
    let mut cmd: ksu_uapi::ksu_version_spoof_cmd = unsafe { std::mem::zeroed() };
    cmd.op = ksu_uapi::KSU_VERSION_SPOOF_IO_SET;
    if let Some(version) = config.version {
        cmd.mask |= ksu_uapi::KSU_VERSION_SPOOF_WORKING_VERSION;
        cmd.working_version = version;
    }
    if let Some(uapi) = config.uapi {
        cmd.mask |= ksu_uapi::KSU_VERSION_SPOOF_UAPI_VERSION;
        cmd.uapi_version = uapi;
    }
    ksucalls::version_spoof(&mut cmd).context("写入版本伪装配置失败（内核可能不支持）")?;
    Ok(())
}

fn apply_apps(config: &VersionConfig) -> Result<()> {
    let mut clear: ksu_uapi::ksu_app_compat_cmd = unsafe { std::mem::zeroed() };
    clear.op = 2;
    ksucalls::app_compat(&mut clear).context("清空按应用兼容配置失败")?;

    for app in &config.apps {
        if app.appid == 0 || app.appid >= 100_000 || app.package.len() > MAX_COMPAT_PACKAGE {
            bail!(
                "非法的按应用兼容配置: appid={} package={}",
                app.appid,
                app.package
            );
        }
        let mut cmd: ksu_uapi::ksu_app_compat_cmd = unsafe { std::mem::zeroed() };
        cmd.op = 0;
        cmd.appid = app.appid;
        cmd.version = app.version;
        cmd.uapi_version = app.uapi;
        write_field(&mut cmd.package, &app.package);
        ksucalls::app_compat(&mut cmd)
            .with_context(|| format!("写入按应用兼容配置失败: {}", app.package))?;
    }
    Ok(())
}

fn apply_config(config: &VersionConfig) -> Result<()> {
    apply_global(config)?;
    apply_apps(config)?;
    Ok(())
}

#[allow(clippy::unnecessary_cast)]
fn write_field(buf: &mut [c_char], value: &str) {
    let bytes = value.as_bytes();
    let len = bytes.len().min(buf.len().saturating_sub(1));
    for (index, slot) in buf.iter_mut().enumerate() {
        *slot = if index < len {
            bytes[index] as c_char
        } else {
            0
        };
    }
}

pub fn version_get() -> Result<String> {
    let mut cmd: ksu_uapi::ksu_version_spoof_cmd = unsafe { std::mem::zeroed() };
    cmd.op = ksu_uapi::KSU_VERSION_SPOOF_IO_GET;
    ksucalls::version_spoof(&mut cmd).context("读取版本伪装配置失败（内核可能不支持）")?;
    let config = load_config()?;
    let view = serde_json::json!({
        "version": cmd.working_version,
        "uapi": cmd.uapi_version,
        "default_version": cmd.default_working_version,
        "default_uapi": cmd.default_uapi_version,
        "config": config,
    });
    Ok(serde_json::to_string_pretty(&view)?)
}

pub fn version_set(version: Option<u32>, uapi: Option<u32>, reset: bool) -> Result<String> {
    if reset {
        let mut cmd: ksu_uapi::ksu_version_spoof_cmd = unsafe { std::mem::zeroed() };
        cmd.op = ksu_uapi::KSU_VERSION_SPOOF_IO_RESET;
        ksucalls::version_spoof(&mut cmd).context("重置版本伪装失败")?;
        let mut clear: ksu_uapi::ksu_app_compat_cmd = unsafe { std::mem::zeroed() };
        clear.op = 2;
        ksucalls::app_compat(&mut clear).context("清空按应用兼容配置失败")?;
        save_config(&VersionConfig::default())?;
        return Ok("{\"ok\":true}".to_string());
    }

    let mut config = load_config()?;
    config.version = version;
    config.uapi = uapi;
    apply_config(&config)?;
    save_config(&config)?;
    Ok("{\"ok\":true}".to_string())
}

pub fn app_compat_set(appid: u32, package: &str, version: u32, uapi: u32) -> Result<String> {
    if appid == 0 || appid >= 100_000 {
        bail!("appid 必须在 1..99999 之间");
    }
    if package.is_empty() || package.len() > MAX_COMPAT_PACKAGE {
        bail!("包名长度必须在 1..{MAX_COMPAT_PACKAGE} 字节之间");
    }
    if version == 0 && uapi == 0 {
        bail!("version 和 uapi 至少填一个");
    }
    let mut config = load_config()?;
    config.apps.retain(|app| app.appid != appid);
    config.apps.push(AppCompat {
        appid,
        package: package.to_string(),
        version,
        uapi,
    });
    apply_apps(&config)?;
    save_config(&config)?;
    Ok("{\"ok\":true}".to_string())
}

pub fn app_compat_del(appid: u32) -> Result<String> {
    let mut config = load_config()?;
    config.apps.retain(|app| app.appid != appid);
    apply_apps(&config)?;
    save_config(&config)?;
    Ok("{\"ok\":true}".to_string())
}

pub fn replay_saved() -> Result<()> {
    let config = load_config()?;
    if config.version.is_some() || config.uapi.is_some() || !config.apps.is_empty() {
        apply_config(&config)?;
    }
    Ok(())
}

#[cfg(target_os = "android")]
pub fn spoof_cpu(cpu: u32, midr: u32, bogomips: u32, hwcap: u64, hwcap2: u64) -> Result<String> {
    let mut cmd = ksu_uapi::ksu_spoof_cpu_cmd {
        cpu_index: cpu,
        midr,
        bogomips,
        reserved: 0,
        hwcap,
        hwcap2,
    };
    ksucalls::spoof_cpu(&mut cmd).with_context(|| format!("CPU {cpu} 身份伪装失败"))?;
    Ok("{\"ok\":true}".to_string())
}
