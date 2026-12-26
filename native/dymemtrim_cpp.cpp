#include <jni.h>
#include <dlfcn.h>
#include <fcntl.h>
#include <pthread.h>
#include <unistd.h>
#include <sys/mman.h>
#include <cstdint>
#include <cstring>
#include <cstdlib>

#ifndef M_PURGE
#define M_PURGE (-101)
#endif
#ifndef M_PURGE_ALL
#define M_PURGE_ALL (-104)
#endif
#ifndef MADV_COLD
#define MADV_COLD 20
#endif

namespace dyclean::mem {

// Zero-dependency C++17 string view (avoids NDK libc++ __libcpp_verbose_abort)
struct StrView {
    const char* ptr = nullptr;
    size_t len = 0;

    constexpr StrView() noexcept = default;
    constexpr StrView(const char* p, size_t n) noexcept : ptr(p), len(n) {}
    template <size_t N>
    constexpr StrView(const char (&lit)[N]) noexcept : ptr(lit), len(N - 1) {}

    constexpr bool empty() const noexcept { return len == 0; }
    constexpr char operator[](size_t i) const noexcept { return ptr[i]; }

    constexpr StrView sub(size_t pos, size_t count = static_cast<size_t>(-1)) const noexcept {
        if (pos >= len) return {};
        size_t avail = len - pos;
        return {ptr + pos, (count < avail) ? count : avail};
    }

    size_t find(char ch, size_t pos = 0) const noexcept {
        if (pos >= len) return static_cast<size_t>(-1);
        const void* p = std::memchr(ptr + pos, static_cast<unsigned char>(ch), len - pos);
        return p ? static_cast<size_t>(static_cast<const char*>(p) - ptr) : static_cast<size_t>(-1);
    }

    bool starts_with(StrView prefix) const noexcept {
        return len >= prefix.len && (prefix.len == 0 || std::memcmp(ptr, prefix.ptr, prefix.len) == 0);
    }

    bool equals(StrView other) const noexcept {
        return len == other.len && (len == 0 || std::memcmp(ptr, other.ptr, len) == 0);
    }

