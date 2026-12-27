#![allow(clippy::unreadable_literal)]
use anyhow::{Context, Result, bail};

use crate::ksu_uapi;
use std::cell::Cell;
use std::fs;
use std::io;
use std::os::fd::RawFd;
use std::sync::OnceLock;

// sigsys handler
std::thread_local! {
    #[allow(clippy::missing_const_for_thread_local)]
    static SVC_IN_FLIGHT: Cell<bool> = const { Cell::new(false) };
    #[allow(clippy::missing_const_for_thread_local)]
    static SIGSYS_OCCURRED: Cell<bool> = const { Cell::new(false) };
}

const SYS_SECCOMP: libc::c_int = 1;

fn with_svc_call<F, R>(call: F) -> R
where
    F: FnOnce() -> R,
{
    SVC_IN_FLIGHT.with(|in_flight| in_flight.set(true));
    let result = call();
    SVC_IN_FLIGHT.with(|in_flight| in_flight.set(false));
    result
}

fn take_sigsys_occurred() -> bool {
    SIGSYS_OCCURRED.with(|occurred| occurred.replace(false))
}

extern "C" fn sigsys_handler(
    _sig: libc::c_int,
    info: *mut libc::siginfo_t,
    ctx: *mut libc::c_void,
) {
    unsafe {
        if info.is_null() || ctx.is_null() || (*info).si_code != SYS_SECCOMP {
            return;
        }
        if SVC_IN_FLIGHT.with(Cell::get) {
            SIGSYS_OCCURRED.with(|occurred| occurred.set(true));
        }

        #[cfg(not(target_arch = "riscv64"))]
        let ucontext = ctx.cast::<libc::ucontext_t>();
        #[cfg(target_arch = "aarch64")]
        {
            (*ucontext).uc_mcontext.regs[0] = (-libc::EPERM) as u64;
        }
        #[cfg(target_arch = "x86_64")]
        {
            let rax = libc::REG_RAX as usize;
            (*ucontext).uc_mcontext.gregs[rax] = i64::from(-libc::EPERM);
        }
        #[cfg(target_arch = "riscv64")]
        {
            let ucontext = ctx.cast::<ksu_uapi::ucontext_t>();
            (*ucontext).uc_mcontext.__gregs[ksu_uapi::REG_A0 as usize] =
                (-libc::EPERM) as libc::c_ulong;
        }
    }
}

pub fn setup_sigsys_handler() {
    unsafe {
        let mut sa: libc::sigaction = std::mem::zeroed();
        sa.sa_flags = libc::SA_SIGINFO;
        sa.sa_sigaction = sigsys_handler as *const () as usize;
        libc::sigemptyset(std::ptr::addr_of_mut!(sa.sa_mask));
        if libc::sigaction(libc::SIGSYS, std::ptr::addr_of!(sa), std::ptr::null_mut()) != 0 {
            let error = std::io::Error::last_os_error();
            log::warn!("Failed to set SIGSYS handler: {error}");
        }
    }
}

const DRIVER_FD_NAME: &str = "anon_inode:[ksu_driver]";
const SU_DRIVER_FD_NAME: &str = "anon_inode:[ksu_driver_su]";

// Global driver fd cache
static DRIVER_FD: OnceLock<RawFd> = OnceLock::new();
static INFO_CACHE: OnceLock<ksu_uapi::ksu_get_info_cmd> = OnceLock::new();

fn scan_driver_fd() -> io::Result<Option<RawFd>> {
    let fd_dir = fs::read_dir("/proc/self/fd")?;
    let mut driver_fd = None;

    for entry in fd_dir.flatten() {
        if let Ok(fd_num) = entry.file_name().to_string_lossy().parse::<i32>() {
            let link_path = format!("/proc/self/fd/{fd_num}");
            if let Ok(target) = fs::read_link(&link_path) {
                let target_str = target.to_string_lossy();
                if target_str == SU_DRIVER_FD_NAME {
                    return Ok(Some(fd_num));
                }
                if target_str == DRIVER_FD_NAME {
                    driver_fd = Some(fd_num);
                }
            }
        }
    }

    Ok(driver_fd)
}

pub fn claim_inherited_driver_fd() -> io::Result<()> {
    if DRIVER_FD.get().is_none()
        && let Some(fd) = scan_driver_fd()?
    {
        let _ = DRIVER_FD.set(fd);
    }
    Ok(())
}

