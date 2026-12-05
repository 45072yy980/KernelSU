//! 内置 Zygisk 引擎：provider 选择、外部实现让位、状态上报与开机守卫。
//!
//! 引擎本体在 `userspace/diksu-zygisk`（纯用户态 ptrace 注入，不带内核模块），
//! 二进制经 RustEmbed 嵌进 ksud，运行期按 sha256 装到
//! `/data/adb/ksu/bin/diksu-zygisk-versions/<hash>/`。
//!
//! 三条贯穿全模块的约定：
//!
//! 1. **引擎就绪 ≠ 注入成功**。监控进程起来了只说明「能开始工作」，
//!    注入是否真的完成要看 `state.json` 里每个 ABI 的 zygote 确认，
//!    而且还要核对进程身份（pid + start_ticks）。没确认就报「未确认」。
//! 2. **外部 provider 优先**。用户装了 Zygisk Next / ReZygisk 之类，
//!    内置引擎直接让位，不抢、不改别人的模块、也不消耗开机尝试次数。
//! 3. **开机守卫必须有上限**。连续 3 次启动失败就 latch，不再自动重试，
//!    否则一个坏引擎能把设备拖进开机循环 —— 这正是 GhostKey 崩溃循环
//!    教过的课。
//!
//! 移植自 FinaSU 的 `ksud/src/zygisk.rs`（AGPL-3.0-or-later），按本仓库
//! 的路径常量、JSON 纪律与注释风格重写。

#![allow(clippy::missing_errors_doc, clippy::must_use_candidate)]

use anyhow::{Context, Result, ensure};
use serde::{Deserialize, Serialize};
use std::collections::BTreeSet;
use std::fs::{self, File, OpenOptions};
use std::io::Write;
use std::os::fd::AsRawFd;
use std::os::unix::fs::{OpenOptionsExt, PermissionsExt};
use std::path::Path;

use crate::defs;

const FAILURE_LIMIT: u32 = 3;

/// 启动失败的原因码。给管理器显示，也进开机守卫的记录。
#[derive(Clone, Copy, Debug, Deserialize, Eq, PartialEq, Serialize)]
#[serde(rename_all = "snake_case")]
enum StartupIssueCode {
    EngineMissing,
    EngineUpdateFailed,
    RuntimeInvalid,
    RuntimeUnsafe,
    MonitorStartFailed,
    MonitorExited,
    ReadinessTimeout,
    InjectionUnconfirmed,
}

impl StartupIssueCode {
    const fn as_str(self) -> &'static str {
        match self {
            Self::EngineMissing => "engine_missing",
            Self::EngineUpdateFailed => "engine_update_failed",
            Self::RuntimeInvalid => "runtime_invalid",
            Self::RuntimeUnsafe => "runtime_unsafe",
            Self::MonitorStartFailed => "monitor_start_failed",
            Self::MonitorExited => "monitor_exited",
            Self::ReadinessTimeout => "readiness_timeout",
            Self::InjectionUnconfirmed => "injection_unconfirmed",
        }
    }
}

#[derive(Clone, Debug, Deserialize, Serialize)]
struct StartupIssue {
    code: StartupIssueCode,
    detail: String,
    boot_id: String,
    generation: u64,
    /// 这一条有没有算进失败计数。诊断性的记录（比如「引擎缺失」这种
    /// 用户自己能修的问题）不一定该消耗一次尝试。
    counted: bool,
}

/// 开机守卫：跨启动累计失败次数，超限就 latch。
///
/// `boot_id` + `attempted_generation` 一起构成「这一轮用户态是否已经尝试过」，
/// 代际来自 [`crate::startup_epoch`] —— 越狱模式的软重启会让 boot_id 不变但
/// zygote 换一轮，只看 boot_id 会把新的一轮误当成旧的。
#[derive(Default, Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
struct BootGuard {
    #[serde(default)]
    boot_id: String,
    #[serde(default)]
    failures: u32,
    #[serde(default)]
    latched: bool,
    #[serde(default)]
    attempted_generation: u64,
    #[serde(default)]
    last_issue: Option<StartupIssue>,
}

impl BootGuard {
    /// 老版本的守卫文件里 `attempted_generation` 可能是 0（那时候还没有代际），
    /// 而代际恰好从 0 开始。这里把它补成当前代际，避免历史记录被当成
    /// 「本轮已尝试」而白白跳过注入。
    fn prepare_cycle(&mut self, epoch: &crate::startup_epoch::StartupEpoch) {
        if self.attempted_generation == 0 && self.boot_id == epoch.boot_id {
            self.attempted_generation = epoch.generation;
        }
    }

    const fn blocked(&self) -> bool {
        self.latched || self.failures >= FAILURE_LIMIT
    }

    // clippy 觉得 `x.generation == y.generation` 两边字段名不一致像笔误，
    // 但这里比的正是「记录里的代际」与「当前代际」，字段本来就不同名。
    #[allow(clippy::suspicious_operation_groupings)]
    fn handled_this_cycle(&self, epoch: &crate::startup_epoch::StartupEpoch) -> bool {
        self.boot_id == epoch.boot_id && self.attempted_generation == epoch.generation
    }

    fn mark_attempt(
        &mut self,
        epoch: &crate::startup_epoch::StartupEpoch,
        code: StartupIssueCode,
        detail: impl Into<String>,
        counted: bool,
    ) {
        epoch.boot_id.clone_into(&mut self.boot_id);
        self.attempted_generation = epoch.generation;
        if counted {
            self.failures = self.failures.saturating_add(1);
            if self.failures >= FAILURE_LIMIT {
                self.latched = true;
            }
        }
        self.record_issue(epoch, code, detail, counted);
    }

    fn record_issue(
        &mut self,
        epoch: &crate::startup_epoch::StartupEpoch,
        code: StartupIssueCode,
        detail: impl Into<String>,
        counted: bool,
    ) {
        let detail = detail.into();
        self.last_issue = Some(StartupIssue {
            code,
            detail: diagnostic_detail(&detail),
            boot_id: epoch.boot_id.clone(),
            generation: epoch.generation,
            counted,
        });
    }

    fn mark_handled(&mut self, epoch: &crate::startup_epoch::StartupEpoch) {
        epoch.boot_id.clone_into(&mut self.boot_id);
        self.attempted_generation = epoch.generation;
    }

    fn clear_failures(&mut self, epoch: &crate::startup_epoch::StartupEpoch) {
        self.failures = 0;
        self.latched = false;
        self.last_issue = None;
        self.mark_handled(epoch);
    }
}

/// 诊断文本要能安全地进 JSON 和日志：去掉控制字符并限长。
fn diagnostic_detail(detail: &str) -> String {
    detail
        .chars()
        .filter(|character| !character.is_control() || *character == '\t')
        .take(256)
        .collect()
}

fn load_guard(path: &Path) -> Result<BootGuard> {
    match fs::read(path) {
        Ok(bytes) => serde_json::from_slice(&bytes).context("开机守卫记录损坏"),
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => Ok(BootGuard::default()),
        Err(error) => Err(error).context("读取开机守卫记录失败"),
    }
}

/// 清掉上一轮启动留下的运行时残留。
///
/// 运行时目录是持久的，但里面的 socket、锁、状态文件都是「本轮开机」的。
/// 关键一条：**先抢锁再删**。抢不到锁说明有个监控进程正持有它 —— 那可能
/// 是用户手动起的、开机守卫根本没记录的监控。这时候删文件会把它正在用的
/// socket 删掉，表现就是「引擎活着但没人能连上」。
fn clear_stale_runtime(runtime_dir: &Path) -> Result<()> {
    let lock = OpenOptions::new()
        .read(true)
        .write(true)
        .create(true)
        .truncate(false)
        .mode(0o600)
        .custom_flags(libc::O_NOFOLLOW)
        .open(runtime_dir.join("monitor.lock"))?;
    // SAFETY: lock 持有有效描述符，关闭它就会释放 flock。
    ensure!(
        unsafe { libc::flock(lock.as_raw_fd(), libc::LOCK_EX | libc::LOCK_NB) } == 0,
        "有 Zygisk 监控进程正占用运行时目录"
    );
    for entry in fs::read_dir(runtime_dir).context("读取 Zygisk 运行时目录失败")? {
        let entry = entry.context("读取 Zygisk 运行时条目失败")?;
        // 锁文件本身要留着：它的 inode 就是「谁持有」的凭据。
        if entry.file_name() == "monitor.lock" {
            continue;
        }
        let path = entry.path();
        let result = match entry.file_type() {
            Ok(kind) if kind.is_dir() => fs::remove_dir_all(&path),
            _ => fs::remove_file(&path),
        };
        result.with_context(|| format!("清理 Zygisk 运行时残留失败：{}", path.display()))?;
    }
    Ok(())
}

/// init 把 `ksud post-fs-data` 当 oneshot exec 服务跑，服务退出时会 SIGKILL
/// 整个 cgroup。`setsid` 只能脱离会话和进程组，脱不出 cgroup，所以监控进程
/// 必须自己搬到 root cgroup —— 那里 init 不会回收。
///
/// 只在 fork 之后、exec 之前调用：只允许栈操作和 async-signal-safe 的 libc 调用。
#[cfg(any(target_os = "android", test))]
pub fn detach_from_service_cgroup() -> std::io::Result<()> {
    // SAFETY: 见上；这里不分配、不加锁，只做 open/write/close。
    unsafe {
        let fd = libc::open(
            c"/sys/fs/cgroup/cgroup.procs".as_ptr(),
            libc::O_WRONLY | libc::O_CLOEXEC,
        );
        if fd == -1 {
            return Err(std::io::Error::last_os_error());
        }
        let mut pid = libc::getpid() as u32;
        let mut bytes = [0u8; 10];
        let mut offset = bytes.len();
        while pid > 0 {
            offset -= 1;
            bytes[offset] = b'0' + (pid % 10) as u8;
            pid /= 10;
        }
        let size = bytes.len() - offset;
        let written = libc::write(fd, bytes[offset..].as_ptr().cast(), size);
        let error = if written == -1 {
            Some(std::io::Error::last_os_error())
        } else if written as usize != size {
            Some(std::io::Error::from_raw_os_error(libc::EIO))
        } else {
            None
        };
        libc::close(fd);
        error.map_or(Ok(()), Err)
    }
}

