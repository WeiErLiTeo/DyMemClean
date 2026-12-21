#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <unistd.h>

#define PM_PRESENT_BIT   (1ULL << 63)
#define PM_FILE_BIT      (1ULL << 61)
#define MIN_ADVISE_LEN   16384ULL
#define PM_BUF_COUNT     1024
#define FILE_CMP_BUF_SZ   65536ULL
#define FILE_CMP_DYN_SZ   (512ULL * 1024ULL)
#define FADV_DONTNEED_VAL 4

typedef const struct JNINativeInterface_* JNIEnv;
typedef void* jclass;
typedef uint8_t jboolean;
typedef int64_t jlong;

typedef int (*mallopt_fn)(int, int);
typedef int (*malloc_trim_fn)(size_t);
typedef int (*posix_fadvise_fn)(int, off_t, off_t, int);

static pthread_once_t g_alloc_once = PTHREAD_ONCE_INIT;
static mallopt_fn g_mallopt = NULL;
static malloc_trim_fn g_malloc_trim = NULL;
static posix_fadvise_fn g_fadvise = NULL;

static void init_alloc_symbols(void) {
    g_mallopt = (mallopt_fn)dlsym(RTLD_DEFAULT, "mallopt");
    g_malloc_trim = (malloc_trim_fn)dlsym(RTLD_DEFAULT, "malloc_trim");
    g_fadvise = (posix_fadvise_fn)dlsym(RTLD_DEFAULT, "posix_fadvise");
}

/*
 * 调用分配器空页回收：
 * 1 = Scudo M_PURGE_ALL (-104)
 * 2 = Scudo M_PURGE (-101)
 * 3 = malloc_trim(0) 兜底
 * 0 = 无可用回收接口
 */
static jlong purge_allocator_internal(void) {
    pthread_once(&g_alloc_once, init_alloc_symbols);
    if (g_mallopt) {
        if (g_mallopt(-104, 0) != 0) {
            return 1;
        }
        if (g_mallopt(-101, 0) != 0) {
            return 2;
        }
    }
    if (g_malloc_trim) {
        if (g_malloc_trim(0) != 0) {
            return 3;
        }
    }
    return 0;
}

static int has_suffix(const char* s, const char* suffix) {
    if (!s || !suffix) return 0;
    size_t slen = strlen(s);
    size_t suflen = strlen(suffix);
    if (slen < suflen) return 0;
    return strcmp(s + (slen - suflen), suffix) == 0;
}

static int is_excluded_path(const char* path) {
    if (strstr(path, "/dev/") != NULL ||
        strstr(path, "/memfd") != NULL ||
        strstr(path, "/dmabuf") != NULL ||
        strstr(path, "ashmem") != NULL) {
        return 1;
    }
    /* 排除数据库与 KV 映射文件，避免抖动或干扰映射 */
    if (has_suffix(path, ".db") ||
        has_suffix(path, ".db-wal") ||
        has_suffix(path, ".db-shm") ||
        has_suffix(path, ".sqlite") ||
        strstr(path, "/keva/") != NULL ||
        strstr(path, "/mmkv/") != NULL ||
        strstr(path, "libmmkv") != NULL ||
        strstr(path, "libkeva") != NULL) {
        return 1;
    }
    /* 保护模块自身、运行时与 hook 框架段 */
    if (strstr(path, "dyclean") != NULL ||
        strstr(path, "dymemtrim") != NULL ||
        strstr(path, "lspd") != NULL ||
        strstr(path, "lsposed") != NULL ||
        strstr(path, "xposed") != NULL ||
        strstr(path, "zygisk") != NULL ||
        strstr(path, "libart") != NULL ||
        strstr(path, "shadowhook") != NULL ||
        strstr(path, "bytehook") != NULL ||
        strstr(path, "libbinder") != NULL) {
        return 1;
    }
    return 0;
}

