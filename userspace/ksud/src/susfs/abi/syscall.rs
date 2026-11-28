//! Low-level syscall helper.
//!
//! Every SuSFS command is dispatched through the same `reboot(2)` syscall:
//!
//! ```text
//! syscall(SYS_reboot,
//!         KSU_INSTALL_MAGIC1,   // magic #1
//!         SUSFS_MAGIC,          // magic #2
//!         cmd_id,               // which command to run
//!         &mut payload)         // command-specific #[repr(C)] struct
//! ```
//!
//! After the syscall returns, the kernel writes an `err` code into the
//! payload struct; we surface that as an `anyhow::Error` so callers can
//! bubble it up the stack.
use super::consts::{KSU_INSTALL_MAGIC1, SUSFS_MAGIC};
use super::reply::check_reply;
use super::types::{
    SusfsAvcLogSpoofing, SusfsCmdlineOrBootconfig, SusfsFeatures, SusfsHideSusMnts, SusfsKstat,
    SusfsLog, SusfsMap, SusfsOpenRedirect, SusfsPriorityUidFilter, SusfsSusPath, SusfsUname,
    SusfsVariant, SusfsVersion,
};
use libc::SYS_reboot;
/// Dispatch a SuSFS command and return `Ok(())` when the kernel reports no
/// error.
///
/// A handled command overwrites `payload.err` with zero or a kernel error.
/// An unsupported command leaves the userspace sentinel untouched. Both
/// unsupported commands and nonzero kernel replies are errors, never an
/// applied operation; read-only presence queries may deliberately ignore them.
pub fn send<T: HasErr>(cmd: u32, payload: &mut T, op_name: &str) -> anyhow::Result<()> {
    // Pass the payload as a raw `*mut c_void` so the `&mut T` reference
    // isn't moved into the syscall (the FFI signature expects a raw
    // pointer, and the kernel writes back into our buffer, but we still
    // own the `&mut T` on the Rust side).
    unsafe {
        libc::syscall(
            SYS_reboot,
            KSU_INSTALL_MAGIC1,
            SUSFS_MAGIC,
            cmd,
            std::ptr::from_mut::<T>(payload).cast::<libc::c_void>(),
        )
    };
    check_reply(payload.err(), op_name).map_err(anyhow::Error::msg)
}
/// Convenience wrapper: read the `err` field of a SuSFS payload struct.
///
/// Kept as a trait (instead of free-standing `field` access) so the
/// implementation lives next to the struct definitions and new payload
/// types automatically get the right implementation.
pub trait HasErr {
    fn err(&self) -> i32;
}
// `HasErr` is implemented by every concrete payload type via a blanket
// macro that reads the trailing `err` field.
macro_rules! impl_has_err {
    ($($t:ty),* $(,)?) => {
        $(impl HasErr for $t {
            #[inline]
            fn err(&self) -> i32 { self.err }
        })*
    };
}
impl_has_err!(
    SusfsVersion,
    SusfsFeatures,
    SusfsVariant,
    SusfsUname,
    SusfsLog,
    SusfsAvcLogSpoofing,
    SusfsHideSusMnts,
    SusfsOpenRedirect,
    SusfsKstat,
    SusfsMap,
    SusfsSusPath,
    SusfsCmdlineOrBootconfig,
    SusfsPriorityUidFilter,
);