/// 引擎注入需要的 SELinux 规则。
///
/// 引擎的运行时目录在 `/data/adb` 下面，祖先目录都是 `adb_data_file`；
/// 没有 search 权限，zygote 连路径都解析不了，被注入的 `openat`
/// `libzygisk.so` 会直接 EACCES。这些规则与能正常工作的外部 provider
/// （ReZygisk 等）所带的等价。
///
/// 运行中的策略每次重启都会重置，所以**每轮开机都要重新打**，
/// 且必须在监控进程启动之前打。
///
/// `unlabeled` / `sys_chroot` 是给守护进程的 mount namespace fd 用的
/// （一个 nsfs inode），模块请求切换进干净命名空间时要打开它。
#[cfg(target_os = "android")]
const SEPOLICY_RULES: &str = "\
type zygisk_file file_type
typeattribute zygisk_file mlstrustedobject
allow zygote zygisk_file sock_file { read write }
allow zygote adb_data_file dir search
allow zygote adb_data_file file { read open getattr map }
allow zygote ksu dir search
allow zygote ksu file { read open getattr }
allow zygote proc file { read open }
allow zygote unlabeled file { read open }
allow zygote zygote capability sys_chroot
allow zygote adb_data_file lnk_file read
allow zygote ksu lnk_file read
allow zygote system_file file { read open getattr map }
allow zygote system_file lnk_file read
allow zygote system_lib_file file { read open execute execmod map }
allow zygote tmpfs file *
allow zygote appdomain_tmpfs file *
allow zygote zygote process execmem
allow system_server system_server process execmem
";

/// 平台相关的几处调用集中在这里。
///
/// 这样做的目的不只是整洁：Android 专属代码如果直接写在业务逻辑里，
/// 本地非 Android 构建就编译不到它们，类型错误要等 CI 跑十分钟才暴露。
/// 把这些调用收进 shim 之后，`cargo test` 在桌面上就能编译整个模块，
/// 纯逻辑（守卫、状态机、路径校验）也就真的被测到了。
#[cfg(target_os = "android")]
mod platform {
    use super::SEPOLICY_RULES;
    use anyhow::{Context, Result};
    use std::path::Path;

    pub fn is_safe_mode() -> bool {
        crate::utils::is_safe_mode()
    }

    pub fn has_magisk() -> bool {
        crate::utils::has_magisk()
    }

    pub fn set_syscon(path: &Path) -> Result<()> {
        crate::restorecon::setsyscon(path)
    }

    pub fn restore_syscon(path: &Path) -> Result<()> {
        crate::restorecon::restore_syscon(path)
    }

    pub fn apply_sepolicy_rules() -> Result<()> {
        crate::sepolicy::live_patch(SEPOLICY_RULES).context("应用 Zygisk SELinux 规则失败")
    }
}

// 桌面版 shim 的签名必须与 Android 版**完全一致**：调用方按 `Result` 处理，
// 这里只是把实现换成空操作。clippy 只看到空实现就以为返回值多余，
// 但改了返回类型两边就不兼容了。
#[cfg(not(target_os = "android"))]
#[allow(clippy::unnecessary_wraps)]
mod platform {
    use anyhow::Result;
    use std::path::Path;

    // 桌面构建（只用于测试）：这些操作在主机上没有意义，做成空实现，
    // 让 zygisk 的纯逻辑能编译并被测到。
    pub const fn is_safe_mode() -> bool {
        false
    }

    pub const fn has_magisk() -> bool {
        false
    }

    pub const fn set_syscon(_path: &Path) -> Result<()> {
        Ok(())
    }

    pub const fn restore_syscon(_path: &Path) -> Result<()> {
        Ok(())
    }

    pub const fn apply_sepolicy_rules() -> Result<()> {
        Ok(())
    }
}

/// 启动失败的具体原因，用来把 `start_monitor` 里的各类错误分类。
#[cfg(any(target_os = "android", test))]
#[derive(Debug)]
struct StartupFailure {
    code: StartupIssueCode,
    source: anyhow::Error,
}

#[cfg(any(target_os = "android", test))]
impl std::fmt::Display for StartupFailure {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(formatter, "{:#}", self.source)
    }
}

#[cfg(any(target_os = "android", test))]
impl std::error::Error for StartupFailure {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> {
        Some(self.source.root_cause())
    }
}

#[cfg(any(target_os = "android", test))]
const fn monitor_executable() -> &'static str {
    if cfg!(target_pointer_width = "64") {
        "bin/zygisk-ptrace64"
    } else {
        "bin/zygisk-ptrace32"
    }
}

/// 拉起监控进程并等它「就绪」。
///
/// 「就绪」的判据不是进程活着，而是 `state.json` 里的 monitor_pid 与
/// 我们刚起的子进程一致、`ready == true`、`tracing_state == 0`。
/// 只看到文件存在就宣布成功，会在引擎实际没接上 zygote 时给出假状态。
#[cfg(any(target_os = "android", test))]
fn start_monitor() -> Result<()> {
    use std::os::unix::process::CommandExt;
    use std::process::{Command as ProcessCommand, Stdio};
    use std::time::{Duration, Instant};

    if let Err(e) = platform::apply_sepolicy_rules() {
        log::warn!("Zygisk SELinux 规则应用失败：{e}");
    }
    let mut command =
        ProcessCommand::new(Path::new(defs::ZYGISK_ENGINE_DIR).join(monitor_executable()));
    command
        .arg("monitor")
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null());
    // SAFETY: pre_exec 在 fork 之后、exec 之前跑。setsid 是 async-signal-safe 的，
    // 给监控进程一个独立会话；再把整个进程搬出 init 的 exec 服务 cgroup，
    // 这样它 fork 出来的守护进程也继承那个不会被回收的 cgroup。
    unsafe {
        command.pre_exec(|| {
            if libc::setsid() == -1 {
                return Err(std::io::Error::last_os_error());
            }
            detach_from_service_cgroup()
        });
    }
    let mut child = command.spawn().map_err(|source| StartupFailure {
        code: StartupIssueCode::MonitorStartFailed,
        source: source.into(),
    })?;
    let deadline = Instant::now() + Duration::from_secs(2);
    let result = loop {
        match child.try_wait() {
            Ok(Some(_)) => {
                break Err(StartupFailure {
                    code: StartupIssueCode::MonitorExited,
                    source: anyhow::anyhow!("Zygisk 监控进程在就绪前就退出了"),
                }
                .into());
            }
            Err(source) => {
                break Err(StartupFailure {
                    code: StartupIssueCode::MonitorStartFailed,
                    source: source.into(),
                }
                .into());
            }
            Ok(None) => {}
        }
        match read_runtime(
            &Path::new(defs::ZYGISK_RUNTIME_DIR).join("state.json"),
            Path::new("/proc"),
        ) {
            Ok(Some(runtime))
                if runtime.monitor_pid == child.id() as i32
                    && runtime.ready
                    && runtime.tracing_state == 0 =>
            {
                break Ok(());
            }
            Err(error) => log::debug!("等待 Zygisk 状态时就绪：{error:#}"),
            _ => {}
        }
        if Instant::now() >= deadline {
            break Err(StartupFailure {
                code: StartupIssueCode::ReadinessTimeout,
                source: anyhow::anyhow!("Zygisk 监控进程就绪超时"),
            }
            .into());
        }
        std::thread::sleep(Duration::from_millis(20));
    };
    if result.is_err() {
        // 失败必须收尸：留一个半死的监控进程会一直占着 monitor.lock，
        // 下一轮启动的清理会被它挡住，问题会一直传染下去。
        let _ = child.kill();
        let _ = child.wait();
    }
    result
}

#[cfg(any(target_os = "android", test))]
fn kill_and_reap(child: &mut std::process::Child, label: &str) -> Result<()> {
    if child.try_wait()?.is_some() {
        return Ok(());
    }
    let _ = child.kill();
    let deadline = std::time::Instant::now() + std::time::Duration::from_millis(500);
    loop {
        match child.try_wait() {
            Ok(Some(_)) => return Ok(()),
            Ok(None) if std::time::Instant::now() < deadline => {
                std::thread::sleep(std::time::Duration::from_millis(10));
            }
            Ok(None) => anyhow::bail!("{label} 收到终止信号后没有退出"),
            Err(error) => return Err(error).with_context(|| format!("回收 {label} 失败")),
        }
    }
}

#[cfg(any(target_os = "android", test))]
fn wait_child_until(
    child: &mut std::process::Child,
    deadline: std::time::Instant,
    label: &str,
) -> Result<std::process::ExitStatus> {
    loop {
        match child.try_wait() {
            Ok(Some(status)) => return Ok(status),
            Ok(None) if std::time::Instant::now() < deadline => {
                std::thread::sleep(std::time::Duration::from_millis(20));
            }
            Ok(None) => {
                kill_and_reap(child, label)?;
                anyhow::bail!("{label} 超时");
            }
            Err(error) => {
                if let Err(reap_error) = kill_and_reap(child, label) {
                    return Err(error).with_context(|| {
                        format!("等待 {label} 失败；终止它时也失败：{reap_error:#}")
                    });
                }
                return Err(error).with_context(|| format!("等待 {label} 失败"));
            }
        }
    }
}

/// 删除所有已安装的引擎版本目录与软链，返回删掉的版本数。
///
/// 只动 `/data/adb/ksu/bin/diksu-zygisk*` 这一小块，不碰模块目录、
/// 不碰别人的引擎。软链先删，避免删到一半留下一个指空的链接让
/// `engine_available` 误判。
fn remove_engine_files() -> Result<usize> {
    let parent = Path::new(defs::ZYGISK_ENGINE_DIR)
        .parent()
        .context("引擎父目录")?;
    let link = Path::new(defs::ZYGISK_ENGINE_DIR);
    match fs::symlink_metadata(link) {
        Ok(metadata) => {
            ensure!(
                metadata.file_type().is_symlink(),
                "拒绝删除：{} 不是软链，可能是手工放的目录，请自行确认后处理",
                link.display()
            );
            fs::remove_file(link).context("删除引擎软链失败")?;
        }
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => {}
        Err(error) => return Err(error.into()),
    }

    let versions = parent.join(defs::ZYGISK_ENGINE_VERSIONS);
    let mut removed = 0;
    match fs::read_dir(&versions) {
        Ok(entries) => {
            for entry in entries {
                let entry = entry?;
                let path = entry.path();
                // 只删目录；出现文件说明目录被人动过，停下来让人看。
                ensure!(
                    entry.file_type()?.is_dir(),
                    "引擎版本目录里有非目录条目：{}",
                    path.display()
                );
                fs::remove_dir_all(&path)
                    .with_context(|| format!("删除 {} 失败", path.display()))?;
                removed += 1;
            }
        }
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => {}
        Err(error) => return Err(error.into()),
    }
    // 版本目录本身也一起清掉；失败不算错（可能有人正持着它）。
    let _ = fs::remove_dir(&versions);
    Ok(removed)
}

