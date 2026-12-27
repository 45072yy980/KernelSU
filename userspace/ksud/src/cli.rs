use anyhow::{Context, Ok, Result};
use clap::Parser;
use std::path::PathBuf;

use android_logger::Config;
use log::{LevelFilter, error, info};

use crate::boot_patch::{BootPatchArgs, BootRestoreArgs};
use crate::lkm_image::BootPatchV2Args;
use crate::module::regenerate_preinit;
use crate::{
    apk_sign, assets, debug, defs, init_event, ksu_uapi, ksucalls, module, module_config, sulog,
    utils,
};

/// 读整份 stdin。配置走 stdin 而不是临时文件：root 不必去读应用私有目录。
#[cfg(target_os = "android")]
fn read_stdin_json() -> Result<String> {
    use std::io::Read;
    let mut buffer = String::new();
    std::io::stdin().read_to_string(&mut buffer)?;
    Ok(buffer)
}

#[allow(clippy::option_if_let_else)]
fn parse_u32(text: &str) -> Result<u32> {
    let text = text.trim();
    if let Some(hex) = text.strip_prefix("0x").or_else(|| text.strip_prefix("0X")) {
        u32::from_str_radix(hex, 16).with_context(|| format!("无法解析 32 位十六进制数: {text}"))
    } else {
        text.parse::<u32>()
            .with_context(|| format!("无法解析 32 位整数: {text}"))
    }
}

#[allow(clippy::option_if_let_else)]
fn parse_u64(text: &str) -> Result<u64> {
    let text = text.trim();
    if let Some(hex) = text.strip_prefix("0x").or_else(|| text.strip_prefix("0X")) {
        u64::from_str_radix(hex, 16).with_context(|| format!("无法解析 64 位十六进制数: {text}"))
    } else {
        text.parse::<u64>()
            .with_context(|| format!("无法解析 64 位整数: {text}"))
    }
}

/// KernelSU userspace cli
#[derive(Parser, Debug)]
#[command(author, version = defs::FULL_VERSION, about, long_about = None)]
struct Args {
    #[command(subcommand)]
    command: Commands,
}

#[derive(clap::Subcommand, Debug)]
enum Commands {
    /// Manage KernelSU modules
    Module {
        #[command(subcommand)]
        command: Module,
    },

    /// Trigger `post-fs-data` event
    PostFsData,

    /// Trigger `service` event
    Services,

    /// Run sulog reader daemon. Not for user. Use `ksud debug sulogd` to launch daemon.
    #[command(hide = true)]
    Sulogd,

    /// Trigger `boot-complete` event
    BootCompleted,

    /// Load kernelsu.ko and execute late-load stage scripts
    LateLoad {
        /// Use adb root to execute late-load for jailbreaking by Magica
        #[arg(long, default_missing_value = "5555", num_args = 0..=1)]
        magica: Option<u16>,

        /// Pass allow_shell=1 when loading kernelsu.ko
        #[arg(long)]
        allow_shell: bool,

        /// Restore adb properties after magica late-load
        #[arg(long)]
        post_magica: bool,

        /// Specify kernel KMI version instead of auto-detection
        #[arg(long)]
        kmi: Option<String>,

        /// manager package name
        #[arg(long, default_value_t = String::from(defs::DEFAULT_PACKAGE_NAME))]
        package_name: String,
    },

    /// Emulate system reboot
    SoftReboot,

    /// Load a kernel module with kallsyms access
    Insmod {
        /// kernel module path
        module: PathBuf,
        /// module load parameters (e.g. key=val key2=val2)
        #[arg(trailing_var_arg = true, allow_hyphen_values = true, num_args = 0..)]
        params: Vec<String>,
    },

    /// Install KernelSU userspace component to system
    Install {
        #[arg(long, default_value = None)]
        libadbroot: Option<PathBuf>,

        #[arg(long, default_value = None)]
        data_path: Option<PathBuf>,
    },

    /// Unload KernelSU kernel module (LKM Only)
    Unload,

    /// Uninstall KernelSU modules and itself(LKM Only)
    Uninstall {
        #[arg(long, default_value_t = String::from(defs::DEFAULT_PACKAGE_NAME))]
        package_name: String,
    },

    /// SELinux policy Patch tool
    Sepolicy {
        #[command(subcommand)]
        command: Sepolicy,
    },

    /// Manage App Profiles
    Profile {
        #[command(subcommand)]
        command: Profile,
    },

    /// Manage kernel features
    Feature {
        #[command(subcommand)]
        command: Feature,
    },

    /// UTS 视图：按 uid 伪装 uname(2)
    Uts {
        #[command(subcommand)]
        command: Uts,
    },

    /// UID 策略：读取内核授权/卸载策略快照，或监听变化
    UidPolicy {
        #[command(subcommand)]
        command: UidPolicyOp,
    },

    /// 网络隔离：按 uid 拒绝对外 connect(2)
    Netisolate {
        #[command(subcommand)]
        command: Netisolate,
    },

    /// 环境检测：以未授权 UID 的视角探测 root 痕迹
    ///
    /// 探针在 fork 出的子进程里降权到普通应用 UID 再跑，回答的是
    /// 「检测方能看到什么」，而不是「root 能看到什么」。
    /// 结果三态：暴露 / 干净 / 未验证 —— 未验证绝不等同于安全。
    Envcheck,

    /// CPU 身份伪装：改写 MIDR/BogoMIPS/hwcap/vDSO clock mode
    SpoofCpu {
        #[command(subcommand)]
        command: SpoofCpuOp,
    },

    /// KernelSU 版本/UAPI 伪装与按应用版本兼容覆盖
    VersionSpoof {
        #[command(subcommand)]
        command: VersionSpoof,
    },

    /// 动态管理器签名：让重签名后的管理器仍能被内核认出来
    ///
    /// 内核只认编译期内置的那份签名。用户换密钥重签管理器之后，管理器会
    /// 失联（拿不到 root、面板全空）。这个命令登记额外的签名，内核在扫描
    /// /data/app 时一并认。
    ///
    /// 入口需要 root，所以它本身不是提权面；但登记进来的签名会获得管理器
    /// 的全部权力，请只添加你自己签的 APK。
    DynamicManager {
        #[command(subcommand)]
        command: DynamicManager,
    },