/*
 * 命中目标规则：
 * - 严禁触碰任何可执行段（perms[2] == 'x'）与匿名段（非 '/' 开头）
 * - 主包与插件的 .vdex（含 rw-p 与 r--p）
 * - base.apk、base.odex、plugins 下 .apk / .dex / .odex 及包内 .so 的只读段（perms[1] == '-'）
 */
static int is_target_vma(const char* path, const char* perms, int* out_is_vdex) {
    if (out_is_vdex) *out_is_vdex = 0;
    if (!path || path[0] != '/') return 0;
    if (perms[0] != 'r' || perms[2] == 'x') return 0;
    if (perms[3] != 'p' && perms[3] != 's') return 0;
    if (is_excluded_path(path)) return 0;
    if (strstr(path, "com.ss.android.ugc.aweme") == NULL) return 0;

    int is_readonly = (perms[1] == '-');
    int is_rw_private = (perms[1] == 'w' && perms[3] == 'p');
    int is_plugin_dir = (strstr(path, "/plugins/") != NULL);
    int is_vdex = (strstr(path, "/oat/arm64/base.vdex") != NULL) ||
                  (is_plugin_dir && has_suffix(path, ".vdex"));

    if (is_vdex && (is_readonly || is_rw_private)) {
        if (out_is_vdex) *out_is_vdex = 1;
        return 1;
    }

    if (is_readonly) {
        if (strstr(path, "/base.apk") != NULL ||
            strstr(path, "/oat/arm64/base.odex") != NULL ||
            has_suffix(path, ".so")) {
            return 1;
        }
        if (is_plugin_dir &&
            (has_suffix(path, ".apk") || has_suffix(path, ".dex") || has_suffix(path, ".odex"))) {
            return 1;
        }
    }

    return 0;
}

static uint64_t flush_clean_run(uint64_t run_start, uint64_t run_len) {
    if (run_start == 0 || run_len < MIN_ADVISE_LEN) return 0;
    if (madvise((void*)(uintptr_t)run_start, (size_t)run_len, MADV_DONTNEED) == 0) {
        return run_len;
    }
    return 0;
}

/*
 * mincore + 磁盘原文件 pread/memcmp（不依赖 /proc/self/pagemap，零丢修改数学保证）：
 * 优先使用动态 512 KB 缓冲（失败降级至栈上 64 KB）；
 * 每个子块先找首个/末个驻留页 [first_res .. last_res]，仅对该跨度做单次 pread 与 posix_fadvise(POSIX_FADV_DONTNEED)。
 */
