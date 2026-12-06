#include "util.h"
#include <linux/err.h>
#include <linux/fs.h>
#include <linux/gfp.h>
#include <linux/kernel.h>
#include <linux/limits.h>
#include <linux/slab.h>
#include <linux/version.h>
#ifdef CONFIG_KSU_DEBUG
#include <linux/moduleparam.h>
#endif
#include <crypto/hash.h>
#if LINUX_VERSION_CODE >= KERNEL_VERSION(5, 11, 0)
#include <crypto/sha2.h>
#else
#include <crypto/sha.h>
#endif
#if LINUX_VERSION_CODE >= KERNEL_VERSION(6, 4, 0)
#include <linux/hex.h>
#endif

#include "manager/apk_sign.h"
#include "manager/dynamic_manager.h"

/* 单张证书的最大长度。AOSP 的 v2 签名证书远小于这个数。 */
#define CERT_MAX_LENGTH 1024
#include "uapi/app_profile.h"
#include "klog.h" // IWYU pragma: keep

struct sdesc {
    struct shash_desc shash;
    char ctx[];
};

static struct sdesc *init_sdesc(struct crypto_shash *alg)
{
    struct sdesc *sdesc;
    int size;

    size = sizeof(struct shash_desc) + crypto_shash_descsize(alg);
    sdesc = kzalloc(size, GFP_KERNEL);
    if (!sdesc)
        return ERR_PTR(-ENOMEM);
    sdesc->shash.tfm = alg;
    return sdesc;
}

static int calc_hash(struct crypto_shash *alg, const unsigned char *data, unsigned int datalen, unsigned char *digest)
{
    struct sdesc *sdesc;
    int ret;

    sdesc = init_sdesc(alg);
    if (IS_ERR(sdesc)) {
        pr_info("can't alloc sdesc\n");
        return PTR_ERR(sdesc);
    }

    ret = crypto_shash_digest(&sdesc->shash, data, datalen, digest);
    kfree(sdesc);
    return ret;
}

static int ksu_sha256(const unsigned char *data, unsigned int datalen, unsigned char *digest)
{
    struct crypto_shash *alg;
    char *hash_alg_name = "sha256";
    int ret;

    alg = crypto_alloc_shash(hash_alg_name, 0, 0);
    if (IS_ERR(alg)) {
        pr_info("can't alloc alg %s\n", hash_alg_name);
        return PTR_ERR(alg);
    }
    ret = calc_hash(alg, data, datalen, digest);
    crypto_free_shash(alg);
    return ret;
}

static bool read_exact(struct file *fp, void *buffer, size_t size, loff_t *pos, loff_t end)
{
    if (*pos < 0 || *pos > end || size > (size_t)(end - *pos))
        return false;

    return kernel_read(fp, buffer, size, pos) == (ssize_t)size;
}

static bool read_length_prefixed_end(struct file *fp, loff_t *pos, loff_t container_end, loff_t *value_end)
{
    u32 length;

    if (!read_exact(fp, &length, sizeof(length), pos, container_end))
        return false;
    if (length > INT_MAX || length > (u64)(container_end - *pos))
        return false;

    *value_end = *pos + length;
    return true;
}

/*
 * 从 v2 签名块里把证书和它的 sha256 提取出来。
 *
 * 拆成「提取」和「比对」两步，是因为现在有**两份**信任来源要比对：
 * 编译期内置的那份，以及运行期登记的动态表（见 manager/dynamic_manager.c）。
 * 提取只做一次，比对可以分别进行。
 *
 * 返回 0 表示提取成功，负值为错误码。
 */
static int extract_cert(struct file *fp, loff_t *pos, loff_t block_end, u32 *cert_size, u8 digest[SHA256_DIGEST_SIZE])
{
    loff_t signers_end, signer_end, signed_data_end, digests_end, certificates_end;
    u32 certificate_size;

    // v2 block: signers sequence -> first signer -> signed data -> digests
    if (!read_length_prefixed_end(fp, pos, block_end, &signers_end) ||
        !read_length_prefixed_end(fp, pos, signers_end, &signer_end) ||
        !read_length_prefixed_end(fp, pos, signer_end, &signed_data_end) ||
        !read_length_prefixed_end(fp, pos, signed_data_end, &digests_end))
        return -EINVAL;

    *pos = digests_end;
    if (!read_length_prefixed_end(fp, pos, signed_data_end, &certificates_end) ||
        !read_exact(fp, &certificate_size, sizeof(certificate_size), pos, certificates_end))
        return -EINVAL;

    if (certificate_size > INT_MAX || certificate_size > (u64)(certificates_end - *pos))
        return -EINVAL;

    if (certificate_size > CERT_MAX_LENGTH) {
        pr_info("cert length overlimit\n");
        return -E2BIG;
    }

    char cert[CERT_MAX_LENGTH];
    if (!read_exact(fp, cert, certificate_size, pos, certificates_end))
        return -EINVAL;

    if (ksu_sha256(cert, certificate_size, digest)) {
        pr_info("sha256 error\n");
        return -EIO;
    }

    *cert_size = certificate_size;
    return 0;
}

