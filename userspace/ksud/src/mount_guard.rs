//! 危险启动步骤的持久化记录。
//!
//! 有两类步骤一旦出问题，**用户态根本没有机会观察到后果**：
//!
//! 1. 把内嵌的内核模块加载进内核 —— `module_init` 可能把内核卡死，加载调用
//!    直接不返回；
//! 2. 把模块树移交给元模块（overlayfs 等）—— 注入写坏会破坏路径解析，
//!    设备撑不到 `boot_completed`。
//!
//! 这两种情况都不会在下次启动留下任何痕迹，所以这里的做法是：**动手之前**
//! 先把这一步写进文件并 fsync，确认完成后才删除。下次启动读到残留记录，
//! 就说明那一步没走完，**不能再自动重复执行**。
//!
//! 这和我们给 GhostKey 做的「在途标记」是同一个思路，但更通用：
//! 它按用户态启动代际（见 [`crate::startup_epoch`]）判断，所以软重启后的
//! 新一轮不会被上一轮的残留记录误伤。

use std::io::Write as _;
use std::path::Path;

use anyhow::{Context, Result};

/// 记录的是哪一类危险步骤。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Stage {
    /// 正在把内嵌内核模块加载进内核。
    Load,
    /// 正在把模块树移交给元模块 / 提供者。
    Inject,
}

impl Stage {
    #[must_use]
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::Load => "load",
            Self::Inject => "inject",
        }
    }

    #[must_use]
    pub fn parse(value: &str) -> Option<Self> {
        match value.trim() {
            "load" => Some(Self::Load),
            "inject" => Some(Self::Inject),
            _ => None,
        }
    }
}

/// 一条记录，由下一次启动读回。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Inflight {
    pub boot_id: String,
    /// 同一次内核启动内的用户态启动代际。
    pub generation: u64,
    pub stage: Stage,
    /// 这一步属于谁（`lkm`、`metamodule`…）。
    pub provider: String,
    /// 这一步的具体对象：KMI、模块 id 或挂载模式。
    pub detail: String,
}

impl Inflight {
    /// 一行日志，让被跳过的步骤能说清自己跳了什么。
    #[must_use]
    pub fn describe(&self) -> String {
        let detail = if self.detail.is_empty() {
            String::new()
        } else {
            format!("（{}）", self.detail)
        };
        format!(
            "{} {}{detail}，内核启动 {} 第 {} 代",
            self.stage.as_str(),
            self.provider,
            self.boot_id,
            self.generation,
        )
    }
}

/// 当前内核 boot id；读不到时返回空串。
#[must_use]
pub fn current_boot_id() -> String {
    std::fs::read_to_string("/proc/sys/kernel/random/boot_id")
        .map_or_else(|_| String::new(), |value| value.trim().to_string())
}

/// **动手之前**落盘记录这一步。
///
/// 必须 fsync：卡死内核的那一步永远不会返回，也就永远没机会补写，
/// 这条记录是下次启动唯一的线索。
///
/// # Errors
/// 记录写不进去或同步失败时报错 —— 调用方应据此**放弃**这一步，
/// 因为「没有留痕就去做危险操作」正是要避免的情况。
pub fn begin(
    path: &Path,
    stage: Stage,
    provider: &str,
    detail: &str,
    boot_id: &str,
    generation: u64,
) -> Result<()> {
    if let Some(parent) = path.parent() {
        std::fs::create_dir_all(parent).with_context(|| format!("创建 {}", parent.display()))?;
    }
    let stamp = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_or(0, |since| since.as_secs());
    let mut file =
        std::fs::File::create(path).with_context(|| format!("创建 {}", path.display()))?;
    file.write_all(
        format!(
            "boot_id={boot_id}\ngeneration={generation}\nstage={}\nprovider={}\ndetail={}\ntime={stamp}\n",
            stage.as_str(),
            sanitize(provider),
            sanitize(detail),
        )
        .as_bytes(),
    )
    .with_context(|| format!("写入 {}", path.display()))?;
    file.sync_all()
        .with_context(|| format!("同步 {}", path.display()))
}

/// 读回记录；没有就返回 `None`。
#[must_use]
pub fn read(path: &Path) -> Option<Inflight> {
    let content = std::fs::read_to_string(path).ok()?;
    let mut boot_id = None;
    let mut generation = None;
    let mut stage = None;
    let mut provider = None;
    let mut detail = None;
    for line in content.lines() {
        let Some((key, value)) = line.split_once('=') else {
            continue;
        };
        match key {
            "boot_id" => boot_id = Some(value.to_string()),
            "generation" => generation = value.parse().ok(),
            "stage" => stage = Stage::parse(value),
            "provider" => provider = Some(value.to_string()),
            "detail" => detail = Some(value.to_string()),
            _ => {}
        }
    }
    Some(Inflight {
        boot_id: boot_id?,
        generation: generation.unwrap_or(0),
        stage: stage?,
        provider: provider?,
        detail: detail.unwrap_or_default(),
    })
}

/// 是否存在**上一轮启动**留下的记录。
///
/// 有就说明那一步没走完（内核卡死，或设备在它完成前被重启）。
/// 是否重试必须由上层显式决定，不能作为下次启动的自动行为。
#[must_use]
pub fn died(path: &Path) -> bool {
    let Ok(epoch) = crate::startup_epoch::current_or_create() else {
        // 拿不到代际就不敢断言「上次死了」：宁可放过，也不要因为读不到
        // 状态而误判成崩溃循环、把正常启动挡掉。
        return false;
    };
    died_at(path, &epoch)
}

