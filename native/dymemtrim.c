#include <stdint.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <elf.h>
#include <link.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <unistd.h>

#define PM_PRESENT_BIT   (1ULL << 63)
#define PM_FILE_BIT      (1ULL << 61)
#define MIN_ADVISE_LEN   16384ULL
#define PM_BUF_COUNT     1024
#define FILE_CMP_BUF_SZ   16384ULL
#define FILE_CMP_DYN_SZ   (512ULL * 1024ULL)
#define FADV_WILLNEED_VAL 3
#define FADV_DONTNEED_VAL 4
#define MADV_WILLNEED_VAL 3
#define SCUDO_M_DECAY_TIME (-100)
#define SCUDO_M_CACHE_COUNT_MAX (-200)
#define SCUDO_M_CACHE_SIZE_MAX (-201)
#define SCUDO_SEC_COUNT_LIMIT 4
#define SCUDO_SEC_SIZE_LIMIT (512 * 1024)
#define JNI_EXPORT __attribute__((visibility("default")))

typedef const struct JNINativeInterface_* JNIEnv;
typedef void* jclass;
typedef uint8_t jboolean;
typedef int32_t jint;
typedef int64_t jlong;

typedef int (*mallopt_fn)(int, int);
typedef int (*malloc_trim_fn)(size_t);
typedef int (*posix_fadvise_fn)(int, off_t, off_t, int);
typedef int (*madvise_fn)(void*, size_t, int);
typedef int (*mlock_fn)(const void*, size_t);
typedef int (*mlock2_fn)(const void*, size_t, int);
typedef void* (*dlopen_fn)(const char* filename, int flags);
typedef void* (*android_dlopen_ext_fn)(const char* filename, int flags, const void* extinfo);

typedef void* bytehook_stub_t;
typedef bool (*bytehook_caller_allow_filter_t)(const char* caller_path_name, void* arg);
typedef void (*bytehook_hooked_t)(
    bytehook_stub_t task_stub,
    int status_code,
    const char* caller_path_name,
    const char* sym_name,
    void* new_func,
    void* prev_func,
    void* arg
);
typedef bytehook_stub_t (*bytehook_hook_partial_fn)(
    bytehook_caller_allow_filter_t caller_allow_filter,
    void* caller_allow_filter_arg,
    const char* callee_path_name,
    const char* sym_name,
    void* new_func,
    bytehook_hooked_t hooked,
    void* hooked_arg
);
typedef void* (*bytehook_get_prev_func_fn)(void* func);
typedef void (*bytehook_pop_stack_fn)(void* return_address);
typedef int (*bytehook_get_mode_fn)(void);

static pthread_once_t g_alloc_once = PTHREAD_ONCE_INIT;
static mallopt_fn g_mallopt = NULL;
static malloc_trim_fn g_malloc_trim = NULL;
static posix_fadvise_fn g_fadvise = NULL;
static android_dlopen_ext_fn g_android_dlopen_ext = NULL;
static volatile int64_t g_dlopen_blocked_cnt = 0;

static pthread_mutex_t g_bh_mutex = PTHREAD_MUTEX_INITIALIZER;
static int g_bh_syms_loaded = 0;
static int g_bh_guard_installed = 0;
static int g_bh_dlopen_installed = 0;
static int g_bh_mode_manual = 0;
static bytehook_hook_partial_fn g_bh_hook_partial = NULL;
static bytehook_get_prev_func_fn g_bh_get_prev = NULL;
static bytehook_pop_stack_fn g_bh_pop_stack = NULL;
static bytehook_stub_t g_bh_mallopt_stub = NULL;
static bytehook_stub_t g_bh_madvise_stub = NULL;
static bytehook_stub_t g_bh_mlock_stub = NULL;
static bytehook_stub_t g_bh_mlock2_stub = NULL;
static bytehook_stub_t g_bh_fadvise_stub = NULL;
static bytehook_stub_t g_bh_dlopen_stub = NULL;
static bytehook_stub_t g_bh_dlopen_ext_stub = NULL;

#define VDEX_CACHE_SLOTS 8
#define VDEX_MAX_DIRTY_PAGES 256

struct vdex_dirty_entry {
    uint64_t start;
    uint64_t end;
    uint64_t vma_offset;
    uint64_t dirty_kb;
    uint32_t dirty_cnt;
    uint32_t skip_only;
    uint32_t valid;
    uint64_t dirty_pages[VDEX_MAX_DIRTY_PAGES];
};

static pthread_mutex_t g_vdex_cache_mutex = PTHREAD_MUTEX_INITIALIZER;
static struct vdex_dirty_entry g_vdex_cache[VDEX_CACHE_SLOTS];
static int g_vdex_cache_next = 0;

static void vdex_cache_save(
    uint64_t start,
    uint64_t end,
    uint64_t vma_offset,
    uint64_t dirty_kb,
    const uint64_t* dirty_pages,
    uint32_t dirty_cnt,
    uint32_t skip_only
) {
    if (!skip_only && dirty_cnt > VDEX_MAX_DIRTY_PAGES) return;
    pthread_mutex_lock(&g_vdex_cache_mutex);
    int slot = -1;
    for (int i = 0; i < VDEX_CACHE_SLOTS; i++) {
        if (g_vdex_cache[i].valid &&
            g_vdex_cache[i].start == start &&
            g_vdex_cache[i].end == end &&
            g_vdex_cache[i].vma_offset == vma_offset) {
            slot = i;
            break;
        }
    }
    if (slot < 0) {
        for (int i = 0; i < VDEX_CACHE_SLOTS; i++) {
            if (!g_vdex_cache[i].valid) {
                slot = i;
                break;
            }
        }
    }
    if (slot < 0) {
        slot = g_vdex_cache_next;
        g_vdex_cache_next = (g_vdex_cache_next + 1) % VDEX_CACHE_SLOTS;
    }
    g_vdex_cache[slot].start = start;
    g_vdex_cache[slot].end = end;
    g_vdex_cache[slot].vma_offset = vma_offset;
    g_vdex_cache[slot].dirty_kb = dirty_kb;
    g_vdex_cache[slot].skip_only = skip_only;
    g_vdex_cache[slot].dirty_cnt = skip_only ? 0U : dirty_cnt;
    if (!skip_only && dirty_cnt > 0 && dirty_pages != NULL) {
        memcpy(g_vdex_cache[slot].dirty_pages, dirty_pages, dirty_cnt * sizeof(uint64_t));
    }
    g_vdex_cache[slot].valid = 1;
    pthread_mutex_unlock(&g_vdex_cache_mutex);
}



static uint32_t gnu_hash_str(const char* name) {
    uint32_t h = 5381U;
    for (const unsigned char* s = (const unsigned char*)name; *s; s++) {
        h = (h << 5) + h + *s;
    }
    return h;
}

static uintptr_t elf_fix_dyn_ptr(uintptr_t base, uintptr_t ptr) {
    if (ptr == 0) return 0;
    return (ptr < base) ? (base + ptr) : ptr;
}

struct elf_sym_ctx {
    const char* lib_needle;
    const char* sym_name;
    void* result;
};

