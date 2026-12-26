#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
DyXRay Pro v1.0 — ByteDance-Grade Douyin Low-Level Memory & Jank Forensics Engine
Inspired by ByteDance open-source Android governance tools:
  - Raphael (bytedance/memory-leak-detector): smaps/VMA attribution, Native allocator fragmentation, FD/DMA-BUF & Thread Pool audit
  - Tailor  (bytedance/tailor): On-demand in-process HPROF dump + fast ARM64 C X-Ray (NativeAllocationRegistry, View/Activity/Fragment leaks)
  - btrace  (bytedance/btrace): gfxinfo frame jank percentiles + ART GC stall & Choreographer audit

Usage:
  python3 dy_xray_pro.py --now [--hprof]                # Run immediate 6-layer forensic capture
  python3 dy_xray_pro.py --watch [--threshold-mb 1950]  # Watchdog: auto-capture when >=2GB & trim fails (释放 0MB)
"""

import argparse
import collections
import datetime
import os
import re
import subprocess
import sys
import time

PKG = "com.ss.android.ugc.aweme"
OUT_DIR = "/storage/emulated/0/Download/DyXRay"
SCRATCH_DIR = "/data/user/0/com.agy/files/.gemini/antigravity-app/brain/2911058b-0d9c-4246-a179-ccda6985261f/scratch"
HPROF_TRIGGER = f"/data/user/0/{PKG}/cache/.dyclean_dump_hprof"
HPROF_DONE = f"/data/user/0/{PKG}/cache/.dyclean_dump_done"
HPROF_FILE = f"/data/user/0/{PKG}/cache/dy_leak.hprof"


def su_cmd(cmd, timeout=30):
    try:
        p = subprocess.run(
            ["su", "-c", cmd],
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            timeout=timeout,
            text=True,
            errors="replace",
        )
        return p.stdout
    except Exception as e:
        return f"[CMD_ERR] {e}"


def get_pid():
    out = su_cmd(f"pidof {PKG}", timeout=5).strip()
    if not out:
        return None
    return out.split()[0]


def parse_status(pid):
    txt = su_cmd(f"cat /proc/{pid}/status", timeout=5)
    info = {}
    for line in txt.splitlines():
        if ":" in line:
            k, v = line.split(":", 1)
            info[k.strip()] = v.strip()

    def kb(key):
        m = re.search(r"(\d+)", info.get(key, "0"))
        return int(m.group(1)) / 1024.0 if m else 0.0

    return {
        "VmPeak_MB": kb("VmPeak"),
        "VmSize_MB": kb("VmSize"),
        "VmRSS_MB": kb("VmRSS"),
        "RssAnon_MB": kb("RssAnon"),
        "RssFile_MB": kb("RssFile"),
        "RssShmem_MB": kb("RssShmem"),
        "VmSwap_MB": kb("VmSwap"),
        "Threads": int(info.get("Threads", "0") or 0),
    }


def parse_meminfo(pid):
    txt = su_cmd(f"dumpsys meminfo {pid}", timeout=15)
    summary = {}
    objects = {}
    for line in txt.splitlines():
        s = line.strip()
        m = re.match(r"Native Heap\s+(\d+)\s+(\d+)\s+(\d+)\s+(\d+)\s+(\d+)\s+(\d+)\s+(\d+)\s+(\d+)", s)
        if m:
            summary["native_pss_mb"] = int(m.group(1)) / 1024.0
            summary["native_size_mb"] = int(m.group(6)) / 1024.0
            summary["native_alloc_mb"] = int(m.group(7)) / 1024.0
            summary["native_free_mb"] = int(m.group(8)) / 1024.0
        m = re.match(r"Dalvik Heap\s+(\d+)\s+(\d+)\s+(\d+)\s+(\d+)\s+(\d+)\s+(\d+)\s+(\d+)\s+(\d+)", s)
        if m:
            summary["dalvik_pss_mb"] = int(m.group(1)) / 1024.0
            summary["dalvik_size_mb"] = int(m.group(6)) / 1024.0
            summary["dalvik_alloc_mb"] = int(m.group(7)) / 1024.0
            summary["dalvik_free_mb"] = int(m.group(8)) / 1024.0
        m = re.search(r"TOTAL PSS:\s+(\d+)\s+TOTAL RSS:\s+(\d+)\s+TOTAL SWAP PSS:\s+(\d+)", s)
        if m:
            summary["total_pss_mb"] = int(m.group(1)) / 1024.0
            summary["total_rss_mb"] = int(m.group(2)) / 1024.0
            summary["total_swap_mb"] = int(m.group(3)) / 1024.0
        for obj_k in ("Views", "ViewRootImpl", "AppContexts", "Activities", "WebViews", "Local Binders", "Proxy Binders", "Death Recipients"):
            om = re.search(rf"{re.escape(obj_k)}:\s+(\d+)", s)
            if om:
                objects[obj_k] = int(om.group(1))
    return summary, objects


def analyze_smaps_raphael(pid):
    """Raphael-style /proc/<pid>/smaps VMA attribution by category + top dirty VMAs & SOs."""
    txt = su_cmd(f"cat /proc/{pid}/smaps", timeout=25)
    cats = collections.defaultdict(lambda: {"pss": 0, "pdirty": 0, "pclean": 0, "swap": 0, "rss": 0, "cnt": 0})
    so_dirty = collections.defaultdict(int)
    top_vmas = []

    cur_name = "[anon]"
    cur_perms = ""
    cur_pss = cur_pd = cur_pc = cur_sw = cur_rss = 0

    def classify(name):
        n = name.lower()
        if not name or name == "[anon]" or name.startswith("[anon:scudo") or name.startswith("[anon:libc_malloc") or "malloc" in n or "jemalloc" in n:
            if "scudo" in n or "malloc" in n or "jemalloc" in n or "[heap]" in n:
                return "1. Native Allocator (Scudo/Jemalloc/Heap)"
            if "stack" in n:
                return "8. Thread Stacks"
            return "2. Anonymous mmap (anon)"
        if "dalvik" in n or "art" in n or ".art" in n:
            return "3. ART / Dalvik Heap & Spaces"
        if "dmabuf" in n or "gralloc" in n or "kgsl" in n or "/dev/ion" in n or "mali" in n or "gpu" in n:
            return "4. Graphics / GPU / DMA-BUF"
        if "ashmem" in n:
            return "5. Ashmem Shared"
        if any(k in n for k in ("libttmplayer", "libttvesdk", "libttplayer", "libffmpeg", "libmdl", "libvcn", "libheif", "libbytevc", "libnle", "libeffect")):
            return "6. Media / Video / Effect SO"
        if any(k in n for k in ("liblynx", "libv8", "libquickjs", "libwebview", "libjsc", "libjs")):
            return "7. Lynx / JS / WebView SO"
        if "stack" in n:
            return "8. Thread Stacks"
        if n.endswith((".vdex", ".odex", ".dex", ".apk")):
            return "9. APK / DEX / VDEX / ODEX"
        if n.endswith(".so"):
            return "10. Other Native SO"
        return "11. Fonts / Assets / System Files"

    def flush():
        if cur_pss == 0 and cur_rss == 0 and cur_sw == 0:
            return
        cat = classify(cur_name)
        c = cats[cat]
        c["pss"] += cur_pss
        c["pdirty"] += cur_pd
        c["pclean"] += cur_pc
        c["swap"] += cur_sw
        c["rss"] += cur_rss
        c["cnt"] += 1
        if cur_name.endswith(".so") and cur_pd > 0:
            so_dirty[os.path.basename(cur_name)] += cur_pd
        if cur_pd >= 1024:
            top_vmas.append((cur_pd, cur_pss, cur_sw, cur_perms, cur_name))

    hdr_re = re.compile(r"^[0-9a-f]+-[0-9a-f]+\s+(\S+)\s+[0-9a-f]+\s+\S+\s+\d+\s*(.*)$")
    for line in txt.splitlines():
        m = hdr_re.match(line)
        if m:
            flush()
            cur_perms = m.group(1)
            cur_name = m.group(2).strip() or "[anon]"
            cur_pss = cur_pd = cur_pc = cur_sw = cur_rss = 0
        elif line.startswith("Pss:"):
            cur_pss = int(line.split()[1])
        elif line.startswith("Private_Dirty:"):
            cur_pd = int(line.split()[1])
        elif line.startswith("Private_Clean:"):
            cur_pc = int(line.split()[1])
        elif line.startswith("SwapPss:"):
            cur_sw = int(line.split()[1])
        elif line.startswith("Rss:"):
            cur_rss = int(line.split()[1])
    flush()
    top_vmas.sort(reverse=True)
    top_so = sorted(so_dirty.items(), key=lambda x: x[1], reverse=True)[:15]
    return cats, top_vmas[:15], top_so


def analyze_threads_and_fds(pid):
    t_out = su_cmd(f"for f in /proc/{pid}/task/*/comm; do cat $f 2>/dev/null; done", timeout=10)
    t_groups = collections.Counter()
    total_threads = 0
    for line in t_out.splitlines():
        name = line.strip()
        if not name:
            continue
        total_threads += 1
        prefix = re.sub(r"[-_#\s]*\d+$", "", name)
        t_groups[prefix] += 1

    fd_out = su_cmd(f"ls -l /proc/{pid}/fd 2>/dev/null", timeout=10)
    fd_groups = collections.Counter()
    total_fds = 0
    for line in fd_out.splitlines():
        if "->" not in line:
            continue
        total_fds += 1
        target = line.split("->", 1)[1].strip()
        if target.startswith("anon_inode:"):
            key = target[:28]
        elif target.startswith("socket:"):
            key = "socket"
        elif target.startswith("pipe:"):
            key = "pipe"
        elif "dmabuf" in target:
            key = "dmabuf"
        elif "gralloc" in target:
            key = "gralloc"
        elif "/dev/ashmem" in target:
            key = "/dev/ashmem"
        elif "/dev/ion" in target:
            key = "/dev/ion"
        elif target.endswith(".so"):
            key = "*.so"
        elif target.endswith((".db", ".db-wal", ".db-shm")):
            key = "sqlite_db"
        else:
            key = target[:32]
        fd_groups[key] += 1
    return total_threads, t_groups.most_common(15), total_fds, fd_groups.most_common(12)


def analyze_ams_activities():
    txt = su_cmd(f"dumpsys activity activities | grep -E 'Hist #|topResumedActivity|mResumedActivity' | grep -i '{PKG}'", timeout=8)
    return [l.strip() for l in txt.splitlines() if l.strip()]


def analyze_gfx_and_gc(pid):
    gfx = su_cmd(f"dumpsys gfxinfo {PKG}", timeout=8)
    gfx_lines = [
        l.strip() for l in gfx.splitlines()
        if any(k in l for k in ("Total frames rendered", "Janky frames", "percentile", "Number Missed", "Number High input", "Number Slow UI", "Number Slow bitmap", "Number Slow issue"))
    ]
    gc_out = su_cmd(f"logcat -d -t 600 | grep -E ' {pid} ' | grep -E 'GC |Choreographer|Skipped [0-9]+ frames|OutOfMemory' | tail -n 15", timeout=10)
    gc_lines = [l.strip() for l in gc_out.splitlines() if l.strip()]
    return gfx_lines, gc_lines


def analyze_lsposed_logs(pid):
    log_file = su_cmd("ls -t /data/adb/lspd/log/modules_*.log | head -n 1", timeout=5).strip()
    if not log_file:
        return {}, []
    txt = su_cmd(f"grep -E ': {pid}:|:{pid}:' '{log_file}' | grep -E 'DySearchClean|LeakGuard|Mallopt|Dlopen|Error|Exception'", timeout=10)
    stats = collections.Counter()
    zero_freed_streak = 0
    recent = []
    for line in txt.splitlines():
        if "释放 0MB" in line:
            stats["zero_freed_trims"] += 1
            zero_freed_streak += 1
        elif "内存放水完成" in line:
            stats["effective_trims"] += 1
            zero_freed_streak = 0
        if "评论区关闭即时清剿" in line:
            stats["comment_dismiss_cleans"] += 1
        if "僵尸评论 Fragment 巡检清剿" in line:
            stats["comment_fm_sweeps"] += 1
        if "已剥离僵尸页" in line:
            stats["view_strips"] += 1
        if "第三方缓存全量止血" in line:
            stats["3p_cleans"] += 1
        if "内核级瘦身完成" in line:
            stats["kernel_madvise_runs"] += 1
        if "轻量内核碎片归还" in line:
            stats["light_native_purges"] += 1
        if "WARN" in line or "Exception" in line or "Error" in line:
            stats["warnings_or_errors"] += 1
        recent.append(line.strip())
    stats["recent_zero_freed_streak"] = zero_freed_streak
    return dict(stats), recent[-18:]


def run_tailor_hprof_xray(pid):
    xray2 = os.path.join(SCRATCH_DIR, "hprof_xray2")
    frags = os.path.join(SCRATCH_DIR, "hprof_frags")
    if not (os.path.exists(xray2) and os.path.exists(frags)):
        return "[SKIP] C HPROF analyzers not found in scratch dir."
    su_cmd(f"rm -f {HPROF_DONE} {HPROF_FILE} && touch {HPROF_TRIGGER}", timeout=5)
    done = False
    for _ in range(45):
        chk = su_cmd(f"cat {HPROF_DONE} 2>/dev/null", timeout=3).strip()
        if chk:
            done = True
            break
        time.sleep(1)
    if not done:
        su_cmd(f"rm -f {HPROF_TRIGGER}", timeout=3)
        return "[TIMEOUT] HPROF dump did not finish within 45s."

    h_sz = su_cmd(f"ls -lh {HPROF_FILE}", timeout=3).strip()
    out2 = su_cmd(f"{xray2} {HPROF_FILE}", timeout=45)
    out_f = su_cmd(f"{frags} {HPROF_FILE}", timeout=20)
    su_cmd(f"rm -f {HPROF_FILE} {HPROF_DONE} {HPROF_TRIGGER}", timeout=5)
    return f"HPROF File: {h_sz} (auto-deleted after scan)\n\n--- C X-RAY (NativeAllocationRegistry / Views / Bitmaps / Activities) ---\n{out2}\n\n--- FRAGMENT & RECYCLERVIEW POOL AUDIT ---\n{out_f[:4500]}"


def generate_verdict(mem_sum, objs, ams_lines, lsp_stats):
    verdicts = []
    pss = mem_sum.get("total_pss_mb", 0)
    nat = mem_sum.get("native_pss_mb", 0)
    dal = mem_sum.get("dalvik_pss_mb", 0)
    n_size = mem_sum.get("native_size_mb", 0)
    n_alloc = mem_sum.get("native_alloc_mb", 0)
    views = objs.get("Views", 0)
    acts = objs.get("Activities", 0)
    live_ams = max(1, len(ams_lines))

    if views > 20000:
        verdicts.append(f"🔴 **View 树偏高 ({views:,} Views)**：超过健康基线（<8,000），说明仍有未销毁的 Fragment/ViewHolder/RecyclerView 持有大量 View + RenderNode。")
    if acts > live_ams + 2:
        verdicts.append(f"🔴 **僵尸 Activity 泄漏**：堆内 `{acts}` 个 Activity，AMS 栈仅 `{live_ams}` 个活跃，存在约 `{acts - live_ams}` 个已关闭但被强引用钉死的死 Activity。")
    if n_size > 0 and (n_size - n_alloc) > 80:
        frag_pct = (n_size - n_alloc) / n_size * 100.0
        verdicts.append(f"🟠 **Native 分配器碎片偏高**：Size `{n_size:.1f} MB` vs Alloc `{n_alloc:.1f} MB`，空闲碎片 `{n_size - n_alloc:.1f} MB` ({frag_pct:.1f}%)。")
    if nat > 450:
        verdicts.append(f"🔴 **Native Heap 高位 ({nat:.1f} MB PSS)**：重点核对 HPROF 中 `NativeAllocationRegistry` 的 Bitmap/RenderNode 占比与 smaps 中 `Media SO / Anon mmap`。")
    if dal > 400:
        verdicts.append(f"🔴 **Dalvik Heap 高位 ({dal:.1f} MB PSS)**：存在不可 GC 的强引用孤岛，以 HPROF Top Holder 链为准精准断链。")
    if lsp_stats.get("recent_zero_freed_streak", 0) >= 2:
        verdicts.append(f"⚠️ **连续回收失效**：最近连续 `{lsp_stats['recent_zero_freed_streak']}` 次放水 `释放 0MB`。")
    if not verdicts:
        verdicts.append(f"🟢 **当前内存健康可控**：Total PSS `{pss:.1f} MB` (Native `{nat:.1f} MB` / Dalvik `{dal:.1f} MB`), Views `{views:,}`。")
    return verdicts


def capture_full_report(trigger_reason, run_hprof=False):
    pid = get_pid()
    if not pid:
        print("[DyXRay] Douyin is not running.")
        return None
    os.makedirs(OUT_DIR, exist_ok=True)
    ts = datetime.datetime.now().strftime("%Y%m%d_%H%M%S")
    report_path = os.path.join(OUT_DIR, f"dy_forensic_{ts}.md")
    latest_path = os.path.join(OUT_DIR, "LATEST_REPORT.md")

    status = parse_status(pid)
    mem_sum, objs = parse_meminfo(pid)
    cats, top_vmas, top_so = analyze_smaps_raphael(pid)
    t_tot, t_top, fd_tot, fd_top = analyze_threads_and_fds(pid)
    ams_lines = analyze_ams_activities()
    gfx_lines, gc_lines = analyze_gfx_and_gc(pid)
    lsp_stats, lsp_recent = analyze_lsposed_logs(pid)
    verdicts = generate_verdict(mem_sum, objs, ams_lines, lsp_stats)

    hprof_section = "_未开启 HPROF 抓取（使用 --hprof 或达到 2GB+回收失败时自动触发）_"
    if run_hprof:
        hprof_section = run_tailor_hprof_xray(pid)

    lines = [
        "# 抖音底层全栈内存与卡顿诊断报告（DyXRay Pro · ByteDance Raphael+Tailor+btrace 架构）",
        f"- **抓包时间**: `{datetime.datetime.now().strftime('%Y-%m-%d %H:%M:%S')}` | **PID**: `{pid}` | **触发原因**: `{trigger_reason}`",
        f"- **核心总览**: `Total PSS = {mem_sum.get('total_pss_mb', 0):.1f} MB` | `Total RSS = {mem_sum.get('total_rss_mb', 0):.1f} MB` | `VmRSS = {status['VmRSS_MB']:.1f} MB` | `Swap = {status['VmSwap_MB']:.1f} MB`",
        f"- **对象水位**: `Views = {objs.get('Views', 0):,}` | `Activities = {objs.get('Activities', 0)}` (AMS活跃={len(ams_lines)}) | `AppContexts = {objs.get('AppContexts', 0)}` | `Threads = {t_tot}` | `FDs = {fd_tot}`",
        "",
        "## 0. 自动根因裁决（Root-Cause Verdict）",
    ]
    lines.extend(f"- {v}" for v in verdicts)
    lines.extend([
        "",
        "## 1. Layer 1 — 进程与分配器画像（dumpsys meminfo + /proc/status）",
        f"- **Native Heap**: PSS `{mem_sum.get('native_pss_mb', 0):.1f} MB` | Alloc `{mem_sum.get('native_alloc_mb', 0):.1f} MB` | Size `{mem_sum.get('native_size_mb', 0):.1f} MB` | Free碎片 `{mem_sum.get('native_free_mb', 0):.1f} MB`",
        f"- **Dalvik Heap**: PSS `{mem_sum.get('dalvik_pss_mb', 0):.1f} MB` | Alloc `{mem_sum.get('dalvik_alloc_mb', 0):.1f} MB` | Size `{mem_sum.get('dalvik_size_mb', 0):.1f} MB`",
        f"- **Rss拆分**: `RssAnon = {status['RssAnon_MB']:.1f} MB` | `RssFile = {status['RssFile_MB']:.1f} MB` | `RssShmem = {status['RssShmem_MB']:.1f} MB` | `VmSize = {status['VmSize_MB']:.1f} MB`",
        "",
        "## 2. Layer 2 — Raphael 风格 smaps 全量 VMA 归因",
        "| VMA 分类 | PSS (MB) | Private Dirty (MB) | Private Clean (MB) | Swap (MB) | VMA数 |",
        "|---|---:|---:|---:|---:|---:|",
    ])
    for k, v in sorted(cats.items(), key=lambda x: x[1]["pss"], reverse=True):
        lines.append(f"| {k} | {v['pss']/1024:.1f} | {v['pdirty']/1024:.1f} | {v['pclean']/1024:.1f} | {v['swap']/1024:.1f} | {v['cnt']} |")
    lines.append("")
    lines.append("### Top 15 Private Dirty `.so`（静态/全局/RW数据段占用）")
    for so_name, kb in top_so:
        lines.append(f"- `{so_name}`: **{kb/1024:.2f} MB** Private Dirty")
    lines.append("")
    lines.append("### Top 15 最大 Private Dirty VMA 段")
    for pd, pss, sw, perms, name in top_vmas:
        lines.append(f"- `{pd/1024:.1f} MB` Dirty (PSS `{pss/1024:.1f} MB`, Swap `{sw/1024:.1f} MB`, `{perms}`) `{name}`")
    lines.extend([
        "",
        "## 3. Layer 3 — 线程风暴与 FD / DMA-BUF / Ashmem 审计",
        f"- **Top 线程前缀（总计 {t_tot} 线程）**: " + ", ".join(f"`{k}({v})`" for k, v in t_top),
        f"- **Top FD 句柄（总计 {fd_tot} FDs）**: " + ", ".join(f"`{k}({v})`" for k, v in fd_top),
        "- **AMS 真实活跃 Activity 栈**:",
    ])
    lines.extend(f"  - `{a}`" for a in ams_lines)
    lines.extend([
        "",
        "## 4. Layer 4 — btrace 风格帧率掉帧与 GC 停顿审计（gfxinfo + logcat）",
    ])
    lines.extend(f"- `{g}`" for g in gfx_lines)
    if gc_lines:
        lines.append("```text")
        lines.extend(gc_lines[-10:])
        lines.append("```")
    lines.extend([
        "",
        "## 5. Layer 5 — DySearchClean 模块运行统计与回收失效率",
        "- 统计: " + ", ".join(f"`{k}={v}`" for k, v in sorted(lsp_stats.items())),
        "```text",
    ])
    lines.extend(lsp_recent)
    lines.extend([
        "```",
        "",
        "## 6. Layer 6 — Tailor 风格 C 语言 HPROF 深度 X 光（Java + NativeAllocationRegistry）",
        "```text",
        hprof_section,
        "```",
    ])

    content = "\n".join(lines) + "\n"
    with open(report_path, "w", encoding="utf-8") as f:
        f.write(content)
    with open(latest_path, "w", encoding="utf-8") as f:
        f.write(content)
    print(f"[DyXRay] Report written: {report_path}")
    return report_path


def watch_loop(threshold_mb, interval_sec, cooldown_sec):
    os.makedirs(OUT_DIR, exist_ok=True)
    log_path = os.path.join(OUT_DIR, "watchdog.log")
    last_trigger = 0.0

    def wlog(msg):
        line = f"[{datetime.datetime.now().strftime('%Y-%m-%d %H:%M:%S')}] {msg}"
        print(line, flush=True)
        with open(log_path, "a", encoding="utf-8") as f:
            f.write(line + "\n")

    wlog(f"DyXRay Pro Watchdog started | threshold={threshold_mb}MB | interval={interval_sec}s | cooldown={cooldown_sec}s")
    while True:
        try:
            pid = get_pid()
            if pid:
                st = parse_status(pid)
                rss_plus_swap = st["VmRSS_MB"] + st["VmSwap_MB"]
                lsp_stats, _ = analyze_lsposed_logs(pid)
                zero_streak = lsp_stats.get("recent_zero_freed_streak", 0)
                wlog(f"PID={pid} VmRSS={st['VmRSS_MB']:.1f}MB Swap={st['VmSwap_MB']:.1f}MB Anon={st['RssAnon_MB']:.1f}MB Threads={st['Threads']} zeroFreedStreak={zero_streak}")
                now = time.time()
                should_trigger = (
                    (rss_plus_swap >= threshold_mb and zero_streak >= 1)
                    or (st["VmRSS_MB"] >= threshold_mb + 128)
                )
                if should_trigger and (now - last_trigger >= cooldown_sec):
                    last_trigger = now
                    reason = f"AUTO_2GB_TRIM_FAIL (VmRSS={st['VmRSS_MB']:.0f}MB, Swap={st['VmSwap_MB']:.0f}MB, zeroFreedStreak={zero_streak})"
                    wlog(f"!!! TRIGGERED: {reason} — starting full 6-layer + C HPROF X-Ray capture...")
                    res = capture_full_report(reason, run_hprof=True)
                    if res:
                        wlog(f"!!! CAPTURE COMPLETE: {res}")
        except Exception as e:
            wlog(f"Watchdog loop error: {e}")
        time.sleep(interval_sec)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--now", action="store_true", help="Run immediate capture")
    ap.add_argument("--hprof", action="store_true", help="Include C HPROF X-Ray in --now mode")
    ap.add_argument("--watch", action="store_true", help="Run 2GB + trim-fail auto-watchdog daemon")
    ap.add_argument("--threshold-mb", type=float, default=1950.0, help="Trigger threshold in MB (default 1950)")
    ap.add_argument("--interval", type=int, default=15, help="Poll interval seconds")
    ap.add_argument("--cooldown", type=int, default=600, help="Cooldown seconds between auto-captures")
    args = ap.parse_args()

    if args.watch:
        watch_loop(args.threshold_mb, args.interval, args.cooldown)
    else:
        capture_full_report("MANUAL_ON_DEMAND", run_hprof=args.hprof)


if __name__ == "__main__":
    main()