    bool contains(StrView needle) const noexcept {
        if (needle.empty()) return true;
        if (needle.len > len) return false;
        const size_t limit = len - needle.len;
        const char first = needle.ptr[0];
        for (size_t i = 0; i <= limit; ++i) {
            if (ptr[i] == first && std::memcmp(ptr + i, needle.ptr, needle.len) == 0) {
                return true;
            }
        }
        return false;
    }
};

constexpr size_t kNpos = static_cast<size_t>(-1);

struct SmapsStats {
    int64_t pss_kb = 0;
    int64_t private_dirty_kb = 0;
    int64_t swap_pss_kb = 0;
    int64_t cold_advised_kb = 0;
    int64_t purge_ok = 0;
};

static inline int64_t parse_leading_int64(StrView s) noexcept {
    size_t i = 0;
    while (i < s.len && (s[i] == ' ' || s[i] == '\t')) ++i;
    int64_t v = 0;
    while (i < s.len && s[i] >= '0' && s[i] <= '9') {
        v = v * 10 + (s[i] - '0');
        ++i;
    }
    return v;
}

static inline bool parse_hex_val(StrView sv, uintptr_t& out) noexcept {
    if (sv.empty() || sv.len > 16) return false;
    uintptr_t acc = 0;
    for (size_t i = 0; i < sv.len; ++i) {
        char c = sv[i];
        acc <<= 4;
        if (c >= '0' && c <= '9') acc |= static_cast<uintptr_t>(c - '0');
        else if (c >= 'a' && c <= 'f') acc |= static_cast<uintptr_t>(c - 'a' + 10);
        else if (c >= 'A' && c <= 'F') acc |= static_cast<uintptr_t>(c - 'A' + 10);
        else return false;
    }
    out = acc;
    return true;
}

static inline bool parse_hex_range(StrView line, uintptr_t& start, uintptr_t& end) noexcept {
    size_t dash = line.find('-');
    if (dash == kNpos || dash == 0 || dash > 16) return false;
    size_t space = line.find(' ', dash + 1);
    if (space == kNpos) return false;
    return parse_hex_val(line.sub(0, dash), start) &&
           parse_hex_val(line.sub(dash + 1, space - dash - 1), end);
}

static inline bool is_protected_vma(StrView name) noexcept {
    if (name.empty()) return false;
    static constexpr StrView kProtected[] = {
        "[stack", "[vdso]", "[vvar]", "[vectors]",
        "dalvik-", "scudo:", "libc_malloc",
        "libhwui", "libskia", "libGLES", "libvulkan", "libEGL",
        "GraphicBuffer", "gralloc", "RenderThread", "renderthread",
        "libandroid_runtime", "libart.so", "libc.so",
        "libmetasec", "libbdbadger", "libdymemtrim",
        "com.example.dyhelper", "com.yuexin.panel", "dyhelper", "yuexin",
        "libttmplayer", "libbyteaudio", "libaudioeffect", "audiotrack",
        "libttmaudioprocess", "libttffmpeg", "ttmplayer", "byteaudio",
        "audioeffect", "ttmaudioprocess", "audio", "Audio", "aaudio", "opensles",
        "/dev/", "dmabuf", "kgsl", "ashmem"
    };
    for (const auto& p : kProtected) {
        if (name.contains(p)) return true;
    }
    return false;
}

static void read_smaps_rollup(SmapsStats& out) noexcept {
    int fd = ::open("/proc/self/smaps_rollup", O_RDONLY | O_CLOEXEC);
    if (fd < 0) return;
    char buf[4096];
    ssize_t n = ::read(fd, buf, sizeof(buf) - 1);
    ::close(fd);
    if (n <= 0) return;
    buf[n] = '\0';

    StrView content(buf, static_cast<size_t>(n));
    size_t pos = 0;
    while (pos < content.len) {
        size_t nl = content.find('\n', pos);
        if (nl == kNpos) nl = content.len;
        StrView line = content.sub(pos, nl - pos);
        pos = nl + 1;
        if (line.starts_with("Pss:")) {
            out.pss_kb = parse_leading_int64(line.sub(4));
        } else if (line.starts_with("Private_Dirty:")) {
            out.private_dirty_kb = parse_leading_int64(line.sub(14));
        } else if (line.starts_with("SwapPss:")) {
            out.swap_pss_kb = parse_leading_int64(line.sub(8));
        }
    }
}

static int g_cold_scan_busy = 0;

static int64_t advise_cold_large_anon_vmas(int64_t min_cold_kb) noexcept {
    if (__atomic_exchange_n(&g_cold_scan_busy, 1, __ATOMIC_ACQ_REL) != 0) {
        return 0;
    }
    int fd = ::open("/proc/self/smaps", O_RDONLY | O_CLOEXEC);
    if (fd < 0) {
        __atomic_store_n(&g_cold_scan_busy, 0, __ATOMIC_RELEASE);
        return 0;
    }

    char io_buf[32768];
    char line_buf[1024];
    size_t line_len = 0;

    uintptr_t cur_start = 0;
    uintptr_t cur_end = 0;
    bool cur_candidate = false;
    int64_t cur_priv_dirty_kb = 0;
    int64_t total_advised_kb = 0;
    int advised_segments = 0;
    constexpr int kMaxSegmentsPerPass = 128;

    auto flush_vma = [&]() noexcept {
        if (!cur_candidate || advised_segments >= kMaxSegmentsPerPass) return;
        if (cur_end > cur_start && cur_priv_dirty_kb >= min_cold_kb) {
            size_t len = static_cast<size_t>(cur_end - cur_start);
            if (len >= static_cast<size_t>(min_cold_kb) * 1024u && len <= 64u * 1024u * 1024u) {
                if (::madvise(reinterpret_cast<void*>(cur_start), len, MADV_COLD) == 0) {
                    total_advised_kb += cur_priv_dirty_kb;
                    ++advised_segments;
                }
            }
        }
        cur_candidate = false;
        cur_priv_dirty_kb = 0;
    };

    auto process_line = [&](StrView line) noexcept {
        if (line.len > 20 && line.find('-') != kNpos && line.find(' ') != kNpos) {
            uintptr_t s = 0, e = 0;
            if (parse_hex_range(line, s, e)) {
                flush_vma();
                cur_start = s;
                cur_end = e;
                cur_priv_dirty_kb = 0;
                cur_candidate = false;
                size_t sp1 = line.find(' ');
                if (sp1 != kNpos && sp1 + 5 <= line.len) {
                    StrView perms = line.sub(sp1 + 1, 4);
                    if (perms.equals("rw-p")) {
                        size_t col = 0;
                        size_t idx = 0;
                        while (idx < line.len && col < 5) {
                            while (idx < line.len && line[idx] != ' ') ++idx;
                            while (idx < line.len && line[idx] == ' ') ++idx;
                            ++col;
                        }
                        StrView vma_name = (idx < line.len) ? line.sub(idx) : StrView{};
                        if (!is_protected_vma(vma_name)) {
                            if (vma_name.empty() || vma_name.starts_with("[anon:")) {
                                cur_candidate = true;
                            }
                        }
                    }
                }
                return;
            }
        }
        if (cur_candidate && line.starts_with("Private_Dirty:")) {
            cur_priv_dirty_kb = parse_leading_int64(line.sub(14));
        }
    };

    for (;;) {
        ssize_t n = ::read(fd, io_buf, sizeof(io_buf));
        if (n <= 0) break;
        for (ssize_t i = 0; i < n; ++i) {
            char c = io_buf[i];
            if (c == '\n') {
                process_line(StrView(line_buf, line_len));
                line_len = 0;
            } else if (line_len + 1 < sizeof(line_buf)) {
                line_buf[line_len++] = c;
            }
        }
    }
    if (line_len > 0) {
        process_line(StrView(line_buf, line_len));
    }
    flush_vma();
    ::close(fd);
    __atomic_store_n(&g_cold_scan_busy, 0, __ATOMIC_RELEASE);
    return total_advised_kb;
}

using mallopt_fn = int (*)(int, int);
static pthread_once_t g_cpp_mallopt_once = PTHREAD_ONCE_INIT;
static mallopt_fn g_mallopt_fn = nullptr;
static int g_cpp_purge_busy = 0;
static int64_t g_cpp_last_purge_code = 0;

static void resolve_mallopt_once() noexcept {
    g_mallopt_fn = reinterpret_cast<mallopt_fn>(::dlsym(RTLD_DEFAULT, "mallopt"));
}

static int64_t purge_bionic_allocator() noexcept {
    pthread_once(&g_cpp_mallopt_once, resolve_mallopt_once);
    if (!g_mallopt_fn) return 0;
    if (__atomic_exchange_n(&g_cpp_purge_busy, 1, __ATOMIC_ACQ_REL) != 0) {
        return __atomic_load_n(&g_cpp_last_purge_code, __ATOMIC_RELAXED);
    }
    int64_t code = 0;
    if (g_mallopt_fn(M_PURGE_ALL, 0) == 1) {
        code = 2;
    } else if (g_mallopt_fn(M_PURGE, 0) == 1) {
        code = 1;
    }
    __atomic_store_n(&g_cpp_last_purge_code, code, __ATOMIC_RELAXED);
    __atomic_store_n(&g_cpp_purge_busy, 0, __ATOMIC_RELEASE);
    return code;
}

} // namespace dyclean::mem

