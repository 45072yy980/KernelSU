//! Host-only ABI regressions; never calls reboot(2) or loads a module.
#![allow(dead_code)] // The imported ABI also contains unrelated command types.

#[path = "../userspace/ksud/src/susfs/abi/consts.rs"]
mod consts;
#[path = "../userspace/ksud/src/susfs/abi/reply.rs"]
mod reply;
#[path = "../userspace/ksud/src/susfs/abi/types.rs"]
mod types;

#[test]
fn priority_uid_filter_has_c_layout() {
    use std::mem::{align_of, offset_of, size_of};
    assert_eq!(consts::SUSFS_APP_STR_BUF_SIZE, 65535);
    assert_eq!(align_of::<types::SusfsPriorityUidFilter>(), 4);
    assert_eq!(offset_of!(types::SusfsPriorityUidFilter, err), 65536);
    assert_eq!(size_of::<types::SusfsPriorityUidFilter>(), 65540);
}

#[test]
fn payload_is_zero_initialized_without_a_large_stack_temporary() {
    std::thread::Builder::new()
        .stack_size(32 * 1024)
        .spawn(|| {
            let payload = types::SusfsPriorityUidFilter::boxed_zeroed();
            assert!(payload.app_strings.iter().all(|byte| *byte == 0));
            assert_eq!(payload.err, 0);
        })
        .unwrap()
        .join()
        .unwrap();
}

#[test]
fn maximum_text_leaves_a_nul_terminator_and_preserves_error_field() {
    let mut payload = types::SusfsPriorityUidFilter::boxed_zeroed();
    payload.err = consts::ERR_CMD_NOT_SUPPORTED;
    let length = consts::SUSFS_APP_STR_BUF_SIZE - 1;
    payload.app_strings[..length].fill(b'a');
    assert_eq!(payload.app_strings[length], 0);
    assert_eq!(payload.err, consts::ERR_CMD_NOT_SUPPORTED);
}

#[test]
fn only_a_zero_kernel_reply_is_success() {
    assert!(reply::check_reply(0, "test").is_ok());
    let unsupported = reply::check_reply(consts::ERR_CMD_NOT_SUPPORTED, "test").unwrap_err();
    assert!(unsupported.contains("not supported"));
    assert!(reply::check_reply(-22, "test").is_err());
    assert!(reply::check_reply(22, "test").is_err());
}