static bool check_block(struct file *fp, loff_t *pos, loff_t block_end, unsigned expected_size,
                        const char *expected_sha256)
{
    u32 certificate_size = 0;
    u8 digest[SHA256_DIGEST_SIZE];

    if (extract_cert(fp, pos, block_end, &certificate_size, digest) != 0)
        return false;

    /*
     * 先比编译期内置的那份。长度不一致就说明不是同一个密钥 ——
     * 这是原有行为，保留它可以让常见路径（正版管理器）最快返回，
     * 也避免为每个无关 APK 都打一行 sha256 日志。
     */
    if (certificate_size == expected_size) {
        char hash_str[SHA256_DIGEST_SIZE * 2 + 1];
        hash_str[SHA256_DIGEST_SIZE * 2] = '\0';
        bin2hex(hash_str, digest, SHA256_DIGEST_SIZE);
        pr_info("sha256: %s, expected: %s\n", hash_str, expected_sha256);
        if (strcmp(expected_sha256, hash_str) == 0)
            return true;
    }

    /*
     * 再查动态表。这里**不**要求长度等于 expected_size：
     * 用户重签名之后的证书长度本来就可能不同。
     *
     * 只有表非空时才走这一步，表空（绝大多数设备）时直接返回 false，
     * 不为扫描路径增加任何开销。
     */
    if (ksu_dynamic_manager_matches(certificate_size, digest)) {
        pr_info("sha256 matched dynamic manager table (size=%u)\n", certificate_size);
        return true;
    }

    return false;
}