static void scan_clean_via_mincore_cmp(
    uint64_t start,
    uint64_t len,
    uint64_t vma_offset,
    const char* path,
    uint64_t page_size,
    uint64_t* total_dn_bytes,
    uint64_t* skipped_dirty_pages
) {
    if (page_size == 0) {
        return;
    }
    int file_fd = open(path, O_RDONLY | O_CLOEXEC);
    if (file_fd < 0) {
        return;
    }
    pthread_once(&g_alloc_once, init_alloc_symbols);

    uint8_t stack_buf[FILE_CMP_BUF_SZ];
    uint8_t* dyn_buf = (uint8_t*)malloc((size_t)FILE_CMP_DYN_SZ);
    uint8_t* file_buf = dyn_buf ? dyn_buf : stack_buf;
    uint64_t buf_sz = dyn_buf ? FILE_CMP_DYN_SZ : FILE_CMP_BUF_SZ;

    if (page_size > buf_sz || (buf_sz % page_size) != 0) {
        if (dyn_buf) free(dyn_buf);
        close(file_fd);
        return;
    }

    uint8_t vec[PM_BUF_COUNT];
    uint64_t num_pages = len / page_size;
    uint64_t buf_pages = buf_sz / page_size;
    uint64_t done_pages = 0;
    uint64_t run_start = 0;
    uint64_t run_len = 0;

    while (done_pages < num_pages) {
        uint64_t chunk_pages = num_pages - done_pages;
        if (chunk_pages > PM_BUF_COUNT) chunk_pages = PM_BUF_COUNT;

        uint64_t chunk_vaddr = start + done_pages * page_size;
        size_t chunk_bytes = (size_t)(chunk_pages * page_size);
        if (mincore((void*)(uintptr_t)chunk_vaddr, chunk_bytes, vec) != 0) {
            break;
        }

        uint64_t sub_off_pg = 0;
        while (sub_off_pg < chunk_pages) {
            uint64_t sub_pages = chunk_pages - sub_off_pg;
            if (sub_pages > buf_pages) sub_pages = buf_pages;

            /* 找出子块内首个和末个驻留页 [first_res .. last_res] */
            uint64_t first_res = sub_pages;
            uint64_t last_res = 0;
            for (uint64_t k = 0; k < sub_pages; k++) {
                if ((vec[sub_off_pg + k] & 1U) != 0U) {
                    if (first_res == sub_pages) first_res = k;
                    last_res = k;
                }
            }
            if (first_res == sub_pages) {
                if (run_len > 0) {
                    *total_dn_bytes += flush_clean_run(run_start, run_len);
                    run_start = 0;
                    run_len = 0;
                }
                sub_off_pg += sub_pages;
                continue;
            }

            /* first_res 前存在非驻留空洞，先结算此前连续干净区间 */
            if (first_res > 0 && run_len > 0) {
                *total_dn_bytes += flush_clean_run(run_start, run_len);
                run_start = 0;
                run_len = 0;
            }

            uint64_t span_pages = last_res - first_res + 1ULL;
            off_t f_off = (off_t)(vma_offset + (done_pages + sub_off_pg + first_res) * page_size);
            size_t want = (size_t)(span_pages * page_size);
            size_t got = 0;
            while (got < want) {
                ssize_t n = pread(file_fd, file_buf + got, want - got, f_off + (off_t)got);
                if (n < 0) {
                    if (errno == EINTR) continue;
                    break;
                }
                if (n == 0) break;
                got += (size_t)n;
            }
            if (g_fadvise && got > 0) {
                g_fadvise(file_fd, f_off, (off_t)got, FADV_DONTNEED_VAL);
            }

            for (uint64_t k = first_res; k <= last_res; k++) {
                if ((vec[sub_off_pg + k] & 1U) == 0U) {
                    if (run_len > 0) {
                        *total_dn_bytes += flush_clean_run(run_start, run_len);
                        run_start = 0;
                        run_len = 0;
                    }
                    continue;
                }
                uint64_t rel = k - first_res;
                uint64_t need_end = (rel + 1ULL) * page_size;
                uint64_t pg_vaddr = chunk_vaddr + (sub_off_pg + k) * page_size;
                if (got >= need_end &&
                    memcmp((const void*)(uintptr_t)pg_vaddr, file_buf + rel * page_size, (size_t)page_size) == 0) {
                    if (run_start == 0) {
                        run_start = pg_vaddr;
                    }
                    run_len += page_size;
                } else {
                    if (run_len > 0) {
                        *total_dn_bytes += flush_clean_run(run_start, run_len);
                        run_start = 0;
                        run_len = 0;
                    }
                    if (got >= need_end) {
                        (*skipped_dirty_pages)++;
                    }
                }
            }

            /* last_res 后存在非驻留空洞，先结算避免跨越空洞合并下一子块 */
            if (last_res + 1ULL < sub_pages && run_len > 0) {
                *total_dn_bytes += flush_clean_run(run_start, run_len);
                run_start = 0;
                run_len = 0;
            }

            sub_off_pg += sub_pages;
        }
        done_pages += chunk_pages;
    }

    if (run_len > 0) {
        *total_dn_bytes += flush_clean_run(run_start, run_len);
    }
    if (dyn_buf) free(dyn_buf);
    close(file_fd);
}

