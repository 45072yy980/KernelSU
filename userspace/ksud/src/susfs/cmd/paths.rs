//! SuSFS path / map / redirect operations.

use crate::susfs::abi::consts::{
    CMD_SUSFS_ADD_OPEN_REDIRECT, CMD_SUSFS_ADD_SUS_MAP, CMD_SUSFS_ADD_SUS_PATH,
    CMD_SUSFS_ADD_SUS_PATH_LOOP, CMD_SUSFS_SET_PRIORITY_UID_FILTER, ERR_CMD_NOT_SUPPORTED,
    SUSFS_APP_STR_BUF_SIZE, SUSFS_MAX_PATHNAME,
};
use crate::susfs::abi::{SusfsMap, SusfsOpenRedirect, SusfsPriorityUidFilter, SusfsSusPath, send};
use crate::susfs::util::copy_path_into;
/// Mark `path` as a SuSFS hidden path.
pub fn add_sus_path(path: &str) -> anyhow::Result<()> {
    let mut cmd = SusfsSusPath {
        target_pathname: [0; SUSFS_MAX_PATHNAME],
        err: ERR_CMD_NOT_SUPPORTED,
    };
    copy_path_into(&mut cmd.target_pathname, path)?;
    send(CMD_SUSFS_ADD_SUS_PATH, &mut cmd, "add_sus_path")
}
/// Like [`add_sus_path`] but also follows the path across bind mounts.
pub fn add_sus_path_loop(path: &str) -> anyhow::Result<()> {
    let mut cmd = SusfsSusPath {
        target_pathname: [0; SUSFS_MAX_PATHNAME],
        err: ERR_CMD_NOT_SUPPORTED,
    };
    copy_path_into(&mut cmd.target_pathname, path)?;
    send(CMD_SUSFS_ADD_SUS_PATH_LOOP, &mut cmd, "add_sus_path_loop")
}
/// Add an `open()`-time redirect: `target` paths will be silently opened
/// as `redirected` for processes selected by `uid_scheme`.
pub fn add_open_redirect(target: &str, redirected: &str, uid_scheme: u32) -> anyhow::Result<()> {
    let mut cmd = SusfsOpenRedirect {
        target_pathname: [0; SUSFS_MAX_PATHNAME],
        redirected_pathname: [0; SUSFS_MAX_PATHNAME],
        uid_scheme,
        err: ERR_CMD_NOT_SUPPORTED,
    };
    copy_path_into(&mut cmd.target_pathname, target)?;
    copy_path_into(&mut cmd.redirected_pathname, redirected)?;
    send(CMD_SUSFS_ADD_OPEN_REDIRECT, &mut cmd, "add_open_redirect")
}
/// Add `path` to the SuSFS map of overlay / mount roots.
pub fn add_sus_map(path: &str) -> anyhow::Result<()> {
    let mut cmd = SusfsMap {
        target_pathname: [0; SUSFS_MAX_PATHNAME],
        err: ERR_CMD_NOT_SUPPORTED,
    };
    copy_path_into(&mut cmd.target_pathname, path)?;
    send(CMD_SUSFS_ADD_SUS_MAP, &mut cmd, "add_sus_map")
}

/// 设置「优先按 uid 过滤」的应用名单（独立 LKM 的
/// `CMD_SUSFS_SET_PRIORITY_UID_FILTER`）。
///
/// `app_strings` is a comma-, space-, or tab-separated list of package names.
/// The LKM does not parse newline separators or numeric UIDs. Embedded NULs
/// are rejected to prevent silent truncation of the list.
///
/// An unsupported command leaves the sentinel untouched and is an error,
/// rather than being reported as applied.
pub fn set_priority_uid_filter(app_strings: &str) -> anyhow::Result<()> {
    let bytes = app_strings.as_bytes();
    // 必须留出结尾的 NUL，且首字节不能是 NUL（内核两处都会拒）。
    if app_strings.trim().is_empty() {
        anyhow::bail!("priority uid filter list is empty");
    }
    if bytes.len() >= SUSFS_APP_STR_BUF_SIZE {
        anyhow::bail!(
            "priority uid filter list too long ({} >= {})",
            bytes.len(),
            SUSFS_APP_STR_BUF_SIZE
        );
    }
    if bytes.contains(&0) {
        anyhow::bail!("priority uid filter list contains a NUL byte");
    }
    if bytes.contains(&b'\n') || bytes.contains(&b'\r') {
        anyhow::bail!("use commas or spaces between package names, not newlines");
    }
    let mut cmd = SusfsPriorityUidFilter::boxed_zeroed();
    cmd.err = ERR_CMD_NOT_SUPPORTED;
    cmd.app_strings[..bytes.len()].copy_from_slice(bytes);
    send(
        CMD_SUSFS_SET_PRIORITY_UID_FILTER,
        cmd.as_mut(),
        "set_priority_uid_filter",
    )
}
