//! `ksud envcheck` —— 以**未授权 UID** 的视角做只读探测。
//!
//! 以 root 身份去扫「有没有 root 痕迹」是没有意义的：你当然看得见。真正
//! 要回答的问题是「检测方能看到什么」。所以探针在 fork 出来的子进程里跑，
//! 先 setgroups/setgid/setuid 掉到普通应用 UID，再尝试切到 untrusted_app
//! 域；结果通过管道回传，子进程自己的 stdout 指向 /dev/null，保证管理器
//! 收到的只有一个 JSON 对象。
//!
//! 三态语义（这是本模块最要紧的约定）：
//! - `exposed = true`  未授权视角下确实看到了痕迹
//! - `exposed = false` 未授权视角下确实看不到
//! - `exposed = null`  **没能验证**（降权失败、域切换失败、探测本身出错）
//!
//! 第三态绝不能被渲染成「安全」。宁可说「未验证」，也不能给用户一个
//! 伪造的「全部干净」。
//!
//! 移植自 MuSuNext 的 `ksud envcheck`（GPL-3.0-or-later），按本仓库的风格
//! 重写：去掉它的 snapshot::data 依赖，改用内核 ioctl 直接查询授权状态。

// 这个模块大量直接操作 libc 与 /proc，几条 pedantic 规则在这里只会逼出
// 无意义的包装：错误文档在函数注释里已经写了；返回值都是「结果 + 说明」
// 的元组，标 must_use 反而噪声大。
#![allow(
    clippy::missing_errors_doc,
    clippy::must_use_candidate,
    clippy::map_unwrap_or,
    clippy::unnecessary_wraps
)]

use serde_json::{Value, json};

use crate::jsoncmd::{JsonOutcome, error};

#[cfg(unix)]
use anyhow::{Result, bail};
#[cfg(unix)]
use std::{fs::File, io::Read, os::fd::FromRawFd};

/// 探测项：id 是机器可读的键，label 是给人看的说明。
#[cfg(unix)]
const PROBES: &[(&str, &str)] = &[
    ("su_binary", "su 可执行文件"),
    ("adb_dir", "/data/adb 目录可列出"),
    ("ksu_dir", "/data/adb/ksu 目录可见"),
    ("module_mounts", "模块 overlay 挂载暴露"),
    ("ksud_process", "ksud 进程可见"),
    ("zygisk_process", "zygisk 相关进程可见"),
    ("selinux_status", "SELinux 宽容模式可读"),
    ("debuggable", "ro.debuggable / ro.secure 可读"),
    ("magisk_files", "Magisk 常见路径存在"),
];

/// 探针 UID 的搜索起点。
///
/// 普通应用 UID 一定 >= 10000，而这里从一个很高的段位开始找，几乎不可能
/// 撞上真实被授权的应用。真正的判据是内核的 `uid_granted_root`，不是猜。
#[cfg(unix)]
const PROBE_UID_BASE: u32 = 20000;

/// 探针 UID 的搜索范围。找不到就退回 shell(2000)，再不行就报错。
#[cfg(unix)]
const PROBE_UID_RANGE: u32 = 100;

/// 子进程总时限。挂住的 /proc 读取不能把 ksud 一起拖死。
#[cfg(unix)]
const CHILD_ALARM_SECS: libc::c_uint = 15;

#[cfg(unix)]
fn write_line(fd: i32, line: &str) {
    let framed = format!("{line}\n");
    let mut rest = framed.as_bytes();
    while !rest.is_empty() {
        // SAFETY: rest 是指向有效字节切片的指针，长度非零。
        let written = unsafe { libc::write(fd, rest.as_ptr().cast(), rest.len()) };
        if written > 0 {
            rest = &rest[written as usize..];
        } else if written < 0 && std::io::Error::last_os_error().raw_os_error() == Some(libc::EINTR)
        {
            // 被信号打断，重试同一批字节。
        } else {
            return;
        }
    }
}

