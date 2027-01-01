use crate::module::{ScriptWait, handle_updated_modules, prune_modules};
use crate::utils::is_safe_mode;
use crate::{
    assets, defs, ksucalls, metamodule, restorecon,
    utils::{self},
};
use anyhow::{Context, Result};
use log::{error, info, warn};
use std::{path::Path, time::Instant};

/*
 * 音量+ 三连按 → 请求进 fastbootd。
 *
 * 这是最后一道救砖手段：系统被改坏、recovery 也进不去时，靠这个手势把设备
 * 送进 fastbootd 刷回原厂镜像。放在模块脚本**之前**判断 —— 那些脚本正是
 * 最可能把系统搞坏的东西，等它们跑完再判断就晚了。
 *
 * 只在动态分区设备上做：非动态分区设备的 fastbootd 没有意义，直接重启反而
 * 可能把用户送进一个用不了的模式。
 */
fn maybe_fastbootd_rescue() -> bool {
    if !ksucalls::check_kernel_fastbootd() {
        return false;
    }

    let dynamic = utils::getprop("ro.boot.dynamic_partitions")
        .is_some_and(|v| matches!(v.as_str(), "1" | "y" | "yes" | "on" | "true"));
    if !dynamic {
        info!("fastbootd rescue skipped: dynamic partitions are not enabled");
        return false;
    }

    info!("fastbootd rescue requested, rebooting through Android init");
    // 走 init 的 powerctl，让它自己完成重启；我们不直接调 reboot(2)，
    // 因为那会跳过 init 的收尾，可能留下未卸载的文件系统。
    // SAFETY: 两个 C 字符串都以 NUL 结尾且在本调用期间有效。
    let ret = unsafe {
        libc::__system_property_set(c"sys.powerctl".as_ptr(), c"reboot,fastboot".as_ptr())
    };
    if ret != 0 {
        warn!("failed to request fastbootd reboot ({ret}), continue normal boot");
        return false;
    }
    true
}

pub fn on_post_fs_data() -> Result<()> {
    if let Err(e) = ksucalls::ensure_uapi_version_matched() {
        error!("{e:#}, skip on_post_fs_data");
        return Ok(());
    }

    ksucalls::report_post_fs_data();

    utils::umask(0);

    // Clear all temporary module configs early
    if let Err(e) = crate::module_config::clear_all_temp_configs() {
        warn!("clear temp configs failed: {e}");
    }

    let _ = catch_bootlog("logcat", &["logcat", "-b", "all"]);
    let _ = catch_bootlog("dmesg", &["dmesg", "-w", "-r"]);

    // 救砖手势要在模块脚本之前处理，见 maybe_fastbootd_rescue 的注释。
    if maybe_fastbootd_rescue() {
        return Ok(());
    }

    if utils::has_magisk() {
        warn!("Magisk detected, skip post-fs-data!");
        return Ok(());
    }

    crate::module::init_module_dirs();

    let safe_mode = crate::utils::is_safe_mode();
    let wait = ScriptWait::Until(Instant::now() + defs::BOOT_STAGE_TIMEOUT);

    if safe_mode {
        // we should still ensure module directory exists in safe mode
        // because we may need to operate the module dir in safe mode
        warn!("safe mode, skip common post-fs-data.d scripts");
    } else {
        // Then exec common post-fs-data scripts
        if let Err(e) = crate::module::exec_common_scripts("post-fs-data.d", wait) {
            warn!("exec common post-fs-data scripts failed: {e}");
        }
    }

    let module_dir = defs::MODULE_DIR;

    assets::ensure_binaries(true).with_context(|| "Failed to extract bin assets")?;

    /*
     * 把用户登记的动态管理器签名重推给内核。
     *
     * 内核里的表是易失的（模块重载就没了），所以每轮开机都要推一次。
     * 放在安全模式判断**之前**：安全模式恰恰是「管理器失联」之后最可能
     * 进到的状态，这时更需要把签名推回去，否则用户连恢复的入口都没有。
     *
     * 失败只告警：推不回去最多是管理器暂时认不出来，不该让开机失败。
     */
    if let Err(e) = crate::dynamic_manager::replay_on_boot() {
        warn!("replay dynamic manager signatures failed: {e:#}");
    }

    // UTS view / netisolate 只在内存里；硬重启或软重启后必须重新下发。
    if let Err(e) = crate::runtime_config::replay_all() {
        warn!("replay runtime kernel configs failed: {e:#}");
    }

    /*
     * 上一次启动有没有在哪一步崩掉？
     *
     * 有残留记录就说明「加载 LKM」或「挂载元模块」那一步没走完 ——
     * 要么内核卡死在里面，要么设备在它完成前被重启。把现场报出来，
     * 用户才知道该去查什么；否则只会看到「莫名其妙开不了机」。
     *
     * 只告警不阻止启动：这一步是取证，不是保护。真正的保护在
     * late_load 里（那一步会先落盘再动手）。
     */
    if crate::mount_guard::died(std::path::Path::new(defs::MOUNT_GUARD_PATH))
        && let Some(record) = crate::mount_guard::read(std::path::Path::new(defs::MOUNT_GUARD_PATH))
    {
        warn!(
            "上次启动未完成：{}。若反复出现，请检查该步骤对应的模块或元模块",
            record.describe()
        );
    }

    crate::hot_install::clean_trash();

    // if we are in safe mode, we should disable all modules
    if safe_mode {
        warn!("safe mode, skip post-fs-data scripts and disable all modules!");
        if let Err(e) = crate::module::disable_all_modules() {
            warn!("disable all modules failed: {e}");
        }
        return Ok(());
    }

    if let Err(e) = handle_updated_modules() {
        warn!("handle updated modules failed: {e}");
    }

    if let Err(e) = prune_modules() {
        warn!("prune modules failed: {e}");
    }

    // Refresh /metadata/watchdog/ksu/{modules.rc,preinit/} so the next boot's kernel hook sees the
    // current module set. Acts as a safety net when state was changed outside
    // of ksud's normal mutation commands.
    if let Err(e) = crate::module::regenerate_preinit() {
        warn!("regenerate preinit failed: {e:#}");
    }

    if let Err(e) = restorecon::restorecon() {
        warn!("restorecon failed: {e}");
    }

    // load sepolicy.rule
    if crate::module::load_sepolicy_rule().is_err() {
        warn!("load sepolicy.rule failed");
    }

    if let Err(e) = crate::profile::apply_sepolies() {
        warn!("apply root profile sepolicy failed: {e}");
    }

    crate::feature::init_forced_features();

    // load feature config
    if is_safe_mode() {
        warn!("safe mode, skip load feature config");
    } else if let Err(e) = crate::feature::init_features() {
        warn!("init features failed: {e}");
    }

    // execute metamodule post-fs-data script first (priority)
    if let Err(e) = metamodule::exec_stage_script("post-fs-data", wait) {
        warn!("exec metamodule post-fs-data script failed: {e}");
    }

    // exec modules post-fs-data scripts
    if let Err(e) = crate::module::exec_stage_script("post-fs-data", wait) {
        warn!("exec post-fs-data scripts failed: {e}");
    }

    // load system.prop
    if let Err(e) = crate::module::load_system_prop() {
        warn!("load system.prop failed: {e}");
    }

    // execute metamodule mount script
    if let Err(e) = metamodule::exec_mount_script(module_dir) {
        warn!("execute metamodule mount failed: {e}");
    }

    run_stage("post-mount", wait);

    std::env::set_current_dir("/").with_context(|| "failed to chdir to /")?;

    Ok(())
}