static int elf_dlsym_cb(struct dl_phdr_info* info, size_t size, void* data) {
    (void)size;
    struct elf_sym_ctx* ctx = (struct elf_sym_ctx*)data;
    if (!info || !info->dlpi_name || info->dlpi_name[0] == '\0') return 0;
    if (strstr(info->dlpi_name, ctx->lib_needle) == NULL) return 0;

    uintptr_t base = (uintptr_t)info->dlpi_addr;
    const Elf64_Dyn* dyn = NULL;
    for (int i = 0; i < info->dlpi_phnum; i++) {
        if (info->dlpi_phdr[i].p_type == PT_DYNAMIC) {
            dyn = (const Elf64_Dyn*)(base + info->dlpi_phdr[i].p_vaddr);
            break;
        }
    }
    if (!dyn) return 0;

    const Elf64_Sym* symtab = NULL;
    const char* strtab = NULL;
    const uint32_t* sysv_hash = NULL;
    const uint32_t* gnu_hash = NULL;

    for (const Elf64_Dyn* d = dyn; d->d_tag != DT_NULL; d++) {
        if (d->d_tag == DT_SYMTAB) {
            symtab = (const Elf64_Sym*)elf_fix_dyn_ptr(base, (uintptr_t)d->d_un.d_ptr);
        } else if (d->d_tag == DT_STRTAB) {
            strtab = (const char*)elf_fix_dyn_ptr(base, (uintptr_t)d->d_un.d_ptr);
        } else if (d->d_tag == DT_HASH) {
            sysv_hash = (const uint32_t*)elf_fix_dyn_ptr(base, (uintptr_t)d->d_un.d_ptr);
        } else if (d->d_tag == DT_GNU_HASH) {
            gnu_hash = (const uint32_t*)elf_fix_dyn_ptr(base, (uintptr_t)d->d_un.d_ptr);
        }
    }
    if (!symtab || !strtab) return 0;

    if (gnu_hash) {
        uint32_t nbuckets = gnu_hash[0];
        uint32_t symoffset = gnu_hash[1];
        uint32_t bloom_size = gnu_hash[2];
        const uint64_t* bloom = (const uint64_t*)(gnu_hash + 4);
        const uint32_t* buckets = (const uint32_t*)(bloom + bloom_size);
        const uint32_t* chain = buckets + nbuckets;
        if (nbuckets > 0) {
            uint32_t h = gnu_hash_str(ctx->sym_name);
            uint32_t idx = buckets[h % nbuckets];
            if (idx >= symoffset) {
                for (;;) {
                    const Elf64_Sym* s = &symtab[idx];
                    uint32_t ch = chain[idx - symoffset];
                    if ((ch | 1U) == (h | 1U)) {
                        if (s->st_shndx != SHN_UNDEF && s->st_value != 0 &&
                            strcmp(strtab + s->st_name, ctx->sym_name) == 0) {
                            ctx->result = (void*)(base + s->st_value);
                            return 1;
                        }
                    }
                    if (ch & 1U) break;
                    idx++;
                }
            }
        }
    }

    if (sysv_hash) {
        uint32_t nchain = sysv_hash[1];
        for (uint32_t i = 0; i < nchain; i++) {
            const Elf64_Sym* s = &symtab[i];
            if (s->st_shndx != SHN_UNDEF && s->st_value != 0 &&
                strcmp(strtab + s->st_name, ctx->sym_name) == 0) {
                ctx->result = (void*)(base + s->st_value);
                return 1;
            }
        }
    }
    return 0;
}

static void* elf_dlsym_loaded(const char* lib_needle, const char* sym_name) {
    if (!lib_needle || !sym_name) return NULL;
    struct elf_sym_ctx ctx = { lib_needle, sym_name, NULL };
    dl_iterate_phdr(elf_dlsym_cb, &ctx);
    return ctx.result;
}

static int ensure_bytehook_syms_locked(void) {
    if (g_bh_syms_loaded) return 1;
    bytehook_hook_partial_fn hook_partial = (bytehook_hook_partial_fn)elf_dlsym_loaded("libbytehook.so", "bytehook_hook_partial");
    bytehook_get_prev_func_fn get_prev = (bytehook_get_prev_func_fn)elf_dlsym_loaded("libbytehook.so", "bytehook_get_prev_func");
    bytehook_pop_stack_fn pop_stack = (bytehook_pop_stack_fn)elf_dlsym_loaded("libbytehook.so", "bytehook_pop_stack");
    bytehook_get_mode_fn get_mode = (bytehook_get_mode_fn)elf_dlsym_loaded("libbytehook.so", "bytehook_get_mode");
    if (!hook_partial || !get_prev || !pop_stack) {
        return 0;
    }
    g_bh_hook_partial = hook_partial;
    g_bh_get_prev = get_prev;
    g_bh_pop_stack = pop_stack;
    g_bh_mode_manual = (get_mode && get_mode() == 1) ? 1 : 0;
    g_bh_syms_loaded = 1;
    return 1;
}

static void init_alloc_symbols(void) {
    g_mallopt = (mallopt_fn)dlsym(RTLD_DEFAULT, "mallopt");
    g_malloc_trim = (malloc_trim_fn)dlsym(RTLD_DEFAULT, "malloc_trim");
    g_fadvise = (posix_fadvise_fn)dlsym(RTLD_DEFAULT, "posix_fadvise");
    g_android_dlopen_ext = (android_dlopen_ext_fn)dlsym(RTLD_DEFAULT, "android_dlopen_ext");
}

static bool host_caller_filter_cb(const char* caller_path_name, void* arg) {
    (void)arg;
    if (!caller_path_name || caller_path_name[0] == '\0') return false;
    if (strstr(caller_path_name, "libdymemtrim") != NULL ||
        strstr(caller_path_name, "dyclean_libdymemtrim") != NULL ||
        strstr(caller_path_name, "com.dyclean.searchmid") != NULL ||
        strstr(caller_path_name, "com.example.dyhelper") != NULL ||
        strstr(caller_path_name, "com.yuexin.panel") != NULL ||
        strstr(caller_path_name, "libc.so") != NULL ||
        strstr(caller_path_name, "libdl.so") != NULL ||
        strstr(caller_path_name, "libart") != NULL ||
        strstr(caller_path_name, "libmetasec_ml") != NULL ||
        strstr(caller_path_name, "libbdbadger") != NULL ||
        strstr(caller_path_name, "shadowhook") != NULL ||
        strstr(caller_path_name, "bytehook") != NULL ||
        strstr(caller_path_name, "lspd") != NULL ||
        strstr(caller_path_name, "zygisk") != NULL ||
        strstr(caller_path_name, "libdexkit") != NULL ||
        strstr(caller_path_name, "libmiao") != NULL) {
        return false;
    }
    return strstr(caller_path_name, "com.ss.android.ugc.aweme") != NULL;
}

static bool dlopen_caller_filter_cb(const char* caller_path_name, void* arg) {
    if (!caller_path_name || caller_path_name[0] == '\0') return false;
    /* 拦截 ART libnativeloader.so（Java System.loadLibrary 实际 android_dlopen_ext 调用方）及宿主包内 .so */
    if (strstr(caller_path_name, "libnativeloader.so") != NULL) {
        return true;
    }
    return host_caller_filter_cb(caller_path_name, arg);
}

