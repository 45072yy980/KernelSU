#ifndef CONSTANTS_H
#define CONSTANTS_H

#include <stdbool.h>
#include <stdint.h>

/* DikSU: engine settings, written by the manager (ksud `zygisk config`).
 * Every value here maps to a real switch in the engine; nothing is a
 * decorative option that does nothing. */
/* The manager writes this file with ksud; the daemon only reads it.
 * Absolute on purpose: zygiskd may run with any cwd. */
#define DIKSU_ZYGISK_CONFIG_PATH "/data/adb/ksu/zygisk.json"

/* Denylist policy. Order matters: the numeric values are what gets written
 * to the config file, so they must stay stable across versions. */
enum DenylistPolicy {
  DENYLIST_DISABLED = 0,      /* ignore the denylist entirely */
  DENYLIST_UNMOUNT_ONLY = 1,  /* revert mounts but still inject */
  DENYLIST_ENFORCED = 2       /* revert mounts AND skip injection */
};

struct di_zygisk_config {
  enum DenylistPolicy denylist_policy;
  bool log_to_kernel;
  bool nonroot_as_denylist;
  /* Load modules from an anonymous memfd instead of their real path.
   * Default on: without it every injected process advertises the module's
   * path under /data/adb/modules in its maps. Off only for debugging, where
   * seeing the real path in maps is useful.
   *
   * (Deliberately not writing the path with a wildcard here: a slash directly
   * followed by an asterisk inside a block comment is a nested-comment
   * warning, and this file builds with -Werror.) */
  bool anonymous_memory;
};

#define PROCESS_NAME_MAX_LEN 256 + 1

#define ZYGOTE_INJECTED LP_SELECT(5, 4)
#define DAEMON_SET_INFO LP_SELECT(7, 6)
#define DAEMON_SET_ERROR_INFO LP_SELECT(9, 8)
/* DikSU: same LP_SELECT pattern as the others — the command id differs per
 * ABI so the monitor can tell which zygote reported. */
#define MODULES_LOADED LP_SELECT(11, 10)

enum DaemonSocketAction {
  ZygoteInjected         = 0,
  GetProcessFlags        = 1,
  GetInfo                = 2,
  ReadModules            = 3,
  RequestCompanionSocket = 4,
  GetModuleDir           = 5,
  ZygoteRestart          = 6,
  UpdateMountNamespace   = 7,
  RemoveModule           = 8,
  /* DikSU: report how many modules actually loaded. Lets the monitor publish
   * a real result instead of only "the library got injected". */
  ModulesLoaded          = 9
};

enum ProcessFlags: uint32_t {
  PROCESS_GRANTED_ROOT = (1u << 0),
  PROCESS_ON_DENYLIST = (1u << 1),
  /* DikSU: must match loader/src/injector/module.h PROCESS_ANON_MEMORY. */
  PROCESS_ANON_MEMORY = (1u << 2),
  PROCESS_KERNEL_OWNS_UMOUNT = (1u << 26),
  PROCESS_IS_MANAGER = (1u << 27),
  PROCESS_ROOT_IS_APATCH = (1u << 28),
  PROCESS_ROOT_IS_KSU = (1u << 29),
  PROCESS_ROOT_IS_MAGISK = (1u << 30),
  PROCESS_IS_FIRST_STARTED = (1u << 31)
};

enum RootImplState {
  Supported,
  TooOld,
  Inexistent,
  Abnormal
};

enum MountNamespaceState {
  Clean,
  Mounted
};

#endif /* CONSTANTS_H */