/// 停掉正在运行的引擎（如果有）。
///
/// 这是 `disable` / `uninstall-engine` 必须做的事，也是本模块最容易漏的一步：
/// **只改配置不会让已经在跑的监控进程停下**。它继续 ptrace 着 zygote，
/// 于是用户看到的是「关了但没关掉」，而且它还会挡着第三方 Zygisk 注入
/// （两个实现同时抢 zygote 只有一个能成，通常是先来的那个占着）。
///
/// 分两步，都要做：
/// 1. `ctl exit` 请监控自己退出 —— 它会释放 flock、删掉 socket；
/// 2. 等 `state.json` 消失（监控退出时会清掉）。等不到就报错，
///    不能假装成功 —— 用户需要知道「还在跑」。
fn stop_engine_locked() -> Result<()> {
    use std::process::{Command as ProcessCommand, Stdio};
    use std::time::{Duration, Instant};

    let runtime_path = Path::new(defs::ZYGISK_RUNTIME_DIR).join("state.json");
    // 没有可信状态 = 没有在跑的引擎，直接成功。
    let Some(_runtime) = read_runtime(&runtime_path, Path::new("/proc"))? else {
        return Ok(());
    };
    let monitor = Path::new(defs::ZYGISK_ENGINE_DIR).join(monitor_executable());
    if !monitor.exists() {
        // 引擎二进制都没了，监控不可能还活着（它自己就是那个文件）。
        return Ok(());
    }
    let deadline = Instant::now() + Duration::from_secs(5);
    let mut child = ProcessCommand::new(&monitor)
        .args(["ctl", "exit"])
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .spawn()
        .context("请求 Zygisk 监控进程退出失败")?;
    let status = wait_child_until(&mut child, deadline, "Zygisk ctl exit")?;
    ensure!(status.success(), "Zygisk 监控进程拒绝了退出请求");
    while Instant::now() < deadline {
        if read_runtime(&runtime_path, Path::new("/proc"))?.is_none() {
            return Ok(());
        }
        std::thread::sleep(Duration::from_millis(20));
    }
    // 走到这里说明 ctl 说成功了但状态文件还在。可能监控卡在退出流程里，
    // 也可能状态文件被别的进程写回来了。无论哪种都不能报成功。
    anyhow::bail!("Zygisk 监控进程没有释放运行时目录，仍在运行中")
}

/// 软重启（`stop` + 重新拉起 init）之前，把一个**已经失败**的监控进程收掉。
///
/// 失败的监控会停止跟踪但继续活着，于是继续占着 `monitor.lock`，
/// 下一轮 post-fs-data 的清理会被它挡住 —— 表现就是软重启之后再也不会注入。
/// 健康的监控不动：它能自己跟上替换后的 zygote。
#[cfg(any(target_os = "android", test))]
pub fn prepare_soft_reboot() -> Result<()> {
    use std::process::{Command as ProcessCommand, Stdio};
    use std::time::{Duration, Instant};

    let _lock = lock()?;
    let runtime_path = Path::new(defs::ZYGISK_RUNTIME_DIR).join("state.json");
    let Some(runtime) = read_runtime(&runtime_path, Path::new("/proc"))? else {
        return Ok(());
    };
    if injection_state(Some(&runtime)) != "failed" {
        return Ok(());
    }
    let deadline = Instant::now() + Duration::from_secs(2);
    let mut child =
        ProcessCommand::new(Path::new(defs::ZYGISK_ENGINE_DIR).join(monitor_executable()))
            .args(["ctl", "exit"])
            .stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .spawn()
            .context("停止失败的 Zygisk 监控进程失败")?;
    let status = wait_child_until(&mut child, deadline, "Zygisk ctl exit")?;
    ensure!(
        status.success(),
        "失败的 Zygisk 监控进程拒绝了软重启退出请求"
    );
    while Instant::now() < deadline {
        if read_runtime(&runtime_path, Path::new("/proc"))?.is_none() {
            return Ok(());
        }
        std::thread::sleep(Duration::from_millis(20));
    }
    anyhow::bail!("Zygisk 监控进程在软重启前没有释放运行时目录")
}

/// `post-fs-data` 阶段的入口：决定这一轮要不要注入。
///
/// 顺序是刻意的：
/// 1. 安全模式 / Magisk 直接跳过；
/// 2. 没启用就跳过；
/// 3. **外部 provider 让位放在碰守卫之前** —— 让位不算一次失败尝试，
///    否则用户装个 ReZygisk 反而会把内置引擎的守卫计数刷满；
/// 4. 已有存活监控就只记账，不重复启动；
/// 5. 守卫已 latch 或本轮已处理，直接返回；
/// 6. 引擎缺失/过期就先装；
/// 7. 清残留、记账、启动监控。
#[cfg(any(target_os = "android", test))]
pub fn post_fs_data(safe_mode: bool) -> Result<()> {
    use std::os::unix::fs::MetadataExt;

    if safe_mode || platform::is_safe_mode() || platform::has_magisk() {
        return Ok(());
    }
    let _lock = lock()?;
    if !read_config(Path::new(defs::ZYGISK_CONFIG_PATH))?.enabled {
        return Ok(());
    }
    if !providers(
        Path::new(defs::MODULE_DIR),
        Path::new(defs::MODULE_UPDATE_DIR),
    )?
    .is_empty()
    {
        log::info!("检测到外部 Zygisk 实现，内置引擎让位");
        return Ok(());
    }

    let epoch = crate::startup_epoch::current_or_create()?;
    let mut guard = load_guard(Path::new(defs::ZYGISK_BOOT_GUARD_PATH))?;
    guard.prepare_cycle(&epoch);

    let runtime_path = Path::new(defs::ZYGISK_RUNTIME_DIR).join("state.json");
    if let Some(runtime) = match read_runtime(&runtime_path, Path::new("/proc")) {
        Ok(runtime) => runtime,
        Err(error) => {
            // 状态文件存在但读不懂：可能是引擎版本对不上，也可能是被人改过。
            // 记下来但**不计入失败**：这类问题重试一次也不会好，
            // 让守卫去累计只会把设备拖进 latch。
            log::warn!("Zygisk 运行时状态非法：{error:#}");
            guard.record_issue(
                &epoch,
                StartupIssueCode::RuntimeInvalid,
                format!("{error:#}"),
                false,
            );
            let _ = write_json(Path::new(defs::ZYGISK_BOOT_GUARD_PATH), &guard);
            None
        }
    } {
        log::info!(
            "本轮 Zygisk 监控进程已存活；注入状态：{}",
            injection_state(Some(&runtime))
        );
        guard.mark_handled(&epoch);
        if let Err(error) = write_json(Path::new(defs::ZYGISK_BOOT_GUARD_PATH), &guard) {
            log::warn!("保存 Zygisk 本轮已处理记录失败：{error:#}");
        }
        return Ok(());
    }

    if guard.blocked() || guard.handled_this_cycle(&epoch) {
        guard.mark_handled(&epoch);
        if let Err(error) = write_json(Path::new(defs::ZYGISK_BOOT_GUARD_PATH), &guard) {
            log::warn!("保存 Zygisk 已拦截记录失败：{error:#}");
        }
        return Ok(());
    }

    let available = engine_available(Path::new(defs::ZYGISK_ENGINE_DIR));
    let update_pending = engine_update_required(Path::new(defs::ZYGISK_ENGINE_DIR))?;
    if !available || update_pending {
        if let Err(error) = install_engine_locked(&epoch, &guard) {
            let code = if available {
                StartupIssueCode::EngineUpdateFailed
            } else {
                StartupIssueCode::EngineMissing
            };
            guard.record_issue(&epoch, code, format!("{error:#}"), false);
            if let Err(write_error) = write_json(Path::new(defs::ZYGISK_BOOT_GUARD_PATH), &guard) {
                log::warn!("保存 Zygisk 引擎诊断失败：{write_error:#}；原始错误：{error:#}");
            }
            return Err(error).context("Zygisk 引擎刷新失败");
        }
        log::info!("已从管理器安装包更新 Zygisk 引擎");
    }

    let runtime_dir = Path::new(defs::ZYGISK_RUNTIME_DIR);
    let prepared = (|| -> Result<()> {
        fs::create_dir_all(runtime_dir)?;
        let metadata = fs::symlink_metadata(runtime_dir)?;
        ensure!(
            metadata.is_dir() && metadata.uid() == 0,
            "Zygisk 运行时目录不安全"
        );
        fs::set_permissions(runtime_dir, fs::Permissions::from_mode(0o711))?;
        platform::set_syscon(runtime_dir)?;
        clear_stale_runtime(runtime_dir)
    })();
    if let Err(error) = prepared {
        guard.record_issue(
            &epoch,
            StartupIssueCode::RuntimeUnsafe,
            format!("{error:#}"),
            false,
        );
        if let Err(write_error) = write_json(Path::new(defs::ZYGISK_BOOT_GUARD_PATH), &guard) {
            log::warn!("保存 Zygisk 运行时诊断失败：{write_error:#}；原始错误：{error:#}");
        }
        return Err(error);
    }

    // 先记账再动手：如果监控启动过程中设备被重启，这一轮已经算「尝试过」，
    // 下一次开机不会在同一代际里重复尝试。
    guard.mark_attempt(
        &epoch,
        StartupIssueCode::InjectionUnconfirmed,
        "已记录启动尝试；完整的 zygote 注入尚未确认",
        true,
    );
    write_json(Path::new(defs::ZYGISK_BOOT_GUARD_PATH), &guard)?;

    if let Err(error) = start_monitor() {
        let code = error
            .downcast_ref::<StartupFailure>()
            .map_or(StartupIssueCode::MonitorStartFailed, |failure| failure.code);
        guard.record_issue(&epoch, code, format!("{error:#}"), true);
        if let Err(write_error) = write_json(Path::new(defs::ZYGISK_BOOT_GUARD_PATH), &guard) {
            log::warn!("保存 Zygisk 启动诊断失败：{write_error:#}；原始错误：{error:#}");
        }
        return Err(error);
    }
    Ok(())
}

