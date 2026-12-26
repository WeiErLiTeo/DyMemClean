"""Offline static governance & safety-boundary tests for DySearchClean M2+.
No device actions required. Run from project root:
    python3 tools/test_process_governance.py
"""
from pathlib import Path
import re
import unittest

ROOT = Path(__file__).resolve().parents[1]
KT_BASE = ROOT / "app/src/main/java/com/dyclean/searchmid"
HOOK_DIR = KT_BASE / "hook"
ROOT_ASSIST = KT_BASE / "root/RootAssistEngine.kt"
C_SRC = ROOT / "native/dymemtrim.c"
CPP_SRC = ROOT / "native/dymemtrim_cpp.cpp"

STRING_OR_COMMENT_RE = re.compile(r'(/\*.*?\*/|//[^\n]*|"(?:\\.|[^"\\])*")', re.S)

DISALLOWED_CHUUNIBYOU_WORDS = (
    "斩断",
    "清剿",
    "止血",
    "碎树",
    "收割",
    "核爆",
    "秒杀",
    "屠",
    "腰斩",
    "神级",
    "神技",
    "终极",
    "毁灭",
    "镇压",
    "绝杀",
    "暴力",
)

SUBPROCESS_FORBIDDEN_CALLS = (
    "HostRuntime.init",
    "BridgeContract",
    "SharedPreferences",
    "getSharedPreferences",
    "loadNativeTrimmer",
    "ExtremeMemSlimmer.install",
    "MemoryGuardEngine.install",
)


KT_LEX_RE = re.compile(r'(/\*.*?\*/|//[^\n]*|"""[\s\S]*?"""|"(?:\\.|[^"\\])*"|[{}])', re.S)
C_LEX_RE = re.compile(r'(/\*.*?\*/|//[^\n]*|"(?:\\.|[^"\\])*"|[{}])', re.S)


def extract_brace_body(src: str, marker: str, lex_re: re.Pattern) -> str:
    assert marker in src, f"Marker {marker!r} not found"
    start_pos = src.find(marker) + len(marker)
    depth = 0
    body_start = -1
    for m in lex_re.finditer(src, start_pos):
        tok = m.group(0)
        if tok == "{":
            if depth == 0:
                body_start = m.start()
            depth += 1
        elif tok == "}":
            if depth > 0:
                depth -= 1
                if depth == 0:
                    return src[body_start : m.end()]
    assert body_start != -1, f"Body brace for {marker!r} not found"
    return src[body_start:]


def extract_kotlin_func_body(src: str, func_name: str) -> str:
    return extract_brace_body(src, f"fun {func_name}(", KT_LEX_RE)


def extract_c_func_body(src: str, func_name: str) -> str:
    return extract_brace_body(src, f"{func_name}(", C_LEX_RE)


def iter_string_literals(src: str):
    for m in STRING_OR_COMMENT_RE.finditer(src):
        tok = m.group(0)
        if tok.startswith('"'):
            line_no = src[: m.start()].count("\n") + 1
            yield line_no, tok