    /// Stealth mode: hide the manager from GET_INFO
    ///
    /// With it on, the kernel stops reporting KSU_GET_INFO_FLAG_MANAGER and
    /// KSU_GET_INFO_FLAG_LATE_LOAD, so a caller cannot tell that a manager is
    /// installed or that the module was loaded after boot. The manager keeps
    /// its privileges throughout; only what the kernel admits to changes.
    Stealth {
        #[command(subcommand)]
        command: Stealth,
    },

    /// SuSFS userspace client
    ///
    /// Talks to the SuSFS kernel implementation over its `reboot(2)`
    /// supercall. Works with both an in-kernel build and the standalone
    /// `susfs_guard_lkm` module loaded after boot.
    Susfs {
        #[command(subcommand)]
        command: Susfs,
    },

    /// Patch boot or init_boot images to apply KernelSU
    BootPatch(BootPatchArgs),

    /// Restore boot or init_boot images patched by KernelSU
    BootRestore(BootRestoreArgs),

    /// Patch KernelSU into a boot image
    ///
    /// Always operates on a boot image; never selects init_boot or vendor_boot.
    BootPatchV2(BootPatchV2Args),

    /// Show boot information
    BootInfo {
        #[command(subcommand)]
        command: BootInfo,
    },
    /// For developers
    Debug {
        #[command(subcommand)]
        command: Debug,
    },
    /// Kernel interface
    Kernel {
        #[command(subcommand)]
        command: Kernel,
    },

    /// Resetprop - Magisk-compatible system property tool
    #[command(disable_help_flag = true)]
    Resetprop {
        /// Arguments passed to resetprop
        #[arg(trailing_var_arg = true, allow_hyphen_values = true, num_args = 0..)]
        args: Vec<String>,
    },

    /// Manage initrc injection
    Initrc {
        #[command(subcommand)]
        command: Initrc,
    },
    /// Start Web UI HTTP server
    Webui {
        /// HTTP server port (default: per-device random port, persisted under /data/adb/ksu)
        #[arg(short, long)]
        port: Option<u16>,
        /// Detach into the background and keep serving
        #[arg(short, long)]
        daemon: bool,
        /// Exit after this many seconds without a request (0 = never)
        ///
        /// Generous by default: browsers freeze their timers while the page is hidden, so a
        /// short timeout would kill the server every time the user switches apps.
        #[arg(long, default_value_t = 120)]
        idle_timeout: u64,
        /// Serve until the launcher's guard connection closes, whatever the page is doing
        ///
        /// The launcher holds `/api/watch` open for as long as its background service lives, so
        /// the port is up exactly as long as the app is: swipe the app away from recents and the
        /// connection drops, which closes the port. The idle timeout above then only applies
        /// until that connection arrives.
        #[arg(long)]
        watch: bool,
        /// Issue a fresh access token, invalidating any address that leaked, then exit
        #[arg(long)]
        reset_token: bool,
        /// Serve only while this package has a running process, releasing the port when it goes
        ///
        /// The port is opened when the app appears and closed when it exits, so the address
        /// exists exactly as long as the app does. One resident process wakes up every five
        /// seconds for a single `pidof`: no app-side service, no notification, no wakelock.
        /// 逗号分隔可以给多个：只要其中一个还在用，端口就开着
        ///
        /// **管理器自己要写进去** —— 它内嵌的 WebView 打开的就是这个网页端，而那时候浏览器
        /// 多半是关着的，少写一个自己，面板里每个开关都会报 "Failed to fetch"。
        #[arg(long, value_name = "PACKAGES")]
        auto_browser: Option<String>,
        /// Set the access token — the password typed into the address — then exit
        #[arg(long, value_name = "TOKEN")]
        set_token: Option<String>,
    },
}

#[derive(clap::Subcommand, Debug)]
enum BootInfo {
    /// show current kmi version
    CurrentKmi,

    /// show supported kmi versions
    SupportedKmis,

    /// check if device is A/B capable
    IsAbDevice,

    /// show auto-selected boot partition name
    DefaultPartition,

    /// list available partitions for current or OTA toggled slot
    AvailablePartitions,

    /// show slot suffix for current or OTA toggled slot
    SlotSuffix {
        /// toggle to another slot
        #[arg(short = 'u', long, default_value = "false")]
        ota: bool,
    },
}

#[derive(clap::Subcommand, Debug)]
enum Debug {
    /// Set the manager app, kernel CONFIG_KSU_DEBUG should be enabled.
    SetManager {
        /// manager package name
        #[arg(default_value_t = String::from(defs::DEFAULT_PACKAGE_NAME))]
        apk: String,
    },

    /// Get apk size and hash
    GetSign {
        /// apk path
        apk: String,
    },

    /// Root Shell
    Su {
        /// switch to global mount namespace
        #[arg(short, long, default_value = "false")]
        global_mnt: bool,
    },

    /// Get kernel version
    Version,

    /// For testing
    Test,

    /// Extract an embedded binary to a specified path
    ExtractBinary {
        /// binary name (e.g. busybox, resetprop, bootctl)
        name: String,
        /// destination file path
        path: PathBuf,
    },

    /// Process mark management
    Mark {
        #[command(subcommand)]
        command: MarkCommand,
    },

    /// Launch sulogd daemon manually
    Sulogd,

    /// Get kernel info
    Info,

    /// Print default package name
    Package,
}

#[derive(clap::Subcommand, Debug)]
enum MarkCommand {
    /// Get mark status for a process (or all)
    Get {
        /// target pid (0 for total count)
        #[arg(default_value = "0")]
        pid: i32,
    },

    /// Mark a process
    Mark {
        /// target pid (0 for all processes)
        #[arg(default_value = "0")]
        pid: i32,
    },

    /// Unmark a process
    Unmark {
        /// target pid (0 for all processes)
        #[arg(default_value = "0")]
        pid: i32,
    },

