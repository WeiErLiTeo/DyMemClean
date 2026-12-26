"""Real ARM64 ELF & runtime verification for libdymemtrim.so and Kotlin JNI bindings.
Run from project root: python3 tools/test_native_so.py.
"""
from pathlib import Path
import ctypes
import json
import os
import re
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
SO_PATH = ROOT / "app/src/main/jniLibs/arm64-v8a/libdymemtrim.so"
KOTLIN_SLIMMER = ROOT / "app/src/main/java/com/dyclean/searchmid/hook/ExtremeMemSlimmer.kt"
C_SRC = ROOT / "native/dymemtrim.c"
CPP_SRC = ROOT / "native/dymemtrim_cpp.cpp"


class NativeLibraryVerification(unittest.TestCase):
    def test_elf_triage_and_minimal_dependencies(self):
        self.assertTrue(SO_PATH.is_file(), "libdymemtrim.so missing")
        raw = subprocess.check_output(
            ["craft-anything-cli", "--format", "json", "triage", str(SO_PATH)],
            text=True,
        )
        res = json.loads(raw)["result"]
        self.assertEqual(res["architecture"], "arm64")
        self.assertEqual(res["bits"], 64)
        libs = set(res["libraries"])
        self.assertTrue(libs.issubset({"libc.so", "libdl.so", "liblog.so"}), f"unexpected deps: {libs}")

    def test_kotlin_external_declarations_match_jni_exports(self):
        kt = KOTLIN_SLIMMER.read_text()
        declared = set(re.findall(r"private external fun (\w+)\(", kt))
        self.assertGreaterEqual(len(declared), 12)

        raw = subprocess.check_output(
            ["craft-anything-cli", "--format", "json", "native-layout-show", str(SO_PATH)],
            text=True,
        )
        exports = json.loads(raw)["result"].get("exports") or []
        prefix = "Java_com_dyclean_searchmid_hook_ExtremeMemSlimmer_"
        exported = {
            s["name"][len(prefix):]
            for s in exports
            if isinstance(s, dict) and s.get("name", "").startswith(prefix)
        }
        missing = declared - exported
        self.assertEqual(missing, set(), f"Missing JNI exports: {missing}")

    def test_dlopen_and_mallopt_safety_invariants(self):
        c_text = C_SRC.read_text()
        kt_text = KOTLIN_SLIMMER.read_text()
        # Real Douyin 41.5.0 library uses hyphen, not underscore
        self.assertIn("libbytennllm-jni.so", c_text)
        self.assertIn("libmali_gpu_perf_counter.so", c_text)
        # Never block libraries with host DT_NEEDED reverse dependencies OR unguarded DEX <clinit>/state machines
        blocked_fn = c_text.split("is_blocked_dlopen_target(", 1)[1].split("\n}", 1)[0]
        for forbidden in (
            "libbytebench.so",
            "libbmf_hydra_lite.so",
            "libbytenn.so",
            "libbytennllm.so",
            "libjarvis-binder.so",
            "libjarvis-stacktrace.so",
            "liblighten-bitmap-monitor.so",
        ):
            self.assertNotIn(f'"{forbidden}"', blocked_fn)
        # LightenBitmapMonitor must be blocked cleanly in Java hook before sInitialized flips
        self.assertIn("com.bytedance.lighten.core.bitmap.monitor.LightenBitmapMonitor", kt_text)
        # ART SetIdealFootprint / TargetUtilization / HWUI ResourceCache / JIT GC hooks must be present
        for sym in (
            "optimize_gc_step",
            "nativeSetTargetUtilization",
            "nativeResourceCacheOpt",
            "adjustJitCodeCacheGcThreshold",
        ):
            self.assertIn(sym, kt_text)
        # Decay clamp must guard both negative (Scudo disable) and >1s values, keeping >= 1s to avoid jank
        mallopt_fn = c_text.split("dyclean_mallopt_proxy(", 1)[1].split("\n}", 1)[0]
        self.assertIn("value < 0 || value > 1", mallopt_fn)
        # Never invoke unguarded unwindstack::ElfClearCache()
        purge_fn = c_text.split("purge_host_native_caches_internal(", 1)[1].split("\n}", 1)[0]
        self.assertNotIn("ElfClearCache", purge_fn)
        self.assertIn("WCDBCorePurgeAllDatabase", purge_fn)
        self.assertIn("PurgeHarfBuzzCache", purge_fn)

    def test_runtime_dlopen_and_safe_calls_on_arm64(self):
        # Android linker forbids dlopen from shared storage (/storage/emulated/0); stage into executable tmpdir
        tmp_base = os.environ.get("TMPDIR", "/data/user/0/com.agy/files/usr/tmp")
        with tempfile.TemporaryDirectory(dir=tmp_base if os.path.isdir(tmp_base) else None) as td:
            staged = Path(td) / "libdymemtrim.so"
            shutil.copy2(SO_PATH, staged)
            staged.chmod(0o755)
            lib = ctypes.CDLL(str(staged))

            cfg_fn = lib.Java_com_dyclean_searchmid_hook_ExtremeMemSlimmer_nativeConfigureAllocator
            cfg_fn.argtypes = [ctypes.c_void_p, ctypes.c_void_p]
            cfg_fn.restype = ctypes.c_int32
            cfg_mask = cfg_fn(None, None)
            self.assertGreaterEqual(cfg_mask, 0)

            purge_fn = lib.Java_com_dyclean_searchmid_hook_ExtremeMemSlimmer_nativePurgeAllocator
            purge_fn.argtypes = [ctypes.c_void_p, ctypes.c_void_p]
            purge_fn.restype = ctypes.c_int64
            purge_mode = purge_fn(None, None)
            self.assertIn(purge_mode, (0, 1, 2, 3))

            combo_fn = lib.Java_com_dyclean_searchmid_hook_ExtremeMemSlimmer_nativePurgeNativeCachesAndAllocator
            combo_fn.argtypes = [ctypes.c_void_p, ctypes.c_void_p]
            combo_fn.restype = ctypes.c_int64
            packed = combo_fn(None, None)
            # In python process neither libwcdb2.so nor libtttext_lite.so is loaded -> cache_mask must be 0 and no crash
            self.assertEqual((packed >> 8) & 0xFF, 0)
            self.assertIn(packed & 0xFF, (0, 1, 2, 3))

            stats_fn = lib.Java_com_dyclean_searchmid_hook_ExtremeMemSlimmer_nativeReadSmapsQuickStats
            stats_fn.argtypes = [ctypes.c_void_p, ctypes.c_void_p]
            stats_fn.restype = ctypes.c_int64
            self.assertGreaterEqual(stats_fn(None, None), 0)

            trim0_fn = lib.Java_com_dyclean_searchmid_hook_ExtremeMemSlimmer_nativeTrimCleanPagesEx
            trim0_fn.argtypes = [ctypes.c_void_p, ctypes.c_void_p, ctypes.c_int32]
            trim0_fn.restype = ctypes.c_int64
            self.assertEqual(trim0_fn(None, None, 0), 0)
            self.assertEqual(trim0_fn(None, None, -1), 0)

            blocked_fn = lib.Java_com_dyclean_searchmid_hook_ExtremeMemSlimmer_nativeGetDlopenBlockedCount
            blocked_fn.argtypes = [ctypes.c_void_p, ctypes.c_void_p]
            blocked_fn.restype = ctypes.c_int64
            self.assertEqual(blocked_fn(None, None), 0)

    def test_cpp_protects_background_audio_and_version_bumped(self):
        cpp = CPP_SRC.read_text()
        self.assertIn("C++17-ARM64-v7.0.2", cpp)
        self.assertIn("libttmplayer", cpp)
        self.assertIn("libbyteaudio", cpp)


if __name__ == "__main__":
    unittest.main(verbosity=2)