/*
 * 严格经过 DT_NEEDED 反向依赖 + DEX 字节码异常处理双重审计的纯叶子库：
 * - 0 个宿主 .so DT_NEEDED 强依赖，且 Java/C++ 调用点均有完整异常兜底（CATCH_ALL / UnsatisfiedLinkError / C++ dlopen 判空）：
 *   libbytennllm-jni.so（连带避免加载 1.55MB libbytennllm.so）、libbytenn_plugin_ocl.so、
 *   libbmf_hydra.so、libmali_gpu_perf_counter.so、libjarvis-experience-metric.so。
 * - 绝不在此拦截 libjarvis-stacktrace.so / libjarvis-binder.so（DEX <clinit> 与调用方无 try/catch，会抛 ExceptionInInitializerError 崩溃）
 *   或 liblighten-bitmap-monitor.so（sInitialized 先置 true 再 loadSo，改在 Java 层 Hook LightenBitmapMonitor.init 零崩溃阻断）。
 * - 绝不拦截 libbytebench.so / libbmf_hydra_lite.so / libbytenn.so / libbytennllm.so（被核心库 DT_NEEDED 强依赖）。
 */
static int is_blocked_dlopen_target(const char* filename) {
    if (!filename || filename[0] == '\0') return 0;
    if (strstr(filename, "dyclean") != NULL) return 0;
    return strstr(filename, "libbytennllm-jni.so") != NULL ||
           strstr(filename, "libbytennllm_jni.so") != NULL ||
           strstr(filename, "libbytenn_plugin_ocl.so") != NULL ||
           strstr(filename, "libbmf_hydra.so") != NULL ||
           strstr(filename, "libmali_gpu_perf_counter.so") != NULL ||
           strstr(filename, "libjarvis-experience-metric.so") != NULL ||
           strstr(filename, "libjarvis-trace.so") != NULL ||
           strstr(filename, "libnative_badger_log.so") != NULL;
}

static int dyclean_mallopt_proxy(int param, int value) {
    void* prev_ptr = g_bh_get_prev ? g_bh_get_prev((void*)dyclean_mallopt_proxy) : NULL;
    mallopt_fn orig = prev_ptr ? (mallopt_fn)prev_ptr : g_mallopt;
    /* 与 nativeConfigureAllocator 保持一致：拦截负值(Scudo 禁用 decay)及 >1s 拉长，封顶在 1s，同时避开 0ms 同步 madvise 掉帧 */
    int eff_value = (param == SCUDO_M_DECAY_TIME && (value < 0 || value > 1)) ? 1 : value;
    int ret = orig ? orig(param, eff_value) : 0;
    if (!g_bh_mode_manual && g_bh_pop_stack) {
        g_bh_pop_stack(__builtin_return_address(0));
    }
    return ret;
}

/*
 * 底层地基断根 1：拦截宿主 .so（libjato / libsysoptimizer / libkeva 等）对 madvise(..., MADV_WILLNEED) 的预读拉页。
 * MADV_DONTNEED / MADV_FREE 等回收调用 100% 透传。
 */
static int dyclean_madvise_proxy(void* addr, size_t length, int advice) {
    void* prev_ptr = g_bh_get_prev ? g_bh_get_prev((void*)dyclean_madvise_proxy) : NULL;
    int ret = 0;
    if (advice != MADV_WILLNEED_VAL) {
        madvise_fn orig = prev_ptr ? (madvise_fn)prev_ptr : madvise;
        ret = orig(addr, length, advice);
    }
    if (!g_bh_mode_manual && g_bh_pop_stack) {
        g_bh_pop_stack(__builtin_return_address(0));
    }
    return ret;
}

/*
 * 底层地基断根 2：拦截宿主 libjato.so 的 mlock / mlock2 锁页，避免 vdex/odex 物理页被锁死无法回收。
 */
static int dyclean_mlock_proxy(const void* addr, size_t len) {
    (void)addr;
    (void)len;
    if (!g_bh_mode_manual && g_bh_pop_stack) {
        g_bh_pop_stack(__builtin_return_address(0));
    }
    return 0;
}

static int dyclean_mlock2_proxy(const void* addr, size_t len, int flags) {
    (void)addr;
    (void)len;
    (void)flags;
    if (!g_bh_mode_manual && g_bh_pop_stack) {
        g_bh_pop_stack(__builtin_return_address(0));
    }
    return 0;
}

/*
 * 底层地基断根 3：拦截宿主 libjato.so / libeffect.so 的 posix_fadvise(..., POSIX_FADV_WILLNEED) 文件页预读。
 */
static int dyclean_fadvise_proxy(int fd, off_t offset, off_t len, int advice) {
    void* prev_ptr = g_bh_get_prev ? g_bh_get_prev((void*)dyclean_fadvise_proxy) : NULL;
    int ret = 0;
    if (advice != FADV_WILLNEED_VAL) {
        posix_fadvise_fn orig = prev_ptr ? (posix_fadvise_fn)prev_ptr : g_fadvise;
        ret = orig ? orig(fd, offset, len, advice) : 0;
    }
    if (!g_bh_mode_manual && g_bh_pop_stack) {
        g_bh_pop_stack(__builtin_return_address(0));
    }
    return ret;
}

static void* dyclean_dlopen_proxy(const char* filename, int flags) {
    void* prev_ptr = g_bh_get_prev ? g_bh_get_prev((void*)dyclean_dlopen_proxy) : NULL;
    void* ret = NULL;
    if (is_blocked_dlopen_target(filename)) {
        __atomic_fetch_add(&g_dlopen_blocked_cnt, 1, __ATOMIC_RELAXED);
    } else {
        dlopen_fn orig = prev_ptr ? (dlopen_fn)prev_ptr : dlopen;
        ret = orig(filename, flags);
    }
    if (!g_bh_mode_manual && g_bh_pop_stack) {
        g_bh_pop_stack(__builtin_return_address(0));
    }
    return ret;
}

static void* dyclean_dlopen_ext_proxy(const char* filename, int flags, const void* extinfo) {
    void* prev_ptr = g_bh_get_prev ? g_bh_get_prev((void*)dyclean_dlopen_ext_proxy) : NULL;
    void* ret = NULL;
    if (is_blocked_dlopen_target(filename)) {
        __atomic_fetch_add(&g_dlopen_blocked_cnt, 1, __ATOMIC_RELAXED);
    } else {
        android_dlopen_ext_fn orig = prev_ptr ? (android_dlopen_ext_fn)prev_ptr : g_android_dlopen_ext;
        ret = orig ? orig(filename, flags, extinfo) : NULL;
    }
    if (!g_bh_mode_manual && g_bh_pop_stack) {
        g_bh_pop_stack(__builtin_return_address(0));
    }
    return ret;
}

typedef void (*void_fn_t)(void);

static void_fn_t g_wcdb_purge_fn = NULL;
static void_fn_t g_harfbuzz_purge_fn = NULL;
static pthread_mutex_t g_purge_mutex = PTHREAD_MUTEX_INITIALIZER;
static int g_last_purge_mode = 0;

static int invoke_loaded_void_sym_cached(
    const char* lib_needle,
    const char* sym_name,
    void_fn_t* cache_slot
) {
    void_fn_t fn = __atomic_load_n(cache_slot, __ATOMIC_ACQUIRE);
    if (!fn) {
        fn = (void_fn_t)elf_dlsym_loaded(lib_needle, sym_name);
        if (fn) {
            __atomic_store_n(cache_slot, fn, __ATOMIC_RELEASE);
        }
    }
    if (fn) {
        fn();
        return 1;
    }
    return 0;
}