// Get cached driver fd
fn init_driver_fd() -> Option<RawFd> {
    let fd = scan_driver_fd().ok().flatten();
    if fd.is_none() {
        let mut fd = -1;
        with_svc_call(|| unsafe {
            libc::syscall(
                libc::SYS_reboot,
                ksu_uapi::KSU_INSTALL_MAGIC1,
                ksu_uapi::KSU_INSTALL_MAGIC2,
                0,
                &mut fd,
            )
        });
        if take_sigsys_occurred() {
            eprintln!("KernelSU driver install syscall was blocked by seccomp");
            log::error!("KernelSU driver install syscall was blocked by seccomp");
        }
        if fd >= 0 { Some(fd) } else { None }
    } else {
        fd
    }
}

// ioctl wrapper using libc
//
// `pub`（不是 `pub(crate)`）：本模块本身是私有的，clippy 的
// redundant_pub_crate 会要求用 pub。envcheck 需要直接查
// `uid_granted_root` 来确定探针 UID 确实没有被授权，而不是靠猜一个范围。
pub fn ksuctl<T>(request: u32, arg: *mut T) -> Result<i32> {
    let fd = *DRIVER_FD.get_or_init(|| init_driver_fd().unwrap_or(-1));
    if fd < 0 {
        bail!("could not retrieve kernelsu driver fd")
    }
    // Retry on EAGAIN (os error 11) and EINTR (os error 4) - up to 5 times
    let mut last_err: Option<io::Error> = None;
    for attempt in 0..5 {
        unsafe {
            let ret = libc::ioctl(fd as libc::c_int, request as i32, arg);
            if ret >= 0 {
                return Ok(ret);
            }
            let err = io::Error::last_os_error();
            let raw = err.raw_os_error().unwrap_or(0);
            if (raw == 11 || raw == 4) && attempt < 4 {
                last_err = Some(err);
                std::thread::sleep(std::time::Duration::from_millis(100));
                continue;
            }
            bail!("ksuctl failed: {err}")
        }
    }
    bail!("ksuctl failed after retries: {}", last_err.unwrap())
}

// API implementations
pub fn get_info() -> ksu_uapi::ksu_get_info_cmd {
    *INFO_CACHE.get_or_init(|| {
        let mut cmd = ksu_uapi::ksu_get_info_cmd {
            version: 0,
            flags: 0,
            features: 0,
            uapi_version: 0,
        };
        if ksuctl(ksu_uapi::KSU_IOCTL_GET_INFO, &raw mut cmd).is_err() {
            let _ = ksuctl(ksu_uapi::KSU_IOCTL_GET_INFO_LEGACY, &raw mut cmd);
        }
        cmd
    })
}

/// The flags GET_INFO would report if stealth mode were off.
///
/// `get_info()` is the public answer and stealth mode edits it, hiding
/// LATE_LOAD among others. Anything in ksud that has to *act* on how the
/// module was loaded must read this instead, or a jailbreak session would be
/// mistaken for an ordinary boot whenever the disguise is on.
///
/// Falls back to the public flags when the kernel is too old to know the call,
/// which is the best that can be done and is correct for every build that
/// predates stealth mode.
pub fn get_internal_flags() -> u32 {
    let mut cmd = ksu_uapi::ksu_get_internal_flags_cmd { flags: 0 };
    if ksuctl(ksu_uapi::KSU_IOCTL_GET_INTERNAL_FLAGS, &raw mut cmd).is_err() {
        return get_info().flags;
    }
    cmd.flags
}

pub fn get_version() -> i32 {
    get_info().version as i32
}

pub fn is_late_load() -> bool {
    get_internal_flags() & ksu_uapi::KSU_GET_INFO_FLAG_LATE_LOAD != 0
}

pub fn is_lkm() -> bool {
    get_info().flags & ksu_uapi::KSU_GET_INFO_FLAG_LKM != 0
}

/// Whether stealth mode is on.
pub fn is_stealth_enabled() -> bool {
    let mut cmd = ksu_uapi::ksu_get_stealth_cmd { enabled: 0 };
    ksuctl(ksu_uapi::KSU_IOCTL_GET_STEALTH, &raw mut cmd).is_ok() && cmd.enabled != 0
}

/// Whether the running kernel knows the stealth call at all.
///
/// `is_stealth_enabled()` cannot tell "off" from "not implemented" -- both
/// come back false -- and the CLI needs to tell them apart so it does not
/// claim success on a kernel that ignored the request.
pub fn is_stealth_supported() -> bool {
    let mut cmd = ksu_uapi::ksu_get_stealth_cmd { enabled: 0 };
    ksuctl(ksu_uapi::KSU_IOCTL_GET_STEALTH, &raw mut cmd).is_ok()
}

