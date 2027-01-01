/* SPDX-License-Identifier: GPL-2.0-only WITH Linux-syscall-note */
#ifndef __KSU_UAPI_SUPERCALL_H
#define __KSU_UAPI_SUPERCALL_H

#include <linux/ioctl.h>
#include <linux/types.h>
#include "uts_view.h"
#include "netisolate.h"

#include "uapi/app_profile.h"

// 2: allowlist v4 root profile flags
// 3: scoped su-session driver fd
// 4: add KSU_GET_INFO_FLAG_BUNDLED
// 5: add EVENT_SERVICES with a start/skip result
// 6: add KSU_IOCTL_LOOKUP_SYMBOLS and KSU_GET_INFO_FLAG_PREINIT; modules.rc and preinit may live under /metadata/vold/ksu
// 7: UID policy snapshots and change notifications
// DikSU private commands are allocated from nr 26 onward so the standard
// UAPI 7 UID-policy event fd keeps its upstream command number (nr 25).
static const __u32 KERNEL_SU_UAPI_VERSION = 7;

/* Magic numbers for reboot hook to install fd */
static const __u32 KSU_INSTALL_MAGIC1 = 0xDEADBEEF;
static const __u32 KSU_INSTALL_MAGIC2 = 0xCAFEBABE;

struct ksu_become_daemon_cmd {
    __u8 token[65]; /* Input: daemon token (null-terminated) */
};

static const __u32 EVENT_POST_FS_DATA = 1;
static const __u32 EVENT_BOOT_COMPLETED = 2;
static const __u32 EVENT_MODULE_MOUNTED = 3;
static const __u32 EVENT_SERVICES = 4;

static const __u32 KSU_GET_INFO_FLAG_LKM = (1U << 0);
static const __u32 KSU_GET_INFO_FLAG_MANAGER = (1U << 1);
static const __u32 KSU_GET_INFO_FLAG_LATE_LOAD = (1U << 2);
static const __u32 KSU_GET_INFO_FLAG_PR_BUILD = (1U << 3);
static const __u32 KSU_GET_INFO_FLAG_BUNDLED = (1U << 4);
/* The preinit runner will run module preinit actions on boot */
static const __u32 KSU_GET_INFO_FLAG_PREINIT = (1U << 5);

struct ksu_get_info_cmd {
    __u32 version; /* Output: KERNEL_SU_VERSION */
    __u32 flags; /* Output: KSU_GET_INFO_FLAG_* bits */
    __u32 features; /* Output: max feature ID supported */
    __u32 uapi_version; /* Output: KERNEL_SU_UAPI_VERSION */
};

struct ksu_get_info_legacy_cmd {
    __u32 version; /* Output: KERNEL_SU_VERSION */
    __u32 flags; /* Output: KSU_GET_INFO_FLAG_* bits */
    __u32 features; /* Output: max feature ID supported */
};

struct ksu_report_event_cmd {
    __u32 event; /* Input: EVENT_POST_FS_DATA, EVENT_BOOT_COMPLETED, etc. */
};

struct ksu_set_sepolicy_cmd {
    __u64 data_len; /* Input: bytes of serialized command payload */
    __aligned_u64 data; /* Input: pointer to serialized payload */
};

struct ksu_sepolicy_cmd_hdr {
    __u32 cmd; /* Input: command type, CMD_* */
    __u32 subcmd; /* Input: command subtype */
};
/*
 * After each ksu_sepolicy_cmd_hdr, command arguments are encoded sequentially as:
 * [u32 len][len bytes][\0], where len excludes the trailing '\0'.
 * len == 0 represents ALL.
 * Argument count is derived from cmd:
 * KSU_SEPOLICY_CMD_NORMAL_PERM=4, KSU_SEPOLICY_CMD_XPERM=5,
 * KSU_SEPOLICY_CMD_TYPE_STATE=1, KSU_SEPOLICY_CMD_TYPE=2,
 * KSU_SEPOLICY_CMD_TYPE_ATTR=2, KSU_SEPOLICY_CMD_ATTR=1,
 * KSU_SEPOLICY_CMD_TYPE_TRANSITION=5, KSU_SEPOLICY_CMD_TYPE_CHANGE=4,
 * KSU_SEPOLICY_CMD_GENFSCON=3.
 */

/*
 * 音量+ 三连按 → 请求重启进 fastbootd。
 *
 * 用途：系统被搞坏、连 recovery 都进不去时，还能通过这个手势把设备送进
 * fastbootd 刷回原厂镜像。前提是内核模块加载得够早（越狱模式满足），
 * 且 /data 里有可执行的 ksud。
 */
