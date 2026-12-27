// SPDX-License-Identifier: GPL-2.0
/*
 * KernelSU version/UAPI spoof plus per-app compatibility overrides.
 *
 * Global overrides affect every GET_INFO caller; per-app entries take
 * precedence for processes whose UID belongs to that appid. Both are
 * deliberately isolated from the kernel's real build constants.
 */
#include <linux/errno.h>
#include <linux/mutex.h>
#include <linux/string.h>

#include "feature/version_spoof.h"
#include "ksu.h"
#include "klog.h" // IWYU pragma: keep
#include "manager/manager_identity.h"

struct version_spoof_state {
    u32 mask;
    u32 working_version;
    u32 uapi_version;
};

struct app_compat_entry {
    u32 appid;
    u32 version;
    u32 uapi_version;
    char package[KSU_MAX_PACKAGE_NAME];
};

static DEFINE_MUTEX(version_spoof_lock);
static struct version_spoof_state version_spoof;
static struct app_compat_entry app_compat[KSU_APP_COMPAT_MAX];
static u32 app_compat_count;

static void reset_global_locked(void)
{
    memset(&version_spoof, 0, sizeof(version_spoof));
}

int ksu_version_spoof_ioctl(struct ksu_version_spoof_cmd *cmd)
{
    if (!cmd)
        return -EINVAL;

    if (cmd->op == KSU_VERSION_SPOOF_IO_GET) {
        mutex_lock(&version_spoof_lock);
        cmd->mask = version_spoof.mask;
        cmd->working_version = version_spoof.mask & KSU_VERSION_SPOOF_WORKING_VERSION
                                   ? version_spoof.working_version
                                   : KERNEL_SU_VERSION;
        cmd->uapi_version = version_spoof.mask & KSU_VERSION_SPOOF_UAPI_VERSION
                                ? version_spoof.uapi_version
                                : KERNEL_SU_UAPI_VERSION;
        cmd->default_working_version = KERNEL_SU_VERSION;
        cmd->default_uapi_version = KERNEL_SU_UAPI_VERSION;
        mutex_unlock(&version_spoof_lock);
        return 0;
    }
    if (cmd->op == KSU_VERSION_SPOOF_IO_SET) {
        if (cmd->mask & ~(KSU_VERSION_SPOOF_WORKING_VERSION | KSU_VERSION_SPOOF_UAPI_VERSION))
            return -EINVAL;
        mutex_lock(&version_spoof_lock);
        version_spoof.mask = cmd->mask;
        version_spoof.working_version = cmd->working_version;
        version_spoof.uapi_version = cmd->uapi_version;
        mutex_unlock(&version_spoof_lock);
        return 0;
    }
    if (cmd->op == KSU_VERSION_SPOOF_IO_RESET) {
        mutex_lock(&version_spoof_lock);
        reset_global_locked();
        mutex_unlock(&version_spoof_lock);
        return 0;
    }
    return -EINVAL;
}

static struct app_compat_entry *find_app_compat_locked(u32 appid)
{
    u32 i;

    for (i = 0; i < app_compat_count; i++) {
        if (app_compat[i].appid == appid)
            return &app_compat[i];
    }
    return NULL;
}

int ksu_app_compat_ioctl(struct ksu_app_compat_cmd *cmd)
{
    struct app_compat_entry *entry;
    u32 i;

    if (!cmd || cmd->op > 2)
        return -EINVAL;
    if (cmd->op == 2) {
        mutex_lock(&version_spoof_lock);
        memset(app_compat, 0, sizeof(app_compat));
        app_compat_count = 0;
        mutex_unlock(&version_spoof_lock);
        return 0;
    }
    if (cmd->appid == 0 || cmd->appid >= KSU_PER_USER_RANGE)
        return -EINVAL;
    if (cmd->op == 0 &&
        (cmd->version == 0 && cmd->uapi_version == 0))
        return -EINVAL;
    if (cmd->op == 0 &&
        (cmd->package[0] == '\0' ||
         strnlen(cmd->package, sizeof(cmd->package)) >= sizeof(cmd->package)))
        return -EINVAL;

    mutex_lock(&version_spoof_lock);
    entry = find_app_compat_locked(cmd->appid);
    if (cmd->op == 1) {
        if (entry) {
            u32 index = (u32)(entry - app_compat);
            for (i = index; i + 1 < app_compat_count; i++)
                app_compat[i] = app_compat[i + 1];
            app_compat_count--;
            memset(&app_compat[app_compat_count], 0, sizeof(app_compat[0]));
        }
        mutex_unlock(&version_spoof_lock);
        return 0;
    }

    if (!entry) {
        if (app_compat_count >= KSU_APP_COMPAT_MAX) {
            mutex_unlock(&version_spoof_lock);
            return -ENOSPC;
        }
        entry = &app_compat[app_compat_count++];
    }
    entry->appid = cmd->appid;
    entry->version = cmd->version;
    entry->uapi_version = cmd->uapi_version;
    strscpy(entry->package, cmd->package, sizeof(entry->package));
    mutex_unlock(&version_spoof_lock);
    return 0;
}

static void apply_global_locked(struct ksu_get_info_cmd *cmd)
{
    if (version_spoof.mask & KSU_VERSION_SPOOF_WORKING_VERSION)
        cmd->version = version_spoof.working_version;
    if (version_spoof.mask & KSU_VERSION_SPOOF_UAPI_VERSION)
        cmd->uapi_version = version_spoof.uapi_version;
}

void ksu_version_spoof_apply_info(uid_t uid, struct ksu_get_info_cmd *cmd)
{
    struct app_compat_entry *entry;
    u32 appid = uid % KSU_PER_USER_RANGE;

    /* Manager and ksud need the real version to manage the device. */
    if (uid == 0 || is_uid_manager(uid))
        return;

    mutex_lock(&version_spoof_lock);
    apply_global_locked(cmd);
    entry = find_app_compat_locked(appid);
    if (entry) {
        if (entry->version)
            cmd->version = entry->version;
        if (entry->uapi_version)
            cmd->uapi_version = entry->uapi_version;
    }
    mutex_unlock(&version_spoof_lock);
}

void ksu_version_spoof_apply_info_legacy(uid_t uid, struct ksu_get_info_legacy_cmd *cmd)
{
    struct app_compat_entry *entry;
    u32 appid = uid % KSU_PER_USER_RANGE;

    /* Manager and ksud need the real version to manage the device. */
    if (uid == 0 || is_uid_manager(uid))
        return;

    mutex_lock(&version_spoof_lock);
    if (version_spoof.mask & KSU_VERSION_SPOOF_WORKING_VERSION)
        cmd->version = version_spoof.working_version;
    entry = find_app_compat_locked(appid);
    if (entry && entry->version)
        cmd->version = entry->version;
    mutex_unlock(&version_spoof_lock);
}
