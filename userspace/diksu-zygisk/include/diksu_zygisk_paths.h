/* DikSU built-in Zygisk engine: shared engine/runtime paths.
 * Derived from FinaSU's FolkZygisk, which is derived from ReZygisk.
 * Upstream copyright and license notices remain in LICENSE/NOTICE/UPSTREAM.md.
 */
#ifndef DIKSU_ZYGISK_PATHS_H
#define DIKSU_ZYGISK_PATHS_H

/* The active engine is a symlink into the content-addressed version directory,
 * so switching versions never replaces a binary a running daemon still maps. */
#define DIKSU_ZYGISK_ENGINE_DIR "/data/adb/ksu/bin/diksu-zygisk"
#define DIKSU_ZYGISK_RUNTIME_DIR "/data/adb/ksu/.zygisk"
#define DIKSU_ZYGISK_STATE_FILE DIKSU_ZYGISK_RUNTIME_DIR "/state.json"
#define DIKSU_ZYGISK_MONITOR_LOCK DIKSU_ZYGISK_RUNTIME_DIR "/monitor.lock"
#define DIKSU_ZYGISK_DAEMON_BASE DIKSU_ZYGISK_ENGINE_DIR "/bin/zygiskd"
#define DIKSU_ZYGISK_TRACER_BASE DIKSU_ZYGISK_ENGINE_DIR "/bin/zygisk-ptrace"

#endif
