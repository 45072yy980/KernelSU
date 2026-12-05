//! 动态管理器签名：持久化 + 开机重放。
//!
//! 内核只认编译期内置的那一份签名（Kbuild 里的 `KSU_EXPECTED_HASH`）。
//! 用户一旦重签名管理器（换密钥、换包名），内核就认不出来了 ——
//! 表现为「管理器失联」，拿不到 root，面板全空。
//!
//! 内核为此留了一张运行期可写的附加表（`KSU_IOCTL_SET_DYNAMIC_MANAGERS`）。
//! 本模块负责用户态那一半：
//!
//! 1. 从 APK 里取出 v2 证书签名（长度 + sha256）；
//! 2. 把用户登记的表持久化到 [`defs::DYNAMIC_MANAGER_PATH`]（0600）；
//! 3. 每次开机在 `on_post_fs_data` 阶段重推给内核。
//!
//! ## 安全边界
//!
//! 这个功能的入口是 ksud 子命令，而 ksud 需要 root —— 所以它**不是提权面**：
//! 能调用的人本来就已经是 root。
//!
//! 但它确实扩大了「谁被信任」的范围：登记进来的签名会获得管理器的全部权力
//! （读写 `/data/adb`、管理模块、下发 su 授权）。所以这里坚持三条：
//!
//! - **整体替换**语义：用户删掉一条、重推一次即可，天然具备撤销能力；
//! - 持久化文件 0600，且写入走临时文件 + 原子改名；
//! - 编译期内置的那份**永远有效**，不在这张表里，也不可删除 ——
//!   否则用户误操作就能把自己锁死，只能重刷内核模块。

use std::fs;
use std::io::Write;
use std::os::unix::fs::PermissionsExt;
use std::path::Path;

use anyhow::{Context, Result, ensure};
use serde::{Deserialize, Serialize};

use crate::defs;

/// 内核接受的最大条数，与 `uapi/supercall.h` 保持一致。
pub const MAX_SIGNS: usize = 8;

/// 单张证书的最大长度，与内核侧的 `KSU_DYNAMIC_MANAGER_CERT_MAX` 一致。
const CERT_MAX: u32 = 1024;

/// 持久化的一份签名。
#[derive(Clone, Debug, Deserialize, PartialEq, Eq, Serialize)]
#[serde(deny_unknown_fields)]
pub struct Sign {
    /// 证书字节长度。
    pub size: u32,
    /// 证书 sha256，小写十六进制（64 字符）。
    pub sha256: String,
}

/// 磁盘上的配置。
#[derive(Clone, Debug, Default, Deserialize, PartialEq, Eq, Serialize)]
#[serde(deny_unknown_fields)]
pub struct Config {
    /// 配置格式版本，便于以后迁移。
    pub version: u32,
    pub signs: Vec<Sign>,
}

impl Config {
    const VERSION: u32 = 1;
}

fn config_path() -> &'static Path {
    Path::new(defs::DYNAMIC_MANAGER_PATH)
}

/// 校验一条签名是否可用。
///
/// 长度与 sha256 的形状都必须对得上：内核侧只做长度范围与保留位检查，
/// 哈希内容对不对由这里保证 —— 否则一条打错的哈希会静默失效，
/// 用户只会看到「管理器还是认不出来」。
fn validate(sign: &Sign) -> Result<()> {
    ensure!(
        sign.size > 0 && sign.size <= CERT_MAX,
        "证书长度 {} 超出范围（1..{CERT_MAX}）",
        sign.size
    );
    ensure!(
        sign.sha256.len() == 64 && sign.sha256.bytes().all(|b| b.is_ascii_hexdigit()),
        "sha256 必须是 64 位十六进制，实际是 {} 位",
        sign.sha256.len()
    );
    Ok(())
}

/// 读配置。文件不存在视为空表；**文件损坏必须报错**。
///
/// 损坏时静默当成空表会让用户已经登记的签名在下次开机后凭空消失，
/// 而且没人知道为什么 —— 宁可报错让人看见。
pub fn load() -> Result<Config> {
    match fs::read(config_path()) {
        Ok(bytes) => {
            let config: Config =
                serde_json::from_slice(&bytes).context("动态管理器签名配置损坏")?;
            ensure!(
                config.version == Config::VERSION,
                "不支持的配置版本 {}（期望 {}）",
                config.version,
                Config::VERSION
            );
            for sign in &config.signs {
                validate(sign)?;
            }
            Ok(config)
        }
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => Ok(Config {
            version: Config::VERSION,
            signs: Vec::new(),
        }),
        Err(error) => Err(error).context("读取动态管理器签名配置"),
    }
}