/// Turn stealth mode on or off. Returns an error if the kernel refuses.
pub fn set_stealth(enabled: bool) -> Result<()> {
    let mut cmd = ksu_uapi::ksu_set_stealth_cmd {
        enabled: u32::from(enabled),
    };
    ksuctl(ksu_uapi::KSU_IOCTL_SET_STEALTH, &raw mut cmd).map(|_| ())
}

/// Whether the kernel runs module preinit actions on boot.
pub fn is_preinit_supported() -> bool {
    get_info().flags & ksu_uapi::KSU_GET_INFO_FLAG_PREINIT != 0
}

pub const fn uapi_version() -> u32 {
    ksu_uapi::KERNEL_SU_UAPI_VERSION
}

pub fn runtime_mode() -> &'static str {
    if is_late_load() {
        "late-load"
    } else if is_lkm() {
        "lkm"
    } else {
        "built-in"
    }
}

pub fn ensure_uapi_version_matched() -> anyhow::Result<()> {
    let kernel_uapi = get_info().uapi_version;
    let userspace_uapi = uapi_version();
    if kernel_uapi != userspace_uapi {
        bail!(
            "UAPI version mismatch: kernel={kernel_uapi}, ksud={userspace_uapi}. Please update KernelSU!"
        );
    }
    Ok(())
}

pub fn grant_root() -> Result<()> {
    ksuctl(ksu_uapi::KSU_IOCTL_GRANT_ROOT, std::ptr::null_mut::<u8>())?;
    Ok(())
}

fn report_event(event: u32) {
    let mut cmd = ksu_uapi::ksu_report_event_cmd { event };
    let _ = ksuctl(ksu_uapi::KSU_IOCTL_REPORT_EVENT, &raw mut cmd);
}

pub fn report_post_fs_data() {
    report_event(ksu_uapi::EVENT_POST_FS_DATA);
}

pub fn report_services() -> Result<bool> {
    let mut cmd = ksu_uapi::ksu_report_event_cmd {
        event: ksu_uapi::EVENT_SERVICES,
    };
    Ok(ksuctl(ksu_uapi::KSU_IOCTL_REPORT_EVENT, &raw mut cmd)? == 1)
}

pub fn report_boot_complete() {
    report_event(ksu_uapi::EVENT_BOOT_COMPLETED);
}

pub fn report_module_mounted() {
    report_event(ksu_uapi::EVENT_MODULE_MOUNTED);
}

pub fn check_kernel_safemode() -> bool {
    let mut cmd = ksu_uapi::ksu_check_safemode_cmd { in_safe_mode: 0 };
    let _ = ksuctl(ksu_uapi::KSU_IOCTL_CHECK_SAFEMODE, &raw mut cmd);
    cmd.in_safe_mode != 0
}

/// 内核是否收到了「音量+ 三连按」的 fastbootd 救援请求。
pub fn check_kernel_fastbootd() -> bool {
    let mut cmd = ksu_uapi::ksu_check_fastbootd_cmd { requested: 0 };
    let _ = ksuctl(ksu_uapi::KSU_IOCTL_CHECK_FASTBOOTD, &raw mut cmd);
    cmd.requested != 0
}

pub fn set_sepolicy(payload: *const u8, payload_len: u64) -> Result<i32> {
    let mut ioctl_cmd = crate::ksu_uapi::ksu_set_sepolicy_cmd {
        data_len: payload_len,
        data: payload as u64,
    };

    ksuctl(ksu_uapi::KSU_IOCTL_SET_SEPOLICY, &raw mut ioctl_cmd)
}

#[derive(Debug, Clone, Copy, Default)]
pub struct FeatureState {
    pub value: u64,
    pub supported: bool,
    /// Forced by boot config (ksu_config), the kernel refuses to change it
    pub forced: bool,
}

/// Get feature value and support status from kernel
pub fn get_feature(feature_id: u32) -> Result<FeatureState> {
    let mut cmd = ksu_uapi::ksu_get_feature_cmd {
        feature_id,
        value: 0,
        supported: 0,
    };
    ksuctl(ksu_uapi::KSU_IOCTL_GET_FEATURE, &raw mut cmd)?;
    let flags = u32::from(cmd.supported);
    Ok(FeatureState {
        value: cmd.value,
        // older kernels report 1 for supported, matching the flag
        supported: flags & ksu_uapi::KSU_FEATURE_FLAG_SUPPORTED != 0,
        forced: flags & ksu_uapi::KSU_FEATURE_FLAG_FORCED != 0,
    })
}

/// 读 UTS 视图配置。
pub fn get_uts_config(cmd: &mut ksu_uapi::ksu_uts_config) -> Result<i32> {
    ksuctl(ksu_uapi::KSU_IOCTL_GET_UTS_CONFIG, cmd)
}