/// 切到 untrusted_app 域。失败不算错误，但结果要标成「未验证」。
#[cfg(unix)]
fn try_untrusted_context() -> (bool, String) {
    #[cfg(target_os = "android")]
    {
        let target = "u:r:untrusted_app:s0";
        let written = std::fs::write("/proc/thread-self/attr/current", target.as_bytes());
        let current = std::fs::read_to_string("/proc/self/attr/current")
            .unwrap_or_default()
            .trim()
            .to_string();
        // 先算成局部变量再组装：元组里塞长表达式 rustfmt 一定会拆行，
        // 拆在哪一侧取决于行宽，不如自己写清楚。
        let switched = written.is_ok() && current.contains("untrusted_app");
        (switched, current)
    }
    #[cfg(not(target_os = "android"))]
    {
        (true, String::from("n/a (non-Android host)"))
    }
}

/// 该 UID 是否被内核授予了 root。
///
/// 走 `KSU_IOCTL_UID_GRANTED_ROOT`。查询失败时返回 `None` —— 调用方据此
/// 决定是「换一个 UID」还是「直接放弃」，而不是把失败当成「未授权」。
#[cfg(unix)]
fn uid_granted_root(uid: u32) -> Option<bool> {
    let mut cmd = crate::ksu_uapi::ksu_uid_granted_root_cmd { uid, granted: 0 };
    crate::ksucalls::ksuctl(crate::ksu_uapi::KSU_IOCTL_UID_GRANTED_ROOT, &raw mut cmd)
        .ok()
        .map(|_| cmd.granted != 0)
}

/// 挑一个确定没有被授权 su 的 UID 来做探针。
#[cfg(unix)]
fn select_unauthorized_uid() -> Result<u32> {
    for uid in PROBE_UID_BASE..PROBE_UID_BASE + PROBE_UID_RANGE {
        // 查询失败时**不能**假定它未授权，只能跳过这个 UID。
        if uid_granted_root(uid) == Some(false) {
            return Ok(uid);
        }
    }
    if uid_granted_root(2000) == Some(false) {
        return Ok(2000);
    }
    bail!("没有可用于探针的未授权 UID（内核查询失败或全部已授权）")
}

#[cfg(unix)]
fn child_main(pipe_fd: i32, uid: u32) {
    // SAFETY: alarm 只影响当前进程，参数是常量。
    unsafe { libc::alarm(CHILD_ALARM_SECS) };

    // 子进程的输出一律丢弃，父进程只认管道。
    let devnull = unsafe { libc::open(c"/dev/null".as_ptr(), libc::O_WRONLY) };
    if devnull >= 0 {
        unsafe {
            libc::dup2(devnull, 1);
            libc::dup2(devnull, 2);
            libc::close(devnull);
        }
    }

    let drop_result = (|| -> Result<()> {
        // 顺序与 su.rs 一致：先清附加组，再 gid，最后 uid。
        if unsafe { libc::setgroups(0, std::ptr::null()) } != 0 {
            bail!("setgroups failed: {}", std::io::Error::last_os_error());
        }
        if unsafe { libc::setgid(uid) } != 0 {
            bail!("setgid failed: {}", std::io::Error::last_os_error());
        }
        if unsafe { libc::setuid(uid) } != 0 {
            bail!("setuid failed: {}", std::io::Error::last_os_error());
        }
        // 降权后必须回读确认：setuid 在某些配置下会「成功但没生效」。
        if unsafe { libc::getuid() } != uid || unsafe { libc::getgid() } != uid {
            bail!("identity verification failed after drop");
        }
        Ok(())
    })();
    if let Err(err) = drop_result {
        write_line(
            pipe_fd,
            &json!({"__done": true, "error": err.to_string()}).to_string(),
        );
        return;
    }

    let (context_ok, context) = try_untrusted_context();
    for (id, label) in PROBES {
        let (mut exposed, mut detail) = match *id {
            "su_binary" => probe_su_binary(),
            "adb_dir" => probe_adb_dir(),
            "ksu_dir" => probe_ksu_dir(),
            "module_mounts" => probe_module_mounts(),
            "ksud_process" => probe_visible_process(&["ksud"]),
            "zygisk_process" => probe_visible_process(&["zygiskd", "zygisk-ptrace", "ksu-zygisk"]),
            "selinux_status" => probe_selinux_status(),
            "debuggable" => probe_debuggable(),
            "magisk_files" => probe_magisk_files(),
            _ => (None, String::from("unknown probe")),
        };
        if !context_ok {
            // 域切换没成功：仍然跑探针，但结果**绝不能**当成「未授权应用
            // 会看到的画面」。降成未验证，原始观测留在 detail 里备查。
            detail = format!("探针受 SELinux 限制，未验证；原始观测: {detail}");
            exposed = None;
        }
        write_line(
            pipe_fd,
            &json!({"id": id, "label": label, "exposed": exposed, "detail": detail}).to_string(),
        );
    }
    write_line(
        pipe_fd,
        &json!({
            "__done": true,
            "selinux_limited": !context_ok,
            "context": context,
        })
        .to_string(),
    );
}