/// 原子写配置。先写临时文件再改名，避免中途断电留下半截 JSON。
/// 原子写配置。
pub fn save_config(config: &Config) -> Result<()> {
    let path = config_path();
    let parent = path.parent().context("配置路径没有父目录")?;
    fs::create_dir_all(parent)?;

    let mut file = tempfile::NamedTempFile::new_in(parent)?;
    file.as_file()
        .set_permissions(std::fs::Permissions::from_mode(0o600))?;
    serde_json::to_writer(&mut file, config)?;
    file.write_all(b"\n")?;
    file.as_file().sync_all()?;
    file.persist(path).context("持久化动态管理器签名配置")?;
    Ok(())
}

/// 当前表（供展示）。
///
/// # Errors
/// 配置损坏时报错。
pub fn list() -> Result<Vec<Sign>> {
    Ok(load()?.signs)
}

/// 给管理器用的 JSON 视图。
///
/// 同时回报**配置里登记的**和**内核里实际生效的**两份：两者不一致是真实
/// 会发生的故障（开机重放失败、内核版本不支持这个 ioctl），只看配置文件
/// 永远发现不了。管理器拿 `in_sync` 直接显示出来。
#[must_use]
pub fn list_json() -> crate::jsoncmd::JsonOutcome {
    use serde_json::json;

    let configured = match load() {
        Ok(config) => config.signs,
        Err(error) => {
            return crate::jsoncmd::error(format!("读取配置失败：{error:#}"));
        }
    };

    // 内核侧读不到不算致命：老内核可能没有这个 ioctl。但要如实报告，
    // 让界面能区分「没生效」和「问不到」。
    let (kernel, kernel_error) = match crate::ksucalls::get_dynamic_managers() {
        Ok(entries) => (
            entries
                .into_iter()
                .map(|(size, sha)| {
                    let hex: String = sha.iter().fold(String::with_capacity(64), |mut acc, b| {
                        use std::fmt::Write as _;
                        let _ = write!(acc, "{b:02x}");
                        acc
                    });
                    json!({ "size": size, "sha256": hex })
                })
                .collect::<Vec<_>>(),
            None,
        ),
        Err(error) => (Vec::new(), Some(format!("{error:#}"))),
    };

    // 比较**内容**而不是只比条数：换掉一条签名时两侧条数相同，
    // 只比条数会误报「已生效」。
    let in_sync = kernel_error.is_none()
        && kernel.len() == configured.len()
        && configured.iter().all(|sign| {
            kernel.iter().any(|entry| {
                entry.get("size").and_then(serde_json::Value::as_u64) == Some(u64::from(sign.size))
                    && entry.get("sha256").and_then(serde_json::Value::as_str)
                        == Some(sign.sha256.as_str())
            })
        });

    crate::jsoncmd::JsonOutcome::ok(json!({
        "ok": true,
        "max": MAX_SIGNS,
        "configured": configured,
        "kernel": kernel,
        "kernel_error": kernel_error,
        "in_sync": in_sync,
    }))
}

/// 把整张表推给内核。失败时报错。
///
/// # Errors
/// 内核不支持、拒绝、或回读不一致时报错。
pub fn apply(signs: &[Sign]) -> Result<()> {
    ensure!(signs.len() <= MAX_SIGNS, "最多只能登记 {MAX_SIGNS} 条签名");
    for sign in signs {
        validate(sign)?;
    }
    crate::ksucalls::set_dynamic_managers(signs)
}

/// 从 APK 里取出签名并登记。
///
/// 已经是同一条时直接返回，不重复添加 —— 用户重复点「添加」不该让表里
/// 出现两条一模一样的记录。
///
/// # Errors
/// APK 读不出签名、或写配置/推内核失败时报错。
pub fn add_from_apk(apk: &str) -> Result<Sign> {
    let (size, hash) = crate::apk_sign::get_apk_signature(apk)
        .with_context(|| format!("从 {apk} 读取 v2 签名失败"))?;
    let sign = Sign {
        size,
        sha256: hash.to_lowercase(),
    };
    validate(&sign)?;

    let mut config = load()?;
    if config.signs.contains(&sign) {
        return Ok(sign);
    }
    ensure!(
        config.signs.len() < MAX_SIGNS,
        "已经登记了 {MAX_SIGNS} 条，先删掉一条再加"
    );

    // 先推内核、成功了再落盘：反过来的话，写盘成功但推内核失败，
    // 下次开机会以为已经生效，而实际上内核里没有。
    let mut next = config.clone();
    next.signs.push(sign.clone());
    apply(&next.signs)?;
    config = next;
    save_config(&config)?;
    Ok(sign)
}

