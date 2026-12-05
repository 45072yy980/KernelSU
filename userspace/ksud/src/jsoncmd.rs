//! 只输出 JSON 的子命令共用的 stdout 纪律。
//!
//! 每个这样的命令只返回一个 [`JsonOutcome`]：一个 JSON 对象加一个进程退出码。
//! 日志一律走 `log::*`（最终进 logd），**不允许**往 stdout 写别的东西 ——
//! 否则管理器解析时要么拿到半截 JSON，要么得写一堆容错。
//!
//! 退出码与 JSON 里的 `ok` 是两套并行契约：脚本可以直接看退出码，程序可以
//! 解析 JSON 取更细的错误信息。

use serde_json::Value;

/// 一个命令结果：一个 JSON 对象 + 与之并行的进程退出码。
pub struct JsonOutcome {
    pub json: Value,
    pub code: i32,
}

impl JsonOutcome {
    pub const fn ok(json: Value) -> Self {
        Self { json, code: 0 }
    }

    pub const fn fail(json: Value) -> Self {
        Self { json, code: 1 }
    }
}

/// 构造一个失败结果：`{"ok": false, "error": "..."}`。
pub fn error(message: impl Into<String>) -> JsonOutcome {
    JsonOutcome::fail(serde_json::json!({
        "ok": false,
        "error": message.into(),
    }))
}

/// 打印那个唯一的 JSON 对象然后退出。永不返回。
pub fn emit(outcome: &JsonOutcome) -> ! {
    use std::io::Write;
    println!("{}", outcome.json);
    let _ = std::io::stdout().flush();
    std::process::exit(outcome.code);
}
