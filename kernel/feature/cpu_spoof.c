// SPDX-License-Identifier: GPL-2.0
/*
 * CPU identity spoof: rewrite one CPU's MIDR and, for CPU 0, the global
 * BogoMIPS/hwcap/vDSO clock data. Adapted from SukiSU-Nova's cpu_spoof
 * extension. The write is intentionally one-shot: it is not persisted in
 * kernel memory and is lost when the module is unloaded.
 */
#include <linux/kernel.h>
#include <linux/types.h>
#include <linux/bitops.h>
#include <linux/printk.h>
#include <linux/cpumask.h>
#include <linux/percpu.h>
#include <linux/jiffies.h>
#include <linux/delay.h>
#include <linux/clocksource.h>
#include <linux/errno.h>
#include <linux/uaccess.h>
#include <linux/version.h>

#include "feature/cpu_spoof.h"
#include "infra/symbol_resolver.h"
#include "klog.h" // IWYU pragma: keep

#if defined(CONFIG_ARM64) || defined(__aarch64__)
#include <asm/cpu.h>
#include <asm/cputype.h>
#include <asm/cpufeature.h>
#include <vdso/datapage.h>
#include <vdso/clocksource.h>

#ifndef MIDR_PARTNUM_SHIFT
#define MIDR_PARTNUM_SHIFT 4
#endif

#ifndef MIDR_PARTNUM_MASK
#define MIDR_PARTNUM_MASK (0xfff << MIDR_PARTNUM_SHIFT)
#endif

#ifndef MIDR_PARTNUM
#define MIDR_PARTNUM(midr) (((midr) & MIDR_PARTNUM_MASK) >> MIDR_PARTNUM_SHIFT)
#endif

#ifndef ARM_CPU_PART_NEOVERSE_N1
#define ARM_CPU_PART_NEOVERSE_N1 0xd0c
#endif

#ifndef ARM_CPU_PART_CORTEX_A76
#define ARM_CPU_PART_CORTEX_A76 0xd0b
#endif

#ifndef QCOM_CPU_PART_KRYO_4XX_GOLD
#define QCOM_CPU_PART_KRYO_4XX_GOLD 0x804
#endif

#ifndef CS_HRES_COARSE
#define CS_HRES_COARSE 0
#endif

#ifndef CS_RAW
#define CS_RAW 1
#endif

#ifndef VDSO_CLOCKMODE_ARCHTIMER
#define VDSO_CLOCKMODE_ARCHTIMER 1
#endif

#ifndef ARM64_WORKAROUND_1418040
#define ARM64_WORKAROUND_1418040 37
#endif
#endif