/// 删除一条并重推内核。
///
/// # Errors
/// 找不到该条、或推内核/写配置失败时报错。
pub fn remove(index: usize) -> Result<Sign> {
    let mut config = load()?;
    ensure!(
        index < config.signs.len(),
        "没有第 {} 条签名（当前共 {} 条）",
        index + 1,
        config.signs.len()
    );
    let removed = config.signs.remove(index);
    // 同上：先让内核接受新表，再落盘。
    apply(&config.signs)?;
    save_config(&config)?;
    Ok(removed)
}

/// 清空动态表。
///
/// 编译期内置的那份不受影响 —— 它不在表里，清空只是把「额外信任」
/// 全部撤回。
///
/// # Errors
/// 推内核或写配置失败时报错。
pub fn clear() -> Result<()> {
    apply(&[])?;
    save_config(&Config {
        version: Config::VERSION,
        signs: Vec::new(),
    })?;
    Ok(())
}

/// 开机重放：把持久化的表重新推给内核。
///
/// 内核里的表是易失的（模块重载就没了），所以每次开机都要推一次。
/// 配置不存在时什么都不做 —— 绝大多数设备走这条路径。
///
/// # Errors
/// 配置损坏、或推内核失败时报错。调用方通常只告警，不让开机因此失败。
pub fn replay_on_boot() -> Result<()> {
    let config = load()?;
    if config.signs.is_empty() {
        return Ok(());
    }
    apply(&config.signs)?;
    log::info!(
        "dynamic manager: replayed {} signature(s) to the kernel",
        config.signs.len()
    );
    Ok(())
}

/// 解析用户输入的签名（`size:sha256` 形式）。
///
/// 允许手写，是为了在管理器失联、`add_from_apk` 用不了的时候还能救回来。
///
/// # Errors
/// 格式不对时报错。
pub fn parse_manual(text: &str) -> Result<Sign> {
    let (size, hash) = text
        .split_once(':')
        .context("格式应为 <证书长度>:<sha256>，例如 799:b27c5a47…")?;
    let size = size.trim().parse::<u32>().context("证书长度不是数字")?;
    let sign = Sign {
        size,
        sha256: hash.trim().to_lowercase(),
    };
    validate(&sign)?;
    Ok(sign)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn validates_size_and_hash_shape() {
        assert!(
            validate(&Sign {
                size: 0,
                sha256: "a".repeat(64)
            })
            .is_err()
        );
        assert!(
            validate(&Sign {
                size: 1025,
                sha256: "a".repeat(64)
            })
            .is_err()
        );
        assert!(
            validate(&Sign {
                size: 799,
                sha256: "a".repeat(63)
            })
            .is_err()
        );
        assert!(
            validate(&Sign {
                size: 799,
                sha256: "z".repeat(64)
            })
            .is_err()
        );
        assert!(
            validate(&Sign {
                size: 799,
                sha256: "a".repeat(64)
            })
            .is_ok()
        );
    }

    #[test]
    fn parses_manual_form() -> Result<()> {
        let sign = parse_manual(&format!("799:{}", "AB".repeat(32)))?;
        assert_eq!(sign.size, 799);
        // 统一转小写，避免同一条签名因大小写不同被当成两条。
        assert_eq!(sign.sha256, "ab".repeat(32));
        Ok(())
    }

    #[test]
    fn rejects_bad_manual_form() {
        assert!(parse_manual("799").is_err());
        assert!(parse_manual("abc:").is_err());
        assert!(parse_manual(&format!("799:{}", "a".repeat(10))).is_err());
    }

    /// 配置损坏必须报错，不能静默当成空表。
    #[test]
    fn corrupt_config_is_an_error_not_an_empty_table() {
        // 直接测 serde 行为：损坏的 JSON 解析失败。
        let bad = b"{not json";
        assert!(serde_json::from_slice::<Config>(bad).is_err());
    }
}