/// 写 UTS 视图配置。
pub fn set_uts_config(cmd: &mut ksu_uapi::ksu_uts_config) -> Result<i32> {
    ksuctl(ksu_uapi::KSU_IOCTL_SET_UTS_CONFIG, cmd)
}

/// 读网络隔离配置。
pub fn get_netisolate(cmd: &mut ksu_uapi::ksu_netisolate_config) -> Result<i32> {
    ksuctl(ksu_uapi::KSU_IOCTL_GET_NETISOLATE, cmd)
}

/// 写网络隔离配置。
pub fn set_netisolate(cmd: &mut ksu_uapi::ksu_netisolate_config) -> Result<i32> {
    ksuctl(ksu_uapi::KSU_IOCTL_SET_NETISOLATE, cmd)
}

/// CPU 身份伪装：写一个 CPU 的 MIDR（CPU 0 同时写全局 BogoMIPS/hwcap/vDSO）。
pub fn spoof_cpu(cmd: &mut ksu_uapi::ksu_spoof_cpu_cmd) -> Result<i32> {
    ksuctl(ksu_uapi::KSU_IOCTL_SPOOF_CPU, cmd)
}

/// KernelSU 版本/UAPI 伪装：读/写/重置。
pub fn version_spoof(cmd: &mut ksu_uapi::ksu_version_spoof_cmd) -> Result<i32> {
    ksuctl(ksu_uapi::KSU_IOCTL_VERSION_SPOOF, cmd)
}

/// 按应用覆盖 KernelSU 版本兼容信息。
pub fn app_compat(cmd: &mut ksu_uapi::ksu_app_compat_cmd) -> Result<i32> {
    ksuctl(ksu_uapi::KSU_IOCTL_APP_COMPAT, cmd)
}

/// 与 ksuctl 相同，但把 ioctl 错误原样返回给调用方。
///
/// UID policy snapshot 在容量不足时返回 ENOSPC，同时已经把 count/generation
/// 写回 cmd；ksuctl 会 bail 并丢掉这个信息，所以这里需要单独一套。
fn ksuctl_raw<T>(request: u32, arg: *mut T) -> io::Result<i32> {
    let fd = *DRIVER_FD.get_or_init(|| init_driver_fd().unwrap_or(-1));
    if fd < 0 {
        return Err(io::Error::from_raw_os_error(libc::ENODEV));
    }
    let mut last_err: Option<io::Error> = None;
    for attempt in 0..5 {
        unsafe {
            let ret = libc::ioctl(fd as libc::c_int, request as i32, arg);
            if ret >= 0 {
                return Ok(ret);
            }
            let err = io::Error::last_os_error();
            let raw = err.raw_os_error().unwrap_or(0);
            if (raw == 11 || raw == 4) && attempt < 4 {
                last_err = Some(err);
                std::thread::sleep(std::time::Duration::from_millis(100));
                continue;
            }
            return Err(err);
        }
    }
    Err(last_err.unwrap_or_else(|| io::Error::from_raw_os_error(libc::EIO)))
}

/// UID 策略快照的完整结果。
pub struct UidPolicySnapshot {
    pub generation: u64,
    pub manager_appid: u32,
    pub default_umount_modules: bool,
    pub entries: Vec<ksu_uapi::ksu_uid_policy>,
}

/// 读取 UID 策略快照，自动处理 ENOSPC 并按内核返回的 count 重试。
pub fn get_uid_policy_snapshot_all() -> Result<UidPolicySnapshot> {
    let mut capacity: u32 = 0;
    for _ in 0..3 {
        let mut entries: Vec<ksu_uapi::ksu_uid_policy> = Vec::with_capacity(capacity as usize);
        for _ in 0..capacity {
            entries.push(unsafe { std::mem::zeroed() });
        }
        let mut cmd: ksu_uapi::ksu_get_uid_policy_snapshot_cmd = unsafe { std::mem::zeroed() };
        cmd.entries = entries.as_mut_ptr() as u64;
        cmd.capacity = capacity;
        cmd.reserved = [0; 3];
        match ksuctl_raw(ksu_uapi::KSU_IOCTL_GET_UID_POLICY_SNAPSHOT, &raw mut cmd) {
            Ok(_) => {
                let count = (cmd.count as usize).min(entries.len());
                entries.truncate(count);
                return Ok(UidPolicySnapshot {
                    generation: cmd.generation,
                    manager_appid: cmd.manager_appid,
                    default_umount_modules: cmd.default_umount_modules != 0,
                    entries,
                });
            }
            Err(err) if err.raw_os_error() == Some(libc::ENOSPC) => {
                let needed = cmd.count;
                if needed <= capacity {
                    bail!(
                        "UID policy snapshot: 内核返回 ENOSPC 但没有给出更大的 count ({needed} <= {capacity})"
                    );
                }
                capacity = needed;
            }
            Err(err) => return Err(err).context("读取 UID 策略快照失败"),
        }
    }
    bail!("UID 策略快照容量反复变化，放弃")
}

