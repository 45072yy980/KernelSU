//! 内置 Zygisk 引擎的安装：内容寻址、不可变、绝不覆盖正在运行的引擎。
//!
//! 引擎二进制由 `userspace/diksu-zygisk` 编译后嵌入 ksud 的资产表，
//! 这里只负责把它们从资产搬到 `/data/adb/ksu/bin/`：
//!
//! ```text
//! bin/diksu-zygisk                     -> 软链，指向下面的某个版本
//! bin/diksu-zygisk-versions/<sha256>/  -> 一个完整版本
//! ```
//!
//! 三个不变量：
//!
//! 1. **版本目录不可变**：内容变了就是新版本，旧的留着不动。
//!    正在运行的 zygiskd 已经 mmap 了旧文件，覆盖它等于让守护进程崩溃。
//! 2. **先写全再发布**：新版本在临时目录里凑齐、fsync、打完 SELinux 标签，
//!    最后一步才 rename 成正式目录；软链也是最后才换。
//! 3. **拒绝替换旧式目录**：若 `diksu-zygisk` 是个真目录（历史遗留），
//!    直接报错让人处理，不猜。

use anyhow::{Context, Result, ensure};
use std::fs::{self, File};
use std::io::Write;
use std::os::unix::fs::{PermissionsExt, symlink};
use std::path::Path;

/// 一个完整引擎版本包含的 12 个文件。
///
/// 顺序有意义：`asset_version` 按顺序把「文件名 + 长度 + 内容」喂进 sha256，
/// 所以任何一处增减都会改变版本号，也就不会误认成同一个版本。
pub const FILES: [&str; 12] = [
    "bin/zygisk-ptrace64",
    "bin/zygiskd64",
    "lib64/libzygisk.so",
    "bin/zygisk-ptrace32",
    "bin/zygiskd32",
    "lib/libzygisk.so",
    // 许可证必须随二进制一起分发（AGPL / BSD 的要求）
    "LICENSE",
    "NOTICE",
    "UPSTREAM.md",
    "AGPL-3.0.txt",
    "licenses/CSOLoader/LICENSE",
    "licenses/PLTI/LICENSE",
];

fn mode(name: &str) -> u32 {
    if name.starts_with("bin/") {
        0o755
    } else {
        0o644
    }
}

/// 算出这组资产的版本号（内容哈希）。
pub fn asset_version(files: &[(String, Vec<u8>)]) -> Result<String> {
    ensure!(files.len() == FILES.len(), "引擎资产不完整");
    let mut identity = Vec::new();
    for (expected, (name, bytes)) in FILES.iter().zip(files) {
        ensure!(
            name == expected && !bytes.is_empty(),
            "引擎资产非法：{name}"
        );
        identity.extend_from_slice(name.as_bytes());
        identity.push(0);
        identity.extend_from_slice(&(bytes.len() as u64).to_le_bytes());
        identity.extend_from_slice(bytes);
    }
    Ok(sha256::digest(&identity))
}

/// 当前软链指向的版本号；没装过就是 `None`。
pub fn installed_version(
    parent: &Path,
    link_name: &str,
    versions_name: &str,
) -> Result<Option<String>> {
    let current = parent.join(link_name);
    let target = match fs::read_link(&current) {
        Ok(target) => target,
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => return Ok(None),
        Err(error) => return Err(error.into()),
    };
    // 只接受指进我们自己的版本目录的软链，别的一律当不安全。
    ensure!(
        target.parent() == Some(Path::new(versions_name)),
        "引擎软链指向了不安全的位置"
    );
    let version = target
        .file_name()
        .and_then(|name| name.to_str())
        .context("引擎版本号非法")?;
    Ok(Some(version.to_owned()))
}