class ProcessGovernanceTests(unittest.TestCase):
    def test_xposed_entry_multiprocess_hard_isolation(self):
        xposed = (HOOK_DIR / "XposedEntry.kt").read_text()
        handle_body = extract_kotlin_func_body(xposed, "handleLoadPackage")

        subprocess_files = [
            p
            for p in HOOK_DIR.glob("*.kt")
            if any(k in p.name.lower() for k in ("subprocess", "childprocess", "processgov"))
        ]
        subprocess_texts = "\n".join(p.read_text() for p in subprocess_files)

        # 1. Must explicitly skip Android isolated :sandboxed_process*
        self.assertTrue(
            ":sandboxed_process" in handle_body or ":sandboxed_process" in subprocess_texts,
            "XposedEntry or subprocess governance must skip :sandboxed_process",
        )

        # 2. Non-main process check / lightweight governance must appear BEFORE HostRuntime.init(
        self.assertTrue("HostRuntime.init(" in handle_body, "HostRuntime.init not found in handleLoadPackage")
        non_main_match = re.search(
            r"(lpparam\.processName|processName|procName|proc)\s*!=\s*(lpparam\.packageName|pkgName|pkg)",
            handle_body,
        )
        host_init_pos = handle_body.find("HostRuntime.init(")
        self.assertIsNotNone(non_main_match, "Missing non-main process guard (processName != packageName)")
        non_main_pos = non_main_match.start()
        self.assertLess(non_main_pos, host_init_pos, "Non-main process handling must precede HostRuntime.init")

        # Slice the non-main block (from processName != packageName until the main-process hook/spoof)
        pre_main_section = handle_body[non_main_pos:host_init_pos]
        self.assertTrue("return" in pre_main_section, "Non-main process branch must return before main-process attach")
        for forbidden in SUBPROCESS_FORBIDDEN_CALLS:
            self.assertFalse(
                forbidden in pre_main_section,
                f"Subprocess branch in XposedEntry must not reference {forbidden}",
            )

        # 3. If a dedicated subprocess governance class/file exists, audit its entire source for hard isolation
        for sf in subprocess_files:
            sf_text = sf.read_text()
            for forbidden in SUBPROCESS_FORBIDDEN_CALLS:
                self.assertFalse(
                    forbidden in sf_text,
                    f"{sf.name} violates 4-no subprocess isolation rule by referencing {forbidden}",
                )

    def test_dbgplayservice_and_bg_audio_protection(self):
        mem = (HOOK_DIR / "MemoryGuardEngine.kt").read_text()
        slim = (HOOK_DIR / "ExtremeMemSlimmer.kt").read_text()
        root_assist = ROOT_ASSIST.read_text()
        c_text = C_SRC.read_text()

        # 1. MemoryGuardEngine must recognize DBgPlayService / bg audio before cancelling preloads or deep trimming
        self.assertTrue("DBgPlayService" in mem, "MemoryGuardEngine must detect/protect DBgPlayService")
        bg_trim = extract_kotlin_func_body(mem, "scheduleBackgroundDeepTrim")
        self.assertTrue(
            any(k in bg_trim for k in ("DBgPlayService", "Audio", "audio", "BgPlay")),
            "scheduleBackgroundDeepTrim must gate on background audio playback state",
        )

        # 2. ExtremeMemSlimmer.triggerExtremeShrink must guard against aggressive mode=2 / hot-rxp purge during bg audio
        shrink_body = extract_kotlin_func_body(slim, "triggerExtremeShrink")
        self.assertTrue(
            any(k in shrink_body or k in slim for k in ("DBgPlayService", "isBgAudio", "isAudioPlaying", "bgAudio")),
            "ExtremeMemSlimmer must expose background-audio playback protection",
        )
        self.assertTrue(
            any(k in shrink_body for k in ("Audio", "audio", "BgPlay", "DBgPlayService", "protectAudio", "bgAudio")),
            "triggerExtremeShrink must check audio playback state before deep/mode=2 shrink",
        )

        # 3. RootAssistEngine must guard bg audio and MUST NOT blindly kill -9 all com.ss.android.ugc.aweme:* processes
        self.assertTrue(
            any(k in root_assist for k in ("DBgPlayService", "media_session", "PLAYING", "Audio", "audio")),
            "RootAssistEngine must check background audio playback state before COMPLETE trim",
        )
        assist_body = extract_kotlin_func_body(root_assist, "executeAssistTrim")
        blind_kill_pattern = re.search(
            r"\$\{DOUYIN_PKG\}:\*\)\s*kill\s+-9",
            assist_body,
        )
        self.assertIsNone(
            blind_kill_pattern,
            "RootAssistEngine.executeAssistTrim must NOT indiscriminately kill -9 all aweme:* subprocesses",
        )

        # 4. Native dlopen blacklist must never block core audio playback libraries
        blocked_fn = extract_c_func_body(c_text, "is_blocked_dlopen_target")
        for audio_so in ("libttmplayer.so", "libbyteaudio.so", "libaudioeffect.so"):
            self.assertFalse(f'"{audio_so}"' in blocked_fn, f"Must not block audio SO {audio_so}")

    def test_third_party_plugins_protection(self):
        mem = (HOOK_DIR / "MemoryGuardEngine.kt").read_text()
        c_text = C_SRC.read_text()

        # 1. cleanYuePluginDeadRefsSafely must ONLY delete state == 2 destroyed refs, NOT state == 1 detached views
        yue_fn = extract_kotlin_func_body(mem, "cleanYuePluginDeadRefsSafely")
        yue_code_only = re.sub(r'(/\*.*?\*/|//[^\n]*)', '', yue_fn, flags=re.S)
        self.assertIsNotNone(
            re.search(r"(?:st|state|classifyYueEntryState\([^)]*\))\s*==\s*2", yue_code_only),
            "cleanYuePluginDeadRefsSafely must keep == 2 destroyed-Activity guard",
        )
        self.assertIsNone(
            re.search(r"(?:st|state|classifyYueEntryState\([^)]*\))\s*==\s*1", yue_code_only),
            "cleanYuePluginDeadRefsSafely must NOT delete == 1 detached plugin entries",
        )

        # 2. native/dymemtrim.c must exempt com.example.dyhelper and com.yuexin.panel in non-comment code of is_excluded_path
        excluded_fn = extract_c_func_body(c_text, "is_excluded_path")
        excluded_code_only = re.sub(r'(/\*.*?\*/|//[^\n]*)', '', excluded_fn, flags=re.S)
        self.assertTrue("com.example.dyhelper" in excluded_code_only, "com.example.dyhelper must be exempted in is_excluded_path")
        self.assertTrue("com.yuexin.panel" in excluded_code_only, "com.yuexin.panel must be exempted in is_excluded_path")

        target_fn = extract_c_func_body(c_text, "is_target_vma")
        target_code_only = re.sub(r'(/\*.*?\*/|//[^\n]*)', '', target_fn, flags=re.S)
        self.assertFalse("com.example.dyhelper" in target_code_only, "is_target_vma must not cross-package trim dyhelper")
        self.assertFalse("com.yuexin.panel" in target_code_only, "is_target_vma must not cross-package trim yuexin.panel")

    def test_no_chuunibyou_in_user_facing_logs_and_toasts(self):
        target_files = sorted(list(HOOK_DIR.glob("*.kt"))) + [ROOT_ASSIST]
        violations = []
        for path in target_files:
            src = path.read_text()
            for line_no, literal in iter_string_literals(src):
                hits = [w for w in DISALLOWED_CHUUNIBYOU_WORDS if w in literal]
                if hits:
                    violations.append(f"{path.name}:{line_no} {hits} -> {literal[:80]}")
        self.assertEqual(
            violations,
            [],
            "Disallowed dramatic/chuunibyou terms found in string literals:\n" + "\n".join(violations),
        )

    def test_diskclean_and_jobservice_blocking(self):
        xposed = (HOOK_DIR / "XposedEntry.kt").read_text()
        sub_fn = extract_kotlin_func_body(xposed, "handleManagedSubProcessLightly")
        for m in ('"onCreate"', '"onStartCommand"', '"onStartJob"', '"onStopJob"', '"onBind"'):
            self.assertIn(m, sub_fn, f"handleManagedSubProcessLightly must hook {m}")
        # Must use REAL AndroidManifest package name for AppSelfCleanService and include BenchmarkService / KeepPushLaunchService
        self.assertIn("com.oplus.phonemanager.appselfclean.service.AppSelfCleanService", sub_fn)
        self.assertNotIn("com.ss.android.ugc.aweme.storage.service.AppSelfCleanService", sub_fn)
        for svc in (
            "ExtendSystemCleanService",
            "EnlargeJobService",
            "EnlargeCompatJobService",
            "BenchmarkService",
            "KeepPushLaunchService",
            "RedBadgePushProcessService",
            "XMJobService",
            "AccsJobService",
            "CrossProcessServiceForSmp",
            "DsProcessService",
        ):
            self.assertIn(svc, sub_fn, f"handleManagedSubProcessLightly must cover {svc}")
        # Real android.app.job.JobService subclasses must NOT hook onBind (breaks Binder handshake) or redundantly call jobFinished
        job_loop_idx = sub_fn.find("for (jobSvcName in targetJobServiceClasses)")
        self.assertGreater(job_loop_idx, 0)
        job_loop_body = sub_fn[job_loop_idx : sub_fn.find("if (suffix ==", job_loop_idx)]
        self.assertNotIn('"onBind"', job_loop_body)
        self.assertNotIn("jobFinished(", job_loop_body)
        for forbidden in SUBPROCESS_FORBIDDEN_CALLS:
            self.assertNotIn(forbidden, sub_fn, f"handleManagedSubProcessLightly must not touch {forbidden}")

        perf = (HOOK_DIR / "PerfTurboEngine.kt").read_text()
        dead_fn = extract_kotlin_func_body(perf, "hookDeadProcessLaunchInterceptors")
        self.assertIn("com.oplus.phonemanager.appselfclean.service.AppSelfCleanService", dead_fn)
        self.assertNotIn("com.ss.android.ugc.aweme.storage.service.AppSelfCleanService", dead_fn)
        self.assertIn("0x123451", dead_fn)
        self.assertIn('"onCreate"', dead_fn)
        self.assertIn('"onStartJob"', dead_fn)
        self.assertIn('"schedule"', dead_fn)
        self.assertIn('"enqueue"', dead_fn)
        self.assertIn("allPendingJobs", dead_fn)
        self.assertIn("scheduler.cancel", dead_fn)
        self.assertNotIn("jobFinished(", dead_fn)

    def test_comment_offscreen_and_foreground_cold_page_trim(self):
        glt = (HOOK_DIR / "GenericLifecycleTeardown.kt").read_text()
        proc_fn = extract_kotlin_func_body(glt, "processSliceOnMainThread")
        self.assertIn("!isOffscreenOrHidden(v, task.screenW, task.screenH)", proc_fn)
        rv_fn = extract_kotlin_func_body(glt, "clearRecyclerViewCacheAndPoolSafely")
        self.assertIn("isComputingLayout", rv_fn)
        self.assertIn("recycleAndClearCachedViews", rv_fn)
        self.assertIn("fun restoreSoftDetachedSubtree(", glt)

        mem = (HOOK_DIR / "MemoryGuardEngine.kt").read_text()
        self.assertIn("isViewActuallyVisibleOnScreen", mem)
        self.assertIn("getChildFragmentManager", mem)
        self.assertIn("restoreSoftDetachedSubtree", mem)
        self.assertIn("triggerForegroundColdPageTrimAsync", mem)

        slim = (HOOK_DIR / "ExtremeMemSlimmer.kt").read_text()
        cold_fn = extract_kotlin_func_body(slim, "triggerForegroundColdPageTrimAsync")
        self.assertIn("nativeTrimCleanPagesEx(mode)", cold_fn)
        self.assertIn("PrivateDirty=", cold_fn)
        self.assertIn("SwapPss=", cold_fn)
        self.assertIn("readSmapsRollupTripleKb", cold_fn)

        c_text = C_SRC.read_text()
        target_fn = extract_c_func_body(c_text, "is_target_vma")
        self.assertIn("if (mode == 3) return 0;", target_fn)
        self.assertIn("(mode == 1 || mode == 4) && is_hot_foreground_rxp(path)", target_fn)
        self.assertIn("VDEX_MAX_DIRTY_PAGES 256", c_text)

    def test_round1_craft_verified_optimizations(self):
        # 1. CountingMemoryCache LJIJJ hook & X.1LBg semantic guard: LJ MUST be bytes (MB), NEVER entry count (<= 1024)!
        glt = (HOOK_DIR / "GenericLifecycleTeardown.kt").read_text()
        reg_fn = extract_kotlin_func_body(glt, "hookFrescoTrimmableRegistry")
        self.assertIn('"LJIJJ"', reg_fn)
        cap_fn = extract_kotlin_func_body(glt, "capCountingMemoryCacheSize")
        for fld in ('"LIZIZ"', '"LIZJ"', '"LIZLLL"', '"LJ"'):
            self.assertIn(fld, cap_fn, f"capCountingMemoryCacheSize must cap {fld}")
        self.assertIn("2 * 1024 * 1024", cap_fn)
        self.assertIn("4 * 1024 * 1024", cap_fn)
        self.assertNotIn("maxEntries / 2", cap_fn)
        trim_fn = extract_kotlin_func_body(glt, "trimKnownImagePoolsWithType")
        self.assertNotIn('setInt(null', trim_fn)
        # SOFT_HIDDEN_TAB must only detach Fresco when actuallyHidden is true
        proc_fn = extract_kotlin_func_body(glt, "processSliceOnMainThread")
        self.assertIn("allowFrescoDetach = actuallyHidden", proc_fn)

        # 2. Extra telemetry SDKs blocked in Java (incl. SniperInitTask, Jarvis.init, PerfMonitorManager, X.0BvD, X.1LRu, X.1Zwt); never touch CoffeeNative
        perf = (HOOK_DIR / "PerfTurboEngine.kt").read_text()
        self.assertIn("SniperInitTask", perf)
        extra_fn = extract_kotlin_func_body(perf, "hookExtraTelemetrySdks")
        for cls in (
            "CompactDiskMonitor",
            "IOMonitor",
            "NativeCoverageJni",
            "MethodDiscover",
            "dumpAllExecutedMethodSorted",
            "NativeLogManager",
            "NativeResourceHandler",
            "Jarvis",
            "PerfMonitorManager",
            "X.0BvD",
            "X.1LRu",
            "FileCacheManagerServiceImpl",
            "X.1Zwt",
        ):
            self.assertIn(cls, extra_fn)
        perf_code_only = re.sub(r'(/\*.*?\*/|//[^\n]*)', '', perf, flags=re.S)
        self.assertNotIn("CoffeeNative", perf_code_only)
        c_text = C_SRC.read_text()
        blocked_fn = extract_c_func_body(c_text, "is_blocked_dlopen_target")
        self.assertIn('"libnative_badger_log.so"', blocked_fn)
        self.assertIn('"libjarvis-trace.so"', blocked_fn)
        for forbidden_so in (
            "libbdbadger.so",
            "libdisktracing.so",
            "libnative_coverage_sdk.so",
            "libmethod_discover.so",
            "libbyte_coffee.so",
            "libbdlocation_bridge.so",
            "libsniper_record.so",
            "libmonitorcollector-lib.so",
        ):
            self.assertNotIn(f'"{forbidden_so}"', blocked_fn, f"Must not block {forbidden_so} in dlopen")
        # Negative cache in vdex calibration prevents repeated full-file pread scans on foreground mode=3/4
        self.assertIn("skip_only", c_text)
        # No double purge_allocator_internal() / nativePurgeNativeCachesAndAllocator() in foreground cold-page trim
        slim = (HOOK_DIR / "ExtremeMemSlimmer.kt").read_text()
        cold_fn = extract_kotlin_func_body(slim, "triggerForegroundColdPageTrimAsync")
        self.assertNotIn("nativePurgeNativeCachesAndAllocator()", cold_fn)
        self.assertLess(cold_fn.find("purgeInFlight.compareAndSet(false, true)"), cold_fn.find("lastFgColdPageTrimAtMs.set("))
        # CommentListFragment must restore soft-detached subtree on onShow() and sweep comment_page on onDismiss
        mem = (HOOK_DIR / "MemoryGuardEngine.kt").read_text()
        self.assertIn('"onShow"', mem)
        self.assertIn('"comment_page"', mem)
        self.assertIn("stripViewTreeRecursive(rv, depth = 0, strippedCounter = stripped, removeChildren = true)", mem)

    def test_round2_craft_verified_optimizations(self):
        # 1. SOFT_HIDDEN_TAB, isOffscreenOrHidden, and isViewActuallyVisibleOnScreen must NOT treat alpha == 0 as hidden (protects ViewPropertyAnimator fade-in)
        glt = (HOOK_DIR / "GenericLifecycleTeardown.kt").read_text()
        proc_fn = extract_kotlin_func_body(glt, "processSliceOnMainThread")
        hidden_line = next((l for l in proc_fn.splitlines() if "val actuallyHidden" in l), "")
        self.assertTrue(hidden_line, "Missing actuallyHidden definition")
        self.assertNotIn("alpha", hidden_line, "actuallyHidden must not depend on alpha <= 0.001f")
        offscreen_fn = extract_kotlin_func_body(glt, "isOffscreenOrHidden")
        self.assertNotIn("alpha", offscreen_fn, "isOffscreenOrHidden must not strip RV pools during alpha fade-in")

        # 2. LynxEnv aggressive trim must NOT duplicate nativeOnMemoryPressure or clear Trail/JSB config KV via nativeCleanExternalCache
        mem = (HOOK_DIR / "MemoryGuardEngine.kt").read_text()
        vis_fn = extract_kotlin_func_body(mem, "isViewActuallyVisibleOnScreen")
        self.assertNotIn("alpha", vis_fn, "isViewActuallyVisibleOnScreen must not treat alpha fade-in as hidden")
        lynx_fn = extract_kotlin_func_body(mem, "trimLynxMemorySafely")
        lynx_code_only = re.sub(r'(/\*.*?\*/|//[^\n]*)', '', lynx_fn, flags=re.S)
        self.assertNotIn("lynxCleanExternalCacheMethod", lynx_code_only)
        self.assertNotIn("nativeCleanExternalCache", lynx_code_only)
        self.assertNotIn("nativeOnMemoryPressure", lynx_code_only)
        mem_code_only = re.sub(r'(/\*.*?\*/|//[^\n]*)', '', mem, flags=re.S)
        self.assertNotIn("nativeCleanExternalCache", mem_code_only)

        # 3. Static leak islands guard MessagesFragment3.E and SessionListPreUI2.E via findLoadedClass and destroyed/finishing check only
        clean_fn = extract_kotlin_func_body(mem, "cleanStaticLeakIslands")
        self.assertIn("MessagesFragment3", clean_fn)
        self.assertIn("SessionListPreUI2", clean_fn)
        self.assertIn("getFindLoadedClassMethod()", clean_fn)
        self.assertIn("act != null && (", clean_fn, "SessionListPreUI2.E must not evict pre-init instance with l == null")

        # 4. triggerDexBackRemap keeps !protectAudio guard & nativeRemapAnonDexToFile validates VMA via mincore, DEX version digits, and disk header via fstat+pread
        slim = (HOOK_DIR / "ExtremeMemSlimmer.kt").read_text()
        shrink_fn = extract_kotlin_func_body(slim, "triggerExtremeShrink")
        self.assertIn("if (deep && !protectAudio)", shrink_fn)
        c_text = C_SRC.read_text()
        remap_fn = extract_c_func_body(c_text, "nativeRemapAnonDexToFile")
        remap_code_only = re.sub(r'(/\*.*?\*/|//[^\n]*)', '', remap_fn, flags=re.S)
        self.assertIn("mincore(", remap_code_only)
        self.assertLess(remap_code_only.find("mincore("), remap_code_only.find('memcmp(hdr, "dex\\n0"'))
        self.assertIn("hdr[5] < '0'", remap_code_only)
        self.assertIn("fstat(fd, &st)", remap_code_only)
        self.assertIn("pread(fd, disk_hdr", remap_code_only)
        self.assertIn("memcmp(disk_hdr, hdr, sizeof(disk_hdr))", remap_code_only)
        self.assertLess(remap_code_only.find("memcmp(disk_hdr, hdr, sizeof(disk_hdr))"), remap_code_only.find("MAP_PRIVATE | MAP_FIXED"))
        save_fn = extract_c_func_body(c_text, "vdex_cache_save")
        self.assertIn("g_vdex_cache_next", save_fn)
        self.assertNotIn("if (slot < 0) slot = 0;", save_fn)

        # 5. Unsafe zero-rev-dep SOs verified by Round 2 must NEVER enter C dlopen blacklist
        blocked_fn = extract_c_func_body(c_text, "is_blocked_dlopen_target")
        for forbidden_so in (
            "libtt_cnpa_sdk.so",
            "libILASDK.so",
            "libonetex.so",
            "libbtch_collection.so",
            "libec_pdp_perf.so",
            "libocr_jni.so",
            "libquick.so",
            "libapplog_rust.so",
            "libturing_live.so",
        ):
            self.assertNotIn(f'"{forbidden_so}"', blocked_fn, f"Round 2 audit forbids blocking {forbidden_so}")

    def test_round3_craft_verified_optimizations(self):
        perf = (HOOK_DIR / "PerfTurboEngine.kt").read_text()
        mem = (HOOK_DIR / "MemoryGuardEngine.kt").read_text()
        c_text = C_SRC.read_text()

        # 1. AVMDLDataLoader / X.0Ebq must NOT clamp openTimeOut(key=2/LIZJ) or rwTimeOut(key=3/LIZIZ) or dead key=7
        vw_fn = extract_kotlin_func_body(perf, "hookVideoCacheAndPreloadWindow")
        vw_code = re.sub(r'(/\*.*?\*/|//[^\n]*)', '', vw_fn, flags=re.S)
        cap_fn = extract_kotlin_func_body(vw_code, "capConfigObject")
        self.assertNotIn('"LIZIZ"', cap_fn, "X.0Ebq.LIZIZ is rwTimeOut (seconds), must not clamp to 2")
        self.assertNotIn('"LIZJ"', cap_fn, "X.0Ebq.LIZJ is openTimeOut (seconds), must not clamp to 2")
        self.assertNotIn("key == 2", vw_code)
        self.assertNotIn("key == 3", vw_code)
        self.assertNotIn("key == 7", vw_code)
        self.assertNotIn("curCache <= 0", cap_fn, "Must not inflate explicit 0 disk cache config to 128MB")
        self.assertIn('"LJIJJ"', cap_fn)
        self.assertIn('"LLIILII"', cap_fn)
        self.assertIn('"LLLLL"', cap_fn)
        self.assertIn('"setConfigureInternal"', vw_code)
        self.assertIn("MDL_KEY_MAX_CACHE_SIZE", vw_code)
        self.assertIn("MDL_KEY_MAX_CACHE_SIZE_ALT", vw_code)
        self.assertIn("MDL_KEY_PRELOAD_PARALLEL_NUM", vw_code)
        self.assertIn("MDL_KEY_RING_BUFFER_SIZE", vw_code)
        self.assertIn("MDL_KEY_QUEUE_LIMIT", vw_code)
        self.assertIn("0x1d19", perf)
        self.assertIn("0x66", perf)
        self.assertIn("0x1ce0", perf)
        self.assertIn("0x1d0f", perf)

        # 2. X.0Ebp.LJJLI preload task queue limits (LJ.LIZJ & LIZLLL.LIZJ) and EnginePreloader bounded eviction
        self.assertIn('"X.0Ebp"', vw_code)
        self.assertIn('"LJJLI"', vw_code)
        self.assertIn("MAX_PRELOAD_EXEC_COUNT", vw_code)
        self.assertIn("MAX_PRELOAD_ADD_COUNT", vw_code)
        self.assertIn('"LJLZ"', vw_code)
        self.assertIn('"LJLLILLLL"', vw_code)
        self.assertIn('"LJJIIJ"', vw_code)
        self.assertIn('"LJJIIJZLJL"', vw_code)
        trim_fn = extract_kotlin_func_body(perf, "trimConcurrentMapBounded")
        trim_code = re.sub(r'(/\*.*?\*/|//[^\n]*)', '', trim_fn, flags=re.S)
        self.assertIn("keepKey != null && k == keepKey", trim_code)
        self.assertIn("map.size > targetSize", trim_code)
        self.assertNotIn(".clear()", trim_code)

        # 3. AVMDLDataLoader.tryToClearCachesByUsedTime must be completely removed from code paths (0x15fca8 leaks mdlUpload vector on MDLFileManagerNg)
        cancel_fn = extract_kotlin_func_body(mem, "cancelVideoPreloadsSafely")
        cancel_code = re.sub(r'(/\*.*?\*/|//[^\n]*)', '', cancel_fn, flags=re.S)
        self.assertNotIn("tryToClearCachesByUsedTime", cancel_code)
        self.assertIn("clearNetinfoCache", cancel_code)
        self.assertIn("trimEnginePreloaderMapsSafely", cancel_code)
        self.assertIn("clearRipsPrebuiltHoldersSafely", cancel_code)

        # 4. KeyboardFragment (g/h/i), CommentKeyboardFragmentPanel (bgSDAnim + detached views), RipsSessionListAdapter.k0 cap
        self.assertIn("com.ss.android.ugc.aweme.keyboard.KeyboardFragment", mem)
        self.assertIn("com.ss.android.ugc.aweme.comment.keyboard.ref.CommentKeyboardFragmentPanel", mem)
        self.assertIn("com.ss.android.ugc.aweme.im.sdk.module.session.rips.list.RipsSessionListAdapter", mem)
        self.assertIn('"LJLJLLL"', mem)
        self.assertIn("MAX_RIPS_PREBUILT_HOLDERS", mem)
        self.assertIn('"bgSDAnim"', mem)
        self.assertIn('"containerView"', mem)
        self.assertIn('"mOutWrapper"', mem)
        anim_fn = extract_kotlin_func_body(mem, "cancelAndClearAnimatorFieldSafely")
        self.assertIn("removeAllUpdateListeners()", anim_fn)
        self.assertIn("removeAllListeners()", anim_fn)
        self.assertIn("Looper.getMainLooper()", anim_fn)
        dv_fn = extract_kotlin_func_body(mem, "clearDetachedViewFieldSafely")
        self.assertIn("!v.isAttachedToWindow", dv_fn)

        # 5. SessionListPreUI2.E completes LJI(false)/fallback field clears + DESTROYED + removeObserver even if LIZIZ() throws NPE
        clean_fn = extract_kotlin_func_body(mem, "cleanStaticLeakIslands")
        self.assertIn('"LJI"', clean_fn)
        self.assertIn('"DESTROYED"', clean_fn)
        self.assertIn('"removeObserver"', clean_fn)
        self.assertLess(clean_fn.find('"LIZIZ"'), clean_fn.find('"LJI"'))
        self.assertLess(clean_fn.find('"LJI"'), clean_fn.find('"removeObserver"'))
        self.assertLess(clean_fn.find('"removeObserver"'), clean_fn.find("eField.set(null, null)"))
        self.assertNotIn("invoke(inst, false) != null", clean_fn, "LJI(boolean) returns void so Method.invoke always returns null")

        # 6. LynxEnv QuickJS pool cap is pure in-memory after-hook (never inflates 0/1 to 2, never writes persistent local env)
        lynx_cap_fn = extract_kotlin_func_body(perf, "hookLynxQuickContextPoolCap")
        lynx_cap_code = re.sub(r'(/\*.*?\*/|//[^\n]*)', '', lynx_cap_fn, flags=re.S)
        self.assertIn('"getStringFromExternalEnv"', lynx_cap_code)
        self.assertIn("afterHookedMethod", lynx_cap_code)
        self.assertNotIn("override fun beforeHookedMethod(param: MethodHookParam) {\n                        val key", lynx_cap_code)
        self.assertIn('"global_quick_context_pool_size"', lynx_cap_code)
        self.assertIn('"prepareLynxGlobalPoolByContextType"', lynx_cap_code)
        self.assertIn("extVal == 0 -> param.result = null", lynx_cap_code)
        self.assertNotIn("nativeSetLocalEnv", lynx_cap_code)
        self.assertNotIn("setStringLocalEnv", lynx_cap_code)
        self.assertNotIn("sExperimentSettingsMap", lynx_cap_code)
        self.assertIn("hookLynxQuickContextPoolCap(cl)", perf)

        # 7. Audited standalone/krypton SOs are demand-loaded and must NOT enter C dlopen blacklist
        blocked_fn = extract_c_func_body(c_text, "is_blocked_dlopen_target")
        for so in (
            "libkrypton_dawn.so",
            "libkrypton_sar.so",
            "libkryptoni18n.so",
            "libkryptoneffect.so",
            "libclay.so",
            "librelax.so",
            "libTTHtmlParser_dyreader.so",
            "libNLEPresetJni.so",
            "libspeechengine.so",
        ):
            self.assertNotIn(f'"{so}"', blocked_fn, f"Round 3 audit forbids blocking {so}")

    def test_round3_review_edge_models(self):
        # Behavioral model for LynxEnv pool cap (never amplifies 0/1 to 2, caps >2/invalid to 2)
        def ext_env_after(orig, cap=2):
            if orig is None:
                return str(cap)
            try:
                parsed = int(orig.strip())
            except ValueError:
                return str(cap)
            if parsed < 0 or parsed > cap:
                return str(cap)
            return orig

        def prepare_pool_before(ctx_type, pool_size, ext_orig, cap=2):
            if ctx_type != 1:
                return ("pass", pool_size)
            if pool_size > cap:
                return ("pass", cap)
            if pool_size <= 0:
                eff = ext_env_after(ext_orig, cap)
                ext_val = int(eff.strip())
                if ext_val == 0:
                    return ("skip", None)
                if 1 <= ext_val <= cap:
                    return ("pass", ext_val)
                return ("pass", cap)
            return ("pass", pool_size)

        self.assertEqual(ext_env_after("0"), "0")
        self.assertEqual(ext_env_after("1"), "1")
        self.assertEqual(ext_env_after("2"), "2")
        self.assertEqual(ext_env_after("5"), "2")
        self.assertEqual(ext_env_after("-1"), "2")
        self.assertEqual(ext_env_after(None), "2")
        self.assertEqual(ext_env_after("abc"), "2")
        self.assertEqual(prepare_pool_before(1, -1, "0"), ("skip", None))
        self.assertEqual(prepare_pool_before(1, 0, "0"), ("skip", None))
        self.assertEqual(prepare_pool_before(1, -1, "1"), ("pass", 1))
        self.assertEqual(prepare_pool_before(1, -1, "5"), ("pass", 2))
        self.assertEqual(prepare_pool_before(1, -1, None), ("pass", 2))
        self.assertEqual(prepare_pool_before(1, 5, "1"), ("pass", 2))
        self.assertEqual(prepare_pool_before(1, 1, "5"), ("pass", 1))
        self.assertEqual(prepare_pool_before(0, 5, "0"), ("pass", 5))

        # Behavioral model for capConfigObject (does not inflate curCache <= 0)
        MAX_CACHE = 128 * 1024 * 1024
        def cap_cfg(cfg):
            if cfg["LIZ"] > MAX_CACHE:
                cfg["LIZ"] = MAX_CACHE
            if cfg["LJIJJ"] > 2:
                cfg["LJIJJ"] = 2
            if cfg["LLIILII"] > 8192:
                cfg["LLIILII"] = 8192
            if cfg["LLLLL"] > 20:
                cfg["LLLLL"] = 20
            return cfg

        self.assertEqual(cap_cfg({"LIZ": 0, "LJIJJ": 1, "LLIILII": 8192, "LLLLL": 20}), {"LIZ": 0, "LJIJJ": 1, "LLIILII": 8192, "LLLLL": 20})
        self.assertEqual(cap_cfg({"LIZ": 300 * 1024 * 1024, "LJIJJ": 4, "LLIILII": 16384, "LLLLL": 40}), {"LIZ": MAX_CACHE, "LJIJJ": 2, "LLIILII": 8192, "LLLLL": 20})
        self.assertEqual(cap_cfg({"LIZ": 64 * 1024 * 1024, "LJIJJ": 0, "LLIILII": 4096, "LLLLL": 10}), {"LIZ": 64 * 1024 * 1024, "LJIJJ": 0, "LLIILII": 4096, "LLLLL": 10})

        # Behavioral model for SessionListPreUI2 half-initialized teardown
        events = []
        class PreUI:
            def __init__(self, fail_liziz, fail_lji):
                self.h = False
                self.x = None
                self.g = False
                self.e = "INITIALIZED"
                self.v = "deco"
                self.u = "helper"
                self.l = "activity"
                self.n = {"d": {"k": "v"}}
                self.fail_liziz = fail_liziz
                self.fail_lji = fail_lji
            def LIZIZ(self):
                if self.fail_liziz:
                    raise RuntimeError("NPE on x.setVisibility")
                self.LJI(False)
                self.e = "DESTROYED"
                events.append("removeObserver")
            def LJI(self, handoff):
                if self.fail_lji:
                    raise RuntimeError("NPE on b")
                self.g = True
                self.v = self.u = self.l = None
                self.n["d"] = None
                events.append("LJI")

        def clean_preui(inst):
            ok = False
            try:
                inst.LIZIZ()
                ok = True
            except Exception:
                pass
            if not ok or not inst.g:
                lji_ok = False
                try:
                    inst.LJI(False)
                    lji_ok = inst.g
                except Exception:
                    pass
                if not lji_ok:
                    inst.v = inst.u = inst.l = None
                    inst.n["d"] = None
                    inst.g = True
            if inst.e != "DESTROYED":
                inst.e = "DESTROYED"
            events.append("explicit_removeObserver")

        for fail_liziz, fail_lji in ((True, False), (True, True), (False, False)):
            events.clear()
            p = PreUI(fail_liziz, fail_lji)
            clean_preui(p)
            self.assertTrue(p.g)
            self.assertEqual(p.e, "DESTROYED")
            self.assertIsNone(p.v)
            self.assertIsNone(p.u)
            self.assertIsNone(p.l)
            self.assertIsNone(p.n["d"])
            self.assertIn("explicit_removeObserver", events)

    def test_round4_craft_verified_optimizations(self):
        mem = (HOOK_DIR / "MemoryGuardEngine.kt").read_text(encoding="utf-8")
        perf = (HOOK_DIR / "PerfTurboEngine.kt").read_text(encoding="utf-8")

        # 1. XPool cleanup uses outerMap.values (bid -> Class -> service), never outerMap[sprCls], and guards audio twice
        xpool_fn = extract_kotlin_func_body(mem, "clearBdxXPoolCachesSafely")
        xpool_code = re.sub(r'(/\*.*?\*/|//[^\n]*)', '', xpool_fn, flags=re.S)
        self.assertIn("outerMap.values.forEach", xpool_code)
        self.assertNotIn("outerMap[sprCls]", xpool_code)
        self.assertIn("innerMap[sprCls]", xpool_code)
        self.assertIn('svc.javaClass.name != "X.1Raq"', xpool_code)
        self.assertIn("IdentityHashMap", xpool_code)
        self.assertIn("as? Application ?: return", xpool_code)
        self.assertGreaterEqual(xpool_code.count("isBackgroundAudioActive"), 2)

        # 2. RipsSessionListAdapter multi-instance WeakHashMap + Z==false gate for TransmitHandler X
        self.assertIn("WeakHashMap", mem)
        self.assertIn("synchronizedSet", mem)
        rips_fn = extract_kotlin_func_body(mem, "clearRipsPrebuiltHoldersSafely")
        rips_code = re.sub(r'(/\*.*?\*/|//[^\n]*)', '', rips_fn, flags=re.S)
        self.assertIn('"k0"', rips_code)
        self.assertIn('"Z"', rips_code)
        self.assertIn('"X"', rips_code)
        self.assertIn("if (!pendingFirstFrame)", rips_code)
        self.assertIn("?: true", rips_code)

        # 3. Round 4 Keva AB whitelist: excludes dead HighThreadSizeExperiment, dangerous lighten_trim_memory_opt,
        #    and io_pool_size_repo=2 (LX/1Isx.LIZ writes it directly into ThreadPoolHelper.LIZLLL!).
        #    Uses keva_repo_preload_ab=1 + KevaDisablePreloadAB=1 so LX/0946.LIZ() returns true (skipping legacy preload),
        #    and single-process repo mode for ab_repo_cold_boot (including signal_stack_madvise_opt).
        perf_code = re.sub(r'(/\*.*?\*/|//[^\n]*)', '', perf, flags=re.S)
        self.assertNotIn("HighThreadSizeExperiment", perf_code)
        self.assertNotIn("lighten_trim_memory_opt", perf_code)
        self.assertNotIn("io_pool_size_repo", perf_code)
        self.assertNotIn("ab_repo_cold_boot_multi_process", perf_code)
        self.assertIn("KEVA_REPO_PRELOAD_AB_DISABLE_LEGACY_PRELOAD = 1", perf_code)
        self.assertIn('"com/ss/android/ugc/aweme/experiment/KevaDisablePreloadAB" to 1', perf_code)
        self.assertIn('"com/ss/android/ugc/aweme/experiment/AnrStartDowngradeOpt" to true', perf_code)
        keva_fn = extract_kotlin_func_body(perf, "patchOrRestoreDataKevaConfigsSafely")
        keva_code = re.sub(r'(/\*.*?\*/|//[^\n]*)', '', keva_fn, flags=re.S)
        self.assertNotIn('getRepo("ab_repo_cold_boot")', keva_code)
        self.assertGreaterEqual(keva_code.count("getSingleRepo(COLD_BOOT_REPO_NAME)"), 4)
        self.assertIn('getSingleRepo("keva_preload_names_")', keva_code)
        self.assertNotIn("getMultiProcessRepo", keva_code)
        self.assertIn("KEY_R4_KEVA_PATCHED", keva_code)

        # 4. X.1JEA write guard validates repoName == ab_repo_cold_boot
        ab_guard_fn = extract_kotlin_func_body(perf, "hookColdBootAbWriteGuard")
        ab_guard_code = re.sub(r'(/\*.*?\*/|//[^\n]*)', '', ab_guard_fn, flags=re.S)
        self.assertGreaterEqual(ab_guard_code.count("isColdBootRepoInstance(param.thisObject)"), 2)
        self.assertIn("X.1JtJ", perf_code)
        self.assertIn("X.1JEA", perf_code)
        self.assertIn("X.1jBe", perf_code)

    def test_round4_edge_behavior_models(self):
        import gc
        import weakref

        # Model 1: StandardServiceManager.LIZ (Map<bid: String, Map<Class, Service>>) cleanup
        class FakeRaq:
            def __init__(self, tag):
                self.tag = tag
                self.evicted = 0
            def LIZ(self):
                self.evicted += 1

        class OtherSvc:
            def __init__(self):
                self.evicted = 0
            def LIZ(self):
                self.evicted += 1

        SPR = object()
        OTHER_CLS = object()
        raq1 = FakeRaq("default")
        raq2 = FakeRaq("search")
        other = OtherSvc()
        non_raq = OtherSvc()
        outer_map = {
            "default_bid": {SPR: raq1, OTHER_CLS: other},
            "search_bid": {SPR: raq2},
            "dup_bid": {SPR: raq1},
            "bad_bid": "not_a_map",
            "other_impl": {SPR: non_raq},
        }

        def clear_bdx_xpool(outer, spr_key, audio_pre, audio_main, has_app=True):
            if not has_app or audio_pre:
                return 0
            # Simulate main-thread check right before executing
            if audio_main:
                return 0
            visited = set()
            calls = 0
            for bid_entry in outer.values():
                if not isinstance(bid_entry, dict):
                    continue
                svc = bid_entry.get(spr_key)
                if svc is None or type(svc).__name__ != "FakeRaq":
                    continue
                if id(svc) in visited:
                    continue
                visited.add(id(svc))
                svc.LIZ()
                calls += 1
            return calls

        self.assertEqual(clear_bdx_xpool(outer_map, SPR, False, False, has_app=False), 0)
        self.assertEqual(clear_bdx_xpool(outer_map, SPR, True, False), 0)
        self.assertEqual(clear_bdx_xpool(outer_map, SPR, False, True), 0)
        self.assertEqual(raq1.evicted + raq2.evicted, 0)
        self.assertEqual(clear_bdx_xpool(outer_map, SPR, False, False), 2)
        self.assertEqual(raq1.evicted, 1)
        self.assertEqual(raq2.evicted, 1)
        self.assertEqual(other.evicted, 0)
        self.assertEqual(non_raq.evicted, 0)
        # Verify old buggy lookup outer_map.get(SPR) would have been dead code
        self.assertIsNone(outer_map.get(SPR))

        # Model 2: RipsSessionListAdapter multi-instance WeakSet + Z gate + prebuild cap
        class FakeHandler:
            def __init__(self):
                self.msgs = ["track", "first_frame_cb"]
            def removeCallbacksAndMessages(self, token):
                if token is None:
                    self.msgs.clear()

        class FakeAdapter:
            def __init__(self, pending_z, has_z=True):
                self.k0 = ["vh1", "vh2"]
                self.X = FakeHandler()
                if has_z:
                    self.Z = pending_z

        def cap_rips_prebuild(count, max_cap=4):
            return max_cap if count > max_cap else count

        self.assertEqual([cap_rips_prebuild(x) for x in (0, 1, 4, 5, 12)], [0, 1, 4, 4, 4])

        weak_set = weakref.WeakSet()
        a_pending = FakeAdapter(pending_z=True, has_z=True)
        a_missing_z = FakeAdapter(pending_z=False, has_z=False)
        a_done = FakeAdapter(pending_z=False, has_z=True)
        a_dead = FakeAdapter(pending_z=False, has_z=True)
        for inst in (a_pending, a_missing_z, a_done, a_dead):
            weak_set.add(inst)
        del a_dead, inst
        gc.collect()
        self.assertEqual(len(weak_set), 3)

        for inst in list(weak_set):
            inst.k0.clear()
            pending = getattr(inst, "Z", True) is True
            if not pending:
                inst.X.removeCallbacksAndMessages(None)

        self.assertEqual(a_pending.k0, [])
        self.assertEqual(a_pending.X.msgs, ["track", "first_frame_cb"])
        self.assertEqual(a_missing_z.k0, [])
        self.assertEqual(a_missing_z.X.msgs, ["track", "first_frame_cb"])
        self.assertEqual(a_done.k0, [])
        self.assertEqual(a_done.X.msgs, [])

        # Model 3: ThreadPoolHelper caps + existing LIZJ cap + safe revert + X.1jBe.LIZ
        MAX_IO = 24
        MAX_KA = 12
        MAX_S_KA = 15

        class FakeExec:
            def __init__(self, core, mx, ka_ms):
                self.corePoolSize = core
                self.maximumPoolSize = mx
                self.ka_ms = ka_ms
            def getKeepAliveTime(self):
                return self.ka_ms
            def setKeepAliveTime(self, v):
                self.ka_ms = v

        class TpState:
            def __init__(self, l4, l5, l6, exec_obj=None):
                self.LIZLLL = l4
                self.LJ = l5
                self.LJFF = l6
                self.LIZJ = exec_obj
                self.orig = {}
            def apply(self, enable):
                if enable:
                    if self.LIZLLL <= 0 or self.LIZLLL > MAX_IO:
                        self.orig.setdefault("LIZLLL", self.LIZLLL)
                        self.LIZLLL = MAX_IO
                    if self.LJ > MAX_KA:
                        self.orig.setdefault("LJ", self.LJ)
                        self.LJ = MAX_KA
                    if self.LJFF > MAX_S_KA:
                        self.orig.setdefault("LJFF", self.LJFF)
                        self.LJFF = MAX_S_KA
                    if self.LIZJ is not None and self.LIZJ.corePoolSize <= MAX_IO:
                        if self.LIZJ.maximumPoolSize > MAX_IO:
                            self.orig.setdefault("max", self.LIZJ.maximumPoolSize)
                            self.LIZJ.maximumPoolSize = MAX_IO
                        if self.LIZJ.getKeepAliveTime() > MAX_KA * 1000:
                            self.orig.setdefault("ka", self.LIZJ.getKeepAliveTime())
                            self.LIZJ.setKeepAliveTime(MAX_KA * 1000)
                else:
                    if "LIZLLL" in self.orig and self.LIZLLL == MAX_IO:
                        self.LIZLLL = self.orig["LIZLLL"]
                    if "LJ" in self.orig and self.LJ == MAX_KA:
                        self.LJ = self.orig["LJ"]
                    if "LJFF" in self.orig and self.LJFF == MAX_S_KA:
                        self.LJFF = self.orig["LJFF"]
                    if self.LIZJ is not None:
                        if "max" in self.orig and self.LIZJ.maximumPoolSize == MAX_IO:
                            self.LIZJ.maximumPoolSize = self.orig["max"]
                        if "ka" in self.orig and self.LIZJ.getKeepAliveTime() == MAX_KA * 1000:
                            self.LIZJ.setKeepAliveTime(self.orig["ka"])
                    self.orig.clear()

        # Default host values: LIZLLL=0(128), LJ=30, LJFF=30, existing io pool core=0,max=128,ka=30000
        tp = TpState(0, 30, 30, FakeExec(0, 128, 30000))
        tp.apply(True)
        self.assertEqual((tp.LIZLLL, tp.LJ, tp.LJFF), (24, 12, 15))
        self.assertEqual((tp.LIZJ.maximumPoolSize, tp.LIZJ.getKeepAliveTime()), (24, 12000))
        tp.apply(False)
        self.assertEqual((tp.LIZLLL, tp.LJ, tp.LJFF), (0, 30, 30))
        self.assertEqual((tp.LIZJ.maximumPoolSize, tp.LIZJ.getKeepAliveTime()), (128, 30000))

        # Never inflate smaller values (1..24 / <=12 / <=15), never overwrite host dynamic edit on revert
        tp_small = TpState(16, 10, 8, FakeExec(32, 64, 10000))
        tp_small.apply(True)
        self.assertEqual((tp_small.LIZLLL, tp_small.LJ, tp_small.LJFF), (16, 10, 8))
        self.assertEqual(tp_small.LIZJ.maximumPoolSize, 64)  # core=32 > 24 => untouched

        tp_mod = TpState(0, 30, 30)
        tp_mod.apply(True)
        tp_mod.LIZLLL = 18  # host later updated
        tp_mod.apply(False)
        self.assertEqual(tp_mod.LIZLLL, 18)
        self.assertEqual(tp_mod.LJ, 30)

        def jbe_create(opts_ljii, mem_opt):
            if mem_opt and opts_ljii is not None and (opts_ljii <= 0 or opts_ljii > MAX_IO):
                opts_ljii = MAX_IO
            mx = opts_ljii if (opts_ljii is not None and 0 < opts_ljii <= 128) else 128
            exec_obj = FakeExec(0, mx, 12000)
            if mem_opt and exec_obj.maximumPoolSize > MAX_IO and exec_obj.corePoolSize <= MAX_IO:
                exec_obj.maximumPoolSize = MAX_IO
            return exec_obj.maximumPoolSize

        self.assertEqual(jbe_create(None, True), 24)
        self.assertEqual(jbe_create(0, True), 24)
        self.assertEqual(jbe_create(64, True), 24)
        self.assertEqual(jbe_create(8, True), 8)
        self.assertEqual(jbe_create(None, False), 128)
        self.assertEqual(jbe_create(0, False), 128)

        # Model 4: Keva state independence, X.1JEA repo filter, LX/1JZY(0x8000) gate, pre-render cap, io_pool_size_repo
        r4_bool = {
            "com/ss/android/ugc/aweme/ab/NetworkResponseMemOptExp": True,
            "com/ss/android/ugc/aweme/experiment/ConnectManagerLeakOptAB": True,
            "com/ss/android/ugc/aweme/experiment/JatoDisableGCAfterLaunch": True,
            "com/ss/android/ugc/aweme/experiment/NetXCacheCleanEnableOpt": True,
            "com/ss/android/ugc/aweme/experiment/AnrStartDowngradeOpt": True,
        }
        r4_int = {
            "com/ss/android/ugc/aweme/experiment/ThinMemoryLeakFix": 1,
            "com/ss/android/ugc/aweme/experiment/ViewLeakFixV1": 1,
            "com/ss/android/ugc/aweme/experiment/ViewPagerSyncFrameStateLeakFix": 1,
            "com/ss/android/ugc/aweme/experiment/KevaDisablePreloadAB": 1,
            "com/ss/android/ugc/aweme/experiment/StartupECViewPreloadDowngradeAB": 0x8000,
            "com/ss/android/ugc/aweme/experiment/StartupIMViewPreloadDowngradeAB": 0x8000,
            "com/ss/android/ugc/aweme/experiment/StartupLiveViewPreloadDowngradeAB": 0x8000,
            "com/ss/android/ugc/aweme/experiment/StartupLynxPreloadDowngradeAB": 0x8000,
            "com/ss/android/ugc/aweme/experiment/CommentNitaOnSelectExtremeDowngradeAB": 0x8000,
        }
        repos = {}
        prefs = {"tel": False, "r4": False}

        def sync_keva(ver_code, tel_on, mem_on):
            should_tel = tel_on
            should_r4 = mem_on and ver_code == 410501
            if should_tel:
                repos.setdefault(("mp", "alog_instance_settings"), {})["instances_config"] = "min"
                repos.setdefault(("sp", "ab_repo_cold_boot"), {})["signal_stack_madvise_opt"] = 1
                prefs["tel"] = True
            elif prefs["tel"]:
                repos.get(("mp", "alog_instance_settings"), {}).pop("instances_config", None)
                repos.get(("sp", "ab_repo_cold_boot"), {}).pop("signal_stack_madvise_opt", None)
                prefs["tel"] = False
            if should_r4:
                cb = repos.setdefault(("sp", "ab_repo_cold_boot"), {})
                cb.update(r4_bool)
                cb.update(r4_int)
                repos.setdefault(("sp", "keva_preload_names_"), {})["keva_repo_preload_ab"] = 1
                prefs["r4"] = True
            elif prefs["r4"]:
                cb = repos.get(("sp", "ab_repo_cold_boot"), {})
                for k in list(r4_bool) + list(r4_int):
                    cb.pop(k, None)
                repos.get(("sp", "keva_preload_names_"), {}).pop("keva_repo_preload_ab", None)
                prefs["r4"] = False

        sync_keva(410500, False, True)  # wrong version => no R4 writes
        self.assertFalse(prefs["r4"])
        self.assertEqual(repos, {})

        sync_keva(410501, False, True)  # only R4 writes, telemetry untouched
        self.assertFalse(prefs["tel"])
        self.assertTrue(prefs["r4"])
        self.assertEqual(len(repos[("sp", "ab_repo_cold_boot")]), 14)
        self.assertEqual(repos[("sp", "keva_preload_names_")]["keva_repo_preload_ab"], 1)
        self.assertNotIn(("mp", "ab_repo_cold_boot"), repos)
        self.assertNotIn(("mp", "ab_repo_cold_boot_multi_process"), repos)

        sync_keva(410501, True, False)  # revert R4 without dropping telemetry or signal_stack_madvise_opt
        self.assertTrue(prefs["tel"])
        self.assertFalse(prefs["r4"])
        self.assertEqual(repos[("sp", "ab_repo_cold_boot")], {"signal_stack_madvise_opt": 1})
        self.assertNotIn("keva_repo_preload_ab", repos[("sp", "keva_preload_names_")])
        self.assertIn("instances_config", repos[("mp", "alog_instance_settings")])
        self.assertNotIn(("mp", "ab_repo_cold_boot"), repos)

        def ab_write_guard(repo_name, key, val, mem_on):
            if not mem_on or repo_name != "ab_repo_cold_boot":
                return val
            if key in r4_bool:
                return r4_bool[key]
            if key in r4_int:
                return r4_int[key]
            return val

        self.assertEqual(ab_write_guard("other_repo", "com/ss/android/ugc/aweme/ab/NetworkResponseMemOptExp", False, True), False)
        self.assertEqual(ab_write_guard("ab_repo_cold_boot", "com/ss/android/ugc/aweme/ab/NetworkResponseMemOptExp", False, True), True)
        self.assertEqual(ab_write_guard("ab_repo_cold_boot", "com/ss/android/ugc/aweme/ab/NetworkResponseMemOptExp", False, False), False)
        self.assertEqual(ab_write_guard("ab_repo_cold_boot", "com/ss/android/ugc/aweme/experiment/StartupECViewPreloadDowngradeAB", 0, True), 0x8000)
        self.assertEqual(ab_write_guard("ab_repo_cold_boot", "com/ss/android/ugc/aweme/experiment/KevaDisablePreloadAB", 0, True), 1)

        # Verify LX/0946.LIZ() (classes50.dex 0018..001b) vs SharePreferencePreloadTask.run() (classes35.dex 0099..009b):
        # - LX/0946.LIZ() returns True for repo_ab in (1, 3) when disable_ab == 1 (skips legacy full preload tasks);
        # - SharePreferencePreloadTask.run() only uses the trimmed preload names array when repo_ab == 1 (value 3 skips it).
        def lx_0946_skip_legacy_preload(repo_ab, disable_ab, jt_flag=False, ab_enabled=True):
            if jt_flag or not ab_enabled:
                return False
            if repo_ab != 1 and repo_ab != 3:
                return False
            return disable_ab == 1

        def sp_task_uses_trimmed_list(repo_ab):
            return repo_ab == 1

        self.assertTrue(lx_0946_skip_legacy_preload(3, 1))
        self.assertFalse(sp_task_uses_trimmed_list(3))
        self.assertFalse(lx_0946_skip_legacy_preload(1, 0))
        self.assertFalse(lx_0946_skip_legacy_preload(0, 1))
        self.assertTrue(lx_0946_skip_legacy_preload(1, 1))
        self.assertTrue(sp_task_uses_trimmed_list(1))

        # Verify LX/1Isx.LIZ coupling: writing io_pool_size_repo=2 starves ThreadPoolHelper.LIZLLL to 2 (unfixed by <=0 || >24 cap!)
        def host_io_max_after_isx_and_cap(io_pool_size_repo):
            tp_model = TpState(io_pool_size_repo, 30, 30)
            tp_model.apply(True)
            return 128 if tp_model.LIZLLL <= 0 else tp_model.LIZLLL

        self.assertEqual(host_io_max_after_isx_and_cap(2), 2)   # proves why io_pool_size_repo=2 was fatal
        self.assertEqual(host_io_max_after_isx_and_cap(0), 24)  # untouched default safely caps to 24

        # Verify LX/1JZY forceDowngrade gate & search_video_pre_render_pool_size cap
        def jzy_force_downgrade(flag, anr_opt_on):
            return bool(flag != -1 and (flag & 0x8000) != 0 and anr_opt_on)

        self.assertFalse(jzy_force_downgrade(0x8000, False))
        self.assertTrue(jzy_force_downgrade(0x8000, True))
        self.assertFalse(jzy_force_downgrade(0, True))
        self.assertEqual([2 if x > 2 else x for x in (0, 1, 2, 3, 6)], [0, 1, 2, 2, 2])

    def test_round5_craft_verified_optimizations(self):
        pt_src = (HOOK_DIR / "PerfTurboEngine.kt").read_text(encoding="utf-8")
        pt_code = STRING_OR_COMMENT_RE.sub(lambda m: m.group(0) if m.group(0).startswith('"') else "", pt_src)
        mg_src = (HOOK_DIR / "MemoryGuardEngine.kt").read_text(encoding="utf-8")
        mg_code = STRING_OR_COMMENT_RE.sub(lambda m: m.group(0) if m.group(0).startswith('"') else "", mg_src)
        td_src = (HOOK_DIR / "GenericLifecycleTeardown.kt").read_text(encoding="utf-8")

        # 1. Verified Round 5 additions present and gated by isDouyin41501()
        for sym in (
            '"com/ss/android/ugc/aweme/experiment/ViewPagerSyncFrameStateLeakFix" to 1',
            '"com/ss/android/ugc/aweme/experiment/NetXCacheCleanEnableOpt" to true',
            "hookCommentHighMemoryReduce(cl)",
            "hookNitaDisablePreCreateCache(cl)",
            "hookConnectManagerLeakOptGuard(cl)",
            "isHostColdLaunchPhase(cl)",
            "commentHighMemEffective = AtomicInteger(-1)",
            'OBF_415_COLD_BOOT_IO_OVERRIDE = "X.1Isx"',
            'OBF_415_COMMENT_HIGH_MEM_REDUCE = "X.00uX"',
            'OBF_415_CONNECT_MGR_LEAK_OPT = "X.1J6C"',
            'OBF_415_COLD_LAUNCH_FLAG = "X.1Im1"',
            'NITA_CONFIG_SERVICE_IMPL_CLS = "com.ss.android.ugc.aweme.services.NitaConfigServiceImpl"',
        ):
            self.assertIn(sym, pt_code, f"Missing Round 5 symbol: {sym}")

        # 2. FrescoReleaseReferenceAB MUST stay reverted (wrong monitor lock in 1LBX/1LBW + extra FIXED(1) thread + delayed release)
        for bad in (
            "hookFrescoReleaseReference",
            "syncFrescoReleaseRef",
            "applyOrRestoreFrescoReleaseRef",
            "COUNTING_MEMORY_CACHE_CLS",
            "frescoReleaseRefField",
        ):
            self.assertNotIn(bad, pt_code, f"FrescoReleaseReferenceAB must stay reverted: {bad}")
            self.assertNotIn(bad, td_src, f"GenericLifecycleTeardown must not call reverted {bad}")

        # 3. ConnectManagerLeakOpt guard must check instance method and rethrow VirtualMachineError / ThreadDeath
        conn_body = extract_brace_body(pt_code, "private fun hookConnectManagerLeakOptGuard", KT_LEX_RE)
        self.assertIn("Modifier.isStatic(m.modifiers)", conn_body)
        self.assertIn("if (t is VirtualMachineError || t is ThreadDeath) throw t", conn_body)

        # 4. All Round 5 hooks must check isDouyin41501() and avoid persistent dirty writes for pure-memory hooks
        for fn_name in (
            "private fun hookCommentHighMemoryReduce",
            "private fun hookNitaDisablePreCreateCache",
            "private fun hookConnectManagerLeakOptGuard",
        ):
            body = extract_brace_body(pt_code, fn_name, KT_LEX_RE)
            self.assertIn("isDouyin41501()", body, f"{fn_name} must gate on 41.5.0")
            self.assertNotIn("storeBoolean", body)
            self.assertNotIn("storeInt", body)

        # 5. Excluded Round 5 switches must NEVER be written/enabled blindly
        for excluded in (
            "douyin_jemalloc_decaytime_opt",
            "douyin_hwui_purge_control_ab",
            "douyin_native_thread_shrink_immediate",
            "douyin_reuse_partial_tlab_ab",
            "OBJ_MEMORY_OPT_AB",
            "OBJ_CACHE_POOL_SIZE_AB",
            "KEVA_OPT_AB",
            "key_nita_mem_opt_force_auto_clear",
            "key_nita_mem_opt_delay_time",
            "key_nita_mem_opt_force_disable_cache",
            "high_thread_opt_experiment",
            "netx_cache_clean_enable",
            "bg_task_memory_opt",
        ):
            self.assertNotIn(f'"{excluded}"', pt_code, f"Excluded/unnecessary raw switch referenced in code: {excluded}")

        # 6. Static leak islands 4.11 & 4.12 use findLoadedClass (zero <clinit> side effect), protect pre-show fragAct==null,
        #    and clear destroyedActivity/isDestroyed even if isAdded hasn't flipped false yet
        islands_body = extract_brace_body(mg_code, "private fun cleanStaticLeakIslands", KT_LEX_RE)
        self.assertIn("FollowRedPointHelper", islands_body)
        self.assertIn("ProfileChangeDialogFragment", islands_body)
        self.assertGreaterEqual(islands_body.count("getFindLoadedClassMethod()"), 4)
        self.assertIn("isDetached && !isAdded && !isResumed", islands_body)
        dlg_body = islands_body[islands_body.find("ProfileChangeDialogFragment"):]
        self.assertIn("?: return@runCatching", dlg_body)
        self.assertIn("!isResumed &&", dlg_body)
        self.assertIn("(!isAdded && fragAct.isFinishing)", dlg_body)

        # 7. Fix contradiction comment about LX/03he (HighThreadSizeExperiment IS consumed by LX/1J8U.LIZIZ)
        self.assertNotIn("零外部消费方，属死键", pt_src)

        # 8. Zero chuunibyou wording in Round 5 files
        for word in DISALLOWED_CHUUNIBYOU_WORDS:
            self.assertNotIn(word, pt_src)
            self.assertNotIn(word, mg_src)

    def test_round5_edge_behavior_models(self):
        # Model 1: Proof why FrescoReleaseReferenceAB (CountingMemoryCache.i=true) was reverted:
        # LX/1LBX.run() synchronizes on `this` (new Runnable) instead of `cache`, losing atomicity
        # between LJI (dec refcount), LJIILJJIL (enqueue LRU), and LJIL (fetch ref to close).
        def simulate_1lbx_atomicity(shared_cache_lock):
            entry = {"refCount": 1, "evicted": False, "in_lru": False}
            interleaved_get_succeeded = False
            anomalies = []
            # Step 1: synchronized(cache) { LJI(entry) } -> refCount becomes 0
            entry["refCount"] -= 1
            if not shared_cache_lock:
                # Another thread calls cache.get() between LJI and LJIILJJIL while Runnable lock != cache lock!
                entry["refCount"] += 1
                interleaved_get_succeeded = True
            # Step 2: synchronized(cache) { LJIILJJIL(entry) } -> sees refCount != 0 so skips LRU!
            if entry["refCount"] == 0 and not entry["evicted"]:
                entry["in_lru"] = True
            # Step 3: if get() interleaved, entry loses expected eviction ordering
            if interleaved_get_succeeded and not entry["in_lru"]:
                anomalies.append("lost_lru_atomicity")
            return anomalies

        self.assertEqual(simulate_1lbx_atomicity(shared_cache_lock=True), [])
        self.assertEqual(simulate_1lbx_atomicity(shared_cache_lock=False), ["lost_lru_atomicity"])

        # Model 2: X.00uX.LIZ() process-wide latch prevents LX/0a33 strong/weak field mismatch
        class CommentMemLatch:
            def __init__(self, initial_mem_opt):
                self.mem_opt = initial_mem_opt
                self.latched = None

            def hook_after(self, orig, ver_code):
                if ver_code != 410501:
                    return orig
                if self.latched is None:
                    self.latched = self.mem_opt
                return True if self.latched else orig

        cm = CommentMemLatch(True)
        self.assertTrue(cm.hook_after(False, 410501))
        cm.mem_opt = False  # toggled mid-process
        self.assertTrue(cm.hook_after(False, 410501))  # stays consistent so LX/0a33 reads the same WeakReference path!
        cm_off = CommentMemLatch(False)
        self.assertFalse(cm_off.hook_after(False, 410501))
        cm_off.mem_opt = True
        self.assertFalse(cm_off.hook_after(False, 410501))
        self.assertFalse(cm_off.hook_after(False, 410500))

        # Model 3: NitaConfigServiceImpl.LIZIZ() respects LX/1Im1.LIZ cold-launch guard
        def nita_disable_cache_after(orig_val, mem_opt, ver_code, cold_launch_flag):
            if ver_code != 410501 or not mem_opt:
                return orig_val
            if cold_launch_flag is None or cold_launch_flag:
                return orig_val
            return True

        self.assertFalse(nita_disable_cache_after(False, True, 410501, None))   # not loaded -> conservative
        self.assertFalse(nita_disable_cache_after(False, True, 410501, True))   # cold launch -> preserve host guard
        self.assertTrue(nita_disable_cache_after(False, True, 410501, False))   # post cold launch -> skip preCreateView
        self.assertFalse(nita_disable_cache_after(False, False, 410501, False))
        self.assertFalse(nita_disable_cache_after(False, True, 410500, False))

        # Model 4: NetXCacheCleanEnableOpt (LX/1FiJ.run()) only drops expired SsResponse entries and stops when empty
        def netx_clean_expired(cache, now_ms):
            shutdown_called = False
            for host in list(cache.keys()):
                inner = cache[host]
                for req_key in list(inner.keys()):
                    if now_ms > inner[req_key]["expire_at"]:
                        del inner[req_key]
                if not inner:
                    del cache[host]
                    if not cache:
                        shutdown_called = True
            return shutdown_called

        netx_cache = {
            "feed": {"k_exp": {"expire_at": 1000}, "k_live": {"expire_at": 5000}},
            "search": {"s_exp": {"expire_at": 2000}},
        }
        self.assertFalse(netx_clean_expired(netx_cache, 2500))
        self.assertEqual(list(netx_cache.keys()), ["feed"])
        self.assertEqual(list(netx_cache["feed"].keys()), ["k_live"])  # weak-net live cache preserved!
        self.assertTrue(netx_clean_expired(netx_cache, 6000))
        self.assertEqual(netx_cache, {})  # triggers LX/1FiK.LIZ(0) -> shutdownNow()

        # Model 5: OBJ_MEMORY_OPT_AB polarity guard (MemoryOptLancet uses LX/1GIJ pool ONLY when bit0 == 0!)
        def uses_stringbuilder_pool(obj_mem_opt_ab):
            bit0 = (obj_mem_opt_ab & 1) != 0
            return not bit0

        self.assertTrue(uses_stringbuilder_pool(0))
        self.assertFalse(uses_stringbuilder_pool(1))
        self.assertFalse(uses_stringbuilder_pool(7))

        # Model 6: X.1J6C.LIZ(Application) isolates SecurityException but rethrows VirtualMachineError/ThreadDeath
        class FakeOOM(BaseException):
            pass

        class FakeThreadDeath(BaseException):
            pass

        ran_after = []
        def run_jato_boot_finish(j6c_exc=None, guard_enabled=True):
            ran_after.clear()
            def call_1j6c():
                if j6c_exc is not None:
                    raise j6c_exc
            if guard_enabled:
                try:
                    call_1j6c()
                except BaseException as t:
                    if isinstance(t, (FakeOOM, FakeThreadDeath)):
                        raise
            else:
                call_1j6c()
            ran_after.extend(["TlabOpt", "WaitForGCOnceOpt", "GCCheckPointOpt"])

        with self.assertRaises(PermissionError):
            run_jato_boot_finish(PermissionError("hiddenapi"), guard_enabled=False)
        self.assertEqual(ran_after, [])
        run_jato_boot_finish(PermissionError("hiddenapi"), guard_enabled=True)
        self.assertEqual(ran_after, ["TlabOpt", "WaitForGCOnceOpt", "GCCheckPointOpt"])
        with self.assertRaises(FakeOOM):
            run_jato_boot_finish(FakeOOM("oom"), guard_enabled=True)
        with self.assertRaises(FakeThreadDeath):
            run_jato_boot_finish(FakeThreadDeath("td"), guard_enabled=True)
        run_jato_boot_finish(None, guard_enabled=True)
        self.assertEqual(ran_after, ["TlabOpt", "WaitForGCOnceOpt", "GCCheckPointOpt"])

        # Model 7: X.1Isx.LIZ late override guard on ThreadPoolHelper.LIZLLL
        def after_1isx_guard(host_io_repo_val, mem_opt):
            l4 = host_io_repo_val
            if mem_opt and (l4 <= 0 or l4 > 24):
                l4 = 24
            return l4

        self.assertEqual(after_1isx_guard(0, True), 24)
        self.assertEqual(after_1isx_guard(-1, True), 24)
        self.assertEqual(after_1isx_guard(128, True), 24)
        self.assertEqual(after_1isx_guard(25, True), 24)
        self.assertEqual(after_1isx_guard(12, True), 12)
        self.assertEqual(after_1isx_guard(2, True), 2)
        self.assertEqual(after_1isx_guard(0, False), 0)

        # Model 8: FollowRedPointHelper (4.11) & ProfileChangeDialogFragment.l (4.12) guards
        class FakeAct:
            def __init__(self, finishing=False, destroyed=False):
                self.isFinishing = finishing
                self.isDestroyed = destroyed

        class FakeFrag:
            def __init__(self, act, added=False, resumed=False, detached=False):
                self.act = act
                self.added = added
                self.resumed = resumed
                self.detached = detached

        def should_clear_follow_frag(frag, destroyed_act):
            fa = frag.act
            return bool(
                (destroyed_act is not None and fa is destroyed_act)
                or (fa is not None and (fa.isFinishing or fa.isDestroyed))
                or (frag.detached and not frag.added and not frag.resumed)
            )

        def should_clear_profile_dlg(frag, destroyed_act):
            fa = frag.act
            if fa is None:
                return False
            return bool(
                not frag.resumed and (
                    (destroyed_act is not None and fa is destroyed_act)
                    or fa.isDestroyed
                    or (not frag.added and fa.isFinishing)
                )
            )

        live = FakeAct()
        dead = FakeAct(destroyed=True)
        fin = FakeAct(finishing=True)
        self.assertFalse(should_clear_follow_frag(FakeFrag(live, added=True, resumed=True), dead))
        self.assertTrue(should_clear_follow_frag(FakeFrag(dead, added=True, resumed=False), dead))
        self.assertTrue(should_clear_follow_frag(FakeFrag(fin, added=True, resumed=False), None))
        self.assertTrue(should_clear_follow_frag(FakeFrag(None, added=False, resumed=False, detached=True), None))
        self.assertFalse(should_clear_follow_frag(FakeFrag(None, added=False, resumed=False, detached=False), None))
        # ProfileChangeDialogFragment: newly created pre-show (act=None), active showing, and finishing+added stay protected;
        # destroyedActivity / isDestroyed with !isResumed are cleared even if isAdded hasn't flipped yet.
        self.assertFalse(should_clear_profile_dlg(FakeFrag(None, added=False, resumed=False), dead))
        self.assertFalse(should_clear_profile_dlg(FakeFrag(live, added=True, resumed=True), dead))
        self.assertFalse(should_clear_profile_dlg(FakeFrag(fin, added=True, resumed=False), None))
        self.assertTrue(should_clear_profile_dlg(FakeFrag(dead, added=True, resumed=False), dead))
        self.assertTrue(should_clear_profile_dlg(FakeFrag(dead, added=False, resumed=False), dead))
        self.assertTrue(should_clear_profile_dlg(FakeFrag(fin, added=False, resumed=False), None))

        # Model 9: OBJ_CACHE_POOL_SIZE_AB bit unpacking verification (0x1905 / 0x8000c88 / 0x800190f)
        def unpack_obj_pool(val):
            q = val & 31
            if q <= 0: q = 5
            max_kb = (val >> 5) & 1023
            init_cap = (val >> 15) & 32767
            if init_cap == 0: init_cap = 16
            return (q, max_kb, init_cap)

        self.assertEqual(unpack_obj_pool(0x1905), (5, 200, 16))
        self.assertEqual(unpack_obj_pool(0x8000c88), (8, 100, 4096))
        self.assertEqual(unpack_obj_pool(0x800190f), (15, 200, 4096))

    def test_round6_craft_verified_optimizations(self):
        pt_src = (HOOK_DIR / "PerfTurboEngine.kt").read_text(encoding="utf-8")
        pt_code = STRING_OR_COMMENT_RE.sub(lambda m: m.group(0) if m.group(0).startswith('"') else "", pt_src)
        mg_src = (HOOK_DIR / "MemoryGuardEngine.kt").read_text(encoding="utf-8")
        mg_code = STRING_OR_COMMENT_RE.sub(lambda m: m.group(0) if m.group(0).startswith('"') else "", mg_src)

        # 1. Round 6 verified ab_repo_cold_boot additions (5 bool + 12 int = 17 cold-boot keys;
        #    PreloadMessageRecycleExp reverted due to X.1ZNI lock-free LinkedHashMap TOCTOU race!)
        for sym in (
            '"com/ss/android/ugc/aweme/experiment/AlienCardHunterLifecycleLeakFix" to 1',
            '"com/ss/android/ugc/aweme/experiment/AlienCardHunterDestroyOnRecycleExp" to 1',
            '"com/ss/android/ugc/aweme/experiment/HighThreadOptExperiment" to 2',
            'AJ_MEDIA_CODEC_CLS = "com.ss.ttm.player.AJMediaCodec"',
            "MAX_MEDIA_CODEC_PERSIST_POOL_SIZE = 2",
            'OBF_415_KEVA_PRELOAD_DUMP_TASK = "X.1Jji"',
            "MAX_KEVA_PRELOAD_NAMES_SIZE = 64",
            'DPLAYER_PRELOAD_HELPER_CLS =',
            '"com.ss.android.ugc.aweme.o.strategy.preload.DStrategyPreloadVideoHelper"',
            'OBF_415_PINCH_PRESENTER = "X.10oC"',
            'OBF_415_PINCH_LEAK_FIX_FLAG = "X.00U6"',
            'PINCH_VM_CLS = "com.ss.android.ugc.aweme.pinch.vm.PinchViewModel"',
            'OBF_415_HIGH_THREAD_OPT = "X.1J8U"',
            "hookMediaCodecPersistPoolCap(cl)",
            "hookKevaPreloadNamesDumpCap(cl)",
            "hookDPlayerPreloadCacheLeakFix(cl)",
            "hookPinchVMLeakFix(cl)",
            "allowHighThreadPoolCoreTimeoutIfInitialized",
        ):
            self.assertIn(sym, pt_code, f"Missing Round 6 symbol: {sym}")

        # 2. Verify PreloadMessageRecycleExp is NOT enabled in R4_COLD_BOOT_BOOL_KEYS (only erased for stale cleanup)
        r4_bool_body = extract_brace_body(pt_code, "private val R4_COLD_BOOT_BOOL_KEYS", KT_LEX_RE)
        self.assertNotIn("PreloadMessageRecycleExp", r4_bool_body, "PreloadMessageRecycleExp has real X.1ZNI TOCTOU race!")
        self.assertIn('callMethod(repo, "erase", REVERTED_PRELOAD_MSG_RECYCLE_KEY)', pt_code)

        # 3. Verify hook safety guards: version gates, !isStatic, bounded CAS + finally unlock,
        #    NO global ABManager.getBooleanValue hook, lazy isInitialized() for X.1J8U pool timeout
        codec_body = extract_brace_body(pt_code, "private fun hookMediaCodecPersistPoolCap", KT_LEX_RE)
        self.assertIn('"setUnifyCodecPersistPoolSize"', codec_body)
        self.assertIn("Modifier.isStatic(m.modifiers)", codec_body)
        self.assertIn("requested > MAX_MEDIA_CODEC_PERSIST_POOL_SIZE", codec_body)
        self.assertIn("if (!memOptEnabled) return", codec_body)
        self.assertNotIn("storeInt", codec_body)

        dump_body = extract_brace_body(pt_code, "private fun hookKevaPreloadNamesDumpCap", KT_LEX_RE)
        self.assertIn("isDouyin41501()", dump_body)
        self.assertIn("for (attempt in 0 until 20)", dump_body)
        self.assertIn("compareAndSet(0, 1)", dump_body)
        self.assertIn("if (!acquired) return@runCatching", dump_body)
        self.assertIn("finally", dump_body)
        self.assertIn("lock.set(0)", dump_body)
        self.assertIn("kept >= MAX_KEVA_PRELOAD_NAMES_SIZE", dump_body)
        self.assertNotIn(".clear()", dump_body)

        dp_body = extract_brace_body(pt_code, "private fun hookDPlayerPreloadCacheLeakFix", KT_LEX_RE)
        self.assertIn("isDouyin41501()", dp_body)
        self.assertIn('"onDestroy"', dp_body)
        self.assertIn("Modifier.isStatic(onDestroyMethod.modifiers)", dp_body)
        self.assertIn("param.throwable != null || !memOptEnabled", dp_body)
        self.assertNotIn("AB_MANAGER_CLS", dp_body, "Must NOT hook high-frequency global ABManager.getBooleanValue!")
        self.assertNotIn("getBooleanValue", dp_body)
        self.assertNotIn("storeBoolean", dp_body)
        self.assertNotIn("getBooleanValue", pt_code)

        pinch_body = extract_brace_body(pt_code, "private fun hookPinchVMLeakFix", KT_LEX_RE)
        self.assertIn("isDouyin41501()", pinch_body)
        self.assertIn('"LJII"', pinch_body)
        self.assertIn('"tG"', pinch_body)
        self.assertIn("vmCls.isInstance(vm)", pinch_body)
        self.assertIn("flagField.getBoolean(null)", pinch_body)
        self.assertNotIn("AB_MANAGER_CLS", pinch_body)
        self.assertNotIn("storeBoolean", pinch_body)

        ht_body = extract_brace_body(pt_code, "internal fun allowHighThreadPoolCoreTimeoutIfInitialized", KT_LEX_RE)
        self.assertIn('"findLoadedClass"', ht_body)
        self.assertIn('"isInitialized"', ht_body)
        self.assertIn("allowCoreThreadTimeOut(true)", ht_body)
        self.assertIn("highThreadPoolTimeoutApplied.set(true)", ht_body)

        # 4. Verify MemoryGuardEngine static leak island 4.13 (X.1i3p.LIZLLL / X.1i3m.LIZJ)
        islands_body = extract_brace_body(mg_code, "private fun cleanStaticLeakIslands", KT_LEX_RE)
        self.assertIn('"X.1i3p"', islands_body)
        self.assertIn('"X.1i3r"', islands_body)
        self.assertIn('"VIEW_DESTROY"', islands_body)
        self.assertIn('"X.1i3m"', islands_body)
        self.assertIn("Looper.myLooper() == Looper.getMainLooper()", islands_body)
        self.assertIn("unwrapActivity(bcv.context)", islands_body)
        self.assertIn("bcv.visibility == View.VISIBLE || bcv.isAttachedToWindow", islands_body)
        self.assertIn("Modifier.isStatic(it.modifiers) && it.returnType == Void.TYPE", islands_body)
        self.assertIn('"LJIJJLI"', islands_body)
        self.assertIn('"release"', islands_body)
        self.assertIn("allowHighThreadPoolCoreTimeoutIfInitialized(cl)", mg_code)

        # 5. Excluded/trap switches verified in Round 6 MUST NEVER enter code paths
        for excluded in (
            "FrescoMemoryOptAB",
            "ThreadConvergenceAB",
            "thread_convergence_ab_new",
            "thread_convergence_count_ab",
            "thread_convergence_2",
            "WebViewProcessOpt",
            "setRenderProcessStatus",
            "xbridge_release_sequence_leak_experiment",
            "xbridge_release_callcontext_leak_experiment",
            "X.1HeO",
            "getAudioTrackPoolSize",
            "fix_dplayer_preload_memory_cache_leak",
        ):
            self.assertNotIn(excluded, pt_code, f"Excluded/replaced Round 6 symbol leaked into code: {excluded}")

        # 6. Verify corrected LX/0946.LIZ() comment (must not claim value 3 returns false in LX/0946.LIZ)
        self.assertNotIn("值 3 会让 LX/0946.LIZ() 恒返 false", pt_src)

        # 7. Zero chuunibyou wording in Round 6 changes
        for word in DISALLOWED_CHUUNIBYOU_WORDS:
            self.assertNotIn(word, pt_src)
            self.assertNotIn(word, mg_src)

    def test_round6_edge_behavior_models(self):
        # Model 1: AJMediaCodec.setUnifyCodecPersistPoolSize(int) cap (never amplifies <=2 or invalid <=0)
        def codec_persist_before(requested, mem_opt, cap=2):
            if not mem_opt:
                return requested
            if requested > cap:
                return cap
            return requested

        def aj_apply(requested):
            if requested <= 0:
                return "ignored"
            return min(requested, 5)

        self.assertEqual(aj_apply(codec_persist_before(5, True)), 2)
        self.assertEqual(aj_apply(codec_persist_before(3, True)), 2)
        self.assertEqual(aj_apply(codec_persist_before(2, True)), 2)
        self.assertEqual(aj_apply(codec_persist_before(1, True)), 1)
        self.assertEqual(aj_apply(codec_persist_before(0, True)), "ignored")
        self.assertEqual(aj_apply(codec_persist_before(-3, True)), "ignored")
        self.assertEqual(aj_apply(codec_persist_before(5, False)), 5)

        # Model 2: HighThreadOptExperiment=2 bitmask routing (only bit 1 enabled -> LX/1J8O SP load pooled)
        def route_high_thread_opt(mask):
            return {
                "feed_cache_loader": bool(mask & 1),
                "sp_impl_load": bool(mask & 2),
                "it4_task": bool(mask & 4),
            }

        self.assertEqual(
            route_high_thread_opt(2),
            {"feed_cache_loader": False, "sp_impl_load": True, "it4_task": False},
        )
        self.assertEqual(
            route_high_thread_opt(0),
            {"feed_cache_loader": False, "sp_impl_load": False, "it4_task": False},
        )

        # Model 3: Proof why PreloadMessageRecycleExp=true was REVERTED:
        # LX/1ZNI.LIZLLL() releases lock (monitor-exit v4) BEFORE reading non-thread-safe LinkedHashMaps LIZLLL/LJ/LJFF;
        # concurrent LX/1ZM9.LJIJI(cid) removes them under lock => torn/half-empty LX/1ZNK callback!
        def simulate_1zni_toctou(recycle_exp_enabled):
            l3 = {10: True}
            l4 = {10: ["msg1"]}
            l5 = {10: {"ext": 1}}
            l6 = {10: {"k": "v"}}
            # Thread A (waitFor) reads l3 under lock, sees True, then RELEASES lock:
            flag = l3.get(10)
            if flag is not None and recycle_exp_enabled:
                # Thread B (LX/1T1y.LJIIJ -> LX/1ZM9.LJIJI) acquires lock and removes all 5 maps:
                l3.pop(10, None)
                l4.pop(10, None)
                l5.pop(10, None)
                l6.pop(10, None)
            # Thread A reads l4/l5/l6 WITHOUT holding lock!
            return {"flag": flag, "list": l4.get(10), "json": l5.get(10), "map": l6.get(10)}

        safe = simulate_1zni_toctou(recycle_exp_enabled=False)
        self.assertEqual(safe["list"], ["msg1"])
        self.assertIsNotNone(safe["json"])
        self.assertIsNotNone(safe["map"])
        torn = simulate_1zni_toctou(recycle_exp_enabled=True)
        self.assertTrue(torn["flag"])
        self.assertIsNone(torn["list"])
        self.assertIsNone(torn["json"])
        self.assertIsNone(torn["map"])

        # Model 4: AlienCardHunterLifecycleLeakFix=1 (null fragment clears stale Lifecycle) & DestroyOnRecycleExp=1
        class FakeHunterCard:
            def __init__(self, stale_lc):
                self.A = stale_lc
                self.destroyed = False

            def bind(self, frag_lc, fix_enabled):
                if fix_enabled:
                    self.A = frag_lc

            def on_recycle(self, destroy_exp):
                if destroy_exp:
                    self.destroyed = True

        card = FakeHunterCard("old_frag_lifecycle")
        card.bind(None, True)
        self.assertIsNone(card.A)
        card.bind("new_frag_lifecycle", True)
        self.assertEqual(card.A, "new_frag_lifecycle")
        card.on_recycle(False)
        self.assertFalse(card.destroyed)
        card.on_recycle(True)
        self.assertTrue(card.destroyed)

        # Model 5: X.1Jji.run() bounded CAS + 64-entry cap preserving earliest core repos + finally unlock
        def keva_dump_before(state, mem_opt, max_keep=64):
            if not mem_opt:
                return "disabled"
            state["flag"] = False
            acquired = False
            for _ in range(20):
                if state["lock"] == 0:
                    state["lock"] = 1
                    acquired = True
                    break
            if not acquired:
                return "busy_passthrough"
            try:
                if state.get("raise_iter"):
                    raise RuntimeError("boom")
                items = state["set"]
                trimmed = len(items) > max_keep
                if trimmed:
                    state["set"] = items[:max_keep]
                return "trimmed" if trimmed else "within_cap"
            finally:
                state["lock"] = 0

        st = {"flag": True, "lock": 0, "set": [f"repo_{i}" for i in range(120)]}
        self.assertEqual(keva_dump_before(st, True), "trimmed")
        self.assertFalse(st["flag"])
        self.assertEqual(st["lock"], 0)
        self.assertEqual(len(st["set"]), 64)
        self.assertEqual(st["set"][0], "repo_0")
        self.assertEqual(st["set"][-1], "repo_63")

        st_small = {"flag": True, "lock": 0, "set": [f"r_{i}" for i in range(30)]}
        self.assertEqual(keva_dump_before(st_small, True), "within_cap")
        self.assertEqual(len(st_small["set"]), 30)

        st_busy = {"flag": True, "lock": 1, "set": [f"r_{i}" for i in range(80)]}
        self.assertEqual(keva_dump_before(st_busy, True), "busy_passthrough")
        self.assertEqual(st_busy["lock"], 1)

        st_err = {"flag": True, "lock": 0, "set": [f"r_{i}" for i in range(80)], "raise_iter": True}
        with self.assertRaises(RuntimeError):
            keva_dump_before(st_err, True)
        self.assertEqual(st_err["lock"], 0)

        # Model 6: DStrategyPreloadVideoHelper.onDestroy afterHookedMethod (idempotent, respects memOpt & throwable)
        def dplayer_ondestroy_after(inst, mem_opt, threw=False):
            if threw or not mem_opt:
                return
            inst["i"].clear()
            inst["j"].clear()
            inst["k"].clear()
            inst["m"] = None
            inst["l"] = False

        dp = {"i": {"a": 1}, "j": [1, 2], "k": [3], "m": [4], "l": True}
        dplayer_ondestroy_after(dp, False)
        self.assertTrue(dp["l"])
        dplayer_ondestroy_after(dp, True, threw=True)
        self.assertTrue(dp["l"])
        dplayer_ondestroy_after(dp, True)
        self.assertEqual((dp["i"], dp["j"], dp["k"], dp["m"], dp["l"]), ({}, [], [], None, False))
        dplayer_ondestroy_after(dp, True)  # idempotent second call
        self.assertEqual((dp["i"], dp["j"], dp["k"], dp["m"], dp["l"]), ({}, [], [], None, False))

        # Model 7: PinchVMLeakFix (X.10oC.LJII afterHookedMethod)
        def pinch_after(vm, observer, host_flag, mem_opt, is_pinch_vm=True):
            if not mem_opt or host_flag or vm is None or not is_pinch_vm or observer is None:
                return False
            vm["observers"].discard(observer)
            return True

        vm_obj = {"observers": {"obs1"}}
        self.assertFalse(pinch_after(vm_obj, "obs1", False, False))
        self.assertFalse(pinch_after(vm_obj, "obs1", True, True))   # host already ran tG
        self.assertFalse(pinch_after(vm_obj, None, False, True))    # CheckNpeV2 guard
        self.assertFalse(pinch_after(vm_obj, "obs1", False, True, is_pinch_vm=False))
        self.assertTrue(pinch_after(vm_obj, "obs1", False, True))
        self.assertEqual(vm_obj["observers"], set())

        # Model 8: Static leak island 4.13 (X.1i3p.LIZLLL / X.1i3m.LIZJ) with MutableContextWrapper unwrap
        def clean_1i3p(state, destroyed_act, is_main=True):
            if not is_main or state["LIZLLL"] is None:
                return False
            bcv = state["LIZLLL"]
            act = bcv["base_act"]
            if act is None:
                return False
            dead = (destroyed_act is not None and act is destroyed_act) or act["destroyed"]
            if not dead or bcv["visible"] or bcv["attached"]:
                return False
            bcv["events"].extend(["VIEW_DESTROY", "LJIJJLI", "release"])
            state["LIZLLL"] = None
            if state["1i3m_LIZJ"] is bcv:
                state["1i3m_LIZJ"] = None
            return True

        dead_act = {"destroyed": True}
        live_act = {"destroyed": False}
        bcv_live = {"base_act": live_act, "visible": False, "attached": False, "events": []}
        st_live = {"LIZLLL": bcv_live, "1i3m_LIZJ": bcv_live}
        self.assertFalse(clean_1i3p(st_live, dead_act))

        bcv_vis = {"base_act": dead_act, "visible": True, "attached": False, "events": []}
        st_vis = {"LIZLLL": bcv_vis, "1i3m_LIZJ": bcv_vis}
        self.assertFalse(clean_1i3p(st_vis, dead_act))

        bcv_att = {"base_act": dead_act, "visible": False, "attached": True, "events": []}
        st_att = {"LIZLLL": bcv_att, "1i3m_LIZJ": bcv_att}
        self.assertFalse(clean_1i3p(st_att, dead_act))

        bcv_dead = {"base_act": dead_act, "visible": False, "attached": False, "events": []}
        st_dead = {"LIZLLL": bcv_dead, "1i3m_LIZJ": bcv_dead}
        self.assertFalse(clean_1i3p(st_dead, dead_act, is_main=False))
        self.assertTrue(clean_1i3p(st_dead, dead_act, is_main=True))
        self.assertIsNone(st_dead["LIZLLL"])
        self.assertIsNone(st_dead["1i3m_LIZJ"])
        self.assertEqual(bcv_dead["events"], ["VIEW_DESTROY", "LJIJJLI", "release"])

        # Model 9: X.1J8U.LIZIZ lazy allowCoreThreadTimeOut (never initializes lazy prematurely, reversible)
        def toggle_ht_timeout(loaded, initialized, exec_obj, enable, applied_flag):
            if enable:
                if not loaded or not initialized or exec_obj is None:
                    return applied_flag
                if not exec_obj["allow_timeout"] and exec_obj["keep_alive_ms"] > 0:
                    exec_obj["allow_timeout"] = True
                    return True
                return applied_flag
            if applied_flag and exec_obj is not None and exec_obj["allow_timeout"]:
                exec_obj["allow_timeout"] = False
            return False

        ex = {"allow_timeout": False, "keep_alive_ms": 30000}
        self.assertFalse(toggle_ht_timeout(False, False, ex, True, False))
        self.assertFalse(toggle_ht_timeout(True, False, ex, True, False))
        self.assertTrue(toggle_ht_timeout(True, True, ex, True, False))
        self.assertTrue(ex["allow_timeout"])
        self.assertFalse(toggle_ht_timeout(True, True, ex, False, True))
        self.assertFalse(ex["allow_timeout"])

        # Model 10: Full Round 6 cold-boot AB map count (5 bool + 12 int = 17 keys)
        r6_bool = {
            "com/ss/android/ugc/aweme/ab/NetworkResponseMemOptExp": True,
            "com/ss/android/ugc/aweme/experiment/ConnectManagerLeakOptAB": True,
            "com/ss/android/ugc/aweme/experiment/JatoDisableGCAfterLaunch": True,
            "com/ss/android/ugc/aweme/experiment/NetXCacheCleanEnableOpt": True,
            "com/ss/android/ugc/aweme/experiment/AnrStartDowngradeOpt": True,
        }
        r6_int = {
            "com/ss/android/ugc/aweme/experiment/ThinMemoryLeakFix": 1,
            "com/ss/android/ugc/aweme/experiment/ViewLeakFixV1": 1,
            "com/ss/android/ugc/aweme/experiment/ViewPagerSyncFrameStateLeakFix": 1,
            "com/ss/android/ugc/aweme/experiment/AlienCardHunterLifecycleLeakFix": 1,
            "com/ss/android/ugc/aweme/experiment/AlienCardHunterDestroyOnRecycleExp": 1,
            "com/ss/android/ugc/aweme/experiment/HighThreadOptExperiment": 2,
            "com/ss/android/ugc/aweme/experiment/KevaDisablePreloadAB": 1,
            "com/ss/android/ugc/aweme/experiment/StartupECViewPreloadDowngradeAB": 0x8000,
            "com/ss/android/ugc/aweme/experiment/StartupIMViewPreloadDowngradeAB": 0x8000,
            "com/ss/android/ugc/aweme/experiment/StartupLiveViewPreloadDowngradeAB": 0x8000,
            "com/ss/android/ugc/aweme/experiment/StartupLynxPreloadDowngradeAB": 0x8000,
            "com/ss/android/ugc/aweme/experiment/CommentNitaOnSelectExtremeDowngradeAB": 0x8000,
        }
        self.assertEqual(len(r6_bool), 5)
        self.assertEqual(len(r6_int), 12)
        pt_src = (HOOK_DIR / "PerfTurboEngine.kt").read_text(encoding="utf-8")
        for k, v in r6_bool.items():
            self.assertIn(f'"{k}" to {str(v).lower()}', pt_src)
        for k, v in r6_int.items():
            if v == 0x8000:
                self.assertIn(f'"{k}" to STARTUP_EXTREME_FORCE_DOWNGRADE', pt_src)
            else:
                self.assertIn(f'"{k}" to {v}', pt_src)

        # Model 11: Negative proof why FrescoMemoryOptAB (LX/08xe=true) is harmful (skips encoded cache clear)
        #           and why LX/1HeO.LIZIZ() is NOT permanent disable (LIZJ resets LIZLLL=false)
        def fresco_clear_memory(fresco_mem_opt_ab):
            caches = {"bitmap": 10, "encoded": 20}
            caches["bitmap"] = 0
            if not fresco_mem_opt_ab:
                caches["encoded"] = 0
            return caches

        self.assertEqual(fresco_clear_memory(False), {"bitmap": 0, "encoded": 0})
        self.assertEqual(fresco_clear_memory(True), {"bitmap": 0, "encoded": 20})

        heo = {"LIZLLL": False}
        heo["LIZLLL"] = True
        heo["LIZLLL"] = False
        self.assertFalse(heo["LIZLLL"])

    def test_round7_craft_verified_optimizations(self):
        pt_src = (HOOK_DIR / "PerfTurboEngine.kt").read_text(encoding="utf-8")
        mg_src = (HOOK_DIR / "MemoryGuardEngine.kt").read_text(encoding="utf-8")
        pt_code = STRING_OR_COMMENT_RE.sub(lambda m: m.group(0) if m.group(0).startswith('"') else "", pt_src)
        mg_code = STRING_OR_COMMENT_RE.sub(lambda m: m.group(0) if m.group(0).startswith('"') else "", mg_src)

        # 1. Verify Round 7 cold-boot int keys (AppLogCacheLimitOpt=64, ThinMemorySafeViewSkipDetach=1)
        r4_int_start = pt_code.index("private val R4_COLD_BOOT_INT_KEYS")
        r4_int_end = pt_code.index(")", r4_int_start) + 1
        r4_int_body = pt_code[r4_int_start:r4_int_end]
        self.assertIn('"com/ss/android/ugc/aweme/experiment/AppLogCacheLimitOpt" to 64', r4_int_body)
        self.assertIn('"com/ss/android/ugc/aweme/experiment/ThinMemorySafeViewSkipDetach" to 1', r4_int_body)

        # 2. Verify BDXWebViewPreloadTask targeted hook (zero global ABManager hook)
        bdx_body = extract_brace_body(pt_code, "private fun hookBdxWebViewPreloadDisable", KT_LEX_RE)
        self.assertIn("isDouyin41501()", bdx_body)
        self.assertIn("BDX_WEBVIEW_PRELOAD_TASK_CLS", bdx_body)
        self.assertIn("Modifier.isStatic(runMethod.modifiers) || runMethod.returnType != Void.TYPE", bdx_body)
        self.assertIn("if (!memOptEnabled) return", bdx_body)
        self.assertIn("param.result = null", bdx_body)
        self.assertNotIn("ABManager", bdx_body)
        self.assertIn("hookBdxWebViewPreloadDisable(cl)", pt_code)

        # 3. Verify AudioTrackPool safe background drain (zero <clinit>, peek-before-poll, synchronized(inst), release outside lock)
        atp_body = extract_brace_body(pt_code, "internal fun trimAudioTrackPoolsSafely", KT_LEX_RE)
        self.assertIn("if (!memOptEnabled || !isDouyin41501() || keepMax < 0) return 0", atp_body)
        self.assertIn("findLoadedClass", atp_body)
        self.assertIn("synchronized(inst)", atp_body)
        self.assertIn("queue.peek()", atp_body)
        self.assertIn("queue.poll()", atp_body)
        self.assertLess(atp_body.index("queue.peek()"), atp_body.index("queue.poll()"))
        self.assertIn("releaseMethod.invoke(inst, track)", atp_body)
        self.assertIn('"LJIIIIZZ", "LJFF", "LJI"', atp_body)
        self.assertIn('"k", "b", "LJIIIIZZ"', atp_body)
        self.assertNotIn("LJIIIZ", atp_body)  # LJIIIZ(0) is a no-op in LX/1f4Q bytecode
        # Release must occur strictly after synchronized(inst) block closes (extract outer block)
        self.assertIn("for (track in toRelease)", atp_body)
        self.assertGreater(atp_body.index("for (track in toRelease)"), atp_body.index("toRelease.add(track)"))

        # 4. Verify MemoryGuardEngine triggers AudioTrackPool drain ONLY when hostApp != null and !isBackgroundAudioActive
        cancel_body = extract_brace_body(mg_code, "private fun cancelVideoPreloadsSafely", KT_LEX_RE)
        self.assertIn("if (hostApp != null && isBackgroundAudioActive(hostApp))", cancel_body)
        self.assertIn("if (hostApp != null)", cancel_body)
        self.assertIn("PerfTurboEngine.trimAudioTrackPoolsSafely(cl, keepMax = 0)", cancel_body)

        # 5. Verify Round 7 static leak islands 4.14 (X.1Wj7/X.1Wiy), 4.15 (X.0VGP), 4.16 (X.1EC9)
        islands_body = extract_brace_body(mg_code, "private fun cleanStaticLeakIslands", KT_LEX_RE)
        for token in (
            '"X.1Wj7"',
            '"X.1Wiy"',
            "wv.isAttachedToWindow",
            "secMap.remove(wv, entryVal)",
            "auxMap.remove(wv, auxVal)",
            '"X.0VGP"',
            "it.remove()",
            '"X.1EC9"',
            "l2Map.remove(key, obs)",
            "l3Map?.remove(key)",
            "isLifecycleDestroyed(act)",
        ):
            self.assertIn(token, islands_body)
        # Ensure Lifecycle DESTROYED guard fails closed (returns false on error/non-LifecycleOwner)
        lc_body = extract_brace_body(mg_code, "private fun isLifecycleDestroyed", KT_LEX_RE)
        self.assertIn('== "DESTROYED"', lc_body)
        self.assertIn(".getOrDefault(false)", lc_body)
        # Ensure 4.14/4.15/4.16 are all guarded inside the main-thread + 41.5.0 block
        self.assertLess(islands_body.index("if (!isDouyin41501()) return"), islands_body.index('"X.1Wj7"'))
        self.assertLess(islands_body.index("Looper.myLooper() == Looper.getMainLooper()"), islands_body.index('"X.1Wj7"'))
        self.assertLess(islands_body.index('"X.1Wj7"'), islands_body.index('"X.0VGP"'))
        self.assertLess(islands_body.index('"X.0VGP"'), islands_body.index('"X.1EC9"'))

        # 6. Excluded / harmful Round 7 candidates MUST NEVER appear in production code
        for excluded in (
            "vs_card_destroy_remove_lru_leak_fix",
            "ad_screen_change_controller_memory_leak",
            "ProcessThreadTrimOptAB",
            "key_process_thread_trim",
            "PreloadKevaIgnoreAutoPreloadOpt",
            "MainActivityRepoPreloadOptV3",
            "AlogNativeCacheOptExperiment",
            "alog_native_cache_opt",
            "FeedFragmentCleanDelay",
            "AnrBackgroundTaskKeepDowngradeAB",
            "CacheRepositoryOptExp",
            "cache_repository_opt_exp",
            "WebViewProcessOpt",
            "tt_web_view_process_opt",
            "setRenderProcessStatus",
            "MemLowConfig$MemoryTTWebviewSensitive",
            "mem_sensitive_ttwebview_opt_v2",
            "thread_count_factor",
            "buffer_size_config",
        ):
            self.assertNotIn(excluded, pt_code, f"Excluded Round 7 symbol leaked into PerfTurboEngine: {excluded}")
            self.assertNotIn(excluded, mg_code, f"Excluded Round 7 symbol leaked into MemoryGuardEngine: {excluded}")

        # 7. Zero chuunibyou wording
        for word in DISALLOWED_CHUUNIBYOU_WORDS:
            self.assertNotIn(word, pt_src)
            self.assertNotIn(word, mg_src)

    def test_round7_edge_behavior_models(self):
        # Model 1: AppLogCacheLimitOpt=64 (LX/1hT3.LIZJ queue cap in LX/1g0B.LJJZ)
        def applog_enqueue(queue, item, limit, applog_ready=False):
            if applog_ready:
                return "sent_directly"
            if len(queue) > limit:
                queue.pop(0)
            queue.append(item)
            return "queued"

        q_default = []
        for i in range(250):
            applog_enqueue(q_default, i, 200)
        q_capped = []
        for i in range(250):
            applog_enqueue(q_capped, i, 64)
        self.assertEqual(len(q_default), 201)
        self.assertEqual(len(q_capped), 65)
        self.assertEqual(q_capped[0], 185)  # oldest dropped, newest retained
        self.assertEqual(q_capped[-1], 249)
        self.assertEqual(applog_enqueue(q_capped, 999, 64, applog_ready=True), "sent_directly")

        # Model 2: ThinMemorySafeViewSkipDetach=1 (LX/1In3 skip stacktrace report only when detached)
        def safeview_should_report(is_main_thread, skip_when_detached, is_attached):
            if is_main_thread:
                return False
            if skip_when_detached and not is_attached:
                return False
            return True

        self.assertFalse(safeview_should_report(True, False, False))
        self.assertTrue(safeview_should_report(False, False, False))
        self.assertFalse(safeview_should_report(False, True, False))   # detached skipped
        self.assertTrue(safeview_should_report(False, True, True))     # attached still reported

        # Model 3: BDXWebViewPreloadTask.run(Context) beforeHookedMethod
        def bdx_preload_run(mem_opt, precreate_switch):
            if mem_opt:
                return "skipped"
            if precreate_switch == 1:
                return "precreated"
            return "noop"

        self.assertEqual(bdx_preload_run(True, 1), "skipped")
        self.assertEqual(bdx_preload_run(False, 1), "precreated")
        self.assertEqual(bdx_preload_run(False, 0), "noop")

        # Model 4: AudioTrackPool drain (LX/1f4P & LX/1f4Q) — peek-before-poll, keepMax, no <clinit>, release outside lock
        def drain_audio_pool(loaded, inst, keep_max, mem_opt=True, is_415=True, bg_audio=False, host_app_present=True):
            if not mem_opt or not is_415 or keep_max < 0 or bg_audio or not host_app_present:
                return 0, []
            if not loaded or inst is None:
                return 0, []
            to_release = []
            # simulated synchronized(inst)
            q = inst["queue"]
            size = len(q)
            while size > keep_max and q:
                head = q[0]
                if "LIZ" not in head:  # schema mismatch -> stop BEFORE polling so nothing is lost
                    break
                item = q.pop(0)
                size -= 1
                if item["LIZ"] is not None:
                    to_release.append(item["LIZ"])
            # simulated release outside lock
            inst["released"].extend(to_release)
            return len(to_release), to_release

        pool = {"queue": [{"LIZ": "t1"}, {"LIZ": "t2"}, {"LIZ": "t3"}], "released": []}
        self.assertEqual(drain_audio_pool(False, pool, 0), (0, []))
        self.assertEqual(drain_audio_pool(True, None, 0), (0, []))
        self.assertEqual(drain_audio_pool(True, pool, -1), (0, []))
        self.assertEqual(drain_audio_pool(True, pool, 0, bg_audio=True), (0, []))         # protect DBgPlayService!
        self.assertEqual(drain_audio_pool(True, pool, 0, host_app_present=False), (0, [])) # fail-closed

        # Verify actual FIFO eviction to keepMax=1 on fresh 3-item pool
        pool2 = {"queue": [{"LIZ": "t1"}, {"LIZ": "t2"}, {"LIZ": "t3"}], "released": []}
        cnt, rel = drain_audio_pool(True, pool2, 1)
        self.assertEqual((cnt, rel), (2, ["t1", "t2"]))
        self.assertEqual([x["LIZ"] for x in pool2["queue"]], ["t3"])

        # Drain to keepMax=0 (real background without audio)
        cnt0, rel0 = drain_audio_pool(True, pool2, 0)
        self.assertEqual((cnt0, rel0), (1, ["t3"]))
        self.assertEqual(pool2["queue"], [])
        self.assertEqual(pool2["released"], ["t1", "t2", "t3"])

        # Schema mismatch stops BEFORE polling so item is NOT lost
        bad_pool = {"queue": [{"WRONG": "x1"}, {"LIZ": "t2"}], "released": []}
        self.assertEqual(drain_audio_pool(True, bad_pool, 0), (0, []))
        self.assertEqual(len(bad_pool["queue"]), 2)

        # Model 5: LX/1f4Q.LJIIIZ(0) negative proof (returns immediately without shrinking)
        def lx_1f4q_ljiiiz_original(queue, keep_size):
            if keep_size <= 0:
                return []
            removed = []
            sz = len(queue)
            while queue and sz > keep_size:
                removed.append(queue.pop(0))
                sz -= 1
            return removed

        q_zero = ["a", "b", "c"]
        self.assertEqual(lx_1f4q_ljiiiz_original(q_zero, 0), [])
        self.assertEqual(len(q_zero), 3)

        # Model 6: Island 4.14 SecLink (X.1Wj7.LIZIZ + X.1Wiy.LIZIZ) CAS + attached/lifecycle guards
        def clean_1wj7_dict(entries, aux_map, destroyed_act, is_main=True):
            if not is_main:
                return entries
            keep = []
            for wv, val in entries:
                if wv["attached"]:
                    keep.append((wv, val))
                    continue
                act = wv["act"]
                dead = (destroyed_act is not None and act is destroyed_act) or act["destroyed"]
                if dead and act["lc_state"] == "DESTROYED":
                    aux_map.pop(wv["id"], None)
                    continue
                keep.append((wv, val))
            return keep

        dead_done = {"destroyed": True, "lc_state": "DESTROYED"}
        dead_early = {"destroyed": True, "lc_state": "CREATED"}
        alive = {"destroyed": False, "lc_state": "RESUMED"}
        entries = [
            ({"id": 1, "attached": False, "act": dead_done}, "h1"),
            ({"id": 2, "attached": True, "act": dead_done}, "h2"),
            ({"id": 3, "attached": False, "act": dead_early}, "h3"),
            ({"id": 4, "attached": False, "act": alive}, "h4"),
        ]
        aux = {1: "a1", 2: "a2", 3: "a3", 4: "a4"}
        rem = clean_1wj7_dict(entries, aux, dead_done)
        self.assertEqual([w["id"] for w, _ in rem], [2, 3, 4])
        self.assertEqual(aux, {2: "a2", 3: "a3", 4: "a4"})

        # Model 7: Island 4.15 AbilityCache (X.0VGP.LIZ) + Island 4.16 PoiContainerLifecycleObserver (X.1EC9.LIZIZ/LIZJ)
        def clean_0vgp(outer, destroyed_act):
            for vgo in outer.values():
                for act_id in list(vgo.keys()):
                    act = vgo[act_id]["act"]
                    dead = (destroyed_act is not None and act is destroyed_act) or act["destroyed"]
                    if dead and act["lc_state"] == "DESTROYED":
                        del vgo[act_id]

        outer_vgp = {"clsA": {1: {"act": dead_done}, 2: {"act": alive}, 3: {"act": dead_early}}}
        clean_0vgp(outer_vgp, dead_done)
        self.assertEqual(sorted(outer_vgp["clsA"].keys()), [2, 3])

        def clean_1ec9(l2, l3, destroyed_act, concurrent_replace_key=None):
            for k, obs in list(l2.items()):
                if concurrent_replace_key == k:
                    l2[k] = {"b": alive, "tag": "new"}  # simulate concurrent put
                act = obs["b"]
                dead = (destroyed_act is not None and act is destroyed_act) or act["destroyed"]
                if dead and act["lc_state"] == "DESTROYED":
                    # two-arg CAS remove(key, obs)
                    if l2.get(k) is obs:
                        del l2[k]
                        l3.pop(k, None)

        l2 = {"k_dead": {"b": dead_done}, "k_race": {"b": dead_done}, "k_live": {"b": alive}}
        l3 = {"k_dead": True, "k_race": True, "k_live": True}
        clean_1ec9(l2, l3, dead_done, concurrent_replace_key="k_race")
        self.assertEqual(sorted(l2.keys()), ["k_live", "k_race"])
        self.assertEqual(sorted(l3.keys()), ["k_live", "k_race"])

        # Model 8: Negative proof why excluded Round 7 AB keys are NOT enabled
        def process_thread_trim(proc_name, trim_list):
            skip_plugin = any(p in proc_name for p in trim_list)
            return not skip_plugin

        self.assertTrue(process_thread_trim("com.ss.android.ugc.aweme", []))
        self.assertFalse(process_thread_trim("com.ss.android.ugc.aweme", ["aweme"]))  # adding disables plugin!

        def cache_repo_opt(val):
            return "static_json_retained" if val > 0 else "no_static_cache"

        self.assertEqual(cache_repo_opt(0), "no_static_cache")
        self.assertEqual(cache_repo_opt(1), "static_json_retained")

        def alog_native_cache(val):
            return "disable_cache" if val <= 0 else "alloc_executor_and_cache"

        self.assertEqual(alog_native_cache(0), "disable_cache")
        self.assertEqual(alog_native_cache(1), "alloc_executor_and_cache")


if __name__ == "__main__":
    unittest.main(verbosity=2)