// ---------------------------------------------------------------- 单项探针

#[cfg(unix)]
fn errno_text(err: &std::io::Error) -> String {
    match err.raw_os_error() {
        Some(libc::ENOENT) => String::from("ENOENT"),
        Some(libc::EACCES) => String::from("EACCES"),
        Some(libc::ENOTDIR) => String::from("ENOTDIR"),
        Some(libc::EPERM) => String::from("EPERM"),
        Some(code) => format!("errno {code}"),
        None => err.to_string(),
    }
}

#[cfg(unix)]
fn check_x(path: &str) -> (bool, String) {
    let Ok(c_path) = std::ffi::CString::new(path) else {
        return (false, String::from("invalid path"));
    };
    // SAFETY: c_path 是以 NUL 结尾的有效字符串。
    if unsafe { libc::access(c_path.as_ptr(), libc::X_OK) } == 0 {
        (true, String::from("X_OK 可执行"))
    } else {
        let err = std::io::Error::last_os_error();
        (false, format!("access X_OK 返回 {}", errno_text(&err)))
    }
}

#[cfg(unix)]
fn probe_su_binary() -> (Option<bool>, String) {
    let paths = [
        "/system/bin/su",
        "/system/xbin/su",
        "/data/adb/ksu/bin/su",
        "/debug_ramdisk/su",
    ];
    let mut exposed = false;
    let mut detail = Vec::new();
    for path in paths {
        let (ok, reason) = check_x(path);
        exposed |= ok;
        detail.push(format!("{path}: {reason}"));
    }
    (Some(exposed), detail.join("; "))
}

#[cfg(unix)]
fn probe_adb_dir() -> (Option<bool>, String) {
    match std::fs::read_dir("/data/adb") {
        Ok(_) => (Some(true), String::from("目录可列出")),
        Err(err) => (Some(false), format!("read_dir 返回 {}", errno_text(&err))),
    }
}

#[cfg(unix)]
fn probe_ksu_dir() -> (Option<bool>, String) {
    match std::fs::metadata("/data/adb/ksu") {
        Ok(_) => (Some(true), String::from("路径可见")),
        // 存在但拒绝访问：这本身就是一种痕迹（权限差异可被探测），
        // 但内容没读到，所以算未验证而不是「暴露」。
        Err(err) if err.raw_os_error() == Some(libc::EACCES) => (
            None,
            String::from("路径存在但访问被拒绝（权限差异可被探测，未确认内容）"),
        ),
        Err(err) => (Some(false), format!("metadata 返回 {}", errno_text(&err))),
    }
}

#[cfg(unix)]
fn probe_module_mounts() -> (Option<bool>, String) {
    let text = match std::fs::read_to_string("/proc/self/mounts") {
        Ok(text) => text,
        Err(err) => {
            return (
                None,
                format!("读取 /proc/self/mounts 失败: {}", errno_text(&err)),
            );
        }
    };
    let hit = text
        .lines()
        .find(|line| line.contains("/data/adb/modules") || line.contains("/data/adb/ksu"));
    hit.map_or_else(
        || (Some(false), String::from("mounts 中无模块路径")),
        |line| {
            (
                Some(true),
                format!(
                    "mounts 暴露: {}",
                    line.chars().take(180).collect::<String>()
                ),
            )
        },
    )
}

#[cfg(unix)]
fn probe_visible_process(names: &[&str]) -> (Option<bool>, String) {
    let Ok(entries) = std::fs::read_dir("/proc") else {
        return (None, String::from("无法枚举 /proc"));
    };
    let self_pid = std::process::id().to_string();
    let mut found = Vec::new();
    for entry in entries.flatten() {
        let name = entry.file_name();
        let Some(pid) = name.to_str() else { continue };
        // 只认纯数字目录；跳过自己。
        if !pid.bytes().all(|b| b.is_ascii_digit()) || pid == self_pid {
            continue;
        }
        let Ok(comm) = std::fs::read_to_string(format!("/proc/{pid}/comm")) else {
            continue;
        };
        let comm = comm.trim();
        if names.iter().any(|n| comm.starts_with(n)) {
            found.push(format!("{pid}:{comm}"));
            if found.len() >= 3 {
                break;
            }
        }
    }
    if found.is_empty() {
        (Some(false), String::from("未看到相关进程"))
    } else {
        (Some(true), format!("看到进程 {}", found.join(", ")))
    }
}