static __always_inline bool check_v2_signature(char *path, unsigned expected_size, const char *expected_sha256)
{
    unsigned char buffer[0x10] = { 0 };
    u32 cd_offset, cd_size;
    u32 zip64_locator_magic;
    u64 size_of_block, size_of_block_at_head;

    loff_t pos, pairs_end, file_size, eocd_offset;

    bool v2_signing_valid = false;
    int v2_signing_blocks = 0;

    int i;
    struct file *fp = ksu_filp_open_nonotify(path, O_RDONLY | O_NOATIME);
    if (IS_ERR(fp)) {
        pr_err("open %s error.\n", path);
        return false;
    }

    file_size = generic_file_llseek(fp, 0, SEEK_END);
    if (file_size < 0)
        goto clean;

    // https://en.wikipedia.org/wiki/Zip_(file_format)#End_of_central_directory_record_(EOCD)
    for (i = 0;; ++i) {
        unsigned short comment_size;
        u32 magic;
        pos = file_size - i - 2;
        if (!read_exact(fp, &comment_size, sizeof(comment_size), &pos, file_size))
            goto clean;
        if (comment_size == i) {
            pos -= 22;
            if (!read_exact(fp, &magic, sizeof(magic), &pos, file_size))
                goto clean;
            if (magic == 0x06054b50) {
                eocd_offset = pos - sizeof(magic);
                break;
            }
        }
        if (i == 0xffff) {
            pr_info("error: cannot find eocd\n");
            goto clean;
        }
    }

    // reject ZIP64 before looking for a signing block
    if (eocd_offset >= 20) {
        pos = eocd_offset - 20;
        if (!read_exact(fp, &zip64_locator_magic, sizeof(zip64_locator_magic), &pos, file_size))
            goto clean;
        if (zip64_locator_magic == 0x07064b50)
            goto clean;
    }

    pos = eocd_offset + 12;
    // size of central directory
    if (!read_exact(fp, &cd_size, sizeof(cd_size), &pos, file_size))
        goto clean;
    // offset of central directory
    if (!read_exact(fp, &cd_offset, sizeof(cd_offset), &pos, file_size))
        goto clean;
    if ((u64)cd_offset > (u64)eocd_offset || (u64)cd_size != (u64)eocd_offset - cd_offset)
        goto clean;
    if (cd_offset < 0x20)
        goto clean;

    pairs_end = (loff_t)cd_offset - 0x18;
    pos = pairs_end;

    if (!read_exact(fp, &size_of_block, sizeof(size_of_block), &pos, cd_offset))
        goto clean;
    if (!read_exact(fp, buffer, sizeof(buffer), &pos, cd_offset))
        goto clean;
    if (memcmp((char *)buffer, "APK Sig Block 42", sizeof(buffer)))
        goto clean;

    if (size_of_block < 0x18 || size_of_block > INT_MAX - 0x8 || size_of_block > (u64)cd_offset - 0x8)
        goto clean;

    pos = (loff_t)cd_offset - (loff_t)size_of_block - 0x8;
    if (!read_exact(fp, &size_of_block_at_head, sizeof(size_of_block_at_head), &pos, pairs_end))
        goto clean;
    if (size_of_block_at_head != size_of_block)
        goto clean;

    // Scan every length-prefixed pair, matching AOSP's signing block parser
    // Each valid pair consumes an 8-byte length plus at least a 4-byte ID, so
    // malformed entries fail below instead of spinning in place.
    while (pos < pairs_end) {
        uint32_t id;
        u64 size_of_pair;
        loff_t pair_end;

        if (!read_exact(fp, &size_of_pair, sizeof(size_of_pair), &pos, pairs_end))
            goto invalid;
        if (size_of_pair < sizeof(id) || size_of_pair > INT_MAX || size_of_pair > (u64)(pairs_end - pos))
            goto invalid;

        pair_end = pos + (loff_t)size_of_pair;
        if (!read_exact(fp, &id, sizeof(id), &pos, pair_end))
            goto invalid;

        if (id == 0x7109871au) {
            v2_signing_blocks++;
            v2_signing_valid = check_block(fp, &pos, pair_end, expected_size, expected_sha256);
        } else if (id == 0xf05368c0u || id == 0x1b93ad61u || id == 0x42726577u) {
            /*
             * v3 (0xf05368c0) / v3.1 (0x1b93ad61) / APK verity padding
             * (0x42726577).
             *
             * 这里**不能**因为见到它们就判整个 APK 无效。原来的写法是
             * 「不是 v2 也不是 verity → goto invalid」，但现在的 APK 普遍
             * 同时带 v2 和 v3 块：v3 先出现的话，整个校验会在读到 v2 之前
             * 就被判死，表现为「动态签名表登记了也没用、第三方管理器认不出来」。
             *
             * 我们要的只是 v2 块里的第一张证书；其它块跳过即可。
             * v2 块是否恰好只有一个，由下面的 v2_signing_blocks 检查兜底。
             */
        } else {
            // 真正未知的块仍然拒绝：不能放宽到「什么都认」。
#ifdef CONFIG_KSU_DEBUG
            pr_info("Unexpected signature block id: 0x%08x\n", id);
#endif
            goto invalid;
        }
        pos = pair_end;
    }

    if (v2_signing_blocks != 1) {
#ifdef CONFIG_KSU_DEBUG
        pr_err("Unexpected v2 signature count: %d\n", v2_signing_blocks);
#endif
        v2_signing_valid = false;
    }

    goto clean;

invalid:
    v2_signing_valid = false;
clean:
    filp_close(fp, 0);

    return v2_signing_valid;
}

#ifdef CONFIG_KSU_DEBUG

int ksu_debug_manager_appid = -1;

#include "manager/manager_identity.h"

static int set_expected_size(const char *val, const struct kernel_param *kp)
{
    int rv = param_set_uint(val, kp);
    ksu_set_manager_appid(ksu_debug_manager_appid);
    pr_info("ksu_manager_appid set to %d\n", ksu_debug_manager_appid);
    return rv;
}

static struct kernel_param_ops expected_size_ops = {
    .set = set_expected_size,
    .get = param_get_uint,
};

module_param_cb(ksu_debug_manager_appid, &expected_size_ops, &ksu_debug_manager_appid, S_IRUSR | S_IWUSR);

#endif

// /data/app/XXXXX/<PACKAGE_NAME>-YYY, which contains base.apk
int get_pkg_from_apk_dir_path(char *pkg, const char *path)
{
    int len = strlen(path);
    if (len >= KSU_MAX_PACKAGE_NAME || len < 1)
        return -1;

    const char *last_slash = strrchr(path, '/');
    if (!last_slash)
        return -1;

    const char *last_hyphen = strchr(last_slash, '-');
    if (!last_hyphen)
        return -1;

    int pkg_len = last_hyphen - last_slash - 1;
    if (pkg_len >= KSU_MAX_PACKAGE_NAME || pkg_len <= 0)
        return -1;

    // Copying the package name
    memcpy(pkg, last_slash + 1, pkg_len);
    pkg[pkg_len] = '\0';

    return 0;
}

bool is_manager_apk(char *path)
{
    return check_v2_signature(path, EXPECTED_SIZE, EXPECTED_HASH);
}
