#![deny(clippy::all, clippy::pedantic)]
#![warn(clippy::nursery)]
#![allow(
    clippy::module_name_repetitions,
    clippy::cast_possible_truncation,
    clippy::cast_sign_loss,
    clippy::cast_precision_loss,
    clippy::doc_markdown,
    clippy::too_many_lines,
    clippy::cast_possible_wrap,
    clippy::redundant_field_names
)]

mod apk_sign;
mod apkparser;
mod assets;
mod boot_patch;
#[cfg(target_os = "android")]
mod cli;
#[cfg(not(target_os = "android"))]
mod cli_non_android;
#[cfg(target_os = "android")]
mod debug;
mod defs;
#[cfg(target_os = "android")]
mod dynamic_manager;
#[cfg(target_os = "android")]
mod envcheck;
#[cfg(target_os = "android")]
mod feature;
mod feature_id;
#[cfg(target_os = "android")]
mod hot_install;
#[cfg(target_os = "android")]
mod init_event;
/// 只输出 JSON 的子命令共用的 stdout 纪律。
///
/// 不限定 android：非 Android 目标上的 envcheck 也要用它返回结构化的
/// 「不支持」错误。
mod jsoncmd;
#[cfg(target_os = "android")]
mod ksucalls;
#[cfg(target_os = "android")]
mod late_load;
mod lkm_image;
mod lkm_image_btf;
#[cfg(target_os = "android")]
mod magica;
#[cfg(target_os = "android")]
mod metamodule;
#[cfg(target_os = "android")]
mod module;
#[cfg(target_os = "android")]
mod module_config;
#[cfg(target_os = "android")]
mod mount_guard;
#[cfg(target_os = "android")]
mod netisolate;
#[cfg(target_os = "android")]
mod partition_guard;
#[cfg(target_os = "android")]
mod preinit;
#[cfg(target_os = "android")]
mod profile;
#[cfg(target_os = "android")]
mod resetprop;
#[cfg(target_os = "android")]
mod restorecon;
#[cfg(target_os = "android")]
mod sepolicy;
#[cfg(target_os = "android")]
mod soft_reboot;
#[cfg(any(target_os = "android", test))]
mod startup_epoch;
#[cfg(target_os = "android")]
mod stealth;
#[cfg(target_os = "android")]
mod su;
#[cfg(target_os = "android")]
mod sulog;
#[cfg(target_os = "android")]
mod susfs;
#[cfg(target_os = "android")]
mod unload;
#[cfg(target_os = "android")]
mod utils;
#[cfg(target_os = "android")]
mod uts;
mod webui;
mod webui_apps;
mod webui_files;
mod webui_keymint;
mod webui_shell;
mod webui_spawn;
#[cfg(any(target_os = "android", test))]
#[cfg_attr(not(target_os = "android"), allow(dead_code))]
mod zygisk;
#[cfg(any(target_os = "android", test))]
#[cfg_attr(not(target_os = "android"), allow(dead_code))]
mod zygisk_assets;

#[cfg(target_os = "android")]
#[allow(nonstandard_style, unused, unsafe_op_in_unsafe_fn)]
mod ksu_uapi;

fn main() -> anyhow::Result<()> {
    #[cfg(target_os = "android")]
    {
        cli::run()
    }
    #[cfg(not(target_os = "android"))]
    {
        cli_non_android::run()
    }
}