#[allow(dead_code)]
pub fn get_uid_policy_snapshot(
    cmd: &mut ksu_uapi::ksu_get_uid_policy_snapshot_cmd,
    entries: &mut [ksu_uapi::ksu_uid_policy],
) -> Result<()> {
    cmd.entries = entries.as_mut_ptr() as u64;
    cmd.capacity = u32::try_from(entries.len())?;
    cmd.reserved = [0; 3];
    ksuctl(ksu_uapi::KSU_IOCTL_GET_UID_POLICY_SNAPSHOT, cmd)?;
    Ok(())
}

/// 打开 UID 策略变化通知 fd。
pub fn get_uid_policy_event_fd(generation: u64) -> Result<std::os::fd::RawFd> {
    let mut cmd = ksu_uapi::ksu_get_uid_policy_event_fd_cmd {
        generation,
        flags: 0,
        reserved: 0,
    };
    ksuctl(ksu_uapi::KSU_IOCTL_GET_UID_POLICY_EVENT_FD, &raw mut cmd)
}

/// Set feature value in kernel
/// Note: kernel may set the value successfully but return EAGAIN (os error 11).
/// We verify the value after setting and treat it as success if the value matches.
pub fn set_feature(feature_id: u32, value: u64) -> Result<()> {
    let mut cmd = ksu_uapi::ksu_set_feature_cmd { feature_id, value };
    let result = ksuctl(ksu_uapi::KSU_IOCTL_SET_FEATURE, &raw mut cmd);
    match result {
        Ok(_) => {
            log::info!("set_feature: id={feature_id} value={value} success");
            Ok(())
        }
        Err(e) => {
            let err_str = e.to_string();
            // Kernel bug: may return EAGAIN even when value was set successfully
            if err_str.contains("Try again") || err_str.contains("os error 11") {
                // Verify the value was actually set
                match get_feature(feature_id) {
                    Ok(state) => {
                        let actual_value = state.value;
                        let supported = state.supported;
                        if actual_value == value {
                            log::info!(
                                "set_feature: id={feature_id} value={value} ioctl returned EAGAIN but value verified, treating as success (supported={supported})"
                            );
                            return Ok(());
                        }
                        log::warn!(
                            "set_feature: id={feature_id} value={value} ioctl returned EAGAIN, actual value={actual_value} (mismatch), returning error"
                        );
                    }
                    Err(verify_err) => {
                        log::warn!(
                            "set_feature: id={feature_id} value={value} ioctl returned EAGAIN, verify failed: {verify_err}, returning original error"
                        );
                    }
                }
            }
            log::error!("set_feature: id={feature_id} value={value} failed: {e}");
            Err(e)
        }
    }
}

pub fn get_wrapped_fd(fd: RawFd) -> Result<RawFd> {
    let mut cmd = ksu_uapi::ksu_get_wrapper_fd_cmd {
        fd: fd as u32,
        flags: 0,
    };
    let result = ksuctl(ksu_uapi::KSU_IOCTL_GET_WRAPPER_FD, &raw mut cmd)?;
    Ok(result)
}

pub fn get_sulog_fd() -> Result<RawFd> {
    let mut cmd = ksu_uapi::ksu_get_sulog_fd_cmd { flags: 0 };
    let result = ksuctl(ksu_uapi::KSU_IOCTL_GET_SULOG_FD, &raw mut cmd)?;
    Ok(result)
}

/// Get mark status for a process (pid=0 returns total marked count)
pub fn mark_get(pid: i32) -> Result<u32> {
    let mut cmd = ksu_uapi::ksu_manage_mark_cmd {
        operation: ksu_uapi::KSU_MARK_GET,
        pid,
        result: 0,
    };
    ksuctl(ksu_uapi::KSU_IOCTL_MANAGE_MARK, &raw mut cmd)?;
    Ok(cmd.result)
}

/// Mark a process (pid=0 marks all processes)
pub fn mark_set(pid: i32) -> Result<()> {
    let mut cmd = ksu_uapi::ksu_manage_mark_cmd {
        operation: ksu_uapi::KSU_MARK_MARK,
        pid,
        result: 0,
    };
    ksuctl(ksu_uapi::KSU_IOCTL_MANAGE_MARK, &raw mut cmd)?;
    Ok(())
}