#[cfg(unix)]
fn probe_selinux_status() -> (Option<bool>, String) {
    match std::fs::read_to_string("/sys/fs/selinux/enforce") {
        Ok(text) => {
            let enforcing = text.trim() == "1";
            // 能读到 enforcing=0 才算「宽容模式可被看到」。
            (Some(!enforcing), format!("enforce={}", text.trim()))
        }
        Err(err) => (Some(false), format!("读取失败 {}", errno_text(&err))),
    }
}

#[cfg(unix)]
fn probe_debuggable() -> (Option<bool>, String) {
    let mut exposed = false;
    let mut detail = Vec::new();
    for (name, needle) in [("ro.debuggable", "1"), ("ro.secure", "0")] {
        let value = get_prop(name);
        let hit = value.trim() == needle;
        exposed |= hit;
        detail.push(format!("{name}={value}"));
    }
    (Some(exposed), detail.join("; "))
}

#[cfg(unix)]
fn get_prop(name: &str) -> String {
    #[cfg(target_os = "android")]
    {
        let Ok(c_name) = std::ffi::CString::new(name) else {
            return String::new();
        };
        // c_char 在 Android aarch64 上是 u8，在别的目标是 i8 —— 用 c_char
        // 数组而不是写死 i8，免得换目标就编不过。
        let mut buf = [0 as libc::c_char; 92];
        // SAFETY: buf 是 92 字节的可写缓冲，c_name 是有效 C 字符串。
        let n = unsafe { __system_property_get(c_name.as_ptr(), buf.as_mut_ptr()) };
        if n <= 0 {
            return String::new();
        }
        // 按字节读回来，绕开 c_char 的有符号性差异：两种目标下内存布局一样，
        // 只有 Rust 侧的类型名不同。
        let raw: &[u8] =
            unsafe { std::slice::from_raw_parts(buf.as_ptr().cast::<u8>(), n as usize) };
        String::from_utf8_lossy(raw).into_owned()
    }
    #[cfg(not(target_os = "android"))]
    {
        let _ = name;
        String::new()
    }
}

#[cfg(all(unix, target_os = "android"))]
unsafe extern "C" {
    fn __system_property_get(name: *const libc::c_char, value: *mut libc::c_char) -> libc::c_int;
}

#[cfg(unix)]
fn probe_magisk_files() -> (Option<bool>, String) {
    let paths = [
        "/data/adb/magisk",
        "/data/adb/magisk.db",
        "/sbin/.magisk",
        "/data/adb/modules_update",
    ];
    let mut exposed = false;
    let mut detail = Vec::new();
    for path in paths {
        let hit = std::path::Path::new(path).exists();
        exposed |= hit;
        detail.push(format!("{path}: {}", if hit { "存在" } else { "不存在" }));
    }
    (Some(exposed), detail.join("; "))
}

// ---------------------------------------------------------------- 入口