/*
 * 经 ARM64 反汇编 (craft-anything) 实证 100% 线程安全且空安全的 0 参原生缓存释放函数：
 * 1) libwcdb2.so: WCDBCorePurgeAllDatabase()
 *    - 内部通过 __cxa_guard_acquire Meyers 单例 + 红黑树互斥锁遍历空闲 DB 句柄并 purge，空表安全返回。
 * 2) libtttext_lite.so: ttoffice::tttext::SkShaper::PurgeHarfBuzzCache()
 *    - 内部通过 __cxa_guard_acquire 单例 + std::mutex 加锁清空 HarfBuzz 排版缓存后解锁，空表安全返回。
 * 注意：经反汇编实证 libnpth_unwind.so 的 unwindstack::ElfClearCache() 未对缓存指针判空，绝不裸调！
 * 仅通过 dl_iterate_phdr 解析已加载库（解析成功后原子缓存函数指针，避免重复遍历链接器全局锁），绝不主动 dlopen 未加载 .so。
 */
static int purge_host_native_caches_internal(void) {
    int mask = 0;
    if (invoke_loaded_void_sym_cached("libwcdb2.so", "WCDBCorePurgeAllDatabase", &g_wcdb_purge_fn)) {
        mask |= 1;
    }
    if (invoke_loaded_void_sym_cached("libtttext_lite.so", "_ZN8ttoffice6tttext8SkShaper18PurgeHarfBuzzCacheEv", &g_harfbuzz_purge_fn)) {
        mask |= 2;
    }
    return mask;
}

/*
 * 调用分配器空页回收（非阻塞 trylock 防止并发全堆锁竞争）：
 * 1 = Scudo M_PURGE_ALL (-104)
 * 2 = Scudo M_PURGE (-101)
 * 3 = malloc_trim(0) 兜底
 * 0 = 无可用回收接口
 */
static jlong purge_allocator_internal(void) {
    pthread_once(&g_alloc_once, init_alloc_symbols);
    if (pthread_mutex_trylock(&g_purge_mutex) != 0) {
        return (jlong)__atomic_load_n(&g_last_purge_mode, __ATOMIC_RELAXED);
    }
    int mode = 0;
    if (g_mallopt) {
        /* Android 14+ Bionic (OEM jemalloc & Scudo) 通用全量归还：M_PURGE_ALL(-104) -> M_PURGE(-101) */
        if (g_mallopt(-104, 0) == 1) {
            mode = 1;
        } else if (g_mallopt(-101, 0) == 1) {
            mode = 2;
        }
    }
    if (mode == 0 && g_malloc_trim) {
        if (g_malloc_trim(0) != 0) {
            mode = 3;
        }
    }
    __atomic_store_n(&g_last_purge_mode, mode, __ATOMIC_RELAXED);
    pthread_mutex_unlock(&g_purge_mutex);
    return (jlong)mode;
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
    /* 保护模块自身、受保护第三方插件、运行时与 hook 框架段（注意绝不能误排除 dyclean_dexback 磁盘替身！） */
    if (strstr(path, "dyclean_libdymemtrim") != NULL ||
        strstr(path, "com.dyclean.searchmid") != NULL ||
        strstr(path, "com.example.dyhelper") != NULL ||
        strstr(path, "com.yuexin.panel") != NULL ||
        strstr(path, "dymemtrim") != NULL ||
        strstr(path, "lspd") != NULL ||
        strstr(path, "lsposed") != NULL ||
        strstr(path, "xposed") != NULL ||
        strstr(path, "zygisk") != NULL ||
        strstr(path, "libart") != NULL ||
        strstr(path, "shadowhook") != NULL ||
        strstr(path, "bytehook") != NULL ||
        strstr(path, "libbinder") != NULL ||
        strstr(path, "libhwui") != NULL ||
        strstr(path, "libskia") != NULL ||
        strstr(path, "libGLES") != NULL ||
        strstr(path, "libvulkan") != NULL ||
        strstr(path, "libandroid_runtime") != NULL ||
        strstr(path, "libmetasec_ml") != NULL ||
        strstr(path, "libbdbadger") != NULL ||
        has_suffix(path, "/libc.so") ||
        has_suffix(path, "/libm.so") ||
        has_suffix(path, "/libdl.so")) {
        return 1;
    }
    return 0;
}

static int is_hot_foreground_rxp(const char* path) {
    return strstr(path, "libttmplayer.so") != NULL ||
           strstr(path, "libttffmpeg.so") != NULL ||
           strstr(path, "libavmdlv2.so") != NULL ||
           strstr(path, "libsscronet.so") != NULL ||
           strstr(path, "libbyteVC2dec.so") != NULL ||
           strstr(path, "libByteVC1_dec.so") != NULL ||
           strstr(path, "libpreload.so") != NULL ||
           strstr(path, "libbyteaudio.so") != NULL ||
           strstr(path, "libaudioeffect.so") != NULL ||
           strstr(path, "libttmaudioprocess.so") != NULL ||
           strstr(path, "libaudio_preprocess.so") != NULL ||
           strstr(path, "libopensles.so") != NULL ||
           strstr(path, "libaaudio.so") != NULL;
}

/*
 * 命中目标规则（mode: 0=仅Purge, 1=前台冷页+非热r-xp, 2=真退后台全包零脏页r-xp）：
 * - 严禁触碰匿名段（非 '/' 开头）与受保护系统/风控/hook 库
 * - 主包与插件的 .vdex（含 rw-p 与 r--p）
 * - base.apk、base.odex、plugins 下 .apk / .dex / .odex 及包内 .so 的只读段（r--p）
 * - 仅当 Private_Dirty == 0 时允许对 r-xp 可执行冷代码段做 MADV_DONTNEED（保护 inline hook）
 */