    /// Refresh mark for all running processes
    Refresh,
}

#[derive(clap::Subcommand, Debug)]
enum Sepolicy {
    /// Patch sepolicy
    Patch {
        /// sepolicy statements
        sepolicy: String,
    },

    /// Apply sepolicy from file
    Apply {
        /// sepolicy file path
        file: String,
    },

    /// Check if sepolicy statement is supported/valid
    Check {
        /// sepolicy statements
        sepolicy: String,
    },
}

#[derive(clap::Subcommand, Debug)]
enum Module {
    /// Install module <ZIP>
    Install {
        /// module zip file path
        zip: String,
        /// install even if the module would modify a real partition (jailbreak mode)
        #[arg(long)]
        force: bool,
    },

    /// Undo module uninstall mark <id>
    UndoUninstall {
        /// module id
        id: String,
    },

    /// Uninstall module <id>
    Uninstall {
        /// module id
        id: String,
    },

    /// enable module <id>
    Enable {
        /// module id
        id: String,
    },

    /// disable module <id>
    Disable {
        // module id
        id: String,
    },

    /// run action for module <id>
    Action {
        // module id
        id: String,
    },

    /// list all modules
    List,

    /// preinit actions run before SELinux policy is loaded
    Preinit {
        #[command(subcommand)]
        command: PreinitCmd,
    },

    /// manage module configuration
    Config {
        /// target internal module name (resolved as internal.<name>)
        #[arg(long)]
        internal: Option<String>,
        #[command(subcommand)]
        command: ModuleConfigCmd,
    },
}

#[derive(clap::Subcommand, Debug)]
enum PreinitCmd {
    /// show per-module preinit state for the next boot
    Status,
    /// re-enable preinit after it was disabled by repeated failed boots
    Reset,
}

#[derive(clap::Subcommand, Debug)]
enum ModuleConfigCmd {
    /// Get a config value
    Get {
        /// config key
        key: String,
    },

    /// Set a config value
    Set {
        /// config key
        key: String,
        /// config value (omit to read from stdin)
        value: Option<String>,
        /// read value from stdin (default if value not provided)
        #[arg(long)]
        stdin: bool,
        /// use temporary config (cleared on reboot)
        #[arg(short, long)]
        temp: bool,
    },

    /// List all config entries
    List,

    /// Delete a config entry
    Delete {
        /// config key
        key: String,
        /// delete from temporary config
        #[arg(short, long)]
        temp: bool,
    },

    /// Clear all config entries
    Clear {
        /// clear temporary config
        #[arg(short, long)]
        temp: bool,
    },
}

#[derive(clap::Subcommand, Debug)]
enum Profile {
    /// get root profile's selinux policy of <package-name>
    GetSepolicy {
        /// package name
        package: String,
    },

    /// set root profile's selinux policy of <package-name> to <profile>
    SetSepolicy {
        /// package name
        package: String,
        /// policy statements
        policy: String,
    },

    /// get template of <id>
    GetTemplate {
        /// template id
        id: String,
    },

    /// set template of <id> to <template string>
    SetTemplate {
        /// template id
        id: String,
        /// template string
        template: String,
    },

    /// delete template of <id>
    DeleteTemplate {
        /// template id
        id: String,
    },

    /// list all templates
    ListTemplates,
}

#[derive(clap::Subcommand, Debug)]
enum DynamicManager {
    /// 列出已登记的签名
    List {
        /// 输出 JSON（管理器用），默认是人类可读的文本
        #[arg(long, default_value_t = false)]
        json: bool,
    },
    /// 从 APK 文件登记签名（需要能读到该 APK）
    Add {
        /// APK 路径
        apk: String,
    },
    /// 手动登记一条签名（管理器失联时的救援手段）
    AddManual {
        /// 形如 <证书长度>:<sha256>
        sign: String,
    },
    /// 删除第 N 条（从 1 开始，见 list 的输出）
    Remove {
        /// 序号，从 1 开始
        index: usize,
    },
    /// 清空所有额外信任（编译期内置的那份不受影响）
    Clear,
    /// 把持久化的表重新推给内核
    Replay,
}

#[derive(clap::Subcommand, Debug)]
enum SpoofCpuOp {
    /// Apply a CPU spoof entry and persist it for boot/late-load replay
    Set {
        /// CPU index (0..n-1)
        cpu: u32,
        /// MIDR in hex, e.g. 0x410fd0c0
        midr: String,
        /// BogoMIPS value (only applied to CPU 0)
        #[arg(long, default_value_t = 0)]
        bogomips: u32,
        /// ELF hwcap (hex, only applied to CPU 0)
        #[arg(long, default_value = "0x0")]
        hwcap: String,
        /// ELF hwcap2 (hex, only applied to CPU 0)
        #[arg(long, default_value = "0x0")]
        hwcap2: String,
    },
    /// Print the saved CPU spoof configuration as JSON
    Get,
    /// Remove one CPU from the saved configuration
    Del {
        /// CPU index to remove
        cpu: u32,
    },
    /// Clear all saved CPU spoof entries
    Reset,
}

#[derive(clap::Subcommand, Debug)]
enum VersionSpoof {
    /// Print the current kernel version and saved overrides as JSON
    Get,
    /// Set global version/uapi overrides
    Set {
        /// KERNEL_SU_VERSION override (0 clears)
        #[arg(long, default_value_t = 0)]
        version: u32,
        /// KERNEL_SU_UAPI_VERSION override (0 clears)
        #[arg(long, default_value_t = 0)]
        uapi: u32,
        /// Clear all global and per-app overrides
        #[arg(long, default_value_t = false)]
        reset: bool,
    },
    /// Set a per-app version compatibility override
    AppSet {
        /// Appid (uid % 100000)
        appid: u32,
        /// Package name
        package: String,
        /// KernelSU version override (0 keeps real)
        #[arg(long, default_value_t = 0)]
        version: u32,
        /// UAPI version override (0 keeps real)
        #[arg(long, default_value_t = 0)]
        uapi: u32,
    },
    /// Remove a per-app override
    AppDel {
        /// Appid (uid % 100000)
        appid: u32,
    },
}