/// Unmark a process (pid=0 unmarks all processes)
pub fn mark_unset(pid: i32) -> Result<()> {
    let mut cmd = ksu_uapi::ksu_manage_mark_cmd {
        operation: ksu_uapi::KSU_MARK_UNMARK,
        pid,
        result: 0,
    };
    ksuctl(ksu_uapi::KSU_IOCTL_MANAGE_MARK, &raw mut cmd)?;
    Ok(())
}

/// Refresh mark for all running processes
pub fn mark_refresh() -> Result<()> {
    let mut cmd = ksu_uapi::ksu_manage_mark_cmd {
        operation: ksu_uapi::KSU_MARK_REFRESH,
        pid: 0,
        result: 0,
    };
    ksuctl(ksu_uapi::KSU_IOCTL_MANAGE_MARK, &raw mut cmd)?;
    Ok(())
}

pub fn nuke_ext4_sysfs(mnt: &str) -> anyhow::Result<()> {
    let c_mnt = std::ffi::CString::new(mnt)?;
    let mut ioctl_cmd = ksu_uapi::ksu_nuke_ext4_sysfs_cmd {
        arg: c_mnt.as_ptr() as u64,
    };
    ksuctl(ksu_uapi::KSU_IOCTL_NUKE_EXT4_SYSFS, &raw mut ioctl_cmd)?;
    Ok(())
}

/// Wipe all entries from umount list
pub fn umount_list_wipe() -> Result<()> {
    let mut cmd = ksu_uapi::ksu_add_try_umount_cmd {
        arg: 0,
        flags: 0,
        mode: ksu_uapi::KSU_UMOUNT_WIPE,
    };
    ksuctl(ksu_uapi::KSU_IOCTL_ADD_TRY_UMOUNT, &raw mut cmd)?;
    Ok(())
}

/// Add mount point to umount list
pub fn umount_list_add(path: &str, flags: u32) -> anyhow::Result<()> {
    let c_path = std::ffi::CString::new(path)?;
    let mut cmd = ksu_uapi::ksu_add_try_umount_cmd {
        arg: c_path.as_ptr() as u64,
        flags,
        mode: ksu_uapi::KSU_UMOUNT_ADD,
    };
    ksuctl(ksu_uapi::KSU_IOCTL_ADD_TRY_UMOUNT, &raw mut cmd)?;
    Ok(())
}

/// Delete mount point from umount list
pub fn umount_list_del(path: &str) -> anyhow::Result<()> {
    let c_path = std::ffi::CString::new(path)?;
    let mut cmd = ksu_uapi::ksu_add_try_umount_cmd {
        arg: c_path.as_ptr() as u64,
        flags: 0,
        mode: ksu_uapi::KSU_UMOUNT_DEL,
    };
    ksuctl(ksu_uapi::KSU_IOCTL_ADD_TRY_UMOUNT, &raw mut cmd)?;
    Ok(())
}

/// Set current process's process group to init_group (pgid = 0)
pub fn set_init_pgrp() -> Result<()> {
    ksuctl(
        ksu_uapi::KSU_IOCTL_SET_INIT_PGRP,
        std::ptr::null_mut::<u8>(),
    )?;
    Ok(())
}

/// Look up the addresses of kernel symbols, exported or not.
///
/// Returns one entry per name, `None` when the running kernel has no such
/// symbol.
pub fn lookup_symbols(names: &[&str]) -> Result<Vec<Option<u64>>> {
    let mut result = Vec::with_capacity(names.len());
    for chunk in names.chunks(ksu_uapi::KSU_LOOKUP_SYMBOLS_MAX as usize) {
        let c_names = chunk
            .iter()
            .map(|name| std::ffi::CString::new(*name))
            .collect::<Result<Vec<_>, _>>()?;
        let ptrs: Vec<u64> = c_names.iter().map(|name| name.as_ptr() as u64).collect();
        let mut addrs = vec![0u64; chunk.len()];
        let mut cmd = ksu_uapi::ksu_lookup_symbols_cmd {
            names: ptrs.as_ptr() as u64,
            addrs: addrs.as_mut_ptr() as u64,
            count: chunk.len() as u32,
            flags: 0,
        };
        ksuctl(ksu_uapi::KSU_IOCTL_LOOKUP_SYMBOLS, &raw mut cmd)?;
        result.extend(addrs.into_iter().map(|addr| (addr != 0).then_some(addr)));
    }
    Ok(result)
}