int ksu_spoof_cpu(const struct ksu_spoof_cpu_cmd *cmd)
{
    int missing = 0;

    if (!cmd || cmd->reserved != 0)
        return -EINVAL;

    if (cmd->cpu_index >= num_possible_cpus()) {
        pr_warn("ksu: spoof_cpu out-of-bounds cpu_index %u\n", cmd->cpu_index);
        return -EINVAL;
    }

#if defined(CONFIG_ARM64) || defined(__aarch64__)
    {
        unsigned long cpu_data_base = find_kernel_symbol_exact("cpu_data");
        if (cpu_data_base) {
            struct cpuinfo_arm64 *info =
                per_cpu_ptr((struct cpuinfo_arm64 *)cpu_data_base, cmd->cpu_index);
            if (info)
                info->reg_midr = cmd->midr;
            else
                missing++;
        } else {
            pr_warn("ksu: spoof_cpu failed to resolve 'cpu_data'\n");
            missing++;
        }
    }

    if (cmd->cpu_index == 0) {
        unsigned long *lpj = (unsigned long *)find_kernel_symbol_exact("loops_per_jiffy");
        if (lpj)
            *lpj = ((unsigned long)cmd->bogomips * 500000) / (100 * HZ);
        else {
            pr_warn("ksu: spoof_cpu failed to resolve 'loops_per_jiffy'\n");
            missing++;
        }

        unsigned long *elf_hwcap_bitmap =
            (unsigned long *)find_kernel_symbol_exact("elf_hwcap");
        if (elf_hwcap_bitmap) {
            elf_hwcap_bitmap[0] = cmd->hwcap;
            elf_hwcap_bitmap[1] = cmd->hwcap2;
        } else {
            pr_warn("ksu: spoof_cpu failed to resolve 'elf_hwcap'\n");
            missing++;
        }

        {
            unsigned int part = MIDR_PARTNUM(cmd->midr);
            if (part != ARM_CPU_PART_NEOVERSE_N1 &&
                part != ARM_CPU_PART_CORTEX_A76 &&
                part != QCOM_CPU_PART_KRYO_4XX_GOLD) {
#if LINUX_VERSION_CODE >= KERNEL_VERSION(6, 18, 0)
                struct vdso_time_data **vdso_time_data_ptr =
                    (struct vdso_time_data **)find_kernel_symbol_exact("vdso_time_data");
                if (!vdso_time_data_ptr)
                    vdso_time_data_ptr = (struct vdso_time_data **)find_kernel_symbol_exact(
                        "_vdso_time_data");
                if (!vdso_time_data_ptr)
                    vdso_time_data_ptr =
                        (struct vdso_time_data **)find_kernel_symbol_exact("vdso_data");
                if (vdso_time_data_ptr && *vdso_time_data_ptr) {
                    struct vdso_time_data *vdso = *vdso_time_data_ptr;
                    vdso->clock_data[CS_HRES_COARSE].clock_mode = VDSO_CLOCKMODE_ARCHTIMER;
                    vdso->clock_data[CS_RAW].clock_mode = VDSO_CLOCKMODE_ARCHTIMER;
                } else {
                    pr_warn("ksu: spoof_cpu failed to resolve vDSO time data\n");
                    missing++;
                }
#else
                struct vdso_data **vdso_data_ptr =
                    (struct vdso_data **)find_kernel_symbol_exact("vdso_data");
                if (vdso_data_ptr && *vdso_data_ptr) {
                    struct vdso_data *vdso = *vdso_data_ptr;
                    vdso[CS_HRES_COARSE].clock_mode = VDSO_CLOCKMODE_ARCHTIMER;
                    vdso[CS_RAW].clock_mode = VDSO_CLOCKMODE_ARCHTIMER;
                } else {
                    pr_warn("ksu: spoof_cpu failed to resolve 'vdso_data'\n");
                    missing++;
                }
#endif
                {
                    struct clocksource **curr_cs_ptr =
                        (struct clocksource **)find_kernel_symbol_exact("curr_clocksource");
                    if (curr_cs_ptr && *curr_cs_ptr)
                        (*curr_cs_ptr)->vdso_clock_mode = VDSO_CLOCKMODE_ARCHTIMER;
                    else {
                        pr_warn("ksu: spoof_cpu failed to resolve 'curr_clocksource'\n");
                        missing++;
                    }
                }
                {
                    enum vdso_clock_mode *vd_default =
                        (enum vdso_clock_mode *)find_kernel_symbol_exact("vdso_default");
                    if (vd_default)
                        *vd_default = VDSO_CLOCKMODE_ARCHTIMER;
                    else {
                        pr_warn("ksu: spoof_cpu failed to resolve 'vdso_default'\n");
                        missing++;
                    }
                }
                {
                    unsigned long *caps =
                        (unsigned long *)find_kernel_symbol_exact("cpu_hwcaps");
                    if (!caps)
                        caps = (unsigned long *)find_kernel_symbol_exact("system_cpucaps");
                    if (caps)
                        clear_bit(ARM64_WORKAROUND_1418040, caps);
                    else {
                        pr_warn("ksu: spoof_cpu failed to resolve 'cpu_hwcaps' / 'system_cpucaps'\n");
                        missing++;
                    }
                }
            }
        }
    }

    if (missing) {
        pr_warn("ksu: spoof_cpu for cpu %u incomplete (%d symbol(s) unresolved)\n",
                cmd->cpu_index, missing);
        return -ENXIO;
    }

    pr_info("ksu: CPU %u identity spoofed (MIDR: 0x%08x)\n", cmd->cpu_index, cmd->midr);
    return 0;
#else
    return -EOPNOTSUPP;
#endif
}
