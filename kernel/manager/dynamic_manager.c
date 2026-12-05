/*
 * 动态管理器签名表 —— 实现。
 *
 * 设计取舍写在头文件里，这里只说并发与内存。
 *
 * 并发：读侧在 APK 扫描路径上（throne_tracker），写侧在 ioctl 上。读侧可能
 * 被很多进程同时触发，写侧极少。用 mutex 保护整张表，读侧持锁期间只做
 * memcmp 级别的比较，不做文件 IO —— 单次比较 8 条以内，代价可忽略。
 *
 * 内存：表用 kcalloc 一次分配，写入时**先建新表、再换指针、最后释放旧表**。
 * 这样任何时刻读侧看到的都是一张完整的表，不会读到「删了一半」的状态。
 * 换表期间持锁，因此不需要 RCU；读侧持锁时间极短，不会成为瓶颈。
 */

#include <linux/compiler.h>
#include <linux/errno.h>
#include <linux/kernel.h>
#include <linux/mutex.h>
#include <linux/slab.h>
#include <linux/string.h>

#include "manager/dynamic_manager.h"
#include "klog.h" // IWYU pragma: keep

struct ksu_dynamic_table {
    u32 count;
    struct ksu_dynamic_manager_sign signs[];
};

/* 当前表。NULL 表示「没有动态签名」—— 与「表为空」等价，省一次分配。 */
static struct ksu_dynamic_table *ksu_dynamic_table;
static DEFINE_MUTEX(ksu_dynamic_lock);

bool ksu_dynamic_manager_matches(u32 size, const u8 *sha256)
{
    bool hit = false;

    if (!sha256)
        return false;

    /*
     * 无锁快速路径：绝大多数设备根本没登记过动态签名，表是 NULL。
     * 用 READ_ONCE 读一次指针就能跳过整个比对 —— 扫描 /data/app 时
     * 会对每个 APK 调到这里，不值得为「表为空」付一次 mutex。
     *
     * 这个判断是保守的：如果恰好有人在此时把表从 NULL 换成非 NULL，
     * 这一次调用会返回 false（漏认一次），但不会误认。下一次扫描就正常了。
     */
    if (!READ_ONCE(ksu_dynamic_table))
        return false;

    mutex_lock(&ksu_dynamic_lock);
    if (ksu_dynamic_table) {
        u32 i;
        for (i = 0; i < ksu_dynamic_table->count; i++) {
            const struct ksu_dynamic_manager_sign *entry = &ksu_dynamic_table->signs[i];
            if (entry->size == size && memcmp(entry->sha256, sha256, 32) == 0) {
                hit = true;
                break;
            }
        }
    }
    mutex_unlock(&ksu_dynamic_lock);

    return hit;
}

int ksu_dynamic_manager_set(const struct ksu_dynamic_manager_sign *signs, u32 count)
{
    struct ksu_dynamic_table *fresh = NULL;
    struct ksu_dynamic_table *old;
    u32 i;

    if (count > KSU_DYNAMIC_MANAGER_MAX_SIGNS)
        return -EINVAL;

    if (count > 0) {
        if (!signs)
            return -EINVAL;

        fresh = kcalloc(1, struct_size(fresh, signs, count), GFP_KERNEL);
        if (!fresh)
            return -ENOMEM;

        for (i = 0; i < count; i++) {
            /*
             * 逐条校验。任何一条不合法就整体拒绝 —— 不做「跳过坏的、
             * 收下好的」：那会让调用方以为全部生效，实际少了条目。
             */
            if (signs[i].size == 0 || signs[i].size > KSU_DYNAMIC_MANAGER_CERT_MAX) {
                kfree(fresh);
                return -EINVAL;
            }
            if (signs[i].reserved != 0) {
                kfree(fresh);
                return -EINVAL;
            }
            fresh->signs[i].size = signs[i].size;
            fresh->signs[i].reserved = 0;
            memcpy(fresh->signs[i].sha256, signs[i].sha256, 32);
        }
        fresh->count = count;
    }

    mutex_lock(&ksu_dynamic_lock);
    old = ksu_dynamic_table;
    ksu_dynamic_table = fresh;
    mutex_unlock(&ksu_dynamic_lock);

    kfree(old);

    pr_info("dynamic_manager: table replaced with %u entr%s\n", count, count == 1 ? "y" : "ies");
    return 0;
}

int ksu_dynamic_manager_get(struct ksu_dynamic_manager_entry *entries, u32 capacity, u32 *total)
{
    u32 i;
    u32 written = 0;

    mutex_lock(&ksu_dynamic_lock);
    if (total)
        *total = ksu_dynamic_table ? ksu_dynamic_table->count : 0;
    if (entries && ksu_dynamic_table) {
        u32 limit = min(capacity, ksu_dynamic_table->count);
        for (i = 0; i < limit; i++) {
            entries[i].size = ksu_dynamic_table->signs[i].size;
            entries[i].reserved = 0;
            memcpy(entries[i].sha256, ksu_dynamic_table->signs[i].sha256, 32);
            written++;
        }
    }
    mutex_unlock(&ksu_dynamic_lock);

    return (int)written;
}

void ksu_dynamic_manager_init(void)
{
    mutex_lock(&ksu_dynamic_lock);
    ksu_dynamic_table = NULL;
    mutex_unlock(&ksu_dynamic_lock);
}

void ksu_dynamic_manager_exit(void)
{
    struct ksu_dynamic_table *old;

    mutex_lock(&ksu_dynamic_lock);
    old = ksu_dynamic_table;
    ksu_dynamic_table = NULL;
    mutex_unlock(&ksu_dynamic_lock);

    kfree(old);
}