#[derive(clap::Subcommand, Debug)]
enum Uts {
    /// Print the current UTS config as JSON
    Get,
    /// Read a JSON config from stdin and apply it
    Set,
}

#[derive(clap::Subcommand, Debug)]
enum UidPolicyOp {
    /// Print the current UID policy snapshot as JSON
    Snapshot,
    /// Open a UID policy change event fd and print it
    EventFd {
        /// Last snapshot generation, or 0 for an initial event
        #[arg(long, default_value_t = 0)]
        generation: u64,
    },
    /// Watch UID policy changes and print each generation as JSON
    Watch,
}

#[derive(clap::Subcommand, Debug)]
enum Netisolate {
    /// Print the current netisolate config as JSON
    Get,
    /// Read a JSON config from stdin and apply it
    Set,
}

#[derive(clap::Subcommand, Debug)]
enum Feature {
    /// Get feature value and support status
    Get {
        /// Feature ID or name (su_compat, kernel_umount, sulog, adb_root, selinux_hide, shell_su_adb_only)
        id: String,
        /// Read from config file
        #[arg(long, default_value_t = false)]
        config: bool,
    },

    /// Set feature value
    Set {
        /// Feature ID or name
        id: String,
        /// Feature value (0=disable, 1=enable)
        value: u64,
    },

    /// List all available features
    List,

    /// Check feature status (supported/unsupported/managed/forced)
    Check {
        /// Feature ID or name (su_compat, kernel_umount, sulog, adb_root, selinux_hide, shell_su_adb_only)
        id: String,
    },

    /// Load configuration from file and apply to kernel
    Load,

    /// Save current kernel feature states to file
    Save,
}

#[derive(clap::Subcommand, Debug)]
enum Stealth {
    /// Report whether stealth mode is on
    ///
    /// Prints `1` when on and `0` when off, and exits non-zero if the running
    /// kernel does not support the command at all.
    Get,

    /// Turn stealth mode on or off
    ///
    /// The value is written to /data/adb/ksu/stealth and applied to the kernel
    /// immediately, so it survives a reboot without needing the file to be
    /// re-read from user space.
    Set {
        /// 1 to hide the manager, 0 to show it again
        value: u64,
    },

    /// Toggle stealth mode
    Toggle,
}

#[derive(clap::Subcommand, Debug)]
enum Susfs {
    /// Report whether SuSFS is loaded and, if so, its version
    ///
    /// Prints the version string (e.g. `v2.3.0`) when the kernel answers, or
    /// `unsupport` when nothing implements the supercall.
    Version,

    /// Print the enabled SuSFS feature list reported by the kernel
    Features,

    /// Print the SuSFS build variant reported by the kernel
    Variant,

    /// Query kernel state and the saved configuration in one JSON document
    Status,

    /// Validate JSON from stdin and save it; does not apply
    Import,

    /// Validate and normalize JSON from stdin without saving it
    Preview,

    /// Apply the saved configuration and print the result report
    Apply,

    /// Print the saved configuration
    Export,

    /// Add a path to the SuSFS hidden-path list
    AddSusPath {
        /// Absolute path to hide
        path: String,
    },

    /// Like `add-sus-path` but keeps following the path across bind mounts
    AddSusPathLoop {
        /// Absolute path to hide
        path: String,
    },

    /// Add a path to the SuSFS map list (used for overlay / mount isolation)
    AddSusMap {
        /// Absolute path to map
        path: String,
    },

    /// Begin tracking a path so the kernel can later spoof its `stat`
    AddSusKstat {
        /// Absolute path to track
        path: String,
    },

    /// Complete the spoofing started by `add-sus-kstat`
    UpdateSusKstat {
        /// Absolute path being tracked
        path: String,
    },

    /// Like `update-sus-kstat` but also clones `nlink` and `size`
    UpdateSusKstatFullClone {
        /// Absolute path being tracked
        path: String,
    },

    /// Spoof a path's stat with values supplied here instead of re-stat()ing
    ///
    /// The kernel copies every value verbatim, so this is the way to hand it
    /// a stat the file itself would never produce. `target_ino` is still read
    /// from the path so the kernel can match the entry.
    #[allow(clippy::struct_field_names)]
    AddSusKstatStatically {
        /// Absolute path to spoof
        path: String,
        /// Fake inode number
        ino: u64,
        /// Fake device number
        dev: u64,
        /// Fake hard-link count
        nlink: u32,
        /// Fake file size
        size: u64,
        /// Fake atime, seconds since the epoch
        atime_sec: i64,
        /// Fake atime, nanoseconds
        #[arg(default_value_t = 0)]
        atime_nsec: u64,
        /// Fake mtime, seconds since the epoch
        mtime_sec: i64,
        /// Fake mtime, nanoseconds
        #[arg(default_value_t = 0)]
        mtime_nsec: u64,
        /// Fake ctime, seconds since the epoch
        ctime_sec: i64,
        /// Fake ctime, nanoseconds
        #[arg(default_value_t = 0)]
        ctime_nsec: u64,
        /// Fake block count
        #[arg(default_value_t = 0)]
        blocks: u64,
        /// Fake block size
        #[arg(default_value_t = 0)]
        blksize: i64,
    },

    /// Spoof `open()` of one path so it resolves to another
    AddOpenRedirect {
        /// Path the target process asks for
        target: String,
        /// Path actually opened instead
        redirected: String,
        /// UID scheme selecting which processes get the redirect
        #[arg(default_value_t = 0)]
        uid_scheme: u32,
    },

    /// Spoof the kernel `uname` release / version strings
    SetUname {
        /// Fake release string (e.g. `5.10.115-android12-9-g00000000`)
        release: String,
        /// Fake version string (e.g. `#1 SMP PREEMPT ...`)
        version: String,
    },

    /// Spoof `/proc/cmdline` (non-GKI) or `/proc/bootconfig` (GKI)
    SetCmdline {
        /// Path of a file whose contents become the fake cmdline/bootconfig
        path: String,
    },