/// 装上这组资产并切过去，返回版本号。
///
/// `prepare` 用来在发布前给整个目录打 SELinux 标签（Android 上必须做，
/// 否则 zygote 打不开被注入的库）。
pub fn install(
    parent: &Path,
    link_name: &str,
    versions_name: &str,
    files: &[(String, Vec<u8>)],
    prepare: impl Fn(&Path) -> Result<()>,
) -> Result<String> {
    let version = asset_version(files)?;
    fs::create_dir_all(parent)?;
    let current = parent.join(link_name);
    match fs::symlink_metadata(&current) {
        Ok(metadata) => ensure!(
            metadata.file_type().is_symlink(),
            "拒绝替换旧式的引擎目录（不是软链）"
        ),
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => {}
        Err(error) => return Err(error.into()),
    }
    let versions = parent.join(versions_name);
    fs::create_dir_all(&versions)?;
    ensure!(
        fs::symlink_metadata(&versions)?.is_dir(),
        "引擎版本目录不安全"
    );
    let destination = versions.join(&version);
    if destination.try_exists()? {
        // 同版本重复安装：只校验，不改写。任何一处对不上都说明目录被
        // 动过，这时候宁可报错也不能「修好它」—— 那会让版本号失去意义。
        ensure!(
            fs::symlink_metadata(&destination)?.is_dir(),
            "已存在的引擎版本不安全"
        );
        for (name, bytes) in files {
            let path = destination.join(name);
            let metadata = fs::symlink_metadata(&path)?;
            ensure!(
                metadata.is_file()
                    && metadata.permissions().mode() & 0o777 == mode(name)
                    && fs::read(&path)? == *bytes,
                "引擎资产被改动过：{name}"
            );
        }
    } else {
        let staging = tempfile::tempdir_in(&versions)?;
        for (name, bytes) in files {
            let path = staging.path().join(name);
            fs::create_dir_all(path.parent().context("资产父目录")?)?;
            let mut file = File::create(&path)?;
            file.set_permissions(fs::Permissions::from_mode(mode(name)))?;
            file.write_all(bytes)?;
            file.sync_all()?;
        }
        fs::set_permissions(staging.path(), fs::Permissions::from_mode(0o755))?;
        // 标签要在 rename 之前打：rename 之后的路径已经对外可见，
        // 这一刻它必须已经是可用的。
        prepare(staging.path())?;
        for directory in [
            "bin",
            "lib",
            "lib64",
            "licenses/CSOLoader",
            "licenses/PLTI",
            "licenses",
        ] {
            File::open(staging.path().join(directory))?.sync_all()?;
        }
        File::open(staging.path())?.sync_all()?;
        fs::rename(staging.path(), &destination)?;
        File::open(&versions)?.sync_all()?;
    }
    prepare(&destination)?;
    // 全部就绪之后才切换软链；旧版本原样留着。
    let staging = tempfile::tempdir_in(parent)?;
    let link = staging.path().join("current");
    symlink(Path::new(versions_name).join(&version), &link)?;
    fs::rename(link, &current)?;
    File::open(parent)?.sync_all()?;
    Ok(version)
}

#[cfg(test)]
mod tests {
    use super::*;

    const LINK: &str = "diksu-zygisk";
    const VERSIONS: &str = "diksu-zygisk-versions";

    fn assets(value: u8) -> Vec<(String, Vec<u8>)> {
        FILES
            .iter()
            .map(|name| ((*name).into(), vec![value]))
            .collect()
    }

    #[test]
    fn versions_are_immutable_and_switch_is_explicit() -> Result<()> {
        let dir = tempfile::tempdir()?;
        let first = install(dir.path(), LINK, VERSIONS, &assets(1), |_| Ok(()))?;
        assert_eq!(first, asset_version(&assets(1))?);
        assert_eq!(
            first,
            install(dir.path(), LINK, VERSIONS, &assets(1), |_| Ok(()))?
        );
        assert_eq!(
            installed_version(dir.path(), LINK, VERSIONS)?,
            Some(first.clone())
        );
        let second = install(dir.path(), LINK, VERSIONS, &assets(2), |_| Ok(()))?;
        assert_ne!(first, second);
        assert_eq!(installed_version(dir.path(), LINK, VERSIONS)?, Some(second));
        // 软链指向新版本，旧版本文件仍然原样在
        assert_eq!(
            fs::read(dir.path().join(LINK).join("bin/zygiskd64"))?,
            vec![2]
        );
        assert_eq!(
            fs::read(dir.path().join(VERSIONS).join(&first).join("bin/zygiskd64"))?,
            vec![1]
        );
        // 之后有人动了当前版本的字节：再装同内容必须报错，不能静默接受
        fs::write(dir.path().join(LINK).join("bin/zygiskd64"), [3])?;
        assert!(install(dir.path(), LINK, VERSIONS, &assets(2), |_| Ok(())).is_err());
        Ok(())
    }