struct ksu_check_fastbootd_cmd {
    __u8 requested; /* Output: true if fastbootd rescue was requested */
};

struct ksu_check_safemode_cmd {
    __u8 in_safe_mode; /* Output: true if in safe mode, false otherwise */
};

/* deprecated */
struct ksu_get_allow_list_cmd {
    __u32 uids[128]; /* Output: array of allowed/denied UIDs */
    __u32 count; /* Output: number of UIDs in array */
    __u8 allow; /* Input: true for allow list, false for deny list */
};

struct ksu_new_get_allow_list_cmd {
    __u16 count; /* Input / Output: number of UIDs in array */
    __u16 total_count; /* Output: total number of UIDs in requested list */
    __u32 uids[0]; /* Output: array of allowed/denied UIDs */
};

struct ksu_uid_granted_root_cmd {
    __u32 uid; /* Input: target UID to check */
    __u8 granted; /* Output: true if granted, false otherwise */
};

struct ksu_uid_should_umount_cmd {
    __u32 uid; /* Input: target UID to check */
    __u8 should_umount; /* Output: true if should umount, false otherwise */
};

struct ksu_get_manager_appid_cmd {
    __u32 appid; /* Output: manager app id */
};

struct ksu_get_app_profile_cmd {
    struct app_profile profile; /* Input/Output: app profile structure */
};

struct ksu_set_app_profile_cmd {
    struct app_profile profile; /* Input: app profile structure */
};

struct ksu_get_feature_cmd {
    __u32 feature_id; /* Input: feature ID (enum ksu_feature_id) */
    __u64 value; /* Output: feature value/state */
    __u8 supported; /* Output: KSU_FEATURE_FLAG_* bits, 0 if feature is not supported */
};

#define KSU_FEATURE_FLAG_SUPPORTED (1 << 0)
/* Value is forced by boot config (force_feature param), SET_FEATURE is refused */
#define KSU_FEATURE_FLAG_FORCED (1 << 1)

struct ksu_set_feature_cmd {
    __u32 feature_id; /* Input: feature ID (enum ksu_feature_id) */
    __u64 value; /* Input: feature value/state to set */
};

struct ksu_get_wrapper_fd_cmd {
    __u32 fd; /* Input: userspace fd */
    __u32 flags; /* Input: flags of userspace fd */
};

struct ksu_manage_mark_cmd {
    __u32 operation; /* Input: KSU_MARK_* */
    __s32 pid; /* Input: target pid (0 for all processes) */
    __u32 result; /* Output: for get operation - mark status or reg_count */
};

static const __u32 KSU_MARK_GET = 1;
static const __u32 KSU_MARK_MARK = 2;
static const __u32 KSU_MARK_UNMARK = 3;
static const __u32 KSU_MARK_REFRESH = 4;

struct ksu_nuke_ext4_sysfs_cmd {
    __aligned_u64 arg; /* Input: mnt pointer */
};

struct ksu_add_try_umount_cmd {
    __aligned_u64 arg; /* char ptr, this is the mountpoint */
    __u32 flags; /* this is the flag we use for it */
    __u8 mode; /* denotes what to do with it 0:wipe_list 1:add_to_list 2:delete_entry */
};

struct ksu_get_sulog_fd_cmd {
    __u32 flags; /* Input: reserved for future use, must be 0 */
};

/* UID grants do not include checks that depend on a particular process. */
struct ksu_uid_policy {
    __u32 uid;
    __u8 allow_su; /* Effective UID grant */
    __u8 umount_modules; /* Effective module unmount policy */
    __u16 reserved;
};

/*
 * Returns all recorded UIDs except the default profile at UID 9999.
 * Entries and metadata describe one generation. Entry order is not defined.
 * Generations belong to the current kernel module instance, not persistent storage.
 * On ENOSPC, count and metadata are returned without copying any entries.
 */
struct ksu_get_uid_policy_snapshot_cmd {
    __aligned_u64 entries; /* Input: pointer to ksu_uid_policy array */
    __aligned_u64 generation; /* Output: snapshot generation */
    __u32 capacity; /* Input: array capacity in entries */
    __u32 count; /* Output: required entry count */
    __u32 manager_appid; /* Output: 0xffffffff if no manager */
    __u8 default_umount_modules; /* Output: default for ordinary unrecorded UIDs */
    __u8 reserved[3]; /* Input: must be 0; output: 0 */
};

