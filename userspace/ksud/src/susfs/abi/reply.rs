//! Interpret the reply written into a SuSFS ABI payload.
use super::consts::ERR_CMD_NOT_SUPPORTED;

/// Only a zero error field means the command was applied.
///
/// 126 is the userspace sentinel, not a success status returned by the
/// kernel: an unsupported or unarmed supercall leaves the payload untouched.
///
/// # Errors
/// Returns an explanation for an unsupported command or a kernel error.
pub fn check_reply(err: i32, op_name: &str) -> Result<(), String> {
    match err {
        0 => Ok(()),
        ERR_CMD_NOT_SUPPORTED => Err(format!(
            "{op_name}: not supported by the running SuSFS implementation"
        )),
        _ => Err(format!("{op_name}: kernel returned err={err}")),
    }
}
