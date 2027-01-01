use anyhow::{Context, Result};
use log::{info, warn};
use std::{process::Command, time::Instant};

use crate::module::{ScriptWait, handle_updated_modules, prune_modules};
use crate::{assets, defs, init_event, metamodule, restorecon, utils};

/// 写一条「正在加载 LKM」的守卫记录。
///
/// 返回 false 表示记录没能落盘，调用方必须放弃加载。
fn begin_load_guard(kmi: &str) -> anyhow::Result<bool> {
    let epoch = crate::startup_epoch::current_or_create()?;
    crate::mount_guard::begin(
        std::path::Path::new(crate::defs::MOUNT_GUARD_PATH),
        crate::mount_guard::Stage::Load,
        "lkm",
        kmi,
        &epoch.boot_id,
        epoch.generation,
    )?;
    Ok(true)
}

/// 写一条「正在挂载元模块」的守卫记录。
fn begin_inject_guard() -> anyhow::Result<()> {
    let epoch = crate::startup_epoch::current_or_create()?;
    crate::mount_guard::begin(
        std::path::Path::new(crate::defs::MOUNT_GUARD_PATH),
        crate::mount_guard::Stage::Inject,
        "metamodule",
        "overlayfs",
        &epoch.boot_id,
        epoch.generation,
    )
}

fn dump_process_info(label: &str) {
    use rustix::process::{getgid, getgroups, getpid, getuid};

    let pid = getpid().as_raw_nonzero();
    let uid = getuid().as_raw();
    let gid = getgid().as_raw();
    let groups: Vec<String> = getgroups()
        .unwrap_or_default()
        .iter()
        .map(|g| g.as_raw().to_string())
        .collect();
    let selinux = std::fs::read_to_string("/proc/self/attr/current")
        .unwrap_or_else(|_| "unknown".to_string());
    let seccomp = std::fs::read_to_string("/proc/self/status")
        .ok()
        .and_then(|s| {
            s.lines()
                .find(|l| l.starts_with("Seccomp:"))
                .map(|l| l.trim().to_string())
        })
        .unwrap_or_else(|| "unknown".to_string());

    info!(
        "[{label}] pid={pid}, uid={uid}, gid={gid}, groups=[{}], selinux={}, {seccomp}",
        groups.join(","),
        selinux.trim(),
    );
}