/// `services` 阶段只做健康检查，不启动也不修改任何东西。
#[cfg(any(target_os = "android", test))]
pub fn services() -> Result<()> {
    if platform::is_safe_mode() || !read_config(Path::new(defs::ZYGISK_CONFIG_PATH))?.enabled {
        return Ok(());
    }
    if !providers(
        Path::new(defs::MODULE_DIR),
        Path::new(defs::MODULE_UPDATE_DIR),
    )?
    .is_empty()
    {
        return Ok(());
    }
    let runtime = read_runtime(
        &Path::new(defs::ZYGISK_RUNTIME_DIR).join("state.json"),
        Path::new("/proc"),
    )?;
    log::info!("Zygisk 服务健康度：{}", injection_state(runtime.as_ref()));
    Ok(())
}

/// `boot-completed` 阶段：只有**确认注入成功**才清失败计数。
///
/// 「系统起来了」不等于「引擎干活了」。启动完成时如果注入仍未确认，
/// 就把那条待确认的记录改成一条真正的失败，让守卫去累计 —— 否则
/// 一个每次都静默失败的引擎永远不会触发 latch。
#[cfg(any(target_os = "android", test))]
pub fn boot_completed() -> Result<()> {
    if platform::is_safe_mode() {
        return Ok(());
    }
    let _lock = lock()?;
    let epoch = crate::startup_epoch::current_or_create()?;
    let runtime = read_runtime(
        &Path::new(defs::ZYGISK_RUNTIME_DIR).join("state.json"),
        Path::new("/proc"),
    )?;
    let mut guard = load_guard(Path::new(defs::ZYGISK_BOOT_GUARD_PATH))?;
    let state = injection_state(runtime.as_ref());
    let injected = state == "injected"
        && runtime
            .as_ref()
            .is_some_and(|status| status.boot_id == epoch.boot_id);
    let detail = runtime.as_ref().map_or_else(
        || "启动完成时没有可验证的监控进程".to_owned(),
        |status| status.reason.clone(),
    );
    if apply_boot_receipt(&mut guard, &epoch, injected, state, &detail)
        && let Err(error) = write_json(Path::new(defs::ZYGISK_BOOT_GUARD_PATH), &guard)
    {
        if injected {
            return Err(error).context("清除 Zygisk 启动保护失败");
        }
        log::warn!("保存 Zygisk 启动完成诊断失败：{error:#}");
    }
    Ok(())
}

fn apply_boot_receipt(
    guard: &mut BootGuard,
    epoch: &crate::startup_epoch::StartupEpoch,
    injected: bool,
    state: &str,
    detail: &str,
) -> bool {
    guard.prepare_cycle(epoch);
    if injected {
        guard.clear_failures(epoch);
        return true;
    }
    // 只有「本轮确实记过一次待确认的尝试」才升级成失败。没有尝试过
    // （比如外部 provider 让位、或守卫已 latch）就不该在这里扣分。
    let pending_attempt = guard.last_issue.as_ref().is_some_and(|issue| {
        issue.generation == epoch.generation
            && issue.boot_id == epoch.boot_id
            && issue.counted
            && issue.code == StartupIssueCode::InjectionUnconfirmed
    });
    if !pending_attempt {
        return false;
    }
    guard.record_issue(
        epoch,
        StartupIssueCode::InjectionUnconfirmed,
        format!("完整的 zygote 注入未确认（{state}）：{detail}"),
        true,
    );
    true
}

#[derive(Clone, Debug, clap::Subcommand)]
pub enum Command {
    /// 显示下次开机的选择与本次开机的注入状态
    Status {
        /// 输出单个 JSON 对象（管理器用）
        #[arg(long, default_value_t = false)]
        json: bool,
    },
    /// 为下次开机启用内置 Zygisk
    Enable,
    /// 为下次开机关闭内置 Zygisk
    Disable,
    /// 清除启动失败 latch，但不启用、也不立刻注入
    ResetFailures,
    /// 恢复自动启动（下次用户态启动生效），不立刻注入
    Recover,
    /// 只安装嵌入的引擎资产，不启用、也不启动注入
    InstallEngine,
    /// 停止引擎并删除已安装的引擎文件（不碰其它模块）
    UninstallEngine,
    /// 读 / 改引擎设置（denylist 策略等）
    Settings {
        /// 输出 JSON（管理器用）
        #[arg(long, default_value_t = false)]
        json: bool,
        /// denylist 策略：enforced / unmount_only / disabled
        #[arg(long)]
        denylist: Option<String>,
        /// 把没有 root 授权的应用一并视为 denylist（true/false）
        #[arg(long)]
        nonroot_as_denylist: Option<bool>,
        /// 日志写入 dmesg（开发用）
        #[arg(long)]
        log_to_kernel: Option<bool>,
        /// 模块加载进匿名内存（默认开；关掉会暴露模块路径）
        #[arg(long)]
        anonymous_memory: Option<bool>,
    },
}

// 这个结构就是配置文件的形状，字段一一对应 serde 键。拆成小组件只会让
// 「读写配置文件」这件事变得更绕，所以这里直接放行 struct_excessive_bools。
#[allow(clippy::struct_excessive_bools)]
#[derive(Deserialize, Serialize)]
struct Config {
    #[serde(default)]
    enabled: bool,
    /// denylist 策略：`enforced` / `unmount_only` / `disabled`。
    #[serde(default = "default_policy")]
    denylist_policy: String,
    /// 把「没有 root 授权」的应用一并视为 denylist。
    #[serde(default)]
    nonroot_as_denylist: bool,
    /// 日志写 dmesg（开发用）。
    #[serde(default)]
    log_to_kernel: bool,
    /// 把模块加载进匿名内存，避免 maps 里暴露模块路径。默认开。
    #[serde(default = "default_true")]
    anonymous_memory: bool,
}

const fn default_true() -> bool {
    true
}

fn default_policy() -> String {
    // 与引擎的默认值一致：不是「关闭」。配置文件坏掉时不能悄悄失去隐藏能力。
    "enforced".to_owned()
}

impl Default for Config {
    fn default() -> Self {
        Self {
            enabled: false,
            denylist_policy: default_policy(),
            nonroot_as_denylist: false,
            log_to_kernel: false,
            anonymous_memory: true,
        }
    }
}

impl Config {
    const POLICIES: [&'static str; 3] = ["enforced", "unmount_only", "disabled"];

    /// 校验策略名。写进配置文件的值必须是这三个之一 ——
    /// 拼错了引擎会退回 enforced，用户会以为设置没生效。
    fn validate(&self) -> Result<()> {
        ensure!(
            Self::POLICIES.contains(&self.denylist_policy.as_str()),
            "denylist_policy 必须是 {} 之一，收到 {:?}",
            Self::POLICIES.join(" / "),
            self.denylist_policy
        );
        Ok(())
    }
}

#[derive(Serialize)]
pub struct ProviderStatus {
    pub schema_version: u32,
    pub enabled: bool,
    pub engine_available: bool,
    pub enable_blockers: Vec<&'static str>,
    pub external_providers: Vec<String>,
    /// 注入状态：`injected` / `partial` / `starting` / `failed` / `unverified`。
    /// **`unverified` 不等于成功**，界面必须照实显示。
    ///
    /// ⚠️ 这里的 `injected` 只代表**引擎把自己的库注进了 zygote**（zygote 里
    /// 的代码回了一个 ack）。它**不**代表模块被成功加载 —— 那是更晚一步的事
    /// （`load_modules_only()` 在 `property_get` 钩子里才跑），失败时引擎
    /// 只打一行日志，不会撤回 ack。所以界面必须同时看 [`Self::modules_state`]。
    pub injection_state: &'static str,
    /// 模块加载状态：`loaded` / `none` / `unverified`。
    ///
    /// 两个值分开报的原因：用户真正关心的是「LSPosed 能不能用」，
    /// 这取决于模块有没有被加载，而不是库有没有被注入。只看
    /// `injection_state` 会把「注入了但一个模块都没加载」显示成成功。
    pub modules_state: &'static str,
    pub reboot_required: Option<bool>,
    pub runtime: Option<RuntimeStatus>,
    pub engine: EngineStatus,
    pub modules: Vec<ZygiskModule>,
    pub startup_failures: u32,
    pub startup_blocked: bool,
    pub startup_failure_code: Option<&'static str>,
    pub startup_failure_detail: Option<String>,
    pub startup_generation: u64,
}

#[derive(Default, Serialize)]
pub struct EngineStatus {
    installed_version: Option<String>,
    matches_embedded_assets: Option<bool>,
    can_install: bool,
}

#[derive(Serialize)]
pub struct ZygiskModule {
    id: String,
    name: String,
    abis: Vec<&'static str>,
}

/// 引擎会加载的模块：每个 ABI 都有可读的库，且没被禁用。与启动时的判据一致。
fn zygisk_modules(modules: &Path) -> Result<Vec<ZygiskModule>> {
    let entries = match fs::read_dir(modules) {
        Ok(entries) => entries,
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => return Ok(Vec::new()),
        Err(error) => return Err(error).context("扫描 Zygisk 模块失败"),
    };
    let mut found = Vec::new();
    for entry in entries {
        let entry = entry?;
        let Some(id) = entry.file_name().to_str().map(str::to_owned) else {
            continue;
        };
        let root = modules.join(&id);
        if !root.is_dir() || root.join("disable").exists() || root.join("remove").exists() {
            continue;
        }
        let abis: Vec<&'static str> = [("64", "arm64-v8a"), ("32", "armeabi-v7a")]
            .into_iter()
            .filter(|(_, dir)| root.join("zygisk").join(dir).with_extension("so").is_file())
            .map(|(bits, _)| bits)
            .collect();
        if !abis.is_empty() {
            let name = fs::read_to_string(root.join("module.prop"))
                .ok()
                .and_then(|prop| {
                    prop.lines()
                        .find_map(|line| line.strip_prefix("name="))
                        .map(|name| name.trim().to_owned())
                })
                .filter(|name| !name.is_empty())
                .unwrap_or_else(|| id.clone());
            found.push(ZygiskModule { id, name, abis });
        }
    }
    found.sort_by(|left, right| left.id.cmp(&right.id));
    Ok(found)
}

pub fn provider_status() -> Result<ProviderStatus> {
    let runtime = read_runtime(
        &Path::new(defs::ZYGISK_RUNTIME_DIR).join("state.json"),
        Path::new("/proc"),
    )?;
    let epoch = crate::startup_epoch::current_or_create()?;
    let mut guard = load_guard(Path::new(defs::ZYGISK_BOOT_GUARD_PATH))?;
    guard.prepare_cycle(&epoch);
    let engine = engine_available(Path::new(defs::ZYGISK_ENGINE_DIR));
    let external = providers(
        Path::new(defs::MODULE_DIR),
        Path::new(defs::MODULE_UPDATE_DIR),
    )?;
    let enabled = read_config(Path::new(defs::ZYGISK_CONFIG_PATH))?.enabled;
    let modules = zygisk_modules(Path::new(defs::MODULE_DIR))?;
    let installed_version = crate::zygisk_assets::installed_version(
        Path::new(defs::ZYGISK_ENGINE_DIR)
            .parent()
            .context("引擎父目录")?,
        "diksu-zygisk",
        defs::ZYGISK_ENGINE_VERSIONS,
    )
    .ok()
    .flatten();
    let embedded_version = embedded_engine_files()
        .and_then(|files| crate::zygisk_assets::asset_version(&files))
        .ok();
    let matches_embedded_assets = installed_version
        .as_ref()
        .zip(embedded_version.as_ref())
        .map(|(installed, embedded)| installed == embedded);
    let update_pending = enabled && external.is_empty() && matches_embedded_assets == Some(false);
    let can_install = embedded_version.is_some()
        && ensure_engine_installable(&epoch, &guard, runtime.is_some()).is_ok();
    let blocked = guard.blocked();
    // 模块加载状态。只有「库确实注入了」才有资格谈模块加载 ——
    // 没注入就无从判断，如实报 unverified。
    let injection = injection_state(runtime.as_ref());
    let modules_state = modules_state(injection, runtime.as_ref(), modules.len());
    Ok(ProviderStatus {
        schema_version: 1,
        enabled,
        engine_available: engine,
        enable_blockers: enable_blockers(engine, blocked),
        external_providers: external,
        injection_state: injection,
        modules_state,
        reboot_required: update_pending.then_some(true),
        runtime,
        engine: EngineStatus {
            installed_version,
            matches_embedded_assets,
            can_install,
        },
        modules,
        startup_failures: guard.failures,
        startup_blocked: blocked,
        startup_failure_code: guard.last_issue.as_ref().map(|issue| issue.code.as_str()),
        startup_failure_detail: guard.last_issue.as_ref().map(|issue| issue.detail.clone()),
        startup_generation: epoch.generation,
    })
}

/// 模块加载状态。
///
/// 为什么要单独一个字段：引擎报的 `injected` 只说明「库进了 zygote」，
/// 模块加载是更晚一步（`load_modules_only()` 在 `property_get` 钩子里才跑），
/// 失败时引擎只打一行日志、不撤回 ack。所以存在一种真实状态：
///
/// > 注入成功、模块一个都没加载 → LSPosed 显示「未安装」
///
/// 这不是理论上的可能：越狱模式下模块目录是 overlay 挂载的，zygote 的
/// 挂载命名空间里可能根本看不到那些库，`csoloader_load` 会失败。
/// 界面如果只报 `injected`，用户看到的就是「说成功但没效果」。
///
/// 返回值只表示「按模块目录扫，该加载的有没有加载到」这一层：
/// - `none`：一个该加载的模块都没有（没有装模块，或全被禁用）
/// - `present`：有 N 个模块会被加载（**仍不代表加载成功**，见函数注释）
/// - `unverified`：库都没注入，无从判断
fn modules_state(injection: &str, runtime: Option<&RuntimeStatus>, scanned: usize) -> &'static str {
    if injection != "injected" {
        return "unverified";
    }
    let Some(runtime) = runtime else {
        return "unverified";
    };
    // zygote 报上来的真实数字优先于「按目录扫到几个」。
    let requested: u32 = runtime
        .abis
        .values()
        .filter(|abi| abi.supported)
        .filter_map(|abi| abi.modules_requested)
        .sum();
    let loaded: u32 = runtime
        .abis
        .values()
        .filter(|abi| abi.supported)
        .filter_map(|abi| abi.modules_loaded)
        .sum();
    let reported = runtime
        .abis
        .values()
        .any(|abi| abi.modules_requested.is_some());
    if !reported {
        // zygote 没上报：只能说「目录里有几个」，不能说加载成功与否。
        return if scanned == 0 { "none" } else { "unverified" };
    }
    if requested == 0 {
        return "none";
    }
    if loaded == 0 {
        return "failed";
    }
    if loaded < requested {
        return "partial";
    }
    "loaded"
}

