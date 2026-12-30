// SPDX-License-Identifier: GPL-3.0-only
// Read-only adapters for the four liberofs translation units in this build.
// Never pass a path or host fd to the library. One invocation owns all state.
#include <jni.h>
#include <errno.h>
#include "erofs/print.h"
#include "erofs/internal.h"

struct erofs_configure cfg = { .c_dbg_lvl = -1 };
void erofs_msg(int level, const char *fmt, ...) { (void)level; (void)fmt; }

struct reader {
    struct erofs_sb_info sb;
    JNIEnv *env;
    jobject input;
    jmethodID read;
    u64 bytes, budget;
    unsigned calls;
    bool packed;
};

static int physical(struct reader *r, void *buf, u64 off, size_t n)
{
    JNIEnv *env = r->env;
    if ((*env)->ExceptionCheck(env) || !n || n > (1u << 20) || n > r->bytes ||
        off > r->bytes - n || n > r->budget || ++r->calls > 4096)
        return -EIO;
    r->budget -= n;
    jbyteArray data = (*env)->CallObjectMethod(env, r->input, r->read, (jlong)off, (jint)n);
    if ((*env)->ExceptionCheck(env) || !data) return -EIO;
    bool ok = (*env)->GetArrayLength(env, data) == (jsize)n;
    if (ok) (*env)->GetByteArrayRegion(env, data, 0, (jsize)n, buf);
    (*env)->DeleteLocalRef(env, data);
    return ok && !(*env)->ExceptionCheck(env) ? 0 : -EIO;
}

ssize_t erofs_dev_read(struct erofs_sb_info *sb, int device, void *buf, u64 pos, size_t len)
{
    if (device) return -EOPNOTSUPP;
    return physical((struct reader *)sb, buf, pos, len);
}

ssize_t erofs_io_pread(struct erofs_vfile *vf, void *buf, size_t len, u64 pos)
{
    if (vf->ops) return vf->ops->pread(vf, buf, len, pos);
    struct erofs_sb_info *sb = container_of(vf, struct erofs_sb_info, bdev);
    int rc = physical((struct reader *)sb, buf, pos, len);
    return rc ? rc : (ssize_t)len;
}

static int slice(struct reader *r, u64 nid, u64 expected, u64 pos, size_t n, void *out)
{
    struct erofs_sb_info *sb = &r->sb;
    u64 meta = (u64)sb->meta_blkaddr << sb->blkszbits;
    if (meta >= r->bytes || nid >= (r->bytes - meta) / 32) return -EINVAL;
    struct erofs_inode inode = { .sbi = sb, .nid = nid };
    int rc = erofs_read_inode_from_disk(&inode);
    if (rc) return rc;
    if (!S_ISREG(inode.i_mode) || (expected && inode.i_size != expected) ||
        n > inode.i_size || pos > inode.i_size - n) return -EINVAL;
    struct erofs_vfile f = {0};
    rc = erofs_iopen(&f, &inode);
    return rc ? rc : erofs_pread(&f, out, n, pos);
}

int erofs_packedfile_read(struct erofs_sb_info *sb, void *buf, erofs_off_t len, erofs_off_t pos)
{
    struct reader *r = (struct reader *)sb;
    if (!sb->packed_nid || r->packed || len > (1u << 20)) return -EIO;
    r->packed = true;
    int rc = slice(r, sb->packed_nid, 0, pos, len, buf);
    r->packed = false;
    return rc;
}

JNIEXPORT jint JNICALL Java_dev_winzie_origindroid_ErofsInput_decode(
        JNIEnv *env, jobject self, jlong bytes, jlong nid, jlong size,
        jlong offset, jbyteArray destination)
{
    if (!destination || bytes < 4096 || bytes > (32LL << 30) || nid < 0 ||
        size <= 0 || size > (32LL << 30) || offset < 0) return -EINVAL;
    jsize len = (*env)->GetArrayLength(env, destination);
    if (len <= 0 || len > (1 << 20) || offset > size - len) return -EINVAL;
    jclass cls = (*env)->GetObjectClass(env, self);
    if (!cls) return -EINVAL;
    jmethodID read = (*env)->GetMethodID(env, cls, "readPhysical", "(JI)[B");
    if (!read) return -EINVAL;
    struct reader r = { .env = env, .input = self, .read = read,
                        .bytes = bytes, .budget = 32u << 20 };
    struct erofs_super_block disk;
    int rc = physical(&r, &disk, EROFS_SUPER_OFFSET, sizeof(disk));
    if (rc) return rc;
    // Only the already validated 4 KiB, single-device, 32-bit layout is used.
    if (le32_to_cpu(disk.magic) != EROFS_SUPER_MAGIC_V1 || disk.blkszbits != 12 ||
        le32_to_cpu(disk.feature_incompat) >= 128 || disk.extra_devices)
        return -EOPNOTSUPP;
    struct erofs_sb_info *sb = &r.sb;
    sb->blkszbits = disk.blkszbits;
    sb->primarydevice_blocks = sb->total_blocks = le32_to_cpu(disk.blocks_lo);
    if (!sb->total_blocks || sb->total_blocks > (r.bytes >> 12)) return -EINVAL;
    r.bytes = sb->total_blocks << 12;
    sb->meta_blkaddr = le32_to_cpu(disk.meta_blkaddr);
    sb->feature_compat = le32_to_cpu(disk.feature_compat);
    sb->feature_incompat = le32_to_cpu(disk.feature_incompat);
    sb->packed_nid = le64_to_cpu(disk.packed_nid);
    sb->available_compr_algs = (sb->feature_incompat & EROFS_FEATURE_INCOMPAT_COMPR_CFGS) ?
        le16_to_cpu(disk.u1.available_compr_algs) : 1;
    unsigned char *out = calloc(1, len);
    if (!out) return -ENOMEM;
    rc = slice(&r, nid, size, offset, len, out);
    if (!rc && !(*env)->ExceptionCheck(env))
        (*env)->SetByteArrayRegion(env, destination, 0, len, (const jbyte *)out);
    free(out);
    return rc;
}