pub fn set_ksu_no_new_privs() -> anyhow::Result<()> {
    let result = ksuctl(
        ksu_uapi::KSU_IOCTL_DISABLE_ESCAPE_TO_ROOT,
        std::ptr::null_mut::<u8>(),
    )?;
    if result != 0 {
        bail!("unexpected result: {result}");
    }
    Ok(())
}

/// Get app profile from kernel by uid
pub fn get_app_profile(uid: i32) -> Result<ksu_uapi::app_profile> {
    let mut profile: ksu_uapi::app_profile = unsafe { std::mem::zeroed() };
    profile.version = ksu_uapi::KSU_APP_PROFILE_VER;
    profile.curr_uid = uid;
    let mut cmd = ksu_uapi::ksu_get_app_profile_cmd { profile };
    ksuctl(ksu_uapi::KSU_IOCTL_GET_APP_PROFILE, &raw mut cmd)?;
    Ok(cmd.profile)
}

/// Set app profile to kernel
pub fn set_app_profile(profile: &ksu_uapi::app_profile) -> Result<()> {
    let mut cmd = ksu_uapi::ksu_set_app_profile_cmd { profile: *profile };
    ksuctl(ksu_uapi::KSU_IOCTL_SET_APP_PROFILE, &raw mut cmd)?;
    Ok(())
}

/// Check if an app has root permission (allow_su)
pub fn is_app_granted(uid: i32) -> bool {
    get_app_profile(uid).is_ok_and(|profile| profile.allow_su)
}

/// Fill root_profile with default values matching APK Manager (Natives.kt Profile defaults)
/// Key: use_default=true, but selinux_domain="u:r:ksu:s0" and flags=NO_NEW_PRIVS must still be set
fn fill_default_root_profile(profile: &mut ksu_uapi::app_profile) {
    // Accessing union fields is unsafe in Rust
    unsafe {
        let rp = &mut profile.__bindgen_anon_1.rp_config;
        // APK default: rootUseDefault = true
        rp.use_default = true;
        // template_name stays empty (zeroed)
        // APK default: uid=0, gid=0
        rp.profile.uid = 0;
        rp.profile.gid = 0;
        // APK default: groups = empty list
        rp.profile.groups_count = 0;
        // groups already zeroed
        // APK default: capabilities = empty list -> effective=0, permitted/inheritable stay 0
        rp.profile.capabilities.effective = 0;
        rp.profile.capabilities.permitted = 0;
        rp.profile.capabilities.inheritable = 0;
        // APK default: context = "u:r:ksu:s0" (KERNEL_SU_DOMAIN)
        let domain = b"u:r:ksu:s0";
        for (i, &b) in domain.iter().enumerate() {
            if i < 63 {
                rp.profile.selinux_domain[i] = b as _;
            }
        }
        rp.profile.selinux_domain[domain.len().min(63)] = 0;
        // APK default: namespace = INHERITED (0)
        rp.profile.namespaces = 0;
        // APK default: flags = FLAG_KSU_NO_NEW_PRIVS (1)
        rp.profile.flags = 1;
    }
}

/// Grant root permission to an app
pub fn grant_app(uid: i32, package_name: &str) -> Result<()> {
    let mut profile = get_app_profile(uid).unwrap_or_else(|_| {
        // Create new profile if not exists
        let mut p: ksu_uapi::app_profile = unsafe { std::mem::zeroed() };
        p.version = ksu_uapi::KSU_APP_PROFILE_VER;
        p.curr_uid = uid;
        // Copy package name to key (use `as _` for cross-platform char signedness)
        let name_bytes = package_name.as_bytes();
        let len = name_bytes.len().min(255);
        for (slot, byte) in p.key.iter_mut().zip(&name_bytes[..len]) {
            *slot = *byte as _;
        }
        p
    });
    profile.allow_su = true;
    // Fill root_profile with APK Manager default values
    fill_default_root_profile(&mut profile);
    // Log detailed profile info for debugging
    unsafe {
        let rp = &profile.__bindgen_anon_1.rp_config;
        let domain_str: String = rp
            .profile
            .selinux_domain
            .iter()
            .take_while(|&&c| c != 0)
            .map(|&c| char::from(c.to_ne_bytes()[0]))
            .collect();
        log::info!(
            "grant_app profile: uid={uid} pkg={package_name} version={} curr_uid={} allow_su={} use_default={} rp_uid={} rp_gid={} groups_count={} caps_eff={} caps_perm={} caps_inh={} selinux_domain='{}' namespaces={} flags={}",
            profile.version,
            profile.curr_uid,
            profile.allow_su,
            rp.use_default,
            rp.profile.uid,
            rp.profile.gid,
            rp.profile.groups_count,
            rp.profile.capabilities.effective,
            rp.profile.capabilities.permitted,
            rp.profile.capabilities.inheritable,
            domain_str,
            rp.profile.namespaces,
            rp.profile.flags
        );
    }
    let result = set_app_profile(&profile);
    if let Err(ref e) = result {
        log::error!("grant_app failed for uid={uid} pkg={package_name}: {e}");
    } else {
        log::info!("grant_app succeeded for uid={uid} pkg={package_name}");
    }
    result
}