    /// Enable or disable the SuSFS kernel log
    EnableLog {
        /// 1 to enable, 0 to disable
        value: u32,
    },

    /// Enable or disable SuSFS AVC-log spoofing
    EnableAvcLogSpoofing {
        /// 1 to enable, 0 to disable
        value: u32,
    },

    /// Hide SuSFS mount points from non-SU processes
    HideSusMntsForNonSuProcs {
        /// 1 to enable, 0 to disable
        value: u32,
    },

    /// Set the priority-uid filter list (standalone `susfs_guard_lkm` only)
    ///
    /// An unsupported implementation returns an error, never success.
    /// The LKM accepts package names, not numeric UIDs or newline separators.
    SetPriorityUidFilter {
        /// Comma-, space-, or tab-separated package names
        list: String,
    },
}

#[derive(clap::Subcommand, Debug)]
enum Kernel {
    /// Nuke ext4 sysfs
    NukeExt4Sysfs {
        /// mount point
        mnt: String,
    },
    /// Manage umount list
    Umount {
        #[command(subcommand)]
        command: UmountOp,
    },
    /// Notify that module is mounted
    NotifyModuleMounted,
}

#[derive(clap::Subcommand, Debug)]
enum UmountOp {
    /// Add mount point to umount list
    Add {
        /// mount point path
        mnt: String,
        /// umount flags (default: 0, MNT_DETACH: 2)
        #[arg(short, long, default_value = "0")]
        flags: u32,
    },
    /// Delete mount point from umount list
    Del {
        /// mount point path
        mnt: String,
    },
    /// Wipe all entries from umount list
    Wipe,
    /// Print the persisted umount path list as JSON
    List,
}

#[derive(clap::Subcommand, Debug)]
enum Initrc {
    /// Regenerate preinit rc file and preinit dirs
    Refresh,
}