static int is_target_vma(const char* path, const char* perms, int mode, int* out_is_vdex, int* out_is_rxp) {
    if (out_is_vdex) *out_is_vdex = 0;
    if (out_is_rxp) *out_is_rxp = 0;
    if (mode <= 0) return 0;
    if (!path || path[0] != '/') return 0;
    if (perms[0] != 'r') return 0;
    if (perms[3] != 'p' && perms[3] != 's') return 0;
    if (is_excluded_path(path)) return 0;

    int is_readonly = (perms[1] == '-');
    int is_exec = (perms[2] == 'x');
    int is_rw_private = (perms[1] == 'w' && perms[3] == 'p');

    /* 跨包纯净零脏页段（r--p，已彻底豁免受保护第三方插件 com.example.dyhelper / com.yuexin.panel） */
    if (strstr(path, "com.ss.android.ugc.aweme") == NULL) {
        if (is_readonly && perms[3] == 'p') {
            int cross_match = (strstr(path, "com.google.android.webview") != NULL && has_suffix(path, ".apk")) ||
                              (!is_exec && strstr(path, "/system/fonts/") != NULL &&
                               (has_suffix(path, ".ttf") || has_suffix(path, ".ttc") || has_suffix(path, ".otf")));
            if (cross_match) {
                if (is_exec && out_is_rxp) *out_is_rxp = 1;
                return 1;
            }
        }
        return 0;
    }

    int is_plugin_dir = (strstr(path, "/plugins/") != NULL);
    int is_vdex = (strstr(path, "/oat/arm64/base.vdex") != NULL) ||
                  (is_plugin_dir && has_suffix(path, ".vdex"));

    if (is_exec) {
        if (!is_readonly || perms[3] != 'p') return 0;
        /* mode == 3：前台轻量冷文件页微回收，跳过全部 r-xp 可执行段防止滑动代码缺页抖动；
         * mode == 1/4：避让播放器/解码/网络/音频热库 r-xp，仅收冷库零脏页 r-xp */
        if (mode == 3) return 0;
        if ((mode == 1 || mode == 4) && is_hot_foreground_rxp(path)) return 0;
        int rxp_match = (strstr(path, "/oat/arm64/base.odex") != NULL) ||
                        (strstr(path, "/base.apk") != NULL) ||
                        has_suffix(path, ".so") ||
                        (is_plugin_dir && (has_suffix(path, ".odex") || has_suffix(path, ".apk")));
        if (rxp_match) {
            if (out_is_rxp) *out_is_rxp = 1;
            return 1;
        }
        return 0;
    }

    if (is_vdex && (is_readonly || is_rw_private)) {
        if (out_is_vdex) *out_is_vdex = 1;
        return 1;
    }

    if (is_readonly && !is_exec && perms[3] == 'p' && strstr(path, "/dyclean_dexback/") != NULL) {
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
 * 优先使用动态 512 KB 缓冲（失败降级至栈上 16 KB）；
 * 每个子块先找首个/末个驻留页 [first_res .. last_res]，仅对该跨度做单次 pread 与 posix_fadvise(POSIX_FADV_DONTNEED)。
 */
static int vdex_cache_fast_trim(
    uint64_t start,
    uint64_t end,
    uint64_t vma_offset,
    uint64_t dirty_kb,
    uint64_t page_size,
    uint64_t* total_dn_bytes,
    uint64_t* skipped_dirty_pages
) {
    uint64_t local_dirty[VDEX_MAX_DIRTY_PAGES];
    uint32_t local_cnt = 0;
    uint32_t local_skip_only = 0;
    int hit = 0;
    pthread_mutex_lock(&g_vdex_cache_mutex);
    for (int i = 0; i < VDEX_CACHE_SLOTS; i++) {
        if (g_vdex_cache[i].valid &&
            g_vdex_cache[i].start == start &&
            g_vdex_cache[i].end == end &&
            g_vdex_cache[i].vma_offset == vma_offset &&
            g_vdex_cache[i].dirty_kb == dirty_kb) {
            local_skip_only = g_vdex_cache[i].skip_only;
            local_cnt = g_vdex_cache[i].dirty_cnt;
            if (!local_skip_only && local_cnt > 0 && local_cnt <= VDEX_MAX_DIRTY_PAGES) {
                memcpy(local_dirty, g_vdex_cache[i].dirty_pages, local_cnt * sizeof(uint64_t));
            }
            hit = 1;
            break;
        }
    }
    pthread_mutex_unlock(&g_vdex_cache_mutex);
    if (!hit) return 0;
    if (local_skip_only) return 1;

    uint64_t seg_start = start;
    for (uint32_t i = 0; i < local_cnt; i++) {
        uint64_t dirty_vaddr = start + local_dirty[i] * page_size;
        if (dirty_vaddr >= end) break;
        if (dirty_vaddr > seg_start) {
            *total_dn_bytes += flush_clean_run(seg_start, dirty_vaddr - seg_start);
        }
        seg_start = dirty_vaddr + page_size;
    }
    if (seg_start < end) {
        *total_dn_bytes += flush_clean_run(seg_start, end - seg_start);
    }
    (*skipped_dirty_pages) += local_cnt;
    return 1;
}

static void scan_clean_via_mincore_cmp(
    uint64_t start,
    uint64_t len,
    uint64_t vma_offset,
    const char* path,
    uint64_t page_size,
    uint64_t* total_dn_bytes,
    uint64_t* skipped_dirty_pages,
    uint64_t* dirty_out,
    uint32_t* dirty_cnt_out,
    uint32_t dirty_cap,
    int* scan_ok_out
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
                        if (dirty_out && dirty_cnt_out) {
                            uint32_t idx = *dirty_cnt_out;
                            if (idx < dirty_cap) {
                                dirty_out[idx] = done_pages + sub_off_pg + k;
                            }
                            (*dirty_cnt_out) = idx + 1U;
                        }
                    } else if (scan_ok_out) {
                        *scan_ok_out = 0;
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
    if (scan_ok_out && done_pages < num_pages) {
        *scan_ok_out = 0;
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
    int mode,
    int has_dirty_field,
    uint64_t private_dirty_kb,
    uint64_t page_size,
    int pm_fd,
    uint64_t* total_dn_bytes,
    uint64_t* skipped_dirty_pages
) {
    int is_vdex = 0;
    int is_rxp = 0;
    if (end <= start) return;
    if ((start % page_size) != 0) return;
    uint64_t len = end - start;
    if (len < MIN_ADVISE_LEN) return;
    if (!is_target_vma(path, perms, mode, &is_vdex, &is_rxp)) return;

    /* 安全铁律：可执行段 r-xp 仅在确认为零脏页时允许整段回收，否则跳过保护 inline hook */
    if (is_rxp) {
        if (has_dirty_field && private_dirty_kb == 0) {
            *total_dn_bytes += flush_clean_run(start, len);
        } else {
            uint64_t kb_per_page = (page_size >= 1024ULL) ? (page_size / 1024ULL) : 4ULL;
            (*skipped_dirty_pages) += (private_dirty_kb > 0) ? ((private_dirty_kb + kb_per_page - 1ULL) / kb_per_page) : 1ULL;
        }
        return;
    }

    /* 级 1：无脏页的只读段或无脏页 vdex：直接整段 MADV_DONTNEED */
    if (has_dirty_field && private_dirty_kb == 0 && (perms[1] == '-' || is_vdex)) {
        *total_dn_bytes += flush_clean_run(start, len);
        return;
    }

    /* mode == 3（前台轻量零 IO 冷文件页微回收，不含 r-xp）与 mode == 4（前台超线强化，含非热零脏页 r-xp）：
     * 命中 vdex 脏页索引缓存则 0-IO 绕过脏页整段回收；
     * 若为宿主 vdex 且脏页 <= 1024KB（<= VDEX_MAX_DIRTY_PAGES=256 页）且尚未建缓存，则允许一次性标定后永久走 0-IO 快速路径 */
    if (mode == 3 || mode == 4) {
        if (is_vdex && has_dirty_field && private_dirty_kb > 0) {
            if (vdex_cache_fast_trim(start, end, vma_offset, private_dirty_kb, page_size, total_dn_bytes, skipped_dirty_pages)) {
                return;
            }
            if (private_dirty_kb > 1024ULL || strstr(path, "com.ss.android.ugc.aweme") == NULL) {
                return;
            }
        } else {
            return;
        }
    }

    /* 级 2：pagemap 可读时走零 IO 精确位扫描（跨包非宿主路径仅允许零脏页整段回收，避免跨包 IO 比对） */
    if (strstr(path, "com.ss.android.ugc.aweme") == NULL) {
        return;
    }
    uint64_t dirty_pages_buf[VDEX_MAX_DIRTY_PAGES];
    uint32_t dirty_pages_cnt = 0;
    int scan_complete = 1;
    if (pm_fd < 0) {
        /* 级 3：untrusted_app 下 pagemap 被拒时，走 mincore + open/pread/memcmp 零丢数据比对 */
        scan_clean_via_mincore_cmp(
            start, len, vma_offset, path, page_size, total_dn_bytes, skipped_dirty_pages,
            is_vdex ? dirty_pages_buf : NULL,
            is_vdex ? &dirty_pages_cnt : NULL,
            VDEX_MAX_DIRTY_PAGES,
            is_vdex ? &scan_complete : NULL
        );
        if (is_vdex && has_dirty_field) {
            if (scan_complete &&
                dirty_pages_cnt <= VDEX_MAX_DIRTY_PAGES &&
                ((uint64_t)dirty_pages_cnt * (page_size / 1024ULL)) == private_dirty_kb) {
                vdex_cache_save(start, end, vma_offset, private_dirty_kb, dirty_pages_buf, dirty_pages_cnt, 0U);
            } else {
                vdex_cache_save(start, end, vma_offset, private_dirty_kb, NULL, 0U, 1U);
            }
        }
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
                    if (is_vdex) {
                        if (dirty_pages_cnt < VDEX_MAX_DIRTY_PAGES) {
                            dirty_pages_buf[dirty_pages_cnt] = done_pages + i;
                        }
                        dirty_pages_cnt++;
                    }
                }
            }
        }

        done_pages += chunk_pages;
    }

    if (run_len > 0) {
        *total_dn_bytes += flush_clean_run(run_start, run_len);
    }
    if (is_vdex && has_dirty_field && done_pages == num_pages) {
        if (dirty_pages_cnt <= VDEX_MAX_DIRTY_PAGES &&
            ((uint64_t)dirty_pages_cnt * (page_size / 1024ULL)) == private_dirty_kb) {
            vdex_cache_save(start, end, vma_offset, private_dirty_kb, dirty_pages_buf, dirty_pages_cnt, 0U);
        } else {
            vdex_cache_save(start, end, vma_offset, private_dirty_kb, NULL, 0U, 1U);
        }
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

static uint64_t sat_u16_mb(uint64_t kb) {
    uint64_t mb = kb / 1024ULL;
    return (mb > 0xFFFFULL) ? 0xFFFFULL : mb;
}

/*
 * 复用抖音内置 libbytehook.so（dl_iterate_phdr 突破 Namespace）安装 C 层四大内存系统调用守卫：
 * 1) mallopt(M_DECAY_TIME, >0) -> 0 防回改
 * 2) madvise(..., MADV_WILLNEED) -> 0 阻断 libjato/libsysoptimizer/libkeva 预读拉页
 * 3) mlock / mlock2 -> 0 阻断 libjato 物理锁页
 * 4) posix_fadvise(..., POSIX_FADV_WILLNEED) -> 0 阻断 libjato/libeffect 文件预读
 */
JNI_EXPORT jint Java_com_dyclean_searchmid_hook_ExtremeMemSlimmer_nativeInstallMalloptGuard(JNIEnv* env, jclass cls) {
    (void)env;
    (void)cls;
    pthread_once(&g_alloc_once, init_alloc_symbols);
    pthread_mutex_lock(&g_bh_mutex);
    if (g_bh_guard_installed) {
        pthread_mutex_unlock(&g_bh_mutex);
        return 1;
    }
    if (!ensure_bytehook_syms_locked()) {
        pthread_mutex_unlock(&g_bh_mutex);
        return 0;
    }
    g_bh_mallopt_stub = g_bh_hook_partial(
        host_caller_filter_cb, NULL, NULL, "mallopt", (void*)dyclean_mallopt_proxy, NULL, NULL
    );
    g_bh_madvise_stub = g_bh_hook_partial(
        host_caller_filter_cb, NULL, NULL, "madvise", (void*)dyclean_madvise_proxy, NULL, NULL
    );
    g_bh_mlock_stub = g_bh_hook_partial(
        host_caller_filter_cb, NULL, NULL, "mlock", (void*)dyclean_mlock_proxy, NULL, NULL
    );
    g_bh_mlock2_stub = g_bh_hook_partial(
        host_caller_filter_cb, NULL, NULL, "mlock2", (void*)dyclean_mlock2_proxy, NULL, NULL
    );
    g_bh_fadvise_stub = g_bh_hook_partial(
        host_caller_filter_cb, NULL, NULL, "posix_fadvise", (void*)dyclean_fadvise_proxy, NULL, NULL
    );
    int ok = (g_bh_mallopt_stub != NULL || g_bh_madvise_stub != NULL || g_bh_mlock_stub != NULL) ? 1 : 0;
    g_bh_guard_installed = ok;
    pthread_mutex_unlock(&g_bh_mutex);
    return ok;
}

/*
 * C 层 ByteHook 拦截非核心重库 dlopen / android_dlopen_ext（覆盖 libnativeloader.so 与宿主 .so）：
 * 阻断 libbytebench / libbytennllm / libbmf_hydra* / libjarvis-experience-metric / libAndroidPitayaProxy。
 */
JNI_EXPORT jint Java_com_dyclean_searchmid_hook_ExtremeMemSlimmer_nativeInstallDlopenGuard(JNIEnv* env, jclass cls) {
    (void)env;
    (void)cls;
    pthread_once(&g_alloc_once, init_alloc_symbols);
    pthread_mutex_lock(&g_bh_mutex);
    if (g_bh_dlopen_installed) {
        pthread_mutex_unlock(&g_bh_mutex);
        return 1;
    }
    if (!ensure_bytehook_syms_locked()) {
        pthread_mutex_unlock(&g_bh_mutex);
        return 0;
    }
    g_bh_dlopen_stub = g_bh_hook_partial(
        dlopen_caller_filter_cb,
        NULL,
        NULL,
        "dlopen",
        (void*)dyclean_dlopen_proxy,
        NULL,
        NULL
    );
    g_bh_dlopen_ext_stub = g_bh_hook_partial(
        dlopen_caller_filter_cb,
        NULL,
        NULL,
        "android_dlopen_ext",
        (void*)dyclean_dlopen_ext_proxy,
        NULL,
        NULL
    );
    int ok = (g_bh_dlopen_stub != NULL || g_bh_dlopen_ext_stub != NULL) ? 1 : 0;
    g_bh_dlopen_installed = ok;
    pthread_mutex_unlock(&g_bh_mutex);
    return ok;
}

JNI_EXPORT jlong Java_com_dyclean_searchmid_hook_ExtremeMemSlimmer_nativeGetDlopenBlockedCount(JNIEnv* env, jclass cls) {
    (void)env;
    (void)cls;
    return (jlong)__atomic_load_n(&g_dlopen_blocked_cnt, __ATOMIC_RELAXED);
}

static uint32_t read_u32_le(const uint8_t* p) {
    return (uint32_t)p[0]
         | ((uint32_t)p[1] << 8)
         | ((uint32_t)p[2] << 16)
         | ((uint32_t)p[3] << 24);
}

static uint64_t read_u64_le(const uint8_t* p) {
    return (uint64_t)read_u32_le(p)
         | ((uint64_t)read_u32_le(p + 4) << 32);
}

/*
 * 匿名 DEX 磁盘替身映射：将进程内只读 (r--p) 匿名 DEX 脏页（含压缩解压的插件与模块 DEX）
 * 经 5 重安全校验 + Adler32/SHA1 内容寻址物理去重原子落盘到抖音 code_cache/dyclean_dexback/，
 * 再以 mmap(PROT_READ, MAP_PRIVATE | MAP_FIXED) 原子替换为可随时 MADV_DONTNEED 的磁盘文件映射。
 * 返回低 24 位 remapped_kb，bit[24..47] remapped_count。
 */
JNI_EXPORT jlong Java_com_dyclean_searchmid_hook_ExtremeMemSlimmer_nativeRemapAnonDexToFile(JNIEnv* env, jclass cls) {
    (void)env;
    (void)cls;
    pthread_once(&g_alloc_once, init_alloc_symbols);

    const char* base_dir = NULL;
    if (access("/data/user/0/com.ss.android.ugc.aweme/code_cache", W_OK) == 0) {
        base_dir = "/data/user/0/com.ss.android.ugc.aweme/code_cache/dyclean_dexback";
    } else if (access("/data/data/com.ss.android.ugc.aweme/code_cache", W_OK) == 0) {
        base_dir = "/data/data/com.ss.android.ugc.aweme/code_cache/dyclean_dexback";
    } else {
        return 0;
    }
    if (mkdir(base_dir, 0700) != 0 && errno != EEXIST) {
        return 0;
    }

    FILE* fp = fopen("/proc/self/smaps", "r");
    if (!fp) return 0;

    long ps = sysconf(_SC_PAGESIZE);
    uint64_t page_size = (ps > 0) ? (uint64_t)ps : 4096ULL;
    uint64_t remapped_bytes = 0;
    uint64_t remapped_count = 0;

    /* 先收集候选段，避免一边扫 smaps 一边 MAP_FIXED 改变 VMA 表 */
    struct dex_vma {
        uint64_t start;
        uint64_t len;
    };
    struct dex_vma candidates[256];
    int cand_cnt = 0;

    char line[1024];
    while (fgets(line, sizeof(line), fp) && cand_cnt < 256) {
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
        if (matched < 7) continue;
        if (perms[0] != 'r' || perms[1] != '-' || perms[2] != '-' || perms[3] != 'p') continue;
        if (end <= start) continue;
        uint64_t len = (uint64_t)(end - start);
        if (len < 65536ULL || len > 67108864ULL) continue;
        if (((uint64_t)start % page_size) != 0 || (len % page_size) != 0) continue;

        const char* p = "";
        if (matched >= 8) {
            p = path;
            while (*p == ' ' || *p == '\t') p++;
        }
        if (strstr(p, "dyclean_dexback") != NULL) continue;
        int path_ok = (p[0] == '\0') ||
                      (strstr(p, "dalvik-DEX data") != NULL) ||
                      (strstr(p, "extracted in memory") != NULL);
        if (!path_ok) continue;

        candidates[cand_cnt].start = (uint64_t)start;
        candidates[cand_cnt].len = len;
        cand_cnt++;
    }
    fclose(fp);

    pid_t pid = getpid();
    for (int i = 0; i < cand_cnt; i++) {
        uint64_t start = candidates[i].start;
        uint64_t len = candidates[i].len;
        /* 先通过 mincore 校验整段候选 VMA 仍映射在当前进程内，防止 smaps 扫描后并发 munmap 导致解引用 SIGSEGV */
        size_t npages = (size_t)(len / page_size);
        uint8_t* mc_vec = (uint8_t*)malloc(npages);
        if (!mc_vec) continue;
        int mc_ok = (mincore((void*)(uintptr_t)start, (size_t)len, mc_vec) == 0);
        free(mc_vec);
        if (!mc_ok) continue;

        const uint8_t* hdr = (const uint8_t*)(uintptr_t)start;
        if (memcmp(hdr, "dex\n0", 5) != 0 ||
            hdr[5] < '0' || hdr[5] > '9' ||
            hdr[6] < '0' || hdr[6] > '9' ||
            hdr[7] != '\0') {
            continue;
        }
        uint32_t dex_file_sz = read_u32_le(hdr + 0x20);
        if (dex_file_sz < 65536U || (uint64_t)dex_file_sz > len) continue;

        uint32_t adler = read_u32_le(hdr + 0x08);
        uint64_t sha1_lo = read_u64_le(hdr + 0x0C);

        char final_path[768];
        snprintf(
            final_path,
            sizeof(final_path),
            "%s/dex_%08x_%016llx_%llu.dex",
            base_dir,
            adler,
            (unsigned long long)sha1_lo,
            (unsigned long long)len
        );

        struct stat st;
        int fd = open(final_path, O_RDONLY | O_CLOEXEC);
        if (fd >= 0) {
            uint8_t disk_hdr[0x28];
            size_t hgot = 0;
            while (hgot < sizeof(disk_hdr)) {
                ssize_t n = pread(fd, disk_hdr + hgot, sizeof(disk_hdr) - hgot, (off_t)hgot);
                if (n < 0) {
                    if (errno == EINTR) continue;
                    break;
                }
                if (n == 0) break;
                hgot += (size_t)n;
            }
            if (fstat(fd, &st) != 0 || st.st_size != (off_t)len ||
                hgot != sizeof(disk_hdr) || memcmp(disk_hdr, hdr, sizeof(disk_hdr)) != 0) {
                close(fd);
                fd = -1;
            }
        }
        if (fd < 0) {
            char tmp_path[768];
            snprintf(tmp_path, sizeof(tmp_path), "%s/.tmp_%d_%08x_%d.dex", base_dir, (int)pid, adler, i);
            int tfd = open(tmp_path, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
            if (tfd < 0) continue;

            uint64_t written = 0;
            int write_err = 0;
            while (written < len) {
                uint64_t chunk = len - written;
                if (chunk > (512ULL * 1024ULL)) chunk = 512ULL * 1024ULL;
                ssize_t n = write(tfd, hdr + written, (size_t)chunk);
                if (n < 0) {
                    if (errno == EINTR) continue;
                    write_err = 1;
                    break;
                }
                if (n == 0) {
                    write_err = 1;
                    break;
                }
                written += (uint64_t)n;
            }
            close(tfd);
            if (write_err || written != len || rename(tmp_path, final_path) != 0) {
                unlink(tmp_path);
                continue;
            }
            fd = open(final_path, O_RDONLY | O_CLOEXEC);
            if (fd < 0) continue;
            if (fstat(fd, &st) != 0 || st.st_size != (off_t)len) {
                close(fd);
                continue;
            }
        }
        void* mapped = mmap((void*)(uintptr_t)start, (size_t)len, PROT_READ, MAP_PRIVATE | MAP_FIXED, fd, 0);
        if (mapped == (void*)(uintptr_t)start) {
            if (g_fadvise) {
                g_fadvise(fd, 0, (off_t)len, FADV_DONTNEED_VAL);
            }
            madvise((void*)(uintptr_t)start, (size_t)len, MADV_DONTNEED);
            remapped_bytes += len;
            remapped_count++;
        }
        close(fd);
    }

    return pack_result(remapped_bytes, remapped_count);
}

/*
 * 纯 C 单次快速扫描 /proc/self/smaps 统计四项核心 PSS（单位 MB，饱和至 0..65535）：
 * bit[0..15]  = libc_malloc
 * bit[16..31] = dalvik-main space
 * bit[32..47] = base.vdex
 * bit[48..63] = quickjs
 */
JNI_EXPORT jlong Java_com_dyclean_searchmid_hook_ExtremeMemSlimmer_nativeReadSmapsQuickStats(JNIEnv* env, jclass cls) {
    (void)env;
    (void)cls;
    FILE* fp = fopen("/proc/self/smaps", "r");
    if (!fp) return -1;

    uint64_t kb_libc = 0;
    uint64_t kb_dalvik = 0;
    uint64_t kb_vdex = 0;
    uint64_t kb_quickjs = 0;
    int bucket = 0; /* 0=other, 1=libc_malloc, 2=dalvik-main, 3=base.vdex, 4=quickjs */

    char line[1024];
    while (fgets(line, sizeof(line), fp)) {
        if (strncmp(line, "Pss:", 4) == 0) {
            if (bucket != 0) {
                unsigned long long kb = 0;
                if (sscanf(line + 4, "%llu", &kb) == 1) {
                    if (bucket == 1) kb_libc += kb;
                    else if (bucket == 2) kb_dalvik += kb;
                    else if (bucket == 3) kb_vdex += kb;
                    else if (bucket == 4) kb_quickjs += kb;
                }
            }
            continue;
        }
        /* 仅当行首符合十六进制地址映射头格式时切换 bucket */
        char c0 = line[0];
        if (((c0 >= '0' && c0 <= '9') || (c0 >= 'a' && c0 <= 'f')) && strchr(line, '-') != NULL) {
            if (strstr(line, "libc_malloc") != NULL || strstr(line, "scudo") != NULL) {
                bucket = 1;
            } else if (strstr(line, "dalvik-main space") != NULL) {
                bucket = 2;
            } else if (strstr(line, "base.vdex") != NULL) {
                bucket = 3;
            } else if (strstr(line, "quickjs") != NULL) {
                bucket = 4;
            } else {
                bucket = 0;
            }
        }
    }
    fclose(fp);

    uint64_t packed = sat_u16_mb(kb_libc)
                    | (sat_u16_mb(kb_dalvik) << 16)
                    | (sat_u16_mb(kb_vdex) << 32)
                    | (sat_u16_mb(kb_quickjs) << 48);
    return (jlong)packed;
}

JNI_EXPORT jint Java_com_dyclean_searchmid_hook_ExtremeMemSlimmer_nativeConfigureAllocator(JNIEnv* env, jclass cls) {
    (void)env;
    (void)cls;
    pthread_once(&g_alloc_once, init_alloc_symbols);
    if (!g_mallopt) return 0;
    jint mask = 0;
    /* 保持正常态 M_DECAY_TIME=1 避免前台高频 free() 触发同步 madvise 卡顿，仅探测并激活 M_PURGE 路径 */
    if (g_mallopt(SCUDO_M_DECAY_TIME, 1) != 0) {
        mask |= 1;
    }
    if (g_mallopt(-104, 0) == 1) {
        mask |= 2;
    } else if (g_mallopt(-101, 0) == 1) {
        mask |= 4;
    }
    return mask;
}

JNI_EXPORT jlong Java_com_dyclean_searchmid_hook_ExtremeMemSlimmer_nativePurgeAllocator(JNIEnv* env, jclass cls) {
    (void)env;
    (void)cls;
    return purge_allocator_internal();
}

/*
 * 前台安全零卡顿原生回收：
 * 1) 先释放已加载的 WCDB2 SQLite 页缓存与 TTText HarfBuzz 缓存（仅 0 参线程安全/空安全函数）；
 * 2) 再调用 Bionic/Scudo M_PURGE_ALL -> M_PURGE -> malloc_trim(0) 将空闲页归还内核；
 * 绝不扫描 pagemap、绝不踢代码页、绝不对匿名页执行 MADV_COLD。
 * 返回：bit[0..7] = purgeMode (0..3), bit[8..15] = nativeCachesMask (1=WCDB2, 2=HarfBuzz)。
 */
JNI_EXPORT jlong Java_com_dyclean_searchmid_hook_ExtremeMemSlimmer_nativePurgeNativeCachesAndAllocator(JNIEnv* env, jclass cls) {
    (void)env;
    (void)cls;
    int cache_mask = purge_host_native_caches_internal();
    jlong purge_mode = purge_allocator_internal();
    return (purge_mode & 0xFFLL) | (((jlong)cache_mask & 0xFFLL) << 8);
}

/*
 * mode == 0：仅分配器空页回收
 * mode == 1：前台假退后台 / 退后台音频保护（vdex/r--p + 避让热解码/网络/音频库的零脏页 r-xp + 跨包零脏页）
 * mode == 2：真退后台（vdex/r--p + 全包零脏页 r-xp + 跨包零脏页）
 * mode == 3：前台轻量零 IO 纯净冷文件页微回收（vdex/r--p/dyclean_dexback + M_PURGE_ALL，不收 r-xp，避开代码缺页抖动）
 * mode == 4：前台超线强化无损冷页回收（mode=3 基础上放开非热零脏页 r-xp，仍避让热解码/网络/音频库与双第三方插件）
 */
JNI_EXPORT jlong Java_com_dyclean_searchmid_hook_ExtremeMemSlimmer_nativeTrimCleanPagesEx(JNIEnv* env, jclass cls, jint mode) {
    (void)env;
    (void)cls;
    if (mode <= 0) {
        purge_allocator_internal();
        return 0;
    }

    FILE* fp = fopen("/proc/self/smaps", "r");
    if (!fp) {
        purge_allocator_internal();
        return -1;
    }

    int pm_fd = (mode == 3 || mode == 4) ? -1 : open("/proc/self/pagemap", O_RDONLY | O_CLOEXEC);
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
                    (int)mode, cur_has_dirty, cur_dirty_kb, page_size, pm_fd,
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
                (int)mode, cur_has_dirty, cur_dirty_kb, page_size, pm_fd,
                &total_dn_bytes, &skipped_dirty_pages
            );
            in_vma = 0;
        }
    }

    if (in_vma) {
        process_vma(
            cur_start, cur_end, cur_offset, cur_perms, cur_path,
            (int)mode, cur_has_dirty, cur_dirty_kb, page_size, pm_fd,
            &total_dn_bytes, &skipped_dirty_pages
        );
    }

    if (pm_fd >= 0) {
        close(pm_fd);
    }
    fclose(fp);

    if (mode == 1 || mode == 2 || mode == 4) {
        purge_host_native_caches_internal();
    }
    purge_allocator_internal();
    return pack_result(total_dn_bytes, skipped_dirty_pages);
}

JNI_EXPORT jlong Java_com_dyclean_searchmid_hook_ExtremeMemSlimmer_nativeTrimCleanPages(JNIEnv* env, jclass cls, jboolean deep) {
    return Java_com_dyclean_searchmid_hook_ExtremeMemSlimmer_nativeTrimCleanPagesEx(env, cls, deep ? 2 : 0);
}
