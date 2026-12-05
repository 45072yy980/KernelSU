/*
 * 动态管理器签名表。
 *
 * 背景：`is_manager_apk()` 原本只比对编译期内置的那一份签名
 * （Kbuild 里的 KSU_EXPECTED_SIZE / KSU_EXPECTED_HASH）。用户重签名管理器
 * 之后内核就认不出来了，表现为「管理器失联」。
 *
 * 这里维护一张运行期可写的附加表：内核在扫描 /data/app 时，先比对编译期
 * 那份，再逐条比对这张表。
 *
 * 安全模型：
 * - 写入入口是 ksud 的 ioctl，需要 root。所以它不是提权面 —— 能调用的人
 *   本来就已经是 root。
 * - 但它确实扩大了「谁被信任」的范围。因此：
 *   * 表有上限（KSU_DYNAMIC_MANAGER_MAX_SIGNS），不会无界增长；
 *   * 每次写入都是**整体替换**，调用方天然具备撤销能力；
 *   * 编译期那份不在这张表里，也不可被删除 —— 否则误操作会把自己锁死。
 *
 * 并发：读侧（扫描 /data/app）与写侧（ioctl）用 seqlock 式的「版本号 +
 * 快照」方式解耦。读侧只在持锁时拷贝一份快照出来比对，不做长时间持锁。
 */

#ifndef __KSU_H_DYNAMIC_MANAGER
#define __KSU_H_DYNAMIC_MANAGER

#include <linux/types.h>

#include "uapi/supercall.h"

/*
 * 判断一份证书是否命中动态表。
 *
 * @size   证书字节长度
 * @sha256 证书的 sha256（32 字节）
 *
 * 返回 true 表示命中，应当被当作管理器。
 */
bool ksu_dynamic_manager_matches(u32 size, const u8 *sha256);

/*
 * 整体替换动态表。成功返回 0。
 *
 * 调用方必须已确认有 root 权限（由 supercall 分发层负责）。
 */
int ksu_dynamic_manager_set(const struct ksu_dynamic_manager_sign *signs, u32 count);

/*
 * 回读当前动态表。
 *
 * @entries 输出缓冲（可为 NULL，此时只回报总数）
 * @capacity 输出缓冲容量
 * @total   输出：表内总条数
 *
 * 返回实际写入条数，负值为错误码。
 */
int ksu_dynamic_manager_get(struct ksu_dynamic_manager_entry *entries, u32 capacity, u32 *total);

/* 初始化 / 清理。 */
void ksu_dynamic_manager_init(void);
void ksu_dynamic_manager_exit(void);

#endif /* __KSU_H_DYNAMIC_MANAGER */
