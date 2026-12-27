#ifndef __KSU_FEATURE_CPU_SPOOF_H
#define __KSU_FEATURE_CPU_SPOOF_H

#include <linux/types.h>
#include "uapi/supercall.h"

int ksu_spoof_cpu(const struct ksu_spoof_cpu_cmd *cmd);

#endif