extern "C" {

JNIEXPORT jstring JNICALL
Java_com_dyclean_searchmid_hook_ExtremeMemSlimmer_nativeCppEngineVersion(
    JNIEnv* env,
    jclass /*clazz*/
) {
    return env->NewStringUTF("C++17-ARM64-v7.0.2");
}

JNIEXPORT jlongArray JNICALL
Java_com_dyclean_searchmid_hook_ExtremeMemSlimmer_nativeCppAnalyzeAndPageout(
    JNIEnv* env,
    jclass /*clazz*/,
    jint mode,
    jint minColdKb
) {
    dyclean::mem::SmapsStats stats{};
    const int64_t threshold_kb = (minColdKb >= 256) ? static_cast<int64_t>(minColdKb) : 512;

    if (mode >= 1) {
        stats.cold_advised_kb = dyclean::mem::advise_cold_large_anon_vmas(threshold_kb);
    }
    stats.purge_ok = dyclean::mem::purge_bionic_allocator();
    dyclean::mem::read_smaps_rollup(stats);

    jlongArray arr = env->NewLongArray(5);
    if (!arr) return nullptr;
    jlong out[5] = {
        static_cast<jlong>(stats.pss_kb),
        static_cast<jlong>(stats.private_dirty_kb),
        static_cast<jlong>(stats.swap_pss_kb),
        static_cast<jlong>(stats.cold_advised_kb),
        static_cast<jlong>(stats.purge_ok)
    };
    env->SetLongArrayRegion(arr, 0, 5, out);
    return arr;
}

} // extern "C"