fn enable_blockers(engine: bool, blocked: bool) -> Vec<&'static str> {
    let mut blockers = Vec::new();
    if !engine {
        blockers.push("engine_missing");
    }
    if blocked {
        blockers.push("startup_protection");
    }
    blockers
}

#[derive(Debug, Deserialize, Serialize)]
pub struct AbiStatus {
    supported: bool,
    daemon_running: bool,
    daemon_pid: i32,
    daemon_start_ticks: u64,
    zygote_pid: i32,
    zygote_start_ticks: u64,
    injected: bool,
    /// 引擎在 zygote 里要求加载的模块数。`None` = zygote 还没上报。
    ///
    /// 和 `injected` 分开看：`injected` 只说明库进了 zygote，
    /// 这两个数字才说明模块有没有真的加载起来。
    modules_requested: Option<u32>,
    modules_loaded: Option<u32>,
    reason: String,
}

#[derive(Debug, Deserialize, Serialize)]
pub struct RuntimeStatus {
    schema_version: u32,
    boot_id: String,
    monitor_pid: i32,
    monitor_start_ticks: u64,
    ready: bool,
    tracing_state: u32,
    reason: String,
    abis: std::collections::BTreeMap<String, AbiStatus>,
}

/// 从 `/proc/<pid>/stat` 里取 starttime（第 22 个字段）。
///
/// comm（第 2 个字段）可能含空格和括号，所以要从**最后一个** `)` 之后开始数，
/// 不能按空格切。
fn start_ticks(stat: &str) -> Option<u64> {
    stat.rsplit_once(')')?
        .1
        .split_whitespace()
        .nth(19)?
        .parse()
        .ok()
}

/// 同 [`start_ticks`]，但僵尸进程返回 `None`。
///
/// 僵尸保留了 pid 和 starttime，可是它已经不能服务任何注入请求了。
/// 把僵尸当成活的，正是「状态显示已注入、实际没注入」的来源之一。
fn live_start_ticks(stat: &str) -> Option<u64> {
    let state = stat.rsplit_once(')')?.1.split_whitespace().next()?;
    if matches!(state, "Z" | "X" | "x") {
        return None;
    }
    start_ticks(stat)
}

/// pid 还在，而且确实是我们记录的那个进程（不是 pid 复用出来的新进程）。
fn same_process(proc: &Path, pid: i32, ticks: u64) -> bool {
    pid > 0
        && ticks > 0
        && fs::read_to_string(proc.join(pid.to_string()).join("stat"))
            .ok()
            .and_then(|stat| live_start_ticks(&stat))
            == Some(ticks)
}

/// 读并校验引擎的运行时状态。
///
/// 返回 `None` 表示「没有可信的当前状态」，包括：
/// - 文件不存在；
/// - boot_id 对不上（上一轮开机留下的）；
/// - 监控进程已经不在（或已被 pid 复用）。
///
/// 每个 ABI 的 `injected` 会被重新判定：只有 supported + 守护进程活着 +
/// zygote 身份对得上，才算是真的注入成功。
fn read_runtime(path: &Path, proc: &Path) -> Result<Option<RuntimeStatus>> {
    let bytes = match fs::read(path) {
        Ok(bytes) => bytes,
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => return Ok(None),
        Err(error) => return Err(error).context("读取 Zygisk 运行时状态失败"),
    };
    let mut runtime: RuntimeStatus =
        serde_json::from_slice(&bytes).context("Zygisk 运行时状态非法")?;
    ensure!(runtime.schema_version == 1, "不支持的 Zygisk 状态 schema");
    let boot = fs::read_to_string(proc.join("sys/kernel/random/boot_id"))?;
    if runtime.boot_id != boot.trim()
        || !same_process(proc, runtime.monitor_pid, runtime.monitor_start_ticks)
    {
        return Ok(None);
    }
    ensure!(
        runtime.abis.len() == 2
            && runtime.abis.contains_key("64")
            && runtime.abis.contains_key("32"),
        "Zygisk ABI 状态非法"
    );
    for abi in runtime.abis.values_mut() {
        abi.daemon_running &= same_process(proc, abi.daemon_pid, abi.daemon_start_ticks);
        abi.injected &= abi.supported
            && abi.daemon_running
            && same_process(proc, abi.zygote_pid, abi.zygote_start_ticks);
    }
    Ok(Some(runtime))
}

fn injection_state(runtime: Option<&RuntimeStatus>) -> &'static str {
    let Some(runtime) = runtime else {
        // 没有可信状态。绝不返回 injected —— 这是本模块的红线。
        return "unverified";
    };
    if !runtime.ready || runtime.tracing_state != 0 {
        return "failed";
    }
    let supported: Vec<_> = runtime.abis.values().filter(|abi| abi.supported).collect();
    if supported.is_empty() {
        return "starting";
    }
    if supported.iter().all(|abi| abi.injected) {
        // 库都注进去了。但「注入了」和「模块能跑」是两件事 ——
        // 有模块要加载、却一个都没加载出来时，绝不能报成功。
        // 这正是「界面说已注入、LSPosed 说未安装」的那种情况。
        let expected: u32 = supported
            .iter()
            .filter_map(|abi| abi.modules_requested)
            .sum();
        let loaded: u32 = supported.iter().filter_map(|abi| abi.modules_loaded).sum();
        // 只有当 zygote 明确报告过、且确实一个都没加载出来时，才降级。
        // 没报告过（None）就保持 injected：不能因为「不知道」而报失败。
        let reported = supported.iter().any(|abi| abi.modules_requested.is_some());
        if reported && expected > 0 && loaded == 0 {
            return "modules_failed";
        }
        return "injected";
    }
    if supported.iter().any(|abi| abi.injected) {
        return "partial";
    }
    if supported.iter().any(|abi| !abi.daemon_running) {
        return "failed";
    }
    "starting"
}

/// 识别外部 Zygisk 实现的模块 ID（不是「用了 Zygisk API 的模块」）。
///
/// 这个名单驱动两件事：界面上点名是谁在生效，以及内置引擎开机让位。
/// 它从不阻止任何模块的安装。
fn is_provider(id: &str) -> bool {
    // Zygisk Next / NeoZygisk / NyaZygisk 共用 zygisksu 这个 ID。
    matches!(
        id,
        "zygisksu"
            | "zygisknext"
            | "rezygisk"
            | "neozygisk"
            | "shirokozygisk"
            | "onyxzygisk"
            | "yukizygisk"
            | "brezygisk"
    )
}