static void process_vma(
    uint64_t start,
    uint64_t end,
    uint64_t vma_offset,
    const char* perms,
    const char* path,
    int has_dirty_field,
    uint64_t private_dirty_kb,
    uint64_t page_size,
    int pm_fd,
    uint64_t* total_dn_bytes,
    uint64_t* skipped_dirty_pages
) {
    int is_vdex = 0;
    if (end <= start) return;
    if ((start % page_size) != 0) return;
    uint64_t len = end - start;
    if (len < MIN_ADVISE_LEN) return;
    if (!is_target_vma(path, perms, &is_vdex)) return;

    /* 级 1：无脏页的只读段或无脏页 vdex：直接整段 MADV_DONTNEED */
    if (has_dirty_field && private_dirty_kb == 0 && (perms[1] == '-' || is_vdex)) {
        *total_dn_bytes += flush_clean_run(start, len);
        return;
    }

    /* 级 2：pagemap 可读时走零 IO 精确位扫描 */
    if (pm_fd < 0) {
        /* 级 3：untrusted_app 下 pagemap 被拒时，走 mincore + open/pread/memcmp 零丢数据比对 */
        scan_clean_via_mincore_cmp(start, len, vma_offset, path, page_size, total_dn_bytes, skipped_dirty_pages);
        return;
    }

    uint64_t buf[PM_BUF_COUNT];
    uint64_t num_pages = len / page_size;
    uint64_t done_pages = 0;
    uint64_t run_start = 0;
    uint64_t run_len = 0;

    while (done_pages < num_pages) {
        uint64_t chunk_pages = num_pages - done_pages;
        if (chunk_pages > PM_BUF_COUNT) chunk_pages = PM_BUF_COUNT;

        uint64_t vaddr = start + done_pages * page_size;
        off_t file_off = (off_t)((vaddr / page_size) * 8ULL);
        size_t need_bytes = (size_t)(chunk_pages * sizeof(uint64_t));

        size_t got = 0;
        int read_failed = 0;
        while (got < need_bytes) {
            ssize_t n = pread(pm_fd, ((uint8_t*)buf) + got, need_bytes - got, file_off + (off_t)got);
            if (n < 0) {
                if (errno == EINTR) continue;
                read_failed = 1;
                break;
            }
            if (n == 0) {
                read_failed = 1;
                break;
            }
            got += (size_t)n;
        }
        if (read_failed) {
            break;
        }

        for (uint64_t i = 0; i < chunk_pages; i++) {
            uint64_t val = buf[i];
            int present = ((val & PM_PRESENT_BIT) != 0ULL);
            int is_file = ((val & PM_FILE_BIT) != 0ULL);
            if (present && is_file) {
                if (run_start == 0) {
                    run_start = vaddr + i * page_size;
                }
                run_len += page_size;
            } else {
                if (run_len > 0) {
                    *total_dn_bytes += flush_clean_run(run_start, run_len);
                    run_start = 0;
                    run_len = 0;
                }
                if (present && !is_file) {
                    (*skipped_dirty_pages)++;
                }
            }
        }

        done_pages += chunk_pages;
    }

    if (run_len > 0) {
        *total_dn_bytes += flush_clean_run(run_start, run_len);
    }
}

static uint64_t sat_u24(uint64_t v) {
    return (v > 0xFFFFFFULL) ? 0xFFFFFFULL : v;
}

static jlong pack_result(uint64_t dontneed_bytes, uint64_t skipped_dirty_pages) {
    uint64_t dn_kb = sat_u24(dontneed_bytes / 1024ULL);
    uint64_t skipped = sat_u24(skipped_dirty_pages);
    return (jlong)(dn_kb | (skipped << 24));
}

jlong Java_com_dyclean_searchmid_hook_ExtremeMemSlimmer_nativePurgeAllocator(JNIEnv* env, jclass cls) {
    (void)env;
    (void)cls;
    return purge_allocator_internal();
}