pub fn run_stage(stage: &str, wait: ScriptWait) {
    utils::umask(0);

    if utils::has_magisk() {
        warn!("Magisk detected, skip {stage}");
        return;
    }

    if crate::utils::is_safe_mode() {
        warn!("safe mode, skip {stage} scripts");
        return;
    }

    if let Err(e) = crate::module::exec_common_scripts(&format!("{stage}.d"), wait) {
        warn!("Failed to exec common {stage} scripts: {e}");
    }

    // execute metamodule stage script first (priority)
    if let Err(e) = metamodule::exec_stage_script(stage, wait) {
        warn!("Failed to exec metamodule {stage} script: {e}");
    }

    // execute regular modules stage scripts
    if let Err(e) = crate::module::exec_stage_script(stage, wait) {
        warn!("Failed to exec {stage} scripts: {e}");
    }
}

pub fn on_services() {
    if let Err(e) = ksucalls::ensure_uapi_version_matched() {
        error!("{e:#}, skip on_services");
        return;
    }

    match ksucalls::report_services() {
        Ok(true) => {}
        Ok(false) => {
            info!("services already started, skipping");
            return;
        }
        Err(e) => {
            error!("Failed to report services: {e:#}");
            return;
        }
    }

    info!("on_services triggered!");

    run_stage("service", ScriptWait::NoWait);
}

pub fn on_boot_completed() {
    if let Err(e) = ksucalls::ensure_uapi_version_matched() {
        error!("{e:#}, skip on_boot_completed");
        return;
    }

    ksucalls::report_boot_complete();
    info!("on_boot_completed triggered!");

    crate::preinit::on_boot_completed();

    run_stage("boot-completed", ScriptWait::NoWait);
}

fn catch_bootlog(logname: &str, command: &[&str]) -> Result<()> {
    use std::os::unix::process::CommandExt;
    use std::process::Stdio;

    let logdir = Path::new(defs::LOG_DIR);
    utils::ensure_dir_exists(logdir)?;
    let bootlog = logdir.join(format!("{logname}.log"));
    let oldbootlog = logdir.join(format!("{logname}.old.log"));

    if bootlog.exists() {
        std::fs::rename(&bootlog, oldbootlog)?;
    }

    let bootlog = std::fs::File::create(bootlog)?;

    let mut args = vec!["-s", "9", defs::BOOTLOG_TIMEOUT];
    args.extend_from_slice(command);
    // timeout -s 9 30s logcat > boot.log
    let result = unsafe {
        std::process::Command::new("timeout")
            .process_group(0)
            .pre_exec(|| {
                utils::switch_cgroups();
                Ok(())
            })
            .args(args)
            .stdout(Stdio::from(bootlog))
            .spawn()
    };

    if let Err(e) = result {
        warn!("Failed to start logcat: {e:#}");
    }

    Ok(())
}