fn read_config(path: &Path) -> Result<Config> {
    match fs::read(path) {
        Ok(bytes) => serde_json::from_slice(&bytes).context("Zygisk 配置非法"),
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => Ok(Config::default()),
        Err(error) => Err(error).context("读取 Zygisk 配置失败"),
    }
}

fn active(path: &Path) -> bool {
    path.is_dir() && !path.join("disable").exists() && !path.join("remove").exists()
}

fn providers(modules: &Path, updates: &Path) -> Result<Vec<String>> {
    let mut ids = BTreeSet::new();
    for root in [modules, updates] {
        let entries = match fs::read_dir(root) {
            Ok(entries) => entries,
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => continue,
            Err(error) => return Err(error).context("发现 Zygisk provider 失败"),
        };
        for entry in entries {
            let entry = entry?;
            let Some(id) = entry.file_name().to_str().map(str::to_owned) else {
                continue;
            };
            if !is_provider(&id) {
                continue;
            }
            let installed = modules.join(&id);
            let pending = updates.join(&id);
            // 开机提升（pending → installed）会继承这两个标记，
            // 所以已安装那份被禁用/卸载时，待提升那份也不算生效。
            if installed.join("disable").exists() || installed.join("remove").exists() {
                continue;
            }
            let effective = if pending.is_dir() { pending } else { installed };
            if active(&effective) {
                ids.insert(id);
            }
        }
    }
    Ok(ids.into_iter().collect())
}

/// 串行化 Zygisk 配置修改与开机检查。
///
/// flock 靠关闭描述符释放，出错和 panic 展开时也一样。
fn lock() -> Result<File> {
    fs::create_dir_all(defs::WORKING_DIR)?;
    let file = OpenOptions::new()
        .read(true)
        .write(true)
        .create(true)
        .truncate(false)
        .mode(0o600)
        .open(defs::ZYGISK_LOCK_PATH)?;
    // SAFETY: file 在整个调用期间持有有效描述符。
    if unsafe { libc::flock(file.as_raw_fd(), libc::LOCK_EX | libc::LOCK_NB) } != 0 {
        return Err(std::io::Error::last_os_error()).context("Zygisk 配置正忙，等它结束后重试");
    }
    Ok(file)
}

fn engine_available(root: &Path) -> bool {
    let (monitor, daemon, library) = if cfg!(target_pointer_width = "64") {
        ("bin/zygisk-ptrace64", "bin/zygiskd64", "lib64/libzygisk.so")
    } else {
        ("bin/zygisk-ptrace32", "bin/zygiskd32", "lib/libzygisk.so")
    };
    [monitor, daemon].iter().all(|name| {
        fs::metadata(root.join(name))
            .is_ok_and(|metadata| metadata.is_file() && metadata.permissions().mode() & 0o111 != 0)
    }) && root.join(library).is_file()
}

fn embedded_engine_files() -> Result<Vec<(String, Vec<u8>)>> {
    crate::zygisk_assets::FILES
        .iter()
        .map(|name| {
            let bytes = crate::assets::get_asset_data(&format!("diksu-zygisk/{name}"))?;
            Ok(((*name).to_owned(), bytes.into_owned()))
        })
        .collect()
}

fn engine_update_required(engine: &Path) -> Result<bool> {
    let files = embedded_engine_files()?;
    engine_update_required_for(engine, &files)
}

fn engine_update_required_for(engine: &Path, files: &[(String, Vec<u8>)]) -> Result<bool> {
    let expected = crate::zygisk_assets::asset_version(files)?;
    let installed = crate::zygisk_assets::installed_version(
        engine.parent().context("Zygisk 引擎父目录")?,
        "diksu-zygisk",
        defs::ZYGISK_ENGINE_VERSIONS,
    )?;
    Ok(installed.as_deref() != Some(expected.as_str()))
}

fn write_config(path: &Path, config: &Config) -> Result<()> {
    // 别的版本写进来的字段属于那个版本，一次开关不能把它们丢掉。
    let mut fields = match fs::read(path) {
        Ok(bytes) => serde_json::from_slice(&bytes).context("Zygisk 配置非法")?,
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => serde_json::Map::new(),
        Err(error) => return Err(error).context("读取 Zygisk 配置失败"),
    };
    fields.insert("enabled".to_owned(), config.enabled.into());
    fields.insert(
        "denylist_policy".to_owned(),
        config.denylist_policy.clone().into(),
    );
    fields.insert(
        "nonroot_as_denylist".to_owned(),
        config.nonroot_as_denylist.into(),
    );
    fields.insert("log_to_kernel".to_owned(), config.log_to_kernel.into());
    fields.insert(
        "anonymous_memory".to_owned(),
        config.anonymous_memory.into(),
    );
    write_json(path, &fields)
}

fn write_json(path: &Path, value: &impl Serialize) -> Result<()> {
    let parent = path.parent().context("缺少配置目录")?;
    fs::create_dir_all(parent)?;
    let mut file = tempfile::NamedTempFile::new_in(parent)?;
    file.as_file()
        .set_permissions(fs::Permissions::from_mode(0o600))?;
    serde_json::to_writer(&mut file, value)?;
    file.write_all(b"\n")?;
    file.as_file().sync_all()?;
    file.persist(path).context("持久化 Zygisk 配置失败")?;
    File::open(parent)?.sync_all()?;
    Ok(())
}

fn install_engine_locked(
    epoch: &crate::startup_epoch::StartupEpoch,
    guard: &BootGuard,
) -> Result<String> {
    let runtime_is_live = read_runtime(
        &Path::new(defs::ZYGISK_RUNTIME_DIR).join("state.json"),
        Path::new("/proc"),
    )?
    .is_some();
    ensure_engine_installable(epoch, guard, runtime_is_live)?;
    let files = embedded_engine_files()?;
    crate::zygisk_assets::install(
        Path::new(defs::ZYGISK_ENGINE_DIR)
            .parent()
            .context("引擎父目录")?,
        "diksu-zygisk",
        defs::ZYGISK_ENGINE_VERSIONS,
        &files,
        platform::restore_syscon,
    )
}

/// 什么时候**不允许**换引擎。
///
/// 两条都是「换了就会出事」：
/// - 有监控进程活着：它的守护进程已经 mmap 了当前版本的库，换掉会让它崩；
/// - 本轮启动已经处理过：新引擎要等下一次开机才可能被用上，现在换只是徒增风险。
fn ensure_engine_installable(
    epoch: &crate::startup_epoch::StartupEpoch,
    guard: &BootGuard,
    runtime_is_live: bool,
) -> Result<()> {
    ensure!(
        !runtime_is_live,
        "不能在引擎运行时更新它；请先软重启或关闭 Zygisk"
    );
    ensure!(
        !guard.handled_this_cycle(epoch),
        "本轮用户态启动已经处理过 Zygisk；请先软重启再安装"
    );
    Ok(())
}

fn print_enable_hint() {
    match providers(
        Path::new(defs::MODULE_DIR),
        Path::new(defs::MODULE_UPDATE_DIR),
    ) {
        Ok(external) if !external.is_empty() => println!(
            "已启用内置 Zygisk，但外部实现 {} 优先，内置引擎会让位",
            external.join(", ")
        ),
        Ok(_) => println!("已为下次开机启用内置 Zygisk；需要重启生效"),
        Err(error) => {
            log::warn!("扫描 Zygisk provider 失败：{error:#}");
            println!("已为下次开机启用内置 Zygisk；需要重启生效");
        }
    }
}