    #[test]
    fn incomplete_assets_and_legacy_directory_do_not_publish() -> Result<()> {
        let dir = tempfile::tempdir()?;
        assert!(install(dir.path(), LINK, VERSIONS, &[], |_| Ok(())).is_err());
        assert!(!dir.path().join(LINK).exists());
        // 旧式真目录：拒绝接管
        fs::create_dir(dir.path().join(LINK))?;
        assert!(install(dir.path(), LINK, VERSIONS, &assets(1), |_| Ok(())).is_err());
        assert!(dir.path().join(LINK).is_dir());
        Ok(())
    }

    /// 卸载之后再装回来必须能成。
    ///
    /// 这条是回归测试：曾经因为「本轮启动已处理」的守卫，用户卸载引擎后
    /// 本轮再也装不回来，只能重启。安装这一层本身从来不该有状态残留问题，
    /// 这里把「删干净 → 重新装」这个来回走一遍钉死。
    #[test]
    fn reinstall_after_uninstall_works() -> Result<()> {
        let dir = tempfile::tempdir()?;
        let first = install(dir.path(), LINK, VERSIONS, &assets(1), |_| Ok(()))?;

        // 模拟 remove_engine_files：先删软链，再删版本目录
        fs::remove_file(dir.path().join(LINK))?;
        for entry in fs::read_dir(dir.path().join(VERSIONS))? {
            fs::remove_dir_all(entry?.path())?;
        }
        let _ = fs::remove_dir(dir.path().join(VERSIONS));
        assert_eq!(installed_version(dir.path(), LINK, VERSIONS)?, None);
        assert!(!dir.path().join(LINK).exists());

        // 重新安装必须成功，且版本与第一次相同（内容没变）
        let second = install(dir.path(), LINK, VERSIONS, &assets(1), |_| Ok(()))?;
        assert_eq!(first, second);
        assert_eq!(installed_version(dir.path(), LINK, VERSIONS)?, Some(second));
        Ok(())
    }

    /// 版本目录里只剩半截（比如上次删到一半断了）也不能卡住重装。
    #[test]
    fn leftover_empty_versions_dir_does_not_block_install() -> Result<()> {
        let dir = tempfile::tempdir()?;
        // 软链和版本目录都不存在，但父目录里留了个空的版本目录
        fs::create_dir_all(dir.path().join(VERSIONS))?;
        let version = install(dir.path(), LINK, VERSIONS, &assets(1), |_| Ok(()))?;
        assert_eq!(
            installed_version(dir.path(), LINK, VERSIONS)?,
            Some(version)
        );
        Ok(())
    }

    #[test]
    fn preparation_failure_leaves_selection_unchanged() -> Result<()> {
        let dir = tempfile::tempdir()?;
        let first = install(dir.path(), LINK, VERSIONS, &assets(1), |_| Ok(()))?;
        assert!(
            install(dir.path(), LINK, VERSIONS, &assets(2), |_| {
                anyhow::bail!("label failure")
            })
            .is_err()
        );
        assert_eq!(
            fs::read_link(dir.path().join(LINK))?,
            Path::new(VERSIONS).join(first)
        );
        Ok(())
    }

    #[test]
    fn empty_or_mismatched_assets_are_rejected() {
        // 名字对、内容空：这是「CI 没把引擎产物拷进来」的典型症状，
        // 必须在安装前就拦住，而不是装上一个跑不起来的引擎。
        let mut files = assets(1);
        files[0].1.clear();
        assert!(asset_version(&files).is_err());

        // 名字对不上（顺序被调过）同样拒绝
        let mut files = assets(1);
        files.swap(0, 1);
        assert!(asset_version(&files).is_err());
    }

    #[test]
    fn unsafe_links_are_not_followed() -> Result<()> {
        let dir = tempfile::tempdir()?;
        // 指向版本目录之外
        symlink("../evil", dir.path().join(LINK))?;
        assert!(installed_version(dir.path(), LINK, VERSIONS).is_err());
        Ok(())
    }
}