/*
 * deep == 0（前台）：跳过文件 madvise，仅做分配器空页回收。
 * deep == 1（退后台）：扫描 /proc/self/smaps + /proc/self/pagemap，仅对纯文件 Clean 页执行 MADV_DONTNEED，
 * 随后执行分配器空页回收。返回低 24 位 dn_kb、高 24 位（bit 24..47）skipped_dirty_pages。
 */
jlong Java_com_dyclean_searchmid_hook_ExtremeMemSlimmer_nativeTrimCleanPages(JNIEnv* env, jclass cls, jboolean deep) {
    (void)env;
    (void)cls;
    if (deep == 0) {
        purge_allocator_internal();
        return 0;
    }

    FILE* fp = fopen("/proc/self/smaps", "r");
    if (!fp) {
        purge_allocator_internal();
        return -1;
    }

    int pm_fd = open("/proc/self/pagemap", O_RDONLY | O_CLOEXEC);
    long ps = sysconf(_SC_PAGESIZE);
    uint64_t page_size = (ps > 0) ? (uint64_t)ps : 4096ULL;

    uint64_t total_dn_bytes = 0;
    uint64_t skipped_dirty_pages = 0;

    int in_vma = 0;
    uint64_t cur_start = 0;
    uint64_t cur_end = 0;
    uint64_t cur_offset = 0;
    char cur_perms[8] = {0};
    char cur_path[512] = {0};
    int cur_has_dirty = 0;
    uint64_t cur_dirty_kb = 0;

    char line[1024];
    while (fgets(line, sizeof(line), fp)) {
        unsigned long long start = 0, end = 0, offset = 0;
        unsigned int dev_maj = 0, dev_min = 0;
        unsigned long long inode = 0;
        char perms[8] = {0};
        char path[512] = {0};

        int matched = sscanf(
            line,
            "%llx-%llx %7s %llx %x:%x %llu %511[^\n]",
            &start, &end, perms, &offset, &dev_maj, &dev_min, &inode, path
        );

        if (matched >= 7) {
            if (in_vma) {
                process_vma(
                    cur_start, cur_end, cur_offset, cur_perms, cur_path,
                    cur_has_dirty, cur_dirty_kb, page_size, pm_fd,
                    &total_dn_bytes, &skipped_dirty_pages
                );
            }
            in_vma = 1;
            cur_start = (uint64_t)start;
            cur_end = (uint64_t)end;
            cur_offset = (uint64_t)offset;
            strncpy(cur_perms, perms, sizeof(cur_perms) - 1);
            cur_perms[sizeof(cur_perms) - 1] = '\0';
            if (matched >= 8) {
                char* p = path;
                while (*p == ' ' || *p == '\t') p++;
                strncpy(cur_path, p, sizeof(cur_path) - 1);
                cur_path[sizeof(cur_path) - 1] = '\0';
            } else {
                cur_path[0] = '\0';
            }
            cur_has_dirty = 0;
            cur_dirty_kb = 0;
            continue;
        }

        if (!in_vma) continue;

        if (strncmp(line, "Private_Dirty:", 14) == 0) {
            unsigned long long kb = 0;
            if (sscanf(line + 14, "%llu", &kb) == 1) {
                cur_dirty_kb = kb;
                cur_has_dirty = 1;
            }
        } else if (strncmp(line, "VmFlags:", 8) == 0) {
            process_vma(
                cur_start, cur_end, cur_offset, cur_perms, cur_path,
                cur_has_dirty, cur_dirty_kb, page_size, pm_fd,
                &total_dn_bytes, &skipped_dirty_pages
            );
            in_vma = 0;
        }
    }

    if (in_vma) {
        process_vma(
            cur_start, cur_end, cur_offset, cur_perms, cur_path,
            cur_has_dirty, cur_dirty_kb, page_size, pm_fd,
            &total_dn_bytes, &skipped_dirty_pages
        );
    }

    if (pm_fd >= 0) {
        close(pm_fd);
    }
    fclose(fp);

    purge_allocator_internal();
    return pack_result(total_dn_bytes, skipped_dirty_pages);
}