fn died_at(path: &Path, epoch: &crate::startup_epoch::StartupEpoch) -> bool {
    read(path).is_some_and(|record| {
        record.boot_id != epoch.boot_id
            || (record.generation != 0 && record.generation != epoch.generation)
    })
}

/// 删除记录；失败只告警。
pub fn clear(path: &Path) {
    if let Err(error) = try_clear(path) {
        log::warn!("mount guard: {error:#}");
    }
}

/// 删除记录，失败时报错。
///
/// # Errors
/// 文件存在但删不掉时报错。
pub fn try_clear(path: &Path) -> Result<()> {
    remove(path, "")
}

/// 只在记录属于**本轮**时才删除。
///
/// 过期的记录必须留着：它是告诉下一次启动「别重复那一步」的唯一证据。
/// 例如进安全模式会跳过挂载，那条旧记录不能被这一轮的清理顺手吞掉。
///
/// # Errors
/// 读不到代际或删除失败时报错。
pub fn clear_if_ours(path: &Path) -> Result<()> {
    let epoch = crate::startup_epoch::current_or_create()?;
    clear_if_ours_at(path, &epoch)
}

fn clear_if_ours_at(path: &Path, epoch: &crate::startup_epoch::StartupEpoch) -> Result<()> {
    let ours = read(path).is_none_or(|record| {
        record.boot_id == epoch.boot_id
            && (record.generation == 0 || record.generation == epoch.generation)
    });
    if ours {
        try_clear(path)?;
    }
    Ok(())
}

fn remove(path: &Path, note: &str) -> Result<()> {
    match std::fs::remove_file(path) {
        Ok(()) => Ok(()),
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => Ok(()),
        Err(error) => Err(error).with_context(|| format!("无法清理 {}{note}", path.display())),
    }
}

fn sanitize(value: &str) -> String {
    value.replace(['\n', '\r'], " ")
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;

    fn record(dir: &tempfile::TempDir) -> std::path::PathBuf {
        dir.path().join("guard.json")
    }

    /// 写进去要能原样读回来，`stage` 不能被解析成别的东西。
    #[test]
    fn begin_then_read_round_trips() -> Result<()> {
        let dir = tempfile::tempdir()?;
        let path = record(&dir);
        begin(&path, Stage::Load, "lkm", "6.6.118", "boot-a", 3)?;
        let got = read(&path).expect("记录应能读回");
        assert_eq!(got.boot_id, "boot-a");
        assert_eq!(got.generation, 3);
        assert_eq!(got.stage, Stage::Load);
        assert_eq!(got.provider, "lkm");
        assert_eq!(got.detail, "6.6.118");
        Ok(())
    }

    /// 换行必须被清洗，否则记录会被拆成多行、解析出多余字段。
    #[test]
    fn detail_newlines_are_sanitized() -> Result<()> {
        let dir = tempfile::tempdir()?;
        let path = record(&dir);
        begin(&path, Stage::Inject, "meta", "a\nb", "boot-a", 1)?;
        assert_eq!(read(&path).unwrap().detail, "a b");
        Ok(())
    }

    /// 不同 boot_id / 不同代际都算「上一轮」，同轮不算。
    #[test]
    fn died_only_for_other_boot_or_generation() -> Result<()> {
        let dir = tempfile::tempdir()?;
        let path = record(&dir);
        let same = crate::startup_epoch::StartupEpoch {
            boot_id: "boot-a".into(),
            generation: 2,
        };
        begin(&path, Stage::Load, "lkm", "", "boot-a", 2)?;
        assert!(!died_at(&path, &same), "同一轮不应判死");

        begin(&path, Stage::Load, "lkm", "", "boot-a", 1)?;
        assert!(died_at(&path, &same), "同 boot 不同代际应判死");

        begin(&path, Stage::Load, "lkm", "", "boot-b", 2)?;
        assert!(died_at(&path, &same), "不同 boot 应判死");
        Ok(())
    }

    /// 不属于本轮的记录不能被删：它是下次启动唯一的证据。
    #[test]
    fn clear_if_ours_keeps_a_stale_record() -> Result<()> {
        let dir = tempfile::tempdir()?;
        let path = record(&dir);
        begin(&path, Stage::Load, "lkm", "", "boot-old", 1)?;
        let now = crate::startup_epoch::StartupEpoch {
            boot_id: "boot-new".into(),
            generation: 1,
        };
        clear_if_ours_at(&path, &now)?;
        assert!(path.exists(), "过期的记录必须保留");

        begin(&path, Stage::Load, "lkm", "", "boot-new", 1)?;
        clear_if_ours_at(&path, &now)?;
        assert!(!path.exists(), "本轮的记录应被清掉");
        Ok(())
    }

    #[test]
    fn clear_is_idempotent() -> Result<()> {
        let dir = tempfile::tempdir()?;
        let path = record(&dir);
        try_clear(&path)?;
        fs::write(&path, "x")?;
        try_clear(&path)?;
        assert!(!path.exists());
        Ok(())
    }
}