/*
 * Returns a CLOEXEC fd. poll reports POLLIN when generation has changed.
 * read returns one ksu_uid_policy_event and only then advances this fd's
 * generation. Read the event before fetching a new snapshot. Changes may be
 * combined. Independent fds have independent cursors; dup shares a cursor.
 */
struct ksu_get_uid_policy_event_fd_cmd {
    __aligned_u64 generation; /* Input: last snapshot generation, or 0 for an initial event */
    __u32 flags; /* Input: must be 0 */
    __u32 reserved; /* Input: must be 0 */
};

struct ksu_uid_policy_event {
    __aligned_u64 generation;
};

/*
 * Batch kernel image symbol lookup. Returns the number of symbols found; the
 * address of a symbol that does not exist in the running kernel is set to 0.
 * Matches like ksuinit's /proc/kallsyms walk: a kernel symbol name is cut at
 * its first '$', else at ".llvm.", and the first match in kallsyms order wins.
 * Module symbols are never returned.
 */
struct ksu_lookup_symbols_cmd {
    __aligned_u64 names; /* Input: user pointer to `count` user pointers to null-terminated names */
    __aligned_u64 addrs; /* Output: user pointer to `count` __u64 symbol addresses */
    __u32 count; /* Input: number of symbols, at most KSU_LOOKUP_SYMBOLS_MAX */
    __u32 flags; /* Input: reserved for future use, must be 0 */
};

static const __u32 KSU_LOOKUP_SYMBOLS_MAX = 1024;

/*
 * Stealth mode. `enabled` is 1 when on, 0 when off; GET reports the current
 * value, SET stores it to /data/adb/ksu/stealth so it survives a reboot.
 */
struct ksu_get_stealth_cmd {
    __u32 enabled; /* Output: 1 if stealth mode is on */
};

struct ksu_set_stealth_cmd {
    __u32 enabled; /* Input: 1 to turn stealth mode on, 0 to turn it off */
};

/*
 * The flags GET_INFO would report if stealth mode were off. Asking for these
 * reveals nothing a root caller does not already know, and ksud needs them:
 * whether the module was late-loaded decides which path module mounting takes.
 */
struct ksu_get_internal_flags_cmd {
    __u32 flags; /* Output: KSU_GET_INFO_FLAG_* bits, stealth not applied */
};

static const __u8 KSU_UMOUNT_WIPE = 0; /* ignore everything and wipe list */
static const __u8 KSU_UMOUNT_ADD = 1; /* add entry (path + flags) */
static const __u8 KSU_UMOUNT_DEL = 2; /* delete entry, strcmp */