/// Revoke root permission from an app
pub fn revoke_app(uid: i32) -> Result<()> {
    if let Ok(mut profile) = get_app_profile(uid) {
        profile.allow_su = false;
        set_app_profile(&profile)?;
    }
    Ok(())
}

/// Default non-root profile UID (NOBODY_UID)
const DEFAULT_PROFILE_UID: i32 = 9999;

/// Get default "umount modules" setting for non-root apps
pub fn get_default_umount_modules() -> bool {
    // Missing profile means "enabled", matching stock KernelSU behaviour.
    get_app_profile(DEFAULT_PROFILE_UID).map_or(true, |profile| {
        // Access union field safely - nrp_config is used for non-root profiles
        unsafe { profile.__bindgen_anon_1.nrp_config.profile.umount_modules }
    })
}

/// Set default "umount modules" setting for non-root apps
pub fn set_default_umount_modules(enabled: bool) -> Result<()> {
    let mut profile = get_app_profile(DEFAULT_PROFILE_UID).unwrap_or_else(|_| {
        // Create new default profile if not exists
        let mut p: ksu_uapi::app_profile = unsafe { std::mem::zeroed() };
        p.version = ksu_uapi::KSU_APP_PROFILE_VER;
        p.curr_uid = DEFAULT_PROFILE_UID;
        p.allow_su = false;
        // Set key to special marker for default profile (just "$")
        for (slot, byte) in p.key.iter_mut().zip(b"$") {
            *slot = *byte as _;
        }
        p
    });
    // Set union field - nrp_config for non-root profiles
    profile.__bindgen_anon_1.nrp_config.profile.umount_modules = enabled;
    set_app_profile(&profile)
}

/// 把动态管理器签名表整体推给内核。
///
/// 语义是**整体替换**：内核里那份表被换成这里给的集合。传空数组即清空
/// 额外信任（编译期内置的那份不受影响，它不在表里）。
pub fn set_dynamic_managers(signs: &[crate::dynamic_manager::Sign]) -> Result<()> {
    let mut entries: Vec<ksu_uapi::ksu_dynamic_manager_sign> = signs
        .iter()
        .map(|sign| {
            let mut sha = [0u8; 32];
            // 这里不再校验格式：dynamic_manager 已经校验过了。解析失败
            // 说明调用方绕过了那一层，直接报错比塞个全零哈希安全。
            for (i, byte) in sha.iter_mut().enumerate() {
                let pair = &sign.sha256[i * 2..i * 2 + 2];
                *byte = u8::from_str_radix(pair, 16)
                    .map_err(|_| anyhow::anyhow!("非法 sha256 片段: {pair}"))?;
            }
            Ok(ksu_uapi::ksu_dynamic_manager_sign {
                size: sign.size,
                reserved: 0,
                sha256: sha,
            })
        })
        .collect::<Result<Vec<_>>>()?;

    let mut cmd = ksu_uapi::ksu_set_dynamic_managers_cmd {
        count: entries.len() as u32,
        reserved: 0,
        signs: if entries.is_empty() {
            0
        } else {
            entries.as_mut_ptr() as u64
        },
    };
    ksuctl(ksu_uapi::KSU_IOCTL_SET_DYNAMIC_MANAGERS, &raw mut cmd).map(|_| ())
}

/// 回读内核里的动态管理器签名表。
pub fn get_dynamic_managers() -> Result<Vec<(u32, [u8; 32])>> {
    let mut buffer = vec![
        ksu_uapi::ksu_dynamic_manager_entry {
            size: 0,
            reserved: 0,
            sha256: [0u8; 32],
        };
        crate::dynamic_manager::MAX_SIGNS
    ];
    let mut cmd = ksu_uapi::ksu_get_dynamic_managers_cmd {
        count: buffer.len() as u32,
        total_count: 0,
        entries: buffer.as_mut_ptr() as u64,
    };
    ksuctl(ksu_uapi::KSU_IOCTL_GET_DYNAMIC_MANAGERS, &raw mut cmd)?;
    let written = (cmd.count as usize).min(buffer.len());
    Ok(buffer[..written]
        .iter()
        .map(|entry| (entry.size, entry.sha256))
        .collect())
}