#[cfg(unix)]
pub fn run() -> JsonOutcome {
    let uid = match select_unauthorized_uid() {
        Ok(uid) => uid,
        Err(err) => return error(format!("无法确定未授权探针 UID: {err:#}")),
    };

    let mut fds = [0i32; 2];
    // SAFETY: fds 是本调用拥有的二元数组。
    if unsafe { libc::pipe(fds.as_mut_ptr()) } != 0 {
        return error(format!(
            "创建探针管道失败: {}",
            std::io::Error::last_os_error()
        ));
    }
    // SAFETY: fork 之后子进程只碰裸 fd 与自己的副本，没有跨进程的 Rust 借用。
    let child = unsafe { libc::fork() };
    if child < 0 {
        unsafe {
            libc::close(fds[0]);
            libc::close(fds[1]);
        }
        return error(format!(
            "fork 探针失败: {}",
            std::io::Error::last_os_error()
        ));
    }
    if child == 0 {
        unsafe { libc::close(fds[0]) };
        child_main(fds[1], uid);
        unsafe { libc::_exit(0) };
    }

    unsafe { libc::close(fds[1]) };
    // SAFETY: fds[0] 是刚创建的读端，所有权移交 File 后由它负责关闭。
    let mut reader = unsafe { File::from_raw_fd(fds[0]) };
    let mut output = String::new();
    let read_error = reader.read_to_string(&mut output).err();
    let mut status = 0i32;
    loop {
        // SAFETY: status 是有效的 i32 输出参数。
        if unsafe { libc::waitpid(child, &raw mut status, 0) } >= 0 {
            break;
        }
        if std::io::Error::last_os_error().raw_os_error() != Some(libc::EINTR) {
            unsafe { libc::_exit(1) };
        }
    }

    let mut items = Vec::new();
    let mut done: Option<Value> = None;
    let mut drop_error: Option<String> = None;
    for line in output.lines() {
        let Ok(value) = serde_json::from_str::<Value>(line) else {
            continue;
        };
        if value.get("__done").and_then(Value::as_bool) == Some(true) {
            if let Some(message) = value.get("error").and_then(Value::as_str) {
                drop_error = Some(message.to_string());
            }
            done = Some(value);
        } else if value.get("id").is_some() {
            items.push(value);
        }
    }

    // SAFETY: status 已由上面的 waitpid 填好。
    let status_error = if !libc::WIFEXITED(status) || libc::WEXITSTATUS(status) != 0 {
        Some(format!("探针子进程异常退出 (status {status})"))
    } else {
        drop_error
    };
    let failure = read_error
        .map(|read_error| format!("读取探针结果失败: {read_error}"))
        .or_else(|| {
            if done.is_none() {
                Some(String::from("探针子进程未返回完成标记"))
            } else {
                status_error
            }
        });
    if let Some(message) = failure {
        // 失败时把已经拿到的条目一并带回去：排障时需要知道卡在哪一项。
        return JsonOutcome::fail(json!({
            "ok": false,
            "error": message,
            "partial_items": items,
        }));
    }

    let done = done.unwrap_or_default();
    let limited = done
        .get("selinux_limited")
        .and_then(Value::as_bool)
        .unwrap_or(false);
    let context = done
        .get("context")
        .and_then(Value::as_str)
        .unwrap_or("unknown")
        .to_string();
    let exposed_count = items
        .iter()
        .filter(|item| item.get("exposed").and_then(Value::as_bool) == Some(true))
        .count();
    let unverified_count = items
        .iter()
        .filter(|item| item.get("exposed").map(Value::is_null).unwrap_or(true))
        .count();

    JsonOutcome::ok(json!({
        "ok": true,
        "view": "unauthorized_uid",
        "uid": uid,
        "items": items,
        "exposed_count": exposed_count,
        "unverified_count": unverified_count,
        "selinux_limited": limited,
        "context": context,
        "checked_at": chrono::Local::now().format("%Y-%m-%d %H:%M:%S").to_string(),
    }))
}

/// 非 Unix 目标（例如 Windows）没有 fork/setuid/procfs 语义。
/// 保留子命令与 JSON 形状，但把「不支持」做成机器可读的明确错误。
#[cfg(not(unix))]
pub fn run() -> JsonOutcome {
    JsonOutcome::fail(json!({
        "ok": false,
        "error": "envcheck is not supported on this platform",
    }))
}

#[cfg(all(test, unix))]
mod tests {
    use super::*;

    /// 探针必须在未授权 UID 下跑，且每一项都要有 id 与 detail。
    #[test]
    fn probe_runs_as_unauthorized_uid() {
        let outcome = run();
        assert_eq!(outcome.code, 0, "{:?}", outcome.json);
        assert_eq!(outcome.json["ok"], true);
        assert_eq!(outcome.json["view"], "unauthorized_uid");
        let items = outcome.json["items"].as_array().unwrap();
        assert_eq!(items.len(), PROBES.len());
        assert!(
            items
                .iter()
                .all(|item| item.get("id").is_some() && item.get("detail").is_some())
        );
    }

    /// 三态必须齐备：exposed 只能是 true / false / null，不能是别的。
    #[test]
    fn exposed_is_tristate() {
        let outcome = run();
        for item in outcome.json["items"].as_array().unwrap() {
            let exposed = &item["exposed"];
            assert!(
                exposed.is_boolean() || exposed.is_null(),
                "exposed must be tri-state, got {exposed:?}"
            );
        }
    }
}
