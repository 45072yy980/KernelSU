#ifndef __KSU_FEATURE_VERSION_SPOOF_H
#define __KSU_FEATURE_VERSION_SPOOF_H

#include <linux/types.h>
#include "uapi/supercall.h"

int ksu_version_spoof_ioctl(struct ksu_version_spoof_cmd *cmd);
int ksu_app_compat_ioctl(struct ksu_app_compat_cmd *cmd);
void ksu_version_spoof_apply_info(uid_t uid, struct ksu_get_info_cmd *cmd);
void ksu_version_spoof_apply_info_legacy(uid_t uid, struct ksu_get_info_legacy_cmd *cmd);

#endif