pub fn run(command: &Command) -> Result<()> {
    let _lock = lock()?;
    match command {
        Command::Status { json } => {
            let status = provider_status()?;
            if *json {
                // 走 jsoncmd 的纪律：stdout 上只允许这一个对象，且带 ok 字段。
                // `ok` 与进程退出码是两套并行契约，管理器两个都会用。
                let mut value = serde_json::to_value(&status)?;
                if let Some(object) = value.as_object_mut() {
                    object.insert("ok".to_owned(), serde_json::Value::Bool(true));
                }
                crate::jsoncmd::emit(&crate::jsoncmd::JsonOutcome::ok(value));
            }
            println!("{}", serde_json::to_string_pretty(&status)?);
        }
        Command::Enable => {
            let guard = load_guard(Path::new(defs::ZYGISK_BOOT_GUARD_PATH))?;
            let engine = engine_available(Path::new(defs::ZYGISK_ENGINE_DIR));
            let blocked = guard.blocked();
            let blockers = enable_blockers(engine, blocked);
            ensure!(
                blockers.is_empty(),
                "ZYGISK_UNAVAILABLE: {}",
                blockers.join(", ")
            );
            write_config(
                Path::new(defs::ZYGISK_CONFIG_PATH),
                &Config {
                    enabled: true,
                    ..read_config(Path::new(defs::ZYGISK_CONFIG_PATH))?
                },
            )?;
            print_enable_hint();
        }
        Command::Disable => {
            // 顺序很重要：先停进程，再落配置。
            // 反过来的话，停进程失败时配置已经写成「关闭」，用户看到的
            // 是「已关闭」，而引擎其实还在跑 —— 这正是之前那个 bug。
            stop_engine_locked().context("内置 Zygisk 已配置为关闭，但正在运行的引擎没能停下")?;
            write_config(
                Path::new(defs::ZYGISK_CONFIG_PATH),
                &Config {
                    enabled: false,
                    ..read_config(Path::new(defs::ZYGISK_CONFIG_PATH))?
                },
            )?;
            println!("已关闭内置 Zygisk，并停止正在运行的引擎");
        }
        Command::ResetFailures => {
            let epoch = crate::startup_epoch::current_or_create()?;
            let mut guard = load_guard(Path::new(defs::ZYGISK_BOOT_GUARD_PATH))?;
            guard.failures = 0;
            guard.latched = false;
            guard.last_issue = None;
            // 兼容语义：清了计数也不允许本轮再试一次。
            guard.mark_handled(&epoch);
            write_json(Path::new(defs::ZYGISK_BOOT_GUARD_PATH), &guard)?;
            println!("已清除 Zygisk 启动保护；下次开机生效");
        }
        Command::Recover => {
            let epoch = crate::startup_epoch::current_or_create()?;
            let mut guard = load_guard(Path::new(defs::ZYGISK_BOOT_GUARD_PATH))?;
            guard.prepare_cycle(&epoch);
            let installed = if engine_available(Path::new(defs::ZYGISK_ENGINE_DIR)) {
                None
            } else {
                Some(
                    install_engine_locked(&epoch, &guard)
                        .context("本轮用户态启动里无法安全地恢复缺失的 Zygisk 引擎")?,
                )
            };

            // 先把本轮占住。后面万一失败，latch 可能还在，但至少这一轮
            // 不会因为恢复操作而突然尝试启动。
            guard.mark_handled(&epoch);
            write_json(Path::new(defs::ZYGISK_BOOT_GUARD_PATH), &guard)
                .context("Zygisk 恢复无法占住本轮用户态启动")?;
            write_config(
                Path::new(defs::ZYGISK_CONFIG_PATH),
                &Config {
                    enabled: true,
                    ..read_config(Path::new(defs::ZYGISK_CONFIG_PATH))?
                },
            )
            .context("Zygisk 启用失败；本轮用户态启动仍处于保护状态")?;
            guard.clear_failures(&epoch);
            write_json(Path::new(defs::ZYGISK_BOOT_GUARD_PATH), &guard)
                .context("Zygisk 已启用且本轮仍受保护，但启动 latch 没能清除")?;

            if let Some(version) = installed {
                println!("已恢复 Zygisk 并安装引擎：{version}；需要重启");
            } else {
                println!("已恢复 Zygisk；需要重启");
            }
            print_enable_hint();
        }
        Command::Settings {
            json,
            denylist,
            nonroot_as_denylist,
            log_to_kernel,
            anonymous_memory,
        } => {
            let mut config = read_config(Path::new(defs::ZYGISK_CONFIG_PATH))?;
            // 一次调用里可能只改一个字段，所以逐个判断有没有传。
            let changed = denylist.is_some()
                || nonroot_as_denylist.is_some()
                || log_to_kernel.is_some()
                || anonymous_memory.is_some();
            if let Some(value) = denylist {
                config.denylist_policy.clone_from(value);
            }
            if let Some(value) = nonroot_as_denylist {
                config.nonroot_as_denylist = *value;
            }
            if let Some(value) = log_to_kernel {
                config.log_to_kernel = *value;
            }
            if let Some(value) = anonymous_memory {
                config.anonymous_memory = *value;
            }
            if changed {
                // 先校验再落盘：把拼错的策略名写进去，引擎会静默退回
                // enforced，用户会以为设置没生效。
                config.validate()?;
                write_config(Path::new(defs::ZYGISK_CONFIG_PATH), &config)?;
                // 引擎在 daemon 启动时读配置，所以改了要等下次开机。
                // 明确说出来，别让用户以为立刻生效。
                if !*json {
                    println!("设置已保存；下次开机会由引擎读取生效");
                }
            }
            if *json {
                crate::jsoncmd::emit(&crate::jsoncmd::JsonOutcome::ok(serde_json::json!({
                    "ok": true,
                    "enabled": config.enabled,
                    "denylist_policy": config.denylist_policy,
                    "nonroot_as_denylist": config.nonroot_as_denylist,
                    "log_to_kernel": config.log_to_kernel,
                    "anonymous_memory": config.anonymous_memory,
                    "policies": Config::POLICIES,
                })));
            }
            if !changed {
                println!("denylist_policy = {}", config.denylist_policy);
                println!("nonroot_as_denylist = {}", config.nonroot_as_denylist);
                println!("log_to_kernel = {}", config.log_to_kernel);
                println!("anonymous_memory = {}", config.anonymous_memory);
            }
        }
        Command::UninstallEngine => {
            // 先停后删：删掉正在使用的文件会让监控进程的后续 dlopen 失败，
            // 而那些 dlopen 失败不会有任何提示，只会表现为「莫名其妙不工作」。
            stop_engine_locked().context("删除引擎前必须先停止它，但停止失败")?;
            write_config(
                Path::new(defs::ZYGISK_CONFIG_PATH),
                &Config {
                    enabled: false,
                    ..read_config(Path::new(defs::ZYGISK_CONFIG_PATH))?
                },
            )?;
            let removed = remove_engine_files()?;
            if removed == 0 {
                println!("引擎本来就没有安装");
            } else {
                println!("已停止引擎并删除 {removed} 个版本目录；下次开机不会再注入");
            }
        }
        Command::InstallEngine => {
            let epoch = crate::startup_epoch::current_or_create()?;
            let mut guard = load_guard(Path::new(defs::ZYGISK_BOOT_GUARD_PATH))?;
            guard.prepare_cycle(&epoch);
            let version = install_engine_locked(&epoch, &guard)?;
            println!("已安装 Zygisk 引擎：{version}；provider 选择未变，未启动注入");
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    /// 造一个能通过解析的 `/proc/<pid>/stat`。
    ///
    /// 字段布局照真实 stat：comm（第 2 字段）之后依次是 state、ppid、…
    /// starttime 是第 22 个字段，也就是 `)` 之后的第 20 个（下标 19）。
    /// comm 故意塞空格和括号，验证解析走的是**最后**一个 `)`。
    fn fake_process(proc: &Path, pid: i32, ticks: u64) -> Result<()> {
        let dir = proc.join(pid.to_string());
        fs::create_dir_all(&dir)?;
        let mut fields: Vec<String> = vec!["S".to_owned(), "1".to_owned()];
        // pgrp 到 itrealvalue：17 个字段
        fields.extend((0..17).map(|_| "0".to_owned()));
        fields.push(ticks.to_string());
        debug_assert_eq!(fields.len(), 20);
        fs::write(
            dir.join("stat"),
            format!("{pid} (a b) c) {}\n", fields.join(" ")),
        )?;
        Ok(())
    }

    #[test]
    fn boot_guard_counts_once_and_latches_after_three_failed_boots() {
        let epoch = crate::startup_epoch::StartupEpoch {
            boot_id: "boot".to_owned(),
            generation: 1,
        };
        let mut guard = BootGuard::default();
        for expected in 1..=FAILURE_LIMIT {
            guard.mark_attempt(
                &epoch,
                StartupIssueCode::InjectionUnconfirmed,
                "attempt",
                true,
            );
            assert_eq!(guard.failures, expected);
            assert_eq!(guard.blocked(), expected >= FAILURE_LIMIT);
        }
        assert!(guard.latched);
        assert!(guard.handled_this_cycle(&epoch));
    }

    #[test]
    fn uncounted_preflight_issue_does_not_consume_an_attempt() {
        let epoch = crate::startup_epoch::StartupEpoch {
            boot_id: "boot".to_owned(),
            generation: 3,
        };
        let mut guard = BootGuard::default();
        // 引擎缺失这类问题用户自己能修，重试也不会更糟，所以不计数。
        guard.record_issue(&epoch, StartupIssueCode::EngineMissing, "gone", false);
        assert_eq!(guard.failures, 0);
        assert!(!guard.blocked());
        assert!(!guard.handled_this_cycle(&epoch));
    }

    #[test]
    fn handled_cycle_is_scoped_to_its_boot_id_and_generation() {
        let mut guard = BootGuard::default();
        let first = crate::startup_epoch::StartupEpoch {
            boot_id: "a".to_owned(),
            generation: 1,
        };
        guard.mark_handled(&first);
        assert!(guard.handled_this_cycle(&first));
        // 软重启：同一 boot_id，新代际 → 不算处理过
        let soft = crate::startup_epoch::StartupEpoch {
            boot_id: "a".to_owned(),
            generation: 2,
        };
        assert!(!guard.handled_this_cycle(&soft));
        // 冷启动：新 boot_id → 不算处理过
        let cold = crate::startup_epoch::StartupEpoch {
            boot_id: "b".to_owned(),
            generation: 3,
        };
        assert!(!guard.handled_this_cycle(&cold));
    }

    #[test]
    fn legacy_guard_with_zero_generation_is_adopted() {
        let epoch = crate::startup_epoch::StartupEpoch {
            boot_id: "boot".to_owned(),
            generation: 0,
        };
        let mut guard = BootGuard {
            boot_id: "boot".to_owned(),
            attempted_generation: 0,
            ..BootGuard::default()
        };
        guard.prepare_cycle(&epoch);
        assert_eq!(guard.attempted_generation, 0);
        assert!(guard.handled_this_cycle(&epoch));
    }

    #[test]
    fn boot_receipt_only_clears_complete_injection() {
        let epoch = crate::startup_epoch::StartupEpoch {
            boot_id: "boot".to_owned(),
            generation: 1,
        };
        let mut guard = BootGuard::default();
        guard.mark_attempt(
            &epoch,
            StartupIssueCode::InjectionUnconfirmed,
            "pending",
            true,
        );
        // 没注入成功 → 升级成失败
        assert!(apply_boot_receipt(
            &mut guard,
            &epoch,
            false,
            "starting",
            "no zygote"
        ));
        assert_eq!(guard.failures, 1);
        // 真注入成功 → 清零
        assert!(apply_boot_receipt(
            &mut guard, &epoch, true, "injected", "ok"
        ));
        assert_eq!(guard.failures, 0);
        assert!(!guard.blocked());
    }

    #[test]
    fn boot_receipt_preserves_a_specific_startup_failure() {
        let epoch = crate::startup_epoch::StartupEpoch {
            boot_id: "boot".to_owned(),
            generation: 1,
        };
        let mut guard = BootGuard::default();
        // 记录的是一个具体失败（不是待确认），启动完成不该把它改写掉
        guard.mark_attempt(&epoch, StartupIssueCode::MonitorExited, "died", true);
        assert!(!apply_boot_receipt(
            &mut guard, &epoch, false, "failed", "x"
        ));
        assert_eq!(
            guard.last_issue.as_ref().map(|issue| issue.code),
            Some(StartupIssueCode::MonitorExited)
        );
    }

    #[test]
    fn recognizes_known_external_providers() {
        for id in [
            "zygisksu",
            "rezygisk",
            "neozygisk",
            "shirokozygisk",
            "onyxzygisk",
            "yukizygisk",
            "brezygisk",
            "zygisknext",
        ] {
            assert!(is_provider(id), "{id} 应被识别为 provider");
        }
        // 普通模块即便用了 Zygisk API 也不是 provider
        assert!(!is_provider("lsposed"));
        assert!(!is_provider("some-zygisk-module"));
    }

    #[test]
    fn pending_only_providers_are_discovered_but_plugins_are_not() -> Result<()> {
        let dir = tempfile::tempdir()?;
        let modules = dir.path().join("modules");
        let updates = dir.path().join("modules_update");
        fs::create_dir_all(updates.join("rezygisk"))?;
        fs::create_dir_all(modules.join("lsposed"))?;
        let found = providers(&modules, &updates)?;
        assert_eq!(found, vec!["rezygisk".to_owned()]);
        Ok(())
    }

    #[test]
    fn disabled_installed_provider_wins_over_pending_copy() -> Result<()> {
        let dir = tempfile::tempdir()?;
        let modules = dir.path().join("modules");
        let updates = dir.path().join("modules_update");
        fs::create_dir_all(modules.join("rezygisk"))?;
        fs::create_dir_all(updates.join("rezygisk"))?;
        // 已安装那份被禁用：待提升那份也不算生效
        fs::write(modules.join("rezygisk/disable"), [])?;
        assert_eq!(providers(&modules, &updates)?, Vec::<String>::new());
        Ok(())
    }

    #[test]
    fn missing_directories_do_not_imply_an_external_provider() -> Result<()> {
        let dir = tempfile::tempdir()?;
        let found = providers(&dir.path().join("nope"), &dir.path().join("nope2"))?;
        assert_eq!(found, Vec::<String>::new());
        Ok(())
    }

    #[test]
    fn provider_results_are_unique_and_sorted() -> Result<()> {
        let dir = tempfile::tempdir()?;
        let modules = dir.path().join("modules");
        let updates = dir.path().join("modules_update");
        for root in [&modules, &updates] {
            fs::create_dir_all(root.join("rezygisk"))?;
            fs::create_dir_all(root.join("zygisksu"))?;
        }
        assert_eq!(
            providers(&modules, &updates)?,
            vec!["rezygisk".to_owned(), "zygisksu".to_owned()]
        );
        Ok(())
    }

    #[test]
    fn runtime_requires_current_boot_and_process_identity() -> Result<()> {
        let dir = tempfile::tempdir()?;
        let proc_root = dir.path().join("proc");
        fs::create_dir_all(proc_root.join("sys/kernel/random"))?;
        fs::write(proc_root.join("sys/kernel/random/boot_id"), "boot-1\n")?;
        fake_process(&proc_root, 100, 500)?;
        fake_process(&proc_root, 200, 600)?;
        fake_process(&proc_root, 300, 700)?;
        let state = dir.path().join("state.json");
        let body = |boot: &str, monitor_ticks: u64| {
            serde_json::json!({
                "schema_version": 1,
                "boot_id": boot,
                "monitor_pid": 100,
                "monitor_start_ticks": monitor_ticks,
                "ready": true,
                "tracing_state": 0,
                "reason": "ok",
                "abis": {
                    "64": {"supported": true, "daemon_running": true, "daemon_pid": 200,
                           "daemon_start_ticks": 600, "zygote_pid": 300,
                           "zygote_start_ticks": 700, "injected": true, "reason": "ok"},
                    "32": {"supported": false, "daemon_running": false, "daemon_pid": 0,
                           "daemon_start_ticks": 0, "zygote_pid": 0,
                           "zygote_start_ticks": 0, "injected": false, "reason": "unsupported"}
                }
            })
        };
        fs::write(&state, body("boot-1", 500).to_string())?;
        let runtime = read_runtime(&state, &proc_root)?.context("应能读到状态")?;
        assert_eq!(injection_state(Some(&runtime)), "injected");

        // boot_id 变了 → 状态作废
        fs::write(&state, body("boot-0", 500).to_string())?;
        assert!(read_runtime(&state, &proc_root)?.is_none());

        // 监控 pid 的 starttime 对不上（pid 被复用）→ 状态作废
        fs::write(&state, body("boot-1", 501).to_string())?;
        assert!(read_runtime(&state, &proc_root)?.is_none());
        Ok(())
    }

    #[test]
    fn zombies_do_not_validate_as_live_injection_processes() -> Result<()> {
        let dir = tempfile::tempdir()?;
        let proc_root = dir.path().join("proc");
        fs::create_dir_all(&proc_root)?;
        fake_process(&proc_root, 42, 900)?;
        // 把 state 改成 Z（僵尸）
        let stat = fs::read_to_string(proc_root.join("42/stat"))?;
        fs::write(
            proc_root.join("42/stat"),
            stat.replacen(" (a b) c) S", " (a b) c) Z", 1),
        )?;
        assert!(!same_process(&proc_root, 42, 900));
        Ok(())
    }

    #[test]
    fn stat_parser_handles_parentheses_and_rejects_truncation() {
        // /proc/pid/stat 里 comm（第 2 字段）后面还有 20 个字段，
        // starttime 是最后一个。comm 故意塞空格和右括号，
        // 验证解析从**最后**一个 ')' 开始数。
        let after_comm = format!(
            "{} 777 0",
            (0..19).map(|_| "0").collect::<Vec<_>>().join(" ")
        );
        let stat = format!("42 (a b) c) {after_comm}");
        assert_eq!(start_ticks(&stat), Some(777));
        // 字段不够就返回 None，不能返回一个瞎猜的值
        assert_eq!(start_ticks("42 (x) S"), None);
    }

    #[test]
    fn runtime_cleanup_refuses_live_monitor_lock() -> Result<()> {
        let dir = tempfile::tempdir()?;
        let owner = File::create(dir.path().join("monitor.lock"))?;
        // SAFETY: owner 持有有效描述符
        assert_eq!(
            unsafe { libc::flock(owner.as_raw_fd(), libc::LOCK_EX | libc::LOCK_NB) },
            0
        );
        fs::write(dir.path().join("state.json"), b"{}")?;
        assert!(clear_stale_runtime(dir.path()).is_err());
        // 锁还在，状态文件也没被删
        assert!(dir.path().join("state.json").exists());
        Ok(())
    }

    #[test]
    fn stale_runtime_artifacts_are_cleared_before_startup() -> Result<()> {
        let dir = tempfile::tempdir()?;
        fs::write(dir.path().join("state.json"), b"{}")?;
        fs::create_dir(dir.path().join("nested"))?;
        fs::write(dir.path().join("nested/x"), b"y")?;
        clear_stale_runtime(dir.path())?;
        assert!(dir.path().join("monitor.lock").exists());
        assert!(!dir.path().join("state.json").exists());
        assert!(!dir.path().join("nested").exists());
        Ok(())
    }

    #[test]
    fn hanging_child_is_reaped_at_the_deadline() {
        let mut child = std::process::Command::new("sleep")
            .arg("30")
            .spawn()
            .expect("spawn sleep");
        let deadline = std::time::Instant::now() + std::time::Duration::from_millis(100);
        assert!(wait_child_until(&mut child, deadline, "sleep").is_err());
        assert!(child.try_wait().expect("wait").is_some());
    }

    #[test]
    fn config_is_default_off_and_rejects_corruption() -> Result<()> {
        let dir = tempfile::tempdir()?;
        let path = dir.path().join("zygisk.json");
        // 默认关闭：没配置过就不该自动启用
        assert!(!read_config(&path)?.enabled);
        fs::write(&path, b"not json")?;
        assert!(read_config(&path).is_err());
        Ok(())
    }

    #[test]
    fn config_write_preserves_foreign_fields() -> Result<()> {
        let dir = tempfile::tempdir()?;
        let path = dir.path().join("zygisk.json");
        fs::write(&path, br#"{"enabled": false, "future_field": 7}"#)?;
        write_config(
            &path,
            &Config {
                enabled: true,
                ..Config::default()
            },
        )?;
        let value: serde_json::Value = serde_json::from_slice(&fs::read(&path)?)?;
        assert_eq!(value["enabled"], serde_json::json!(true));
        // 别的版本写的字段必须留着
        assert_eq!(value["future_field"], serde_json::json!(7));
        Ok(())
    }

    #[test]
    fn modules_are_read_from_libraries_that_startup_would_load() -> Result<()> {
        let dir = tempfile::tempdir()?;
        let modules = dir.path().join("modules");
        // 只有 64 位库
        fs::create_dir_all(modules.join("only64/zygisk"))?;
        fs::write(modules.join("only64/zygisk/arm64-v8a.so"), [])?;
        fs::write(modules.join("only64/module.prop"), "name=Only 64\n")?;
        // 两个 ABI 都有
        fs::create_dir_all(modules.join("both/zygisk"))?;
        fs::write(modules.join("both/zygisk/arm64-v8a.so"), [])?;
        fs::write(modules.join("both/zygisk/armeabi-v7a.so"), [])?;
        // 没有 zygisk 库的普通模块
        fs::create_dir_all(modules.join("plain"))?;
        // 被禁用的
        fs::create_dir_all(modules.join("disabled/zygisk"))?;
        fs::write(modules.join("disabled/zygisk/arm64-v8a.so"), [])?;
        fs::write(modules.join("disabled/disable"), [])?;

        let found = zygisk_modules(&modules)?;
        let ids: Vec<_> = found.iter().map(|module| module.id.as_str()).collect();
        assert_eq!(ids, vec!["both", "only64"]);
        assert_eq!(found[0].abis, vec!["64", "32"]);
        assert_eq!(found[1].abis, vec!["64"]);
        // 没有 module.prop 的用 id 兜底
        assert_eq!(found[0].name, "both");
        assert_eq!(found[1].name, "Only 64");
        Ok(())
    }

    #[test]
    fn activation_keeps_operational_protection() {
        // 守卫已 latch 时，即便引擎在，也必须报启动保护这个 blocker。
        assert_eq!(enable_blockers(true, true), vec!["startup_protection"]);
        assert_eq!(enable_blockers(false, false), vec!["engine_missing"]);
        assert_eq!(enable_blockers(true, false), Vec::<&'static str>::new());
    }

    #[test]
    fn recovery_reservation_keeps_the_old_protection_until_enablement_succeeds() {
        // 先 mark_handled 再启用：中间失败的话 latch 还在，本轮不会启动。
        let epoch = crate::startup_epoch::StartupEpoch {
            boot_id: "boot".to_owned(),
            generation: 1,
        };
        let mut guard = BootGuard::default();
        guard.mark_attempt(&epoch, StartupIssueCode::MonitorExited, "x", true);
        guard.mark_attempt(&epoch, StartupIssueCode::MonitorExited, "x", true);
        guard.mark_attempt(&epoch, StartupIssueCode::MonitorExited, "x", true);
        assert!(guard.blocked());
        guard.mark_handled(&epoch);
        // 此时若启用失败，blocked 仍为 true
        assert!(guard.blocked());
        // 启用成功后才清
        guard.clear_failures(&epoch);
        assert!(!guard.blocked());
    }
}