/* IOCTL command definitions */
static const __u32 KSU_IOCTL_GRANT_ROOT = _IOC(_IOC_NONE, 'K', 1, 0);
static const __u32 KSU_IOCTL_GET_INFO = _IOR('K', 2, struct ksu_get_info_cmd);
/* deprecated */
static const __u32 KSU_IOCTL_GET_INFO_LEGACY = _IOC(_IOC_READ, 'K', 2, 0);
static const __u32 KSU_IOCTL_REPORT_EVENT = _IOC(_IOC_WRITE, 'K', 3, 0);
static const __u32 KSU_IOCTL_SET_SEPOLICY = _IOC(_IOC_READ | _IOC_WRITE, 'K', 4, 0);
static const __u32 KSU_IOCTL_CHECK_SAFEMODE = _IOC(_IOC_READ, 'K', 5, 0);
/* deprecated */
static const __u32 KSU_IOCTL_GET_ALLOW_LIST = _IOC(_IOC_READ | _IOC_WRITE, 'K', 6, 0);
/* deprecated */
static const __u32 KSU_IOCTL_GET_DENY_LIST = _IOC(_IOC_READ | _IOC_WRITE, 'K', 7, 0);
static const __u32 KSU_IOCTL_NEW_GET_ALLOW_LIST = _IOWR('K', 6, struct ksu_new_get_allow_list_cmd);
static const __u32 KSU_IOCTL_NEW_GET_DENY_LIST = _IOWR('K', 7, struct ksu_new_get_allow_list_cmd);
static const __u32 KSU_IOCTL_UID_GRANTED_ROOT = _IOC(_IOC_READ | _IOC_WRITE, 'K', 8, 0);
static const __u32 KSU_IOCTL_UID_SHOULD_UMOUNT = _IOC(_IOC_READ | _IOC_WRITE, 'K', 9, 0);
static const __u32 KSU_IOCTL_GET_MANAGER_APPID = _IOC(_IOC_READ, 'K', 10, 0);
static const __u32 KSU_IOCTL_GET_APP_PROFILE = _IOC(_IOC_READ | _IOC_WRITE, 'K', 11, 0);
static const __u32 KSU_IOCTL_SET_APP_PROFILE = _IOC(_IOC_WRITE, 'K', 12, 0);
static const __u32 KSU_IOCTL_GET_FEATURE = _IOC(_IOC_READ | _IOC_WRITE, 'K', 13, 0);
static const __u32 KSU_IOCTL_SET_FEATURE = _IOC(_IOC_WRITE, 'K', 14, 0);
static const __u32 KSU_IOCTL_GET_WRAPPER_FD = _IOC(_IOC_WRITE, 'K', 15, 0);
static const __u32 KSU_IOCTL_MANAGE_MARK = _IOC(_IOC_READ | _IOC_WRITE, 'K', 16, 0);
static const __u32 KSU_IOCTL_NUKE_EXT4_SYSFS = _IOC(_IOC_WRITE, 'K', 17, 0);
static const __u32 KSU_IOCTL_ADD_TRY_UMOUNT = _IOC(_IOC_WRITE, 'K', 18, 0);
static const __u32 KSU_IOCTL_SET_INIT_PGRP = _IO('K', 19);
static const __u32 KSU_IOCTL_GET_SULOG_FD = _IOW('K', 20, struct ksu_get_sulog_fd_cmd);
static const __u32 KSU_IOCTL_DISABLE_ESCAPE_TO_ROOT = _IO('K', 21);
static const __u32 KSU_IOCTL_LOOKUP_SYMBOLS = _IOW('K', 22, struct ksu_lookup_symbols_cmd);
/* 23 号原本空着（24 之后留给下面的隐身模式），正好给 fastbootd 救援用。 */
static const __u32 KSU_IOCTL_CHECK_FASTBOOTD = _IOC(_IOC_READ, 'K', 23, 0);
// DikSU 私有命令统一从 nr 26 起连续编号；nr 25 留给上游 UAPI 7 的
// KSU_IOCTL_GET_UID_POLICY_EVENT_FD，不能占用。
static const __u32 KSU_IOCTL_GET_STEALTH = _IOR('K', 26, struct ksu_get_stealth_cmd);
static const __u32 KSU_IOCTL_SET_STEALTH = _IOW('K', 27, struct ksu_set_stealth_cmd);
static const __u32 KSU_IOCTL_GET_INTERNAL_FLAGS = _IOR('K', 28, struct ksu_get_internal_flags_cmd);

/* UTS 视图：读/写 uname(2) 的伪装配置 */
static const __u32 KSU_IOCTL_GET_UTS_CONFIG = _IOR('K', 29, struct ksu_uts_config);
static const __u32 KSU_IOCTL_SET_UTS_CONFIG = _IOW('K', 30, struct ksu_uts_config);

/* 网络隔离：按 uid 拒绝对外 connect(2) */
static const __u32 KSU_IOCTL_GET_NETISOLATE = _IOR('K', 31, struct ksu_netisolate_config);
static const __u32 KSU_IOCTL_SET_NETISOLATE = _IOW('K', 32, struct ksu_netisolate_config);

/*
 * 动态管理器签名：编译期内置一份签名之外，允许运行期再登记若干份。
 *
 * 用途：用户自己重签名了管理器（换密钥、换包名）之后，内核只认编译期那份，
 * 管理器就再也拿不到 root —— 表现为「管理器失联」。这里让 ksud 能把新的
 * (证书长度, 证书 sha256) 推给内核，内核在扫描 /data/app 时一并认。
 *
 * 安全边界（重要）：
 * - 入口是 ksud 子命令，而 ksud 需要 root。所以这个接口**不是**提权面：
 *   能调用它的人本来就已经是 root。
 * - 但它确实扩大了「谁被信任」的范围：加进来的签名会获得管理器全部权力
 *   （读写 /data/adb、管模块、下发 su 授权）。所以表里每一条都必须能被
 *   用户看见和撤销，不能有隐藏项。
 * - 编译期内置的那份永远有效，且**不可被删除** —— 否则用户误操作就能把
 *   自己锁死，只能重刷内核模块。
 */
#define KSU_DYNAMIC_MANAGER_MAX_SIGNS 8
#define KSU_DYNAMIC_MANAGER_CERT_MAX 1024