pub fn run(package_name: &String, kmi: Option<String>, allow_shell: bool) -> Result<()> {
    utils::daemonize(false)?;
    info!("late-load command triggered!");
    dump_process_info("late-load start");

    // 1. Check if KernelSU is already loaded
    if ksuinit::has_kernelsu() {
        info!("KernelSU already loaded, skip loading ko");
    } else {
        // 2. Detect current KMI version
        let kmi = kmi.map_or_else(
            || crate::boot_patch::get_current_kmi().context("Failed to detect current KMI version"),
            Ok,
        )?;
        info!("Detected KMI: {kmi}");

        // 3. Get kernelsu.ko from embedded assets
        let ko_name = format!("{kmi}_kernelsu.ko");
        let ko_data = assets::get_asset_data(&ko_name)
            .with_context(|| format!("Failed to get {ko_name} from assets"))?;

        // 4. Load kernelsu.ko from memory with manual relocation
        info!("Loading kernelsu.ko for KMI {kmi}...");
        // bundled flag is meaningless in jailbreak mode since we can't flash boot to update it.
        let mut params = if allow_shell {
            "allow_shell=1".to_string()
        } else {
            String::new()
        };
        // 模块黑名单是内核模块参数：boot 补丁模式从 ksu_config 里来，越狱模式没人喂它，
        // 于是从 /data/adb/ksu/block_modules 读一份（逗号或空白分隔），否则这个功能静默失效。
        if let Ok(list) = std::fs::read_to_string(defs::BLACKLIST_PATH) {
            let list: String = list.split_whitespace().collect::<Vec<_>>().join(",");
            if !list.is_empty() {
                if !params.is_empty() {
                    params.push(' ');
                }
                params.push_str("block_modules=");
                params.push_str(&list);
            }
        }
        let params = std::ffi::CString::new(params).context("invalid module params")?;

        /*
         * 加载内嵌内核模块是整条链里最危险的一步：`module_init` 可能把内核
         * 卡死，那时这个调用**永远不会返回**，用户态没有任何机会记录现场。
         * 所以先落盘一条记录并 fsync，成功后再删掉；下次启动看到残留记录，
         * 就知道上次崩在了这里。
         *
         * 记录写不进去就**不做这一步**：宁可这次不加载，也不要留下
         * 「崩了但没人知道为什么」的现场。
         */
        let guard_ready = begin_load_guard(&kmi).unwrap_or_else(|error| {
            warn!("mount guard unavailable, refusing to load LKM: {error:#}");
            false
        });
        if !guard_ready {
            anyhow::bail!("refusing to load kernelsu.ko without a durable guard record");
        }

        ksuinit::load_module(&ko_data, params.as_c_str()).context("Failed to load kernelsu.ko")?;
        info!("kernelsu.ko loaded successfully!");
        dump_process_info("after load_module");

        // 加载已经返回：这一步完成了，把记录清掉。
        if let Err(error) =
            crate::mount_guard::clear_if_ours(std::path::Path::new(crate::defs::MOUNT_GUARD_PATH))
        {
            warn!("clear mount guard after load failed: {error:#}");
        }
    }

    // We need to reset stdin/stdout/stderr; otherwise, sending file descriptors via cmd transactions
    // will be blocked by SELinux because its fsec->sid is still u:r:su:s0 instead of u:r:ksu:s0.
    utils::reset_std()?;

    /*
     * late-load 是从**用户已有的 shell/应用进程**里被调起来的，所以它继承的
     * 是调用者那一层的 mount namespace —— 那里面可能已经带着模块 overlay、
     * 或者被某些工具改过。后续要 insmod、要遍历 /data/adb/modules、要写
     * /metadata，都必须看到**真实的** init 命名空间，否则会看到一份被改动
     * 过的视图（比如模块目录里多出/少掉东西），行为无法预期。
     *
     * 上游 #4032 补的就是这一步。pid 1 是 init，它的命名空间就是基准。
     */
    utils::switch_mnt_ns(1).context("Failed to switch to init mount namespace")?;

    utils::umask(0);

    if let Err(e) = crate::module_config::clear_all_temp_configs() {
        warn!("clear temp configs failed: {e}");
    }

    utils::install(None, None).context("Failed to install ksud")?;

    crate::module::init_module_dirs();
    crate::hot_install::clean_trash();

    // 5. Handle module updates
    if let Err(e) = handle_updated_modules() {
        warn!("handle updated modules failed: {e}");
    }

    if let Err(e) = prune_modules() {
        warn!("prune modules failed: {e}");
    }

    if let Err(e) = restorecon::restorecon() {
        warn!("restorecon failed: {e}");
    }

    // 6. Load SELinux rules
    if crate::module::load_sepolicy_rule().is_err() {
        warn!("load sepolicy.rule failed");
    }

    if let Err(e) = crate::profile::apply_sepolies() {
        warn!("apply root profile sepolicy failed: {e}");
    }

    // 7. Initialize features
    crate::feature::init_forced_features();
    if let Err(e) = crate::feature::init_features() {
        warn!("init features failed: {e}");
    }

    // 下面这些配置的内核状态都会随模块重载归零；late-load 不经过
    // on_post_fs_data，所以必须在把管理器拉起来之前补一遍。
    if let Err(e) = crate::dynamic_manager::replay_on_boot() {
        warn!("replay dynamic manager signatures failed: {e:#}");
    }
    if let Err(e) = crate::runtime_config::replay_all() {
        warn!("replay runtime kernel configs failed: {e:#}");
    }
    if crate::susfs::get_susfs_status()
        && crate::susfs::has_saved_config()
        && let Err(e) = crate::susfs::apply_saved()
    {
        warn!("replay saved susfs config failed: {e:#}");
    }

    // 8. Execute late-load stage scripts with a shared boot deadline
    let wait = ScriptWait::Until(Instant::now() + defs::BOOT_STAGE_TIMEOUT);
    init_event::run_stage("late-load", wait);

    // 9. Load system.prop
    if let Err(e) = crate::module::load_system_prop() {
        warn!("load system.prop failed: {e}");
    }

    // 10. Execute metamodule mount script (OverlayFS)
    //
    // 这一步同样会「悄悄弄死开机」：注入写坏会在到达 boot_completed 之前
    // 破坏路径解析。所以同样先落盘再执行。
    //
    // 与 LKM 加载的区别：这里写不进守卫记录**不阻止**执行。元模块挂载
    // 失败通常只是模块不生效，不会变砖；而 LKM 加载卡死是真正致命的。
    // 两者的风险等级不同，处理方式也就不该一样。
    let mount_guard = begin_inject_guard();
    if let Err(error) = &mount_guard {
        warn!("mount guard unavailable for metamodule mount: {error:#}");
    }
    if let Err(e) = metamodule::exec_mount_script(defs::MODULE_DIR) {
        warn!("execute metamodule mount failed: {e}");
    }
    if mount_guard.is_ok()
        && let Err(error) =
            crate::mount_guard::clear_if_ours(std::path::Path::new(crate::defs::MOUNT_GUARD_PATH))
    {
        warn!("clear mount guard after mount failed: {error:#}");
    }

    // 11. Execute post-mount stage scripts using the same deadline
    init_event::run_stage("post-mount", wait);

    // 12. Execute service stage scripts (non-blocking)
    init_event::run_stage("service", ScriptWait::NoWait);

    // 13. Execute boot-completed stage scripts (non-blocking)
    init_event::run_stage("boot-completed", ScriptWait::NoWait);

    // 14. Restart Manager so it gets a fresh ksu fd from the newly loaded kernel module
    info!("Restarting KernelSU Manager {package_name}...");
    let _ = Command::new("am")
        .args(["force-stop", package_name])
        .status();
    let _ = Command::new("am")
        .args([
            "start",
            "-n",
            &format!("{package_name}/com.mngr.app.ui.MainActivity"),
        ])
        .status();

    Ok(())
}