pub fn run() -> Result<()> {
    android_logger::init_once(
        Config::default()
            .with_max_level(crate::debug_select!(LevelFilter::Trace, LevelFilter::Info))
            .with_tag("KernelSU"),
    );

    ksucalls::setup_sigsys_handler();

    // the kernel executes su with argv[0] = "su" and replace it with us
    let arg0 = std::env::args().next().unwrap_or_default();
    if arg0 == "su" || arg0.ends_with("/su") {
        return crate::su::root_shell();
    }

    if arg0.ends_with("resetprop") {
        let all_args: Vec<String> = std::env::args().collect();
        crate::resetprop::resetprop_main(&all_args)
    }

    let cli = Args::parse();

    log::info!("command: {:?}", cli.command);

    let result = match cli.command {
        Commands::PostFsData => init_event::on_post_fs_data(),
        Commands::BootCompleted => {
            init_event::on_boot_completed();
            Ok(())
        }

        Commands::SoftReboot => crate::soft_reboot::soft_reboot(),

        Commands::Insmod { module, params } => debug::insmod(&module, &params),

        Commands::Module { command } => {
            utils::switch_mnt_ns(1)?;
            match command {
                Module::Install { zip, force } => module::install_module(&zip, force),
                Module::UndoUninstall { id } => module::undo_uninstall_module(&id),
                Module::Uninstall { id } => module::uninstall_module(&id),
                Module::Enable { id } => module::enable_module(&id),
                Module::Disable { id } => module::disable_module(&id),
                Module::Action { id } => module::run_action(&id),
                Module::List => module::list_modules(),
                Module::Preinit { command } => match command {
                    PreinitCmd::Status => {
                        crate::preinit::print_status();
                        Ok(())
                    }
                    PreinitCmd::Reset => crate::preinit::reset_bootcount(),
                },
                Module::Config { internal, command } => {
                    let module_id = match internal {
                        Some(internal_name) => format!("internal.{internal_name}"),
                        None => std::env::var("KSU_MODULE").map_err(|_| {
                            anyhow::anyhow!(
                                "This command must be run in the context of a module or passed --internal <name>"
                            )
                        })?,
                    };
                    crate::module::validate_module_id(&module_id)?;

                    match command {
                        ModuleConfigCmd::Get { key } => {
                            // Use merge_configs to respect priority (temp overrides persist)
                            let config = module_config::merge_configs(&module_id)?;
                            match config.get(&key) {
                                Some(value) => {
                                    println!("{value}");
                                    Ok(())
                                }
                                None => anyhow::bail!("Key '{key}' not found"),
                            }
                        }
                        ModuleConfigCmd::Set {
                            key,
                            value,
                            stdin,
                            temp,
                        } => {
                            // Validate key at CLI layer for better user experience
                            module_config::validate_config_key(&key)?;

                            // Read value from stdin or argument
                            let value_str = match value {
                                Some(v) if !stdin => v,
                                _ => {
                                    // Read from stdin
                                    use std::io::Read;
                                    let mut buffer = String::new();
                                    std::io::stdin()
                                        .read_to_string(&mut buffer)
                                        .context("Failed to read from stdin")?;
                                    buffer
                                }
                            };

                            // Validate value
                            module_config::validate_config_value(&value_str)?;

                            let config_type = if temp {
                                module_config::ConfigType::Temp
                            } else {
                                module_config::ConfigType::Persist
                            };
                            module_config::set_config_value(
                                &module_id,
                                &key,
                                &value_str,
                                config_type,
                            )
                        }
                        ModuleConfigCmd::List => {
                            let config = module_config::merge_configs(&module_id)?;
                            if config.is_empty() {
                                println!("No config entries found");
                            } else {
                                for (key, value) in config {
                                    println!("{key}={value}");
                                }
                            }
                            Ok(())
                        }
                        ModuleConfigCmd::Delete { key, temp } => {
                            let config_type = if temp {
                                module_config::ConfigType::Temp
                            } else {
                                module_config::ConfigType::Persist
                            };
                            module_config::delete_config_value(&module_id, &key, config_type)
                        }
                        ModuleConfigCmd::Clear { temp } => {
                            let config_type = if temp {
                                module_config::ConfigType::Temp
                            } else {
                                module_config::ConfigType::Persist
                            };
                            module_config::clear_config(&module_id, config_type)
                        }
                    }
                }
            }
        }
        Commands::Install {
            libadbroot,
            data_path,
        } => utils::install(libadbroot, data_path),
        Commands::Unload => crate::unload::unload(),
        Commands::Uninstall { package_name } => utils::uninstall(&package_name),
        Commands::Sepolicy { command } => match command {
            Sepolicy::Patch { sepolicy } => crate::sepolicy::live_patch(&sepolicy),
            Sepolicy::Apply { file } => crate::sepolicy::apply_file(file),
            Sepolicy::Check { sepolicy } => crate::sepolicy::check_rule(&sepolicy),
        },
        Commands::LateLoad {
            magica,
            allow_shell,
            post_magica,
            kmi,
            package_name,
        } => {
            if let Some(port) = magica {
                return crate::magica::run(port, &package_name, allow_shell).map_err(|e| {
                    error!("Error running magica: {e}");
                    e
                });
            }
            let result = crate::late_load::run(&package_name, kmi, allow_shell);
            if post_magica {
                info!("Restoring adb properties (post-magica cleanup)...");
                if let Err(e) = crate::magica::disable_adb_root() {
                    error!("disable adb root failed: {e}");
                }
            }
            result
        }
        Commands::Services => {
            if ksucalls::get_version() <= 0 {
                info!("KernelSU not available, exiting services");
                std::process::exit(0);
            }
            init_event::on_services();
            Ok(())
        }
        Commands::Sulogd => sulog::run_sulogd(),
        Commands::Profile { command } => match command {
            Profile::GetSepolicy { package } => crate::profile::get_sepolicy(&package),
            Profile::SetSepolicy { package, policy } => {
                crate::profile::set_sepolicy(&package, policy)
            }
            Profile::GetTemplate { id } => crate::profile::get_template(&id),
            Profile::SetTemplate { id, template } => crate::profile::set_template(&id, template),
            Profile::DeleteTemplate { id } => crate::profile::delete_template(&id),
            Profile::ListTemplates => crate::profile::list_templates(),
        },

        Commands::Feature { command } => match command {
            Feature::Get { id, config } => {
                if config {
                    crate::feature::get_feature_config(&id)
                } else {
                    crate::feature::get_feature(&id)
                }
            }
            Feature::Set { id, value } => crate::feature::set_feature(&id, value),
            Feature::List => {
                crate::feature::list_features();
                Ok(())
            }
            Feature::Check { id } => crate::feature::check_feature(&id),
            Feature::Load => crate::feature::load_config_and_apply(),
            Feature::Save => crate::feature::save_config(),
        },
        Commands::Stealth { command } => match command {
            Stealth::Get => crate::stealth::get(),
            Stealth::Set { value } => crate::stealth::set(value != 0),
            Stealth::Toggle => crate::stealth::toggle(),
        },

        Commands::SpoofCpu { command } => match command {
            SpoofCpuOp::Set {
                cpu,
                midr,
                bogomips,
                hwcap,
                hwcap2,
            } => {
                let midr = parse_u32(&midr)?;
                let hwcap = parse_u64(&hwcap)?;
                let hwcap2 = parse_u64(&hwcap2)?;
                println!(
                    "{}",
                    crate::spoof::spoof_cpu(cpu, midr, bogomips, hwcap, hwcap2)?
                );
                Ok(())
            }
            SpoofCpuOp::Get => {
                println!("{}", crate::spoof::cpu_get()?);
                Ok(())
            }
            SpoofCpuOp::Del { cpu } => {
                println!("{}", crate::spoof::cpu_del(cpu)?);
                Ok(())
            }
            SpoofCpuOp::Reset => {
                println!("{}", crate::spoof::cpu_reset()?);
                Ok(())
            }
        },
        Commands::VersionSpoof { command } => match command {
            VersionSpoof::Get => {
                println!("{}", crate::spoof::version_get()?);
                Ok(())
            }
            VersionSpoof::Set {
                version,
                uapi,
                reset,
            } => {
                let version = (version != 0).then_some(version);
                let uapi = (uapi != 0).then_some(uapi);
                println!("{}", crate::spoof::version_set(version, uapi, reset)?);
                Ok(())
            }
            VersionSpoof::AppSet {
                appid,
                package,
                version,
                uapi,
            } => {
                println!(
                    "{}",
                    crate::spoof::app_compat_set(appid, &package, version, uapi)?
                );
                Ok(())
            }
            VersionSpoof::AppDel { appid } => {
                println!("{}", crate::spoof::app_compat_del(appid)?);
                Ok(())
            }
        },
        Commands::Uts { command } => match command {
            Uts::Get => {
                println!("{}", crate::uts::get()?);
                Ok(())
            }
            Uts::Set => {
                let text = read_stdin_json()?;
                println!("{}", crate::uts::set(&text)?);
                Ok(())
            }
        },
        Commands::UidPolicy { command } => match command {
            UidPolicyOp::Snapshot => {
                println!("{}", crate::uid_policy::snapshot()?);
                Ok(())
            }
            UidPolicyOp::EventFd { generation } => {
                println!("{}", crate::uid_policy::event_fd(generation)?);
                Ok(())
            }
            UidPolicyOp::Watch => crate::uid_policy::watch(),
        },
        Commands::Netisolate { command } => match command {
            Netisolate::Get => {
                println!("{}", crate::netisolate::get()?);
                Ok(())
            }
            Netisolate::Set => {
                let text = read_stdin_json()?;
                println!("{}", crate::netisolate::set(&text)?);
                Ok(())
            }
        },
        // envcheck 自己负责输出唯一的 JSON 对象并退出，这里不参与返回码。
        Commands::Envcheck => crate::jsoncmd::emit(&crate::envcheck::run()),
        Commands::DynamicManager { command } => match command {
            DynamicManager::List { json } => {
                // jsoncmd::emit 的返回类型是 `!`（打印后 exit），所以这里
                // 不能写 `return emit(...)`：那会让后面的代码被判不可达。
                // 直接调用即可 —— `!` 会自然发散，不需要 return。
                if json {
                    crate::jsoncmd::emit(&crate::dynamic_manager::list_json());
                }
                let signs = crate::dynamic_manager::list()?;
                if signs.is_empty() {
                    println!("（没有登记额外签名；内核只认编译期内置的那份）");
                } else {
                    for (i, sign) in signs.iter().enumerate() {
                        println!("{}. size={} sha256={}", i + 1, sign.size, sign.sha256);
                    }
                }
                // 顺带把内核里那份打出来做对照：配置写了但内核没生效
                // （开机重放失败、内核版本不支持）是很容易漏掉的一种故障，
                // 只看配置文件永远发现不了。
                // 用 if let 而不是 match：这个位置的外层是
                // `match command { ... }`，分支体里再写 `Ok(..)` 模式会被
                // 编译器当成外层命令枚举的变体去解析（E0532）。
                if let std::result::Result::Ok(kernel) = crate::ksucalls::get_dynamic_managers() {
                    println!("内核当前 {} 条", kernel.len());
                    for (size, sha) in &kernel {
                        let hex = sha.iter().fold(String::with_capacity(64), |mut acc, b| {
                            use std::fmt::Write as _;
                            let _ = write!(acc, "{b:02x}");
                            acc
                        });
                        println!("  size={size} sha256={hex}");
                    }
                }
                Ok(())
            }
            DynamicManager::Add { apk } => {
                let sign = crate::dynamic_manager::add_from_apk(&apk)?;
                println!("已登记: size={} sha256={}", sign.size, sign.sha256);
                Ok(())
            }
            DynamicManager::AddManual { sign } => {
                let parsed = crate::dynamic_manager::parse_manual(&sign)?;
                let mut config = crate::dynamic_manager::load()?;
                if config.signs.contains(&parsed) {
                    println!("这条已经在表里了");
                    return Ok(());
                }
                config.signs.push(parsed.clone());
                crate::dynamic_manager::apply(&config.signs)?;
                crate::dynamic_manager::save_config(&config)?;
                println!("已登记: size={} sha256={}", parsed.size, parsed.sha256);
                Ok(())
            }
            DynamicManager::Remove { index } => {
                let removed = crate::dynamic_manager::remove(index.saturating_sub(1))?;
                println!("已删除: size={} sha256={}", removed.size, removed.sha256);
                Ok(())
            }
            DynamicManager::Clear => {
                crate::dynamic_manager::clear()?;
                println!("已清空额外信任");
                Ok(())
            }
            DynamicManager::Replay => {
                crate::dynamic_manager::replay_on_boot()?;
                println!("已重放");
                Ok(())
            }
        },
        Commands::Susfs { command } => match command {
            Susfs::Version => {
                // Print the load state first, then the version, so a caller that
                // only wants "is SuSFS there?" can read the first token.
                let status = crate::susfs::get_susfs_status();
                println!(
                    "{}\n{}",
                    u8::from(status),
                    crate::susfs::get_susfs_version()
                );
                Ok(())
            }
            Susfs::Features => {
                println!("{}", crate::susfs::get_susfs_features());
                Ok(())
            }
            Susfs::Variant => {
                println!("{}", crate::susfs::get_susfs_variant());
                Ok(())
            }
            Susfs::Status => {
                println!("{}", crate::susfs::status_document()?);
                Ok(())
            }
            Susfs::Import => {
                let text = read_stdin_json()?;
                println!("{}", crate::susfs::import_document(&text)?);
                Ok(())
            }
            Susfs::Preview => {
                let text = read_stdin_json()?;
                println!("{}", crate::susfs::preview_document(&text)?);
                Ok(())
            }
            Susfs::Apply => {
                println!("{}", crate::susfs::apply_saved()?);
                Ok(())
            }
            Susfs::Export => {
                println!("{}", crate::susfs::export_document()?);
                Ok(())
            }
            Susfs::AddSusPath { path } => crate::susfs::add_sus_path(&path),
            Susfs::AddSusPathLoop { path } => crate::susfs::add_sus_path_loop(&path),
            Susfs::AddSusMap { path } => crate::susfs::add_sus_map(&path),
            Susfs::AddSusKstat { path } => crate::susfs::add_sus_kstat(&path),
            Susfs::UpdateSusKstat { path } => crate::susfs::update_sus_kstat(&path),
            Susfs::UpdateSusKstatFullClone { path } => {
                crate::susfs::update_sus_kstat_full_clone(&path)
            }
            #[allow(clippy::too_many_arguments)]
            Susfs::AddSusKstatStatically {
                path,
                ino,
                dev,
                nlink,
                size,
                atime_sec,
                atime_nsec,
                mtime_sec,
                mtime_nsec,
                ctime_sec,
                ctime_nsec,
                blocks,
                blksize,
            } => crate::susfs::add_sus_kstat_statically(
                &path, ino, dev, nlink, size, atime_sec, atime_nsec, mtime_sec, mtime_nsec,
                ctime_sec, ctime_nsec, blocks, blksize,
            ),
            Susfs::AddOpenRedirect {
                target,
                redirected,
                uid_scheme,
            } => crate::susfs::add_open_redirect(&target, &redirected, uid_scheme),
            Susfs::SetUname { release, version } => crate::susfs::set_uname(&release, &version),
            Susfs::SetCmdline { path } => crate::susfs::set_cmdline_or_bootconfig(&path),
            Susfs::EnableLog { value } => crate::susfs::enable_log(value != 0),
            Susfs::EnableAvcLogSpoofing { value } => {
                crate::susfs::enable_avc_log_spoofing(value != 0)
            }
            Susfs::HideSusMntsForNonSuProcs { value } => {
                crate::susfs::hide_sus_mnts_for_non_su_procs(value != 0)
            }
            Susfs::SetPriorityUidFilter { list } => crate::susfs::set_priority_uid_filter(&list),
        },

        Commands::Debug { command } => match command {
            Debug::SetManager { apk } => debug::set_manager(&apk),
            Debug::GetSign { apk } => {
                let sign = apk_sign::get_apk_signature(&apk)?;
                println!("size: {:#x}, hash: {}", sign.0, sign.1);
                Ok(())
            }
            Debug::Version => {
                println!("Kernel Version: {}", ksucalls::get_version());
                Ok(())
            }
            Debug::Su { global_mnt } => crate::su::grant_root(global_mnt),
            Debug::Test => assets::ensure_binaries(false),
            Debug::ExtractBinary { name, path } => {
                let data = assets::get_asset_data(&name)?;
                utils::ensure_binary(&path, &data, false)
            }
            Debug::Mark { command } => match command {
                MarkCommand::Get { pid } => debug::mark_get(pid),
                MarkCommand::Mark { pid } => debug::mark_set(pid),
                MarkCommand::Unmark { pid } => debug::mark_unset(pid),
                MarkCommand::Refresh => debug::mark_refresh(),
            },
            Debug::Sulogd => sulog::ensure_sulogd_running(),
            Debug::Info => {
                let info = ksucalls::get_info();
                println!("version: {}", info.version);
                println!("flags: 0x{:x}", info.flags);
                println!("uapi_version: {}", info.uapi_version);
                println!("features: 0x{:x}", info.features);
                println!("lkm: {}", ksucalls::is_lkm());
                println!(
                    "bundled: {}",
                    (info.flags & ksu_uapi::KSU_GET_INFO_FLAG_BUNDLED) != 0
                );
                println!("late_load: {}", ksucalls::is_late_load());
                println!("runtime_mode: {}", ksucalls::runtime_mode());
                println!(
                    "pr_build: {}",
                    (info.flags & ksu_uapi::KSU_GET_INFO_FLAG_PR_BUILD) != 0
                );
                Ok(())
            }
            Debug::Package => {
                println!("{}", defs::DEFAULT_PACKAGE_NAME);
                Ok(())
            }
        },

        Commands::BootPatch(boot_patch) => crate::boot_patch::patch(boot_patch),

        Commands::BootInfo { command } => match command {
            BootInfo::CurrentKmi => {
                let kmi = crate::boot_patch::get_current_kmi()?;
                println!("{kmi}");
                // return here to avoid printing the error message
                return Ok(());
            }
            BootInfo::SupportedKmis => {
                let kmi = crate::assets::list_supported_kmi();
                for kmi in &kmi {
                    println!("{kmi}");
                }
                return Ok(());
            }
            BootInfo::IsAbDevice => {
                let val = crate::utils::getprop("ro.build.ab_update")
                    .unwrap_or_else(|| String::from("false"));
                let is_ab = val.trim().to_lowercase() == "true";
                println!("{}", if is_ab { "true" } else { "false" });
                return Ok(());
            }
            BootInfo::DefaultPartition => {
                let kmi = crate::boot_patch::get_current_kmi().unwrap_or_else(|_| String::new());
                let name = crate::boot_patch::choose_boot_partition(&kmi, false, &None);
                println!("{name}");
                return Ok(());
            }
            BootInfo::SlotSuffix { ota } => {
                let suffix = crate::boot_patch::get_slot_suffix(ota);
                println!("{suffix}");
                return Ok(());
            }
            BootInfo::AvailablePartitions => {
                let parts = crate::boot_patch::list_available_partitions();
                for p in &parts {
                    println!("{p}");
                }
                return Ok(());
            }
        },
        Commands::BootRestore(boot_restore) => crate::boot_patch::restore(boot_restore),
        Commands::BootPatchV2(patch) => crate::lkm_image::patch_boot(&patch),
        Commands::Resetprop { args } => {
            let mut full_args = vec!["resetprop".to_string()];
            full_args.extend(args);
            crate::resetprop::resetprop_main(&full_args)
        }

        Commands::Kernel { command } => match command {
            Kernel::NukeExt4Sysfs { mnt } => ksucalls::nuke_ext4_sysfs(&mnt),
            Kernel::Umount { command } => match command {
                UmountOp::Add { mnt, flags } => crate::umount_paths::add(&mnt, flags),
                UmountOp::Del { mnt } => crate::umount_paths::del(&mnt),
                UmountOp::Wipe => crate::umount_paths::wipe(),
                UmountOp::List => {
                    println!("{}", crate::umount_paths::list_json()?);
                    Ok(())
                }
            },
            Kernel::NotifyModuleMounted => {
                ksucalls::report_module_mounted();
                Ok(())
            }
        },
        Commands::Initrc { command } => match command {
            Initrc::Refresh => regenerate_preinit(),
        },
        Commands::Webui {
            port,
            daemon,
            idle_timeout,
            watch,
            reset_token,
            auto_browser,
            set_token,
        } => {
            if let Some(token) = set_token {
                println!("{}", crate::webui::set_token(&token)?);
                Ok(())
            } else if reset_token {
                println!("{}", crate::webui::reset_token()?);
                Ok(())
            } else if let Some(package) = auto_browser {
                // Detached before anything is bound: the port is meant to stay closed until the
                // watched app shows up, so returning leaves nothing listening behind.
                if daemon {
                    crate::utils::daemonize(true)?;
                }
                let packages: Vec<String> = package
                    .split(',')
                    .map(str::trim)
                    .filter(|name| !name.is_empty())
                    .map(ToString::to_string)
                    .collect();
                crate::webui::serve_for_browser(&packages, port)
            } else {
                // Bind (and persist the port) before detaching, so the caller can read the
                // chosen port as soon as this returns.
                let (listener, bound_port) = crate::webui::bind_webui(port)?;
                log::info!("Starting Web UI on port {bound_port}");
                if daemon {
                    crate::utils::daemonize(true)?;
                }
                let idle = std::time::Duration::from_secs(idle_timeout);
                if watch {
                    crate::webui::serve_watched(listener, idle)
                } else {
                    crate::webui::serve(listener, idle)
                }
            }
        }
    };

    if let Err(e) = &result {
        log::error!("Error: {e:?}");
    }
    result
}