struct ksu_dynamic_manager_sign {
    __u32 size; /* Input: 证书字节长度（1..KSU_DYNAMIC_MANAGER_CERT_MAX） */
    __u32 reserved; /* Input: 必须为 0 */
    __u8 sha256[32]; /* Input: 证书的 sha256 */
};

/*
 * 整体替换语义：内核里那份动态表被换成这次传来的集合。
 * 用「替换」而不是「追加」是为了让调用方天然具备撤销能力 ——
 * 用户删掉一条，重推一次即可，不需要另一套删除接口。
 */
struct ksu_set_dynamic_managers_cmd {
    __u32 count; /* Input: signs 里的条目数（0..KSU_DYNAMIC_MANAGER_MAX_SIGNS） */
    __u32 reserved; /* Input: 必须为 0 */
    __aligned_u64 signs; /* Input: struct ksu_dynamic_manager_sign 数组的用户态地址 */
};

/* 一条已登记的动态签名，用于回读。 */
struct ksu_dynamic_manager_entry {
    __u32 size;
    __u32 reserved;
    __u8 sha256[32];
};

struct ksu_get_dynamic_managers_cmd {
    __u32 count; /* Input: entries 容量；Output: 实际写入条数 */
    __u32 total_count; /* Output: 当前表里总条数（可能大于 count） */
    __aligned_u64 entries; /* Output: struct ksu_dynamic_manager_entry 数组 */
};

/*
 * DikSU：内核编译时采用的 syscall hook 机制。
 * 旧内核没有这条命令，管理器调用失败后会退回日志/符号探测。
 */
struct ksu_hook_type_cmd {
    char hook_type[32]; /* Output: "Tracepoint Syscall Redirect" 或 "Syscall Table Patch" */
};

/* CPU identity spoof: write one CPU's MIDR and (for CPU 0) global timing/hwcap data. */
struct ksu_spoof_cpu_cmd {
    __u32 cpu_index;
    __u32 midr;
    __u32 bogomips;
    __u32 reserved;
    __aligned_u64 hwcap;
    __aligned_u64 hwcap2;
};

static const __u32 KSU_VERSION_SPOOF_IO_GET = 0;
static const __u32 KSU_VERSION_SPOOF_IO_SET = 1;
static const __u32 KSU_VERSION_SPOOF_IO_RESET = 2;
static const __u32 KSU_VERSION_SPOOF_WORKING_VERSION = (1U << 0);
static const __u32 KSU_VERSION_SPOOF_UAPI_VERSION = (1U << 1);

struct ksu_version_spoof_cmd {
    __u32 op; /* Input: KSU_VERSION_SPOOF_IO_* */
    __u32 mask; /* Input/Output: KSU_VERSION_SPOOF_* bits */
    __u32 working_version;
    __u32 uapi_version;
    __u32 default_working_version; /* Output for GET */
    __u32 default_uapi_version; /* Output for GET */
};

#define KSU_APP_COMPAT_MAX 64

/* Per-app KernelSU version compatibility override. op 0 = set, 1 = delete, 2 = clear. */
struct ksu_app_compat_cmd {
    __u32 op;
    __u32 appid;
    __u32 version;
    __u32 uapi_version;
    char package[KSU_MAX_PACKAGE_NAME];
};

static const __u32 KSU_IOCTL_SET_DYNAMIC_MANAGERS = _IOW('K', 33, struct ksu_set_dynamic_managers_cmd);
static const __u32 KSU_IOCTL_GET_DYNAMIC_MANAGERS = _IOWR('K', 34, struct ksu_get_dynamic_managers_cmd);
static const __u32 KSU_IOCTL_HOOK_TYPE = _IOR('K', 35, struct ksu_hook_type_cmd);
static const __u32 KSU_IOCTL_SPOOF_CPU = _IOW('K', 36, struct ksu_spoof_cpu_cmd);
static const __u32 KSU_IOCTL_VERSION_SPOOF = _IOWR('K', 37, struct ksu_version_spoof_cmd);
static const __u32 KSU_IOCTL_APP_COMPAT = _IOW('K', 38, struct ksu_app_compat_cmd);
/* 标准 UAPI 7：snapshot 在 nr24，event fd 在 nr25，与上游逐字一致。 */
static const __u32 KSU_IOCTL_GET_UID_POLICY_SNAPSHOT = _IOWR('K', 24, struct ksu_get_uid_policy_snapshot_cmd);
static const __u32 KSU_IOCTL_GET_UID_POLICY_EVENT_FD = _IOW('K', 25, struct ksu_get_uid_policy_event_fd_cmd);

#endif
