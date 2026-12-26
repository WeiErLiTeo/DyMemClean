#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
DySearchClean 真机端到端自动化压测与分层低干扰采样脚本 (M1 基线 & M4 验收共用)

特性:
- 统一参数化控制: --mode baseline|verify, --warmup-sec, --duration-sec, --sample-interval, --meminfo-interval, --output-dir
- Root 安全边界: 仅使用 su -c 读取只读 proc/dumpsys 与受控 UI/am 动作，严禁强杀 gl_v112 或修改系统分区/内核参数
- 低干扰采样: 高频 15s 仅读取 /proc/<pid>/smaps_rollup 与 ps，严格分离 Total PSS / Private_Dirty / SwapPss；低频 150s 采集 dumpsys meminfo
- 拟真交互与防跑飞自愈: 按真实分辨率动态计算滑动与高危路径坐标（评论区、搜索页/个人主页），每次复杂交互后校验 topResumedActivity 并自愈回归
- 结构化输出: 生成 verify_report.json 与 verify_report.md
"""

import argparse
import collections
import datetime
import json
import os
import random
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET
from typing import Any, Dict, List, Optional, Tuple

TARGET_PKG = "com.ss.android.ugc.aweme"
MODULE_PKG = "com.dyclean.searchmid"
PSS_THRESHOLD_MIB = 1150.0
PSS_THRESHOLD_KIB = int(PSS_THRESHOLD_MIB * 1024)


def su_cmd(cmd: str, timeout: int = 15) -> Tuple[int, str, str]:
    try:
        p = subprocess.run(
            ["su", "-c", cmd],
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            timeout=timeout,
            text=True,
            errors="replace",
        )
        return p.returncode, p.stdout, p.stderr
    except subprocess.TimeoutExpired:
        return -1, "", f"TIMEOUT({timeout}s)"
    except Exception as e:
        return -2, "", f"ERR({e})"


def parse_smaps_rollup(text: str) -> Dict[str, Any]:
    """解析 /proc/<pid>/smaps_rollup，严格分离 Total PSS / Private_Dirty / SwapPss"""
    fields: Dict[str, int] = {}
    for line in text.splitlines():
        m = re.match(r"^([A-Za-z0-9_]+):\s+(\d+)\s+kB", line.strip())
        if m:
            fields[m.group(1)] = int(m.group(2))

    if "Pss" not in fields:
        return {"valid": False}

    pss_kib = fields.get("Pss", 0)
    pdirty_kib = fields.get("Private_Dirty", 0)
    pclean_kib = fields.get("Private_Clean", 0)
    swappss_kib = fields.get("SwapPss", 0)
    rss_kib = fields.get("Rss", 0)
    pss_anon_kib = fields.get("Pss_Anon", 0)
    pss_file_kib = fields.get("Pss_File", 0)
    pss_shmem_kib = fields.get("Pss_Shmem", 0)

    return {
        "valid": True,
        "total_pss_kib": pss_kib,
        "total_pss_mib": round(pss_kib / 1024.0, 2),
        "private_dirty_kib": pdirty_kib,
        "private_dirty_mib": round(pdirty_kib / 1024.0, 2),
        "private_clean_kib": pclean_kib,
        "private_clean_mib": round(pclean_kib / 1024.0, 2),
        "swap_pss_kib": swappss_kib,
        "swap_pss_mib": round(swappss_kib / 1024.0, 2),
        "rss_kib": rss_kib,
        "rss_mib": round(rss_kib / 1024.0, 2),
        "pss_anon_mib": round(pss_anon_kib / 1024.0, 2),
        "pss_file_mib": round(pss_file_kib / 1024.0, 2),
        "pss_shmem_mib": round(pss_shmem_kib / 1024.0, 2),
    }


def parse_ps_aweme(text: str) -> List[Dict[str, Any]]:
    """解析 ps -A -o PID,PPID,STAT,ARGS 输出中归属 aweme 的进程"""
    procs: List[Dict[str, Any]] = []
    for line in text.splitlines():
        s = line.strip()
        if not s or s.startswith("PID"):
            continue
        parts = s.split(None, 3)
        if len(parts) < 4:
            continue
        pid_s, ppid_s, stat, args = parts
        if not pid_s.isdigit():
            continue
        # 剔除 grep 自身或非目标进程
        if "grep" in args or "verify_dy_e2e" in args:
            continue
        proc_name = args.split()[0]
        if TARGET_PKG not in proc_name:
            continue
        role = "main" if proc_name == TARGET_PKG else proc_name.replace(TARGET_PKG, "", 1)
        procs.append({
            "pid": int(pid_s),
            "ppid": int(ppid_s) if ppid_s.isdigit() else -1,
            "stat": stat,
            "name": proc_name,
            "role": role,
            "is_zombie": "Z" in stat.upper(),
        })
    return procs


def parse_dumpsys_meminfo(text: str) -> Dict[str, Any]:
    """解析 dumpsys meminfo <pid> 中的 Heap / Views / Activities 等结构趋势"""
    res: Dict[str, Any] = {}
    for line in text.splitlines():
        s = line.strip()
        m = re.match(r"Native Heap\s+(\d+)\s+(\d+)\s+(\d+)\s+(\d+)\s+(\d+)\s+(\d+)\s+(\d+)\s+(\d+)", s)
        if m:
            res["native_pss_mib"] = round(int(m.group(1)) / 1024.0, 2)
            res["native_private_dirty_mib"] = round(int(m.group(2)) / 1024.0, 2)
            res["native_swap_pss_mib"] = round(int(m.group(4)) / 1024.0, 2)
            res["native_size_mib"] = round(int(m.group(6)) / 1024.0, 2)
            res["native_alloc_mib"] = round(int(m.group(7)) / 1024.0, 2)
            res["native_free_mib"] = round(int(m.group(8)) / 1024.0, 2)
        m = re.match(r"Dalvik Heap\s+(\d+)\s+(\d+)\s+(\d+)\s+(\d+)\s+(\d+)\s+(\d+)\s+(\d+)\s+(\d+)", s)
        if m:
            res["dalvik_pss_mib"] = round(int(m.group(1)) / 1024.0, 2)
            res["dalvik_private_dirty_mib"] = round(int(m.group(2)) / 1024.0, 2)
            res["dalvik_swap_pss_mib"] = round(int(m.group(4)) / 1024.0, 2)
            res["dalvik_size_mib"] = round(int(m.group(6)) / 1024.0, 2)
            res["dalvik_alloc_mib"] = round(int(m.group(7)) / 1024.0, 2)
            res["dalvik_free_mib"] = round(int(m.group(8)) / 1024.0, 2)
        m = re.search(r"TOTAL PSS:\s+(\d+)\s+TOTAL RSS:\s+(\d+)\s+TOTAL SWAP PSS:\s+(\d+)", s)
        if m:
            res["total_pss_mib"] = round(int(m.group(1)) / 1024.0, 2)
            res["total_rss_mib"] = round(int(m.group(2)) / 1024.0, 2)
            res["total_swap_pss_mib"] = round(int(m.group(3)) / 1024.0, 2)
        for obj_k, out_k in (
            ("Views", "views"),
            ("ViewRootImpl", "view_root_impl"),
            ("AppContexts", "app_contexts"),
            ("Activities", "activities"),
            ("WebViews", "webviews"),
        ):
            om = re.search(rf"{re.escape(obj_k)}:\s+(\d+)", s)
            if om:
                res[out_k] = int(om.group(1))
    return res


def parse_gfxinfo(text: str) -> Dict[str, Any]:
    """解析 dumpsys gfxinfo 输出"""
    gfx: Dict[str, Any] = {}
    for line in text.splitlines():
        s = line.strip()
        m = re.match(r"Total frames rendered:\s*(\d+)", s)
        if m:
            gfx["total_frames"] = int(m.group(1))
        m = re.match(r"Janky frames:\s*(\d+)\s*\(([\d.]+)%\)", s)
        if m:
            gfx["janky_frames"] = int(m.group(1))
            gfx["janky_pct"] = float(m.group(2))
        m = re.match(r"Janky frames \(legacy\):\s*(\d+)\s*\(([\d.]+)%\)", s)
        if m:
            gfx["janky_frames_legacy"] = int(m.group(1))
            gfx["janky_pct_legacy"] = float(m.group(2))
        for p in ("50th", "90th", "95th", "99th"):
            pm = re.match(rf"{p} percentile:\s*(\d+)ms", s)
            if pm:
                gfx[f"p{p[:-2]}_ms"] = int(pm.group(1))
        for k, out_k in (
            ("Number Missed Vsync", "missed_vsync"),
            ("Number High input latency", "high_input_latency"),
            ("Number Slow UI thread", "slow_ui_thread"),
            ("Number Slow bitmap uploads", "slow_bitmap_uploads"),
            ("Number Slow issue draw commands", "slow_draw_commands"),
        ):
            km = re.match(rf"{re.escape(k)}:\s*(\d+)", s)
            if km:
                gfx[out_k] = int(km.group(1))
    return gfx


def parse_top_activity(text: str) -> Tuple[bool, str]:
    """解析 topResumedActivity / mResumedActivity 并判断抖音是否位于前台"""
    activities = []
    for line in text.splitlines():
        s = line.strip()
        if "topResumedActivity" in s or "mResumedActivity" in s:
            m = re.search(r"([A-Za-z0-9_.]+/[A-Za-z0-9_.$]+)", s)
            if m:
                activities.append(m.group(1))
    if not activities:
        return False, ""
    top = activities[0]
    is_fg = top.startswith(f"{TARGET_PKG}/")
    return is_fg, top


def compute_stats(values: List[float], timestamps_sec: Optional[List[float]] = None) -> Dict[str, Any]:
    if not values:
        return {"count": 0, "mean": 0.0, "p95": 0.0, "max": 0.0, "min": 0.0, "slope_per_10min": 0.0}
    sv = sorted(values)
    n = len(sv)
    p95_idx = min(n - 1, max(0, int(round(0.95 * (n - 1)))))
    mean_v = sum(values) / n

    slope_per_10min = 0.0
    if timestamps_sec and len(timestamps_sec) == n and n >= 2:
        t_mean = sum(timestamps_sec) / n
        denom = sum((t - t_mean) ** 2 for t in timestamps_sec)
        if denom > 1e-9:
            slope_per_sec = sum((t - t_mean) * (v - mean_v) for t, v in zip(timestamps_sec, values)) / denom
            slope_per_10min = slope_per_sec * 600.0

    return {
        "count": n,
        "mean": round(mean_v, 2),
        "p95": round(sv[p95_idx], 2),
        "max": round(sv[-1], 2),
        "min": round(sv[0], 2),
        "slope_per_10min": round(slope_per_10min, 2),
    }


def get_screen_size() -> Tuple[int, int]:
    rc, out, _ = su_cmd("wm size", timeout=5)
    if rc == 0:
        matches = re.findall(r"(\d+)x(\d+)", out)
        if matches:
            w, h = int(matches[-1][0]), int(matches[-1][1])
            if w > 100 and h > 100:
                return w, h
    return 1080, 2400


def ensure_screen_awake_unlocked() -> Dict[str, Any]:
    rc, pwr, _ = su_cmd("dumpsys power | grep -E 'mWakefulness=|Display Power'", timeout=5)
    rc2, win, _ = su_cmd("dumpsys window | grep -E 'mDreamingLockscreen|isStatusBarKeyguard|mCurrentFocus'", timeout=5)
    was_awake = "mWakefulness=Awake" in pwr
    was_locked = ("mDreamingLockscreen=true" in win) or ("isStatusBarKeyguard=true" in win)

    actions = []
    if not was_awake:
        su_cmd("input keyevent KEYCODE_WAKEUP", timeout=5)
        actions.append("KEYCODE_WAKEUP")
        time.sleep(1.0)
    if was_locked:
        w, h = get_screen_size()
        su_cmd(f"input swipe {w // 2} {int(h * 0.8)} {w // 2} {int(h * 0.2)} 250", timeout=5)
        actions.append("SWIPE_UNLOCK")
        time.sleep(1.0)

    return {
        "was_awake": was_awake,
        "was_locked": was_locked,
        "actions": actions,
    }


def get_module_and_host_info() -> Dict[str, Any]:
    _, mod_out, _ = su_cmd(
        f"dumpsys package {MODULE_PKG} | grep -E 'versionCode|versionName|lastUpdateTime'", timeout=5
    )
    _, host_out, _ = su_cmd(
        f"dumpsys package {TARGET_PKG} | grep -E 'versionCode|versionName'", timeout=5
    )
    _, cfg_out, _ = su_cmd(
        f"cat /data/user/0/{MODULE_PKG}/shared_prefs/dyclean_module_prefs.xml 2>/dev/null || true",
        timeout=5,
    )
    verbose_enabled = None
    m = re.search(r"verboseLogEnabled&quot;:(true|false)", cfg_out)
    if m:
        verbose_enabled = (m.group(1) == "true")

    mod_vc = re.search(r"versionCode=(\d+)", mod_out)
    mod_vn = re.search(r"versionName=([^\s]+)", mod_out)
    host_vc = re.search(r"versionCode=(\d+)", host_out)
    host_vn = re.search(r"versionName=([^\s]+)", host_out)
    return {
        "module_pkg": MODULE_PKG,
        "module_version_name": mod_vn.group(1) if mod_vn else "unknown",
        "module_version_code": int(mod_vc.group(1)) if mod_vc else -1,
        "verbose_log_enabled": verbose_enabled,
        "host_pkg": TARGET_PKG,
        "host_version_name": host_vn.group(1) if host_vn else "unknown",
        "host_version_code": int(host_vc.group(1)) if host_vc else -1,
    }


def clamp_bottom_tab_point(cx: int, cy: int, w: int, h: int) -> Tuple[int, int]:
    """确保底部导航栏点击点远离屏幕底部全面屏手势区（至少保留 3.6% 高度安全边距）"""
    safe_max_y = int(h * 0.964)
    safe_min_x = int(w * 0.08)
    safe_max_x = int(w * 0.92)
    return max(safe_min_x, min(safe_max_x, cx)), min(safe_max_y, cy)


def resolve_bottom_tab_point(tab_keyword: str, fallback_x_ratio: float, w: int, h: int) -> Tuple[int, int, str]:
    """优先使用 uiautomator dump 定位底部 Tab（首页/我），并约束 y 坐标避开全面屏手势条"""
    xml_path = "/data/local/tmp/_verify_dy_tab.xml"
    rc, out, _ = su_cmd(
        f"uiautomator dump --compressed {xml_path} >/dev/null 2>&1 && cat {xml_path} && rm -f {xml_path}",
        timeout=4,
    )
    if rc == 0 and "<hierarchy" in out:
        xml_str = out[out.find("<?xml"):] if "<?xml" in out else out[out.find("<hierarchy"):]
        try:
            root = ET.fromstring(xml_str)
            for node in root.iter("node"):
                desc = node.attrib.get("content-desc", "")
                txt = node.attrib.get("text", "")
                bounds = node.attrib.get("bounds", "")
                if txt.strip() == tab_keyword or f"{tab_keyword}，" in desc or desc.strip() == tab_keyword:
                    bm = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", bounds)
                    if bm:
                        x1, y1, x2, y2 = map(int, bm.groups())
                        if y1 >= int(h * 0.88) and x2 > x1 and y2 > y1:
                            cx = (x1 + x2) // 2
                            # 优先取控件上半安全区（如 y1 + 35% 高度）并限制不触底
                            cy = min(int(h * 0.962), y1 + max(8, (y2 - y1) // 3))
                            sx, sy = clamp_bottom_tab_point(cx, cy, w, h)
                            return sx, sy, f"uiautomator({tab_keyword})"
        except Exception:
            pass
    sx, sy = clamp_bottom_tab_point(int(w * fallback_x_ratio), int(h * 0.958), w, h)
    return sx, sy, f"fallback_safe({fallback_x_ratio:.3f},0.958)"


def find_ui_button(keywords: Tuple[str, ...]) -> Optional[Tuple[int, int, str]]:
    xml_path = "/data/local/tmp/_verify_dy_ui.xml"
    rc, out, _ = su_cmd(f"uiautomator dump --compressed {xml_path} >/dev/null 2>&1 && cat {xml_path} && rm -f {xml_path}", timeout=4)
    if rc != 0 or "<hierarchy" not in out:
        return None
    xml_str = out[out.find("<?xml"):] if "<?xml" in out else out[out.find("<hierarchy"):]
    try:
        root = ET.fromstring(xml_str)
    except Exception:
        return None
    for node in root.iter("node"):
        desc = node.attrib.get("content-desc", "")
        txt = node.attrib.get("text", "")
        bounds = node.attrib.get("bounds", "")
        combined = f"{desc} {txt}"
        if any(k in combined for k in keywords):
            bm = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", bounds)
            if bm:
                x1, y1, x2, y2 = map(int, bm.groups())
                cx, cy = (x1 + x2) // 2, (y1 + y2) // 2
                if x2 > x1 and y2 > y1:
                    return cx, cy, (desc or txt).strip()
    return None


def launch_douyin_cold() -> Optional[int]:
    su_cmd(f"am force-stop {TARGET_PKG}", timeout=10)
    time.sleep(2.0)
    su_cmd(f"monkey -p {TARGET_PKG} -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1", timeout=10)
    for _ in range(15):
        time.sleep(1.0)
        rc, out, _ = su_cmd(f"pidof {TARGET_PKG}", timeout=5)
        pids = [int(p) for p in out.split() if p.isdigit()]
        # 选主进程（检查 ps 确认名字精确等于 TARGET_PKG）
        rc2, ps_out, _ = su_cmd("ps -A -o PID,PPID,STAT,ARGS | grep aweme", timeout=5)
        for p in parse_ps_aweme(ps_out):
            if p["role"] == "main":
                return p["pid"]
        if pids:
            return pids[0]
    return None


def check_and_recover_fg(w: int, h: int, recovery_events: List[Dict[str, Any]], context: str) -> Tuple[bool, str]:
    """检查顶层 Activity 和输入法状态，若偏离抖音或滞留非首页，无破坏地拉回主推荐流"""
    ensure_screen_awake_unlocked()
    _, out, _ = su_cmd(
        "dumpsys activity activities | grep -E 'mResumedActivity|topResumedActivity';"
        "dumpsys input_method | grep -E 'mInputShown='",
        timeout=6,
    )
    is_fg, top_act = parse_top_activity(out)
    ime_shown = "mInputShown=true" in out

    # 仅在抖音本身处于前台且输入法弹出时按 BACK 收起键盘；若已切出抖音，切勿向外部 App/桌面发送 KEYCODE_BACK
    if is_fg and ime_shown:
        su_cmd("input keyevent KEYCODE_BACK", timeout=4)
        recovery_events.append({
            "time": datetime.datetime.now().isoformat(timespec="seconds"),
            "context": context,
            "reason": "ime_shown",
            "top_activity": top_act,
            "action": "KEYCODE_BACK",
        })
        time.sleep(0.6)
        _, out2, _ = su_cmd("dumpsys activity activities | grep -E 'mResumedActivity|topResumedActivity'", timeout=5)
        is_fg, top_act = parse_top_activity(out2)

    if is_fg and any(safe in top_act for safe in ("MainActivity", "SplashActivity")):
        return True, top_act

    # 若仍在抖音内（子页面/弹窗/详情页），优先温和 BACK 回到主界面（最多 2 次，每次确认仍在抖音内）
    if is_fg:
        for attempt in range(2):
            su_cmd("input keyevent KEYCODE_BACK", timeout=4)
            time.sleep(0.8)
            _, out2, _ = su_cmd("dumpsys activity activities | grep -E 'mResumedActivity|topResumedActivity'", timeout=5)
            is_fg, top_act = parse_top_activity(out2)
            if is_fg and any(safe in top_act for safe in ("MainActivity", "SplashActivity")):
                recovery_events.append({
                    "time": datetime.datetime.now().isoformat(timespec="seconds"),
                    "context": context,
                    "reason": "back_to_main",
                    "top_activity": top_act,
                    "action": f"KEYCODE_BACKx{attempt + 1}",
                })
                return True, top_act
            if not is_fg:
                break

    # 若已意外切出抖音（桌面/其他App/系统弹窗切走）或 BACK 未能回到主界面，无破坏地重排任务回前台
    prev_top = top_act
    su_cmd(
        f"am start -W -n {TARGET_PKG}/.splash.SplashActivity -f 0x10200000 >/dev/null 2>&1 "
        f"|| monkey -p {TARGET_PKG} -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1",
        timeout=10,
    )
    time.sleep(1.5)
    hx, hy, h_method = resolve_bottom_tab_point("首页", 0.167, w, h)
    su_cmd(f"input tap {hx} {hy}", timeout=4)
    time.sleep(0.8)
    _, out3, _ = su_cmd("dumpsys activity activities | grep -E 'mResumedActivity|topResumedActivity'", timeout=5)
    is_fg, top_act = parse_top_activity(out3)
    recovery_events.append({
        "time": datetime.datetime.now().isoformat(timespec="seconds"),
        "context": context,
        "reason": "relaunch_to_feed" if prev_top else "relaunch_from_unknown",
        "prev_activity": prev_top,
        "top_activity": top_act,
        "action": f"am_start_reorder+tap_home({hx},{hy},{h_method})",
    })
    return is_fg, top_act


def do_feed_swipe(w: int, h: int) -> None:
    # 严格避开左右侧边缘返回热区(0..10%, 90..100%)、底部全面屏手势区(>92%)及顶部通知栏(<18%)
    x1 = int(w * random.uniform(0.42, 0.58))
    x2 = int(w * random.uniform(0.42, 0.58))
    y1 = int(h * random.uniform(0.70, 0.76))
    y2 = int(h * random.uniform(0.24, 0.30))
    dur = random.randint(180, 280)
    su_cmd(f"input swipe {x1} {y1} {x2} {y2} {dur}", timeout=5)


def parse_smaps_buckets(text: str) -> Dict[str, Any]:
    """按 Raphael 风格分类解析 /proc/<pid>/smaps，严区分 PSS / Private_Dirty / Private_Clean / SwapPss"""
    buckets: Dict[str, Dict[str, Any]] = {}
    top_dirty: List[Tuple[int, str, str, int, int]] = []
    cur_path = ""
    cur_perms = ""
    cur_pss = 0
    cur_pd = 0
    cur_pc = 0
    cur_sw = 0
    in_vma = False

    def classify(path: str, perms: str) -> str:
        p = path.strip()
        if any(k in p for k in ("libc_malloc", "scudo", "[heap]")):
            return "1.Native_Alloc"
        if any(k in p for k in ("dalvik", "base.art", "jit-cache", "linearalloc")):
            return "2.ART_Dalvik"
        if any(k in p for k in ("/dmabuf", "kgsl", "mali", "gralloc", "egl", "vulkan", "ion")):
            return "3.Graphics_GPU"
        if "ashmem" in p or "memfd" in p:
            return "4.Ashmem_Shared"
        if any(k in p for k in ("base.vdex", "base.odex", "base.apk", ".dex", ".vdex", ".odex", ".apk")):
            return "5.APK_DEX_VDEX_ODEX"
        if any(k in p for k in ("libttmplayer", "libttffmpeg", "libavmdl", "libeffect", "libttvesdk", "libbyteaudio", "libByteVC", "libbyteVC")):
            return "6.Media_Video_SO"
        if ".so" in p:
            return "7.Other_SO"
        if "stack" in p:
            return "8.Thread_Stacks"
        if any(k in p for k in (".ttf", ".ttc", ".otf", "/system/framework", ".hyb")):
            return "9.Fonts_System"
        if p.startswith("[anon") or not p:
            return "10.Anon_mmap"
        return "11.Other_Files"

    def flush() -> None:
        if not in_vma:
            return
        cat = classify(cur_path, cur_perms)
        b = buckets.setdefault(cat, {"pss_kib": 0, "pd_kib": 0, "pc_kib": 0, "sw_kib": 0, "vmas": 0})
        b["pss_kib"] += cur_pss
        b["pd_kib"] += cur_pd
        b["pc_kib"] += cur_pc
        b["sw_kib"] += cur_sw
        b["vmas"] += 1
        if cur_pd >= 2048:
            top_dirty.append((cur_pd, cur_perms, cur_path[:90], cur_pss, cur_sw))

    hdr_re = re.compile(r"^[0-9a-f]+-[0-9a-f]+\s+([rwxps-]{4})\s+[0-9a-f]+\s+[0-9a-f:]+\s+\d+\s*(.*)$")
    for line in text.splitlines():
        hm = hdr_re.match(line)
        if hm:
            flush()
            in_vma = True
            cur_perms = hm.group(1)
            cur_path = hm.group(2).strip()
            cur_pss = cur_pd = cur_pc = cur_sw = 0
        elif in_vma:
            if line.startswith("Pss:"):
                cur_pss = int(line.split()[1])
            elif line.startswith("Private_Dirty:"):
                cur_pd = int(line.split()[1])
            elif line.startswith("Private_Clean:"):
                cur_pc = int(line.split()[1])
            elif line.startswith("SwapPss:"):
                cur_sw = int(line.split()[1])
    flush()
    top_dirty.sort(key=lambda x: x[0], reverse=True)
    formatted_buckets = {
        k: {
            "pss_mib": round(v["pss_kib"] / 1024.0, 2),
            "private_dirty_mib": round(v["pd_kib"] / 1024.0, 2),
            "private_clean_mib": round(v["pc_kib"] / 1024.0, 2),
            "swap_pss_mib": round(v["sw_kib"] / 1024.0, 2),
            "vmas": v["vmas"],
        }
        for k, v in sorted(buckets.items())
    }
    return {
        "buckets": formatted_buckets,
        "top_dirty_vmas": [
            {
                "dirty_mib": round(x[0] / 1024.0, 2),
                "perms": x[1],
                "path": x[2],
                "pss_mib": round(x[3] / 1024.0, 2),
                "swap_mib": round(x[4] / 1024.0, 2),
            }
            for x in top_dirty[:12]
        ],
    }


def read_battery_state() -> Dict[str, Any]:
    _, out, _ = su_cmd("dumpsys battery | grep -E 'AC powered|USB powered|Wireless powered|level:|status:'", timeout=5)
    ac = "AC powered: true" in out
    usb = "USB powered: true" in out
    wl = "Wireless powered: true" in out
    m_lvl = re.search(r"level:\s*(\d+)", out)
    lvl = int(m_lvl.group(1)) if m_lvl else -1
    return {"charging": (ac or usb or wl), "level": lvl}


def capture_full_memory_profile(main_pid: int, out_dir: str, tag: str) -> Optional[str]:
    """低频或 1.5GiB 触发时抓取完整 smaps 分类 + dumpsys meminfo 现场快照"""
    _, smaps_out, _ = su_cmd(f"cat /proc/{main_pid}/smaps 2>/dev/null", timeout=20)
    _, mi_out, _ = su_cmd(f"dumpsys meminfo {main_pid}", timeout=15)
    _, ps_out, _ = su_cmd("ps -A -o PID,PPID,STAT,ARGS | grep aweme || true", timeout=5)
    if not smaps_out:
        return None
    profile = {
        "tag": tag,
        "captured_at": datetime.datetime.now().isoformat(timespec="seconds"),
        "pid": main_pid,
        "smaps_breakdown": parse_smaps_buckets(smaps_out),
        "meminfo": parse_dumpsys_meminfo(mi_out),
        "procs": parse_ps_aweme(ps_out),
    }
    path = os.path.join(out_dir, f"{tag}_{main_pid}.json")
    with open(path, "w", encoding="utf-8") as pf:
        json.dump(profile, pf, ensure_ascii=False, indent=2)
    return path


DANGEROUS_UI_WORDS = (
    "点赞", "喜欢", "关注", "购买", "下单", "抢购", "购物车", "橱窗",
    "发评论", "发送", "说点什么", "直播", "礼物", "分享", "收藏", "加购", "领券",
)


def find_safe_ui_button(
    keywords: Tuple[str, ...],
    min_y_ratio: float = 0.0,
    max_y_ratio: float = 1.0,
    w: int = 1080,
    h: int = 2400,
    exact_text: bool = False,
) -> Optional[Tuple[int, int, str]]:
    """带眼睛安全定位：必须经 UI XML 精准命中且排除点赞/关注/下单/发评论等危险元素"""
    xml_path = "/data/local/tmp/_verify_dy_ui.xml"
    rc, out, _ = su_cmd(
        f"uiautomator dump --compressed {xml_path} >/dev/null 2>&1 && cat {xml_path} && rm -f {xml_path}",
        timeout=5,
    )
    if rc != 0 or "<hierarchy" not in out:
        return None
    xml_str = out[out.find("<?xml"):] if "<?xml" in out else out[out.find("<hierarchy"):]
    try:
        root = ET.fromstring(xml_str)
    except Exception:
        return None
    min_y = int(h * min_y_ratio)
    max_y = int(h * max_y_ratio)
    for node in root.iter("node"):
        desc = node.attrib.get("content-desc", "").strip()
        txt = node.attrib.get("text", "").strip()
        bounds = node.attrib.get("bounds", "")
        combined = f"{desc} {txt}".strip()
        if not combined:
            continue
        if any(bad in combined for bad in DANGEROUS_UI_WORDS):
            continue
        matched = (txt in keywords or desc in keywords or any(desc.startswith(f"{k}，") for k in keywords)) if exact_text else any(k in combined for k in keywords)
        if not matched:
            continue
        bm = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", bounds)
        if not bm:
            continue
        x1, y1, x2, y2 = map(int, bm.groups())
        if x2 <= x1 or y2 <= y1:
            continue
        cx, cy = (x1 + x2) // 2, (y1 + y2) // 2
        if cy < min_y or cy > max_y:
            continue
        return cx, cy, combined[:40]
    return None


def probe_bg_audio_and_plugins(main_pid: int) -> Dict[str, Any]:
    """退后台 18s 检验 DBgPlayService / MediaSession / AudioTrack 状态及双第三方插件注入健康"""
    _, svc_out, _ = su_cmd(f"dumpsys activity services {TARGET_PKG} 2>/dev/null | grep -E 'DBgPlayService|isForeground'", timeout=6)
    _, ms_out, _ = su_cmd("dumpsys media_session 2>/dev/null | grep -A 6 -i aweme | head -n 20", timeout=6)
    _, audio_out, _ = su_cmd("dumpsys audio 2>/dev/null | grep -iE 'aweme|AudioPlaybackConfiguration.*started' | head -n 15", timeout=6)
    _, log_file, _ = su_cmd("ls -t /data/adb/lspd/log/modules_*.log 2>/dev/null | head -n 1", timeout=5)
    plugin_health: Dict[str, Any] = {}
    lf = log_file.strip()
    if lf:
        for pkg in ("com.example.dyhelper", "com.yuexin.panel"):
            _, pout, _ = su_cmd(f"grep -E '(:| ){main_pid}:' '{lf}' 2>/dev/null | grep -E '{pkg}' | head -n 10", timeout=6)
            lines = [l for l in pout.splitlines() if l.strip()]
            plugin_health[pkg] = {
                "loaded_hits": len(lines),
                "has_exception": any(("Exception" in l or "Error" in l) for l in lines),
            }
    return {
        "dbg_play_service_alive": "DBgPlayService" in svc_out,
        "media_session_playing": "PLAYING" in ms_out.upper() or "state=3" in ms_out.lower(),
        "audio_active_hint": bool(audio_out.strip()),
        "plugin_health": plugin_health,
    }


def do_high_risk_action(
    action_idx: int,
    w: int,
    h: int,
    recovery_events: List[Dict[str, Any]],
) -> Dict[str, Any]:
    """全场景带眼睛轮换（禁止盲点危险坐标，遇无安全控件自动跳过）：
    0=评论区, 1=搜索页, 2=消息页, 3=个人主页, 4=作者主页(经安全评论/头像跳过危险按钮)
    """
    slot = action_idx % 5
    if slot == 0:
        btn = find_safe_ui_button(("评论",), min_y_ratio=0.35, max_y_ratio=0.88, w=w, h=h)
        if not btn:
            return {"type": "comment_cycle", "skipped": True, "reason": "no_safe_comment_btn"}
        cx, cy, label = btn
        su_cmd(f"input tap {cx} {cy}", timeout=4)
        time.sleep(1.6)
        # 在评论列表中央安全区域温和浏览滑动 2 次（绝不点击输入框或爱心）
        for _ in range(2):
            su_cmd(f"input swipe {int(w * 0.50)} {int(h * 0.72)} {int(w * 0.50)} {int(h * 0.42)} 260", timeout=5)
            time.sleep(1.0)
        _, act_out, _ = su_cmd("dumpsys activity activities | grep -E 'mResumedActivity|topResumedActivity'", timeout=4)
        still_fg, _ = parse_top_activity(act_out)
        if still_fg:
            su_cmd("input keyevent KEYCODE_BACK", timeout=4)
            time.sleep(1.0)
        fg, top = check_and_recover_fg(w, h, recovery_events, "comment_cycle")
        return {"type": "comment_cycle", "tap": [cx, cy], "locate": f"xml({label})", "fg_after": fg, "top_after": top}
    elif slot == 1:
        btn = find_safe_ui_button(("搜索",), min_y_ratio=0.02, max_y_ratio=0.16, w=w, h=h)
        if not btn:
            return {"type": "search_cycle", "skipped": True, "reason": "no_safe_search_btn"}
        cx, cy, label = btn
        su_cmd(f"input tap {cx} {cy}", timeout=4)
        time.sleep(2.0)
        _, act_out, _ = su_cmd("dumpsys activity activities | grep -E 'mResumedActivity|topResumedActivity'", timeout=4)
        still_fg, _ = parse_top_activity(act_out)
        if still_fg:
            su_cmd("input keyevent KEYCODE_BACK", timeout=4)
            time.sleep(0.9)
            # 可能先收键盘再退页面
            _, ime_out, _ = su_cmd("dumpsys input_method | grep -E 'mInputShown='", timeout=4)
            if "mInputShown=true" in ime_out:
                su_cmd("input keyevent KEYCODE_BACK", timeout=4)
                time.sleep(0.8)
        fg, top = check_and_recover_fg(w, h, recovery_events, "search_cycle")
        return {"type": "search_cycle", "tap": [cx, cy], "locate": f"xml({label})", "fg_after": fg, "top_after": top}
    elif slot == 2:
        # 消息页切换
        btn = find_safe_ui_button(("消息",), min_y_ratio=0.88, max_y_ratio=0.99, w=w, h=h, exact_text=True)
        if not btn:
            return {"type": "message_cycle", "skipped": True, "reason": "no_safe_message_tab"}
        cx, cy = clamp_bottom_tab_point(btn[0], btn[1], w, h)
        su_cmd(f"input tap {cx} {cy}", timeout=4)
        time.sleep(1.8)
        hx, hy, home_method = resolve_bottom_tab_point("首页", 0.167, w, h)
        su_cmd(f"input tap {hx} {hy}", timeout=4)
        time.sleep(0.9)
        fg, top = check_and_recover_fg(w, h, recovery_events, "message_cycle")
        return {"type": "message_cycle", "tap": [cx, cy], "locate": f"xml({btn[2]})->{home_method}", "fg_after": fg, "top_after": top}
    elif slot == 3:
        # 个人主页（我）
        btn = find_safe_ui_button(("我",), min_y_ratio=0.88, max_y_ratio=0.99, w=w, h=h, exact_text=True)
        if not btn:
            return {"type": "profile_cycle", "skipped": True, "reason": "no_safe_me_tab"}
        cx, cy = clamp_bottom_tab_point(btn[0], btn[1], w, h)
        su_cmd(f"input tap {cx} {cy}", timeout=4)
        time.sleep(1.8)
        su_cmd(f"input swipe {int(w * 0.50)} {int(h * 0.70)} {int(w * 0.50)} {int(h * 0.40)} 250", timeout=5)
        time.sleep(0.9)
        hx, hy, home_method = resolve_bottom_tab_point("首页", 0.167, w, h)
        su_cmd(f"input tap {hx} {hy}", timeout=4)
        time.sleep(0.9)
        fg, top = check_and_recover_fg(w, h, recovery_events, "profile_cycle")
        return {"type": "profile_cycle", "tap": [cx, cy], "home_tap": [hx, hy], "locate": f"xml({btn[2]})->{home_method}", "fg_after": fg, "top_after": top}
    else:
        # 作者主页：安全左滑（抖音推荐流左滑进入作者主页，避开关注/点赞/直播按钮）
        _, pre_out, _ = su_cmd("dumpsys activity activities | grep -E 'mResumedActivity|topResumedActivity'", timeout=4)
        pre_fg, pre_top = parse_top_activity(pre_out)
        if not pre_fg or "MainActivity" not in pre_top:
            return {"type": "author_profile_cycle", "skipped": True, "reason": "not_on_main_feed"}
        # 从屏幕中部偏右向左滑进作者主页（严格避开右侧 edge 返回热区和点赞列）
        su_cmd(f"input swipe {int(w * 0.78)} {int(h * 0.45)} {int(w * 0.18)} {int(h * 0.45)} 260", timeout=5)
        time.sleep(1.8)
        su_cmd(f"input swipe {int(w * 0.50)} {int(h * 0.70)} {int(w * 0.50)} {int(h * 0.42)} 250", timeout=5)
        time.sleep(0.9)
        _, mid_out, _ = su_cmd("dumpsys activity activities | grep -E 'mResumedActivity|topResumedActivity'", timeout=4)
        mid_fg, _ = parse_top_activity(mid_out)
        if mid_fg:
            su_cmd("input keyevent KEYCODE_BACK", timeout=4)
            time.sleep(0.9)
        fg, top = check_and_recover_fg(w, h, recovery_events, "author_profile_cycle")
        return {"type": "author_profile_cycle", "locate": "safe_left_swipe", "fg_after": fg, "top_after": top}


def sample_lightweight(main_pid: int) -> Dict[str, Any]:
    """
    单次合并 su -c 只读采样:
    - /proc/<main_pid>/smaps_rollup (低干扰, 不调用 dumpsys meminfo)
    - ps -A -o PID,PPID,STAT,ARGS | grep aweme
    - topResumedActivity / mResumedActivity
    """
    cmd = (
        f"echo '===SMAPS==='; cat /proc/{main_pid}/smaps_rollup 2>/dev/null || echo 'NO_PROC'; "
        f"echo '===PS==='; ps -A -o PID,PPID,STAT,ARGS 2>/dev/null | grep aweme || true; "
        f"echo '===ACT==='; dumpsys activity activities 2>/dev/null | grep -E 'mResumedActivity|topResumedActivity' || true"
    )
    rc, out, err = su_cmd(cmd, timeout=8)
    smaps_txt = ""
    ps_txt = ""
    act_txt = ""
    section = None
    for line in out.splitlines():
        if line == "===SMAPS===":
            section = "smaps"
        elif line == "===PS===":
            section = "ps"
        elif line == "===ACT===":
            section = "act"
        elif section == "smaps":
            smaps_txt += line + "\n"
        elif section == "ps":
            ps_txt += line + "\n"
        elif section == "act":
            act_txt += line + "\n"

    smaps = parse_smaps_rollup(smaps_txt)
    procs = parse_ps_aweme(ps_txt)
    is_fg, top_act = parse_top_activity(act_txt)
    main_alive = any(p["pid"] == main_pid and not p["is_zombie"] for p in procs)
    return {
        "smaps": smaps,
        "procs": procs,
        "foreground": is_fg,
        "top_activity": top_act,
        "main_alive": main_alive,
        "raw_err": err if rc != 0 else "",
    }


def check_logcat_crash(since_time_str: str) -> List[str]:
    """检查自测试开始以来的 logcat 中是否存在抖音崩溃 / ANR / Tombstone / 外部强杀"""
    cmd = (
        f"logcat -d -b all -t '{since_time_str}' 2>/dev/null | "
        f"grep -E 'FATAL EXCEPTION|ANR in {TARGET_PKG}|Fatal signal .* \\({TARGET_PKG}\\)|am_crash.*{TARGET_PKG}|am_anr.*{TARGET_PKG}|Force stopping {TARGET_PKG}|am_proc_died.*{TARGET_PKG}'"
    )
    _, out, _ = su_cmd(cmd, timeout=10)
    hits = [l.strip() for l in out.splitlines() if l.strip()]
    # 二次过滤确保属于 com.ss.android.ugc.aweme（因为 FATAL EXCEPTION 行可能不含包名，需确认上下文或下一行）
    if any("FATAL EXCEPTION" in l for l in hits):
        _, ctx_out, _ = su_cmd(
            f"logcat -d -t '{since_time_str}' 2>/dev/null | grep -A 3 'FATAL EXCEPTION' | grep -E 'Process: {TARGET_PKG}|FATAL EXCEPTION'",
            timeout=10,
        )
        lines = ctx_out.splitlines()
        confirmed = []
        for idx, l in enumerate(lines):
            if f"Process: {TARGET_PKG}" in l:
                confirmed.append(l.strip())
                if idx > 0:
                    confirmed.append(lines[idx - 1].strip())
        # 保留非 FATAL EXCEPTION 的明确匹配项
        for l in hits:
            if "FATAL EXCEPTION" not in l:
                confirmed.append(l)
        return confirmed
    return hits


def collect_lsposed_summary(main_pid: int) -> Dict[str, Any]:
    _, log_file, _ = su_cmd("ls -t /data/adb/lspd/log/modules_*.log 2>/dev/null | head -n 1", timeout=5)
    log_file = log_file.strip()
    if not log_file:
        return {"log_file": "", "line_count": 0, "counts": {}, "tail": []}
    _, out, _ = su_cmd(
        f"grep -E '(:| ){main_pid}:' '{log_file}' 2>/dev/null | grep -E 'DySearchClean|LeakGuard|Mallopt|Dlopen|Native|Error|Exception|FATAL'",
        timeout=10,
    )
    lines = [l.strip() for l in out.splitlines() if l.strip()]
    counts: Dict[str, int] = collections.Counter()
    for l in lines:
        if "释放 0MB" in l:
            counts["zero_freed_trims"] += 1
        elif "内存放水完成" in l or "内存释放" in l:
            counts["effective_trims"] += 1
        if "评论区" in l:
            counts["comment_events"] += 1
        if "已剥离僵尸页" in l or "剥离" in l:
            counts["view_strips"] += 1
        if "内核级瘦身完成" in l or "madvise" in l.lower():
            counts["native_madvise_runs"] += 1
        if "HPROF" in l or "hprof" in l:
            counts["hprof_events"] += 1
        if "Error" in l or "Exception" in l or "WARN" in l:
            counts["warn_or_error"] += 1
    return {
        "log_file": log_file,
        "line_count": len(lines),
        "counts": dict(counts),
        "tail": lines[-25:],
    }


def render_markdown_report(report: Dict[str, Any]) -> str:
    meta = report["meta"]
    summary = report["summary"]
    gfx = report.get("gfxinfo", {})
    proc_sum = report.get("process_lifecycle", {})
    meminfo_list = report.get("meminfo_snapshots", [])
    lsp = report.get("lsposed_summary", {})

    pss_s = summary["total_pss_mib"]
    pd_s = summary["private_dirty_mib"]
    sw_s = summary["swap_pss_mib"]
    foot_s = summary["private_dirty_plus_swap_mib"]

    lines = [
        f"# DySearchClean 真机压测与采样报告（mode={meta['mode']}）",
        "",
        "## 1. 运行元数据",
        f"- **开始时间**: `{meta['started_at']}` | **结束时间**: `{meta['ended_at']}`",
        f"- **模块版本**: `{meta['module_pkg']}` `{meta['module_version_name']} ({meta['module_version_code']})` | `verboseLogEnabled={meta['verbose_log_enabled']}`",
        f"- **宿主版本**: `{meta['host_pkg']}` `{meta['host_version_name']} ({meta['host_version_code']})` | 屏幕 `{meta['screen_w']}x{meta['screen_h']}`",
        f"- **压测参数**: `warmup={meta['warmup_sec']}s`, `duration={meta['duration_sec']}s`, `sample_interval={meta['sample_interval']}s`, `meminfo_interval={meta['meminfo_interval']}s`",
        f"- **初始主进程 PID**: `{meta['initial_main_pid']}` | **崩溃/ANR 检测**: `{'FAIL' if report['crash_detected'] else 'PASS (0 崩溃 / 0 ANR)'}`",
        "",
        "## 2. 预热后前台内存核心统计（smaps_rollup 低干扰口径）",
        f"- **有效前台样本数**: `{summary['valid_fg_samples']}` / `{summary['measure_samples']}`（预热期样本 `{summary['warmup_samples']}` 个已单独隔离）",
        f"- **PSS <= {PSS_THRESHOLD_MIB:.0f} MiB 达标率**: **`{summary['pss_pass_rate_pct']:.2f}%`** (`{summary['pss_pass_count']}/{summary['valid_fg_samples']}`)",
        "",
        "| 指标 (MiB) | 样本数 | 均值 | P95 | 最大值 | 最小值 | 增长斜率 (MiB/10min) |",
        "|---|---:|---:|---:|---:|---:|---:|",
        f"| **Total PSS** | {pss_s['count']} | {pss_s['mean']:.2f} | {pss_s['p95']:.2f} | {pss_s['max']:.2f} | {pss_s['min']:.2f} | {pss_s['slope_per_10min']:+.2f} |",
        f"| **Private_Dirty** | {pd_s['count']} | {pd_s['mean']:.2f} | {pd_s['p95']:.2f} | {pd_s['max']:.2f} | {pd_s['min']:.2f} | {pd_s['slope_per_10min']:+.2f} |",
        f"| **SwapPss** | {sw_s['count']} | {sw_s['mean']:.2f} | {sw_s['p95']:.2f} | {sw_s['max']:.2f} | {sw_s['min']:.2f} | {sw_s['slope_per_10min']:+.2f} |",
        f"| **Private_Dirty + SwapPss** | {foot_s['count']} | {foot_s['mean']:.2f} | {foot_s['p95']:.2f} | {foot_s['max']:.2f} | {foot_s['min']:.2f} | {foot_s['slope_per_10min']:+.2f} |",
        "",
        "## 3. dumpsys meminfo 周期结构趋势（低频补充）",
        "| 相对时间 (s) | Native PSS | Native Alloc/Size | Dalvik PSS | Dalvik Alloc/Size | Views | Activities | AppContexts |",
        "|---:|---:|---|---:|---|---:|---:|---:|",
    ]
    for m in meminfo_list:
        lines.append(
            f"| {m['rel_sec']:.0f} ({m['phase']}) | {m.get('native_pss_mib', 0):.1f} | "
            f"{m.get('native_alloc_mib', 0):.1f}/{m.get('native_size_mib', 0):.1f} | "
            f"{m.get('dalvik_pss_mib', 0):.1f} | "
            f"{m.get('dalvik_alloc_mib', 0):.1f}/{m.get('dalvik_size_mib', 0):.1f} | "
            f"{m.get('views', 0)} | {m.get('activities', 0)} | {m.get('app_contexts', 0)} |"
        )
    lines.extend([
        "",
        "## 4. 流畅度统计（预热后重置 dumpsys gfxinfo）",
        f"- **总帧数**: `{gfx.get('total_frames', 'N/A')}` | **Janky 帧数**: `{gfx.get('janky_frames', 'N/A')}` | **Janky 占比**: **`{gfx.get('janky_pct', 'N/A')}%`**",
        f"- **帧耗时分位**: 50th=`{gfx.get('p50_ms', 'N/A')}ms`, 90th=`{gfx.get('p90_ms', 'N/A')}ms`, 95th=`{gfx.get('p95_ms', 'N/A')}ms`, 99th=`{gfx.get('p99_ms', 'N/A')}ms`",
        f"- **Slow UI / Missed Vsync**: SlowUI=`{gfx.get('slow_ui_thread', 'N/A')}`, MissedVsync=`{gfx.get('missed_vsync', 'N/A')}`",
        "",
        "## 5. 子进程生命周期与死进程/拉起观测",
        f"- **主进程 PID 变更次数**: `{proc_sum.get('main_pid_changes', 0)}` | **子进程累计拉起事件**: `{proc_sum.get('total_child_spawns', 0)}` | **子进程反复复活次数**: `{proc_sum.get('total_child_respawns', 0)}` | **Z态僵尸观测次数**: `{proc_sum.get('zombie_observations', 0)}`",
        f"- **正式期单次最高并发进程数**: `{proc_sum.get('max_concurrent_procs', 0)}` | **平均进程数**: `{proc_sum.get('avg_concurrent_procs', 0):.2f}`",
        "",
        "| 子进程角色 | 首次出现(s) | 拉起次数 | 消失次数 | 复活(反复拉起)次数 | 观测到的 PID 列表 | Z态次数 |",
        "|---|---:|---:|---:|---:|---|---:|",
    ])
    for role, st in sorted(proc_sum.get("roles", {}).items()):
        pids_str = ", ".join(str(p) for p in st["pids"][:10])
        if len(st["pids"]) > 10:
            pids_str += f" (+{len(st['pids']) - 10})"
        lines.append(
            f"| `{role}` | {st['first_seen_sec']:.0f} | {st['spawns']} | {st['exits']} | {st['respawns']} | `{pids_str}` | {st['zombie_hits']} |"
        )

    lines.extend([
        "",
        "## 6. 交互与防跑飞自愈记录",
        f"- **总滑动次数**: `{report['interactions']['feed_swipes']}` | **高危动作次数**: `{report['interactions']['high_risk_actions']}` | **防跑飞自愈触发次数**: `{len(report['recovery_events'])}`",
        "",
        "## 7. LSPosed 模块日志摘要",
        f"- **日志文件**: `{lsp.get('log_file', '')}` | **匹配行数**: `{lsp.get('line_count', 0)}`",
        f"- **事件统计**: `{json.dumps(lsp.get('counts', {}), ensure_ascii=False)}`",
        "```text",
    ])
    lines.extend(lsp.get("tail", []))
    lines.append("```")
    if report["crashes"]:
        lines.extend(["", "## 8. 崩溃/ANR 详情", "```text"] + report["crashes"] + ["```"])
    return "\n".join(lines) + "\n"


def run_self_test() -> int:
    """离线自检: 验证全部解析函数与统计口径"""
    smaps_sample = (
        "000000000000-ffffffffffff ---p 00000000 00:00 0 [rollup]\n"
        "Rss:             1420000 kB\n"
        "Pss:             1120000 kB\n"
        "Pss_Anon:         850000 kB\n"
        "Pss_File:         260000 kB\n"
        "Pss_Shmem:         10000 kB\n"
        "Private_Clean:    120000 kB\n"
        "Private_Dirty:    820000 kB\n"
        "SwapPss:           45000 kB\n"
    )
    sm = parse_smaps_rollup(smaps_sample)
    assert sm["valid"] is True
    assert sm["total_pss_kib"] == 1120000
    assert sm["private_dirty_kib"] == 820000
    assert sm["swap_pss_kib"] == 45000

    ps_sample = (
        "12345 1000 S com.ss.android.ugc.aweme\n"
        "12400 1000 S com.ss.android.ugc.aweme:push\n"
        "12455 12345 Z com.ss.android.ugc.aweme:diskclean\n"
    )
    procs = parse_ps_aweme(ps_sample)
    assert len(procs) == 3
    assert procs[0]["role"] == "main" and not procs[0]["is_zombie"]
    assert procs[2]["role"] == ":diskclean" and procs[2]["is_zombie"]

    meminfo_sample = (
        "  Native Heap   450000   440000     1000    20000   460000   500000   420000    80000\n"
        "  Dalvik Heap   300000   295000      500     5000   310000   360000   310000    50000\n"
        "  TOTAL PSS:  1024000   TOTAL RSS:  1300000   TOTAL SWAP PSS:    25600\n"
        "  Views:   12345   ViewRootImpl:   2\n"
        "  AppContexts:  14   Activities:  3\n"
    )
    mi = parse_dumpsys_meminfo(meminfo_sample)
    assert mi["views"] == 12345 and mi["activities"] == 3 and mi["native_alloc_mib"] == round(420000 / 1024.0, 2)

    gfx_sample = (
        "Total frames rendered: 1200\n"
        "Janky frames: 60 (5.00%)\n"
        "50th percentile: 7ms\n"
        "90th percentile: 14ms\n"
        "95th percentile: 20ms\n"
        "99th percentile: 35ms\n"
        "Number Missed Vsync: 8\n"
    )
    gx = parse_gfxinfo(gfx_sample)
    assert gx["total_frames"] == 1200 and gx["janky_pct"] == 5.0 and gx["p99_ms"] == 35

    is_fg, top = parse_top_activity("topResumedActivity=ActivityRecord{123 u0 com.ss.android.ugc.aweme/.main.MainActivity t1}")
    assert is_fg and top == "com.ss.android.ugc.aweme/.main.MainActivity"

    st = compute_stats([1000.0, 1020.0, 1040.0], [0.0, 300.0, 600.0])
    assert st["mean"] == 1020.0 and st["slope_per_10min"] == 40.0

    sx, sy = clamp_bottom_tab_point(int(w * 0.167), 2380, w=1080, h=2400) if False else clamp_bottom_tab_point(180, 2380, 1080, 2400)
    assert sx == 180 and sy <= int(2400 * 0.964)

    smaps_detail = (
        "1000-2000 r--p 00000000 00:00 0 /data/app/com.ss.android.ugc.aweme/oat/arm64/base.vdex\n"
        "Pss: 102400 kB\nPrivate_Dirty: 128 kB\nPrivate_Clean: 102272 kB\nSwapPss: 0 kB\n"
        "3000-4000 rw-p 00000000 00:00 0 [anon:libc_malloc]\n"
        "Pss: 204800 kB\nPrivate_Dirty: 204800 kB\nPrivate_Clean: 0 kB\nSwapPss: 1024 kB\n"
    )
    sb = parse_smaps_buckets(smaps_detail)
    assert sb["buckets"]["5.APK_DEX_VDEX_ODEX"]["pss_mib"] == 100.0
    assert sb["buckets"]["1.Native_Alloc"]["private_dirty_mib"] == 200.0
    assert sb["buckets"]["1.Native_Alloc"]["swap_pss_mib"] == 1.0
    assert len(sb["top_dirty_vmas"]) == 1

    print("[SELF_TEST] ALL CHECKS PASSED")
    return 0


def main() -> int:
    ap = argparse.ArgumentParser(description="DySearchClean E2E 自动化压测与采样脚本")
    ap.add_argument("--mode", choices=["baseline", "verify"], default="verify")
    ap.add_argument("--warmup-sec", type=int, default=120)
    ap.add_argument("--duration-sec", type=int, default=1800)
    ap.add_argument("--sample-interval", type=int, default=15)
    ap.add_argument("--meminfo-interval", type=int, default=150)
    ap.add_argument("--output-dir", default=".")
    ap.add_argument("--bg-audio-check", action="store_true", help="正式期中途执行一次退后台听声音(18s)再回前台验证")
    ap.add_argument("--self-test", action="store_true", help="运行离线解析与统计自检")
    args = ap.parse_args()

    if args.self_test:
        return run_self_test()

    os.makedirs(args.output_dir, exist_ok=True)
    log_path = os.path.join(args.output_dir, "run.log")

    def log(msg: str) -> None:
        line = f"[{datetime.datetime.now().strftime('%H:%M:%S')}] {msg}"
        print(line, flush=True)
        with open(log_path, "a", encoding="utf-8") as lf:
            lf.write(line + "\n")

    started_dt = datetime.datetime.now()
    logcat_since = started_dt.strftime("%m-%d %H:%M:%S.000")
    screen_state = ensure_screen_awake_unlocked()
    w, h = get_screen_size()
    pkg_info = get_module_and_host_info()
    log(
        f"启动压测 mode={args.mode} | module={pkg_info['module_version_name']}({pkg_info['module_version_code']}) "
        f"| verbose={pkg_info['verbose_log_enabled']} | screen={w}x{h} | awake={screen_state}"
    )

    main_pid = launch_douyin_cold()
    if not main_pid:
        log("错误: 冷启动抖音后未获取到主进程 PID")
        return 2
    initial_main_pid = main_pid
    log(f"抖音冷启动成功，初始主进程 PID={initial_main_pid}")

    t0 = time.monotonic()
    warmup_end_t = t0 + args.warmup_sec
    total_end_t = warmup_end_t + args.duration_sec

    samples: List[Dict[str, Any]] = []
    meminfo_snapshots: List[Dict[str, Any]] = []
    recovery_events: List[Dict[str, Any]] = []
    crashes: List[str] = []
    high_risk_log: List[Dict[str, Any]] = []
    spike_profiles: List[str] = []
    zombie_events: List[Dict[str, Any]] = []
    user_interventions: List[Dict[str, Any]] = []
    bg_audio_results: List[Dict[str, Any]] = []
    last_spike_at = -999.0
    start_profile_done = False
    bg_audio_done = False
    outside_fg_streak = 0
    aborted_reason = ""

    # 进程生命周期追踪
    prev_child_map: Dict[str, Dict[int, str]] = collections.defaultdict(dict)  # role -> {pid: stat}
    role_stats: Dict[str, Dict[str, Any]] = {}
    main_pid_changes = 0
    zombie_observations = 0

    next_sample_t = t0
    next_meminfo_t = t0 + 30.0
    next_swipe_t = t0 + 18.0
    next_high_risk_t = warmup_end_t + 45.0
    gfx_reset_done = False
    high_risk_idx = 0
    feed_swipes = 0
    last_crash_check_t = t0
    crash_detected = False

    def record_procs(procs: List[Dict[str, Any]], rel_sec: float, phase: str) -> None:
        nonlocal main_pid, main_pid_changes, zombie_observations
        cur_main = [p for p in procs if p["role"] == "main"]
        if cur_main:
            if cur_main[0]["pid"] != main_pid:
                main_pid_changes += 1
                crashes.append(f"[{rel_sec:.1f}s] 主进程 PID 变更: {main_pid} -> {cur_main[0]['pid']}")
                main_pid = cur_main[0]["pid"]

        cur_by_role: Dict[str, Dict[int, str]] = collections.defaultdict(dict)
        for p in procs:
            if p["role"] == "main":
                continue
            cur_by_role[p["role"]][p["pid"]] = p["stat"]
            if p["is_zombie"]:
                zombie_observations += 1

        all_roles = set(prev_child_map.keys()) | set(cur_by_role.keys())
        for role in all_roles:
            prev_pids = set(prev_child_map.get(role, {}).keys())
            cur_pids = set(cur_by_role.get(role, {}).keys())
            st = role_stats.setdefault(
                role,
                {
                    "first_seen_sec": rel_sec,
                    "spawns": 0,
                    "exits": 0,
                    "respawns": 0,
                    "pids": [],
                    "zombie_hits": 0,
                    "had_exit": False,
                },
            )
            new_pids = cur_pids - prev_pids
            gone_pids = prev_pids - cur_pids
            if new_pids:
                st["spawns"] += len(new_pids)
                if st["had_exit"]:
                    st["respawns"] += len(new_pids)
                for npid in sorted(new_pids):
                    if npid not in st["pids"]:
                        st["pids"].append(npid)
            if gone_pids:
                st["exits"] += len(gone_pids)
                st["had_exit"] = True
            for cpid, cstat in cur_by_role.get(role, {}).items():
                if "Z" in cstat.upper():
                    st["zombie_hits"] += 1

        prev_child_map.clear()
        prev_child_map.update(cur_by_role)

    while True:
        now = time.monotonic()
        if now >= total_end_t:
            break

        phase = "warmup" if now < warmup_end_t else "measure"
        rel_sec = now - t0

        # 预热结束瞬间重置 gfxinfo
        if not gfx_reset_done and now >= warmup_end_t:
            su_cmd(f"dumpsys gfxinfo {TARGET_PKG} --reset >/dev/null 2>&1", timeout=8)
            gfx_reset_done = True
            log(f"预热结束 ({args.warmup_sec}s)，已执行 dumpsys gfxinfo --reset，进入正式采样期 ({args.duration_sec}s)")

        # 1. 高频 15s 低干扰采样
        if now >= next_sample_t:
            sampled_pid = main_pid
            sample = sample_lightweight(sampled_pid)
            record_procs(sample["procs"], rel_sec, phase)
            sm = sample["smaps"]
            if not sample["main_alive"] or not sm.get("valid"):
                crash_detected = True
                crashes.append(f"[{rel_sec:.1f}s] 主进程 PID={sampled_pid} 消失或 smaps_rollup 不可读")
                log(f"严重告警: 主进程 PID={sampled_pid} 异常消失！")

            # 电池保护：低电量未充电安全中止（绝不发息屏键）
            bat = read_battery_state()
            if not bat["charging"] and 0 <= bat["level"] <= 6:
                aborted_reason = f"low_battery_unplugged({bat['level']}%)"
                log(f"电量安全守卫触发: level={bat['level']}% 且未充电，提前落盘报告防止关机")
                break

            # 任何 Z 态僵尸进程即时抓取父进程现场
            for zp in [p for p in sample["procs"] if p["is_zombie"]]:
                _, z_info, _ = su_cmd(
                    f"cat /proc/{zp['ppid']}/cmdline 2>/dev/null | tr '\\0' ' '; echo; grep -E 'Name|State|PPid' /proc/{zp['ppid']}/status 2>/dev/null || true",
                    timeout=5,
                )
                zombie_events.append({
                    "rel_sec": round(rel_sec, 1),
                    "pid": zp["pid"],
                    "ppid": zp["ppid"],
                    "role": zp["role"],
                    "parent_info": z_info.strip()[:300],
                })
                log(f"僵尸进程取证: pid={zp['pid']} ppid={zp['ppid']} role={zp['role']}")

            # 稳定后起手基准 smaps 分类 + 1.5 GiB 即时抓现场剖析
            if sm.get("valid"):
                if not start_profile_done and phase == "measure" and (now - warmup_end_t) >= 15.0:
                    sp = capture_full_memory_profile(main_pid, args.output_dir, "profile_start")
                    if sp:
                        spike_profiles.append(sp)
                        start_profile_done = True
                        log(f"已采集正式期初始 smaps 分类剖析: {sp}")
                if sm["total_pss_mib"] >= 1536.0 and (rel_sec - last_spike_at) >= 180.0:
                    last_spike_at = rel_sec
                    sp = capture_full_memory_profile(main_pid, args.output_dir, f"spike_{int(rel_sec)}s")
                    if sp:
                        spike_profiles.append(sp)
                        log(f"PSS 触达 1.5 GiB ({sm['total_pss_mib']:.1f} MiB)，已即时抓现场: {sp}")

            # 用户手动干预检测：如果突然切到其他非抖音应用（且非本脚本触发），温和等待并防抢屏
            if not sample["foreground"] and sample["top_activity"] and "com.ss.android.ugc.aweme" not in sample["top_activity"]:
                outside_fg_streak += 1
                user_interventions.append({
                    "rel_sec": round(rel_sec, 1),
                    "top_activity": sample["top_activity"],
                    "streak": outside_fg_streak,
                })
                log(f"检测到外部前台应用 ({sample['top_activity']})，疑似用户手动干预 streak={outside_fg_streak}")
                if outside_fg_streak >= 3:
                    aborted_reason = f"user_intervention({sample['top_activity']})"
                    log("连续 3 次采样位于外部应用，停止触控防抢屏并保存当前报告")
                    break
            else:
                outside_fg_streak = 0

            entry = {
                "ts": datetime.datetime.now().isoformat(timespec="seconds"),
                "rel_sec": round(rel_sec, 1),
                "measure_sec": round(max(0.0, now - warmup_end_t), 1),
                "phase": phase,
                "main_pid": main_pid,
                "foreground": sample["foreground"],
                "top_activity": sample["top_activity"],
                "proc_count": len(sample["procs"]),
                "child_roles": sorted(set(p["role"] for p in sample["procs"] if p["role"] != "main")),
                **{k: v for k, v in sm.items() if k != "valid"},
            }
            samples.append(entry)
            if sm.get("valid"):
                log(
                    f"[{phase} {rel_sec:5.0f}s] fg={entry['foreground']} procs={entry['proc_count']} "
                    f"PSS={sm['total_pss_mib']:.1f}MiB Dirty={sm['private_dirty_mib']:.1f}MiB "
                    f"SwapPss={sm['swap_pss_mib']:.1f}MiB"
                )
            next_sample_t += args.sample_interval
            if next_sample_t < now:
                next_sample_t = now + args.sample_interval

        # 2. 低频 150s dumpsys meminfo 补充采样
        if now >= next_meminfo_t:
            _, mi_out, _ = su_cmd(f"dumpsys meminfo {main_pid}", timeout=15)
            mi = parse_dumpsys_meminfo(mi_out)
            if mi:
                mi["rel_sec"] = round(rel_sec, 1)
                mi["phase"] = phase
                meminfo_snapshots.append(mi)
                log(
                    f"[meminfo {rel_sec:5.0f}s] Native={mi.get('native_pss_mib', 0):.1f}MiB "
                    f"Dalvik={mi.get('dalvik_pss_mib', 0):.1f}MiB Views={mi.get('views', 0)} "
                    f"Acts={mi.get('activities', 0)}"
                )
            next_meminfo_t += args.meminfo_interval
            if next_meminfo_t < now:
                next_meminfo_t = now + args.meminfo_interval

        # 3. 周期性 logcat 崩溃/ANR 检查（每 60s）
        if now - last_crash_check_t >= 60.0:
            hits = check_logcat_crash(logcat_since)
            if hits:
                crash_detected = True
                crashes.extend(hits)
                log(f"严重告警: 检测到崩溃/ANR 日志 {len(hits)} 条")
            last_crash_check_t = now

        # 3.5 可选退后台听声音 (18s) 与插件健康检查（仅正式期过半时执行一次）
        if args.bg_audio_check and not bg_audio_done and phase == "measure" and (now - warmup_end_t) >= max(90.0, args.duration_sec * 0.45):
            bg_audio_done = True
            log("执行退后台听声音验证：切桌面停留 18s")
            su_cmd("input keyevent KEYCODE_HOME", timeout=5)
            time.sleep(18.0)
            res = probe_bg_audio_and_plugins(main_pid)
            res["rel_sec"] = round(time.monotonic() - t0, 1)
            bg_audio_results.append(res)
            log(f"退后台校验结果: {json.dumps(res, ensure_ascii=False)}")
            su_cmd(
                f"am start -W -n {TARGET_PKG}/.splash.SplashActivity -f 0x10200000 >/dev/null 2>&1 || true",
                timeout=10,
            )
            time.sleep(2.0)
            next_swipe_t = time.monotonic() + 3.0
            next_high_risk_t = time.monotonic() + 18.0
            continue

        # 4. 拟真刷屏与高危动作
        if outside_fg_streak > 0:
            time.sleep(2.0)
            continue
        if now >= next_high_risk_t and phase == "measure":
            act_res = do_high_risk_action(high_risk_idx, w, h, recovery_events)
            high_risk_log.append({"rel_sec": round(rel_sec, 1), **act_res})
            if act_res.get("skipped"):
                log(f"[高危动作 #{high_risk_idx}] {act_res['type']} 跳过: {act_res.get('reason')}")
            else:
                log(f"[高危动作 #{high_risk_idx}] {act_res['type']} via {act_res['locate']} -> fg={act_res['fg_after']}")
            high_risk_idx += 1
            next_high_risk_t = time.monotonic() + random.uniform(45.0, 60.0)
            next_swipe_t = time.monotonic() + random.uniform(3.5, 6.0)
        elif now >= next_swipe_t:
            # 确保仍在抖音前台（仅当在抖音内才滑，外部应用交由干预检测处理，绝不抢屏）
            _, act_out, _ = su_cmd("dumpsys activity activities | grep -E 'mResumedActivity|topResumedActivity'", timeout=5)
            is_fg, top_now = parse_top_activity(act_out)
            if not is_fg:
                if top_now and TARGET_PKG not in top_now:
                    outside_fg_streak += 1
                    user_interventions.append({"rel_sec": round(rel_sec, 1), "top_activity": top_now, "streak": outside_fg_streak})
                    time.sleep(2.0)
                    continue
                check_and_recover_fg(w, h, recovery_events, "pre_swipe")
            do_feed_swipe(w, h)
            feed_swipes += 1
            next_swipe_t = time.monotonic() + random.uniform(4.0, 8.0)

        if crash_detected and not any(True for p in samples[-1:] if p.get("total_pss_kib", 0) > 0):
            # 主进程已死则提前退出循环保留现场
            break

        sleep_target = min(next_sample_t, next_swipe_t, total_end_t)
        delta = sleep_target - time.monotonic()
        if delta > 0.2:
            time.sleep(min(delta, 1.0))

    # 结束采集 smaps 分类剖析、gfxinfo、最终崩溃扫尾与 LSPosed 日志
    end_profile = capture_full_memory_profile(main_pid, args.output_dir, "profile_end")
    if end_profile:
        spike_profiles.append(end_profile)
    _, gfx_out, _ = su_cmd(f"dumpsys gfxinfo {TARGET_PKG}", timeout=10)
    gfx_summary = parse_gfxinfo(gfx_out)
    final_crashes = check_logcat_crash(logcat_since)
    if final_crashes:
        crash_detected = True
        for fc in final_crashes:
            if fc not in crashes:
                crashes.append(fc)

    lsp_summary = collect_lsposed_summary(initial_main_pid)

    # 汇总正式期样本
    warmup_samples = [s for s in samples if s["phase"] == "warmup"]
    measure_samples = [s for s in samples if s["phase"] == "measure"]
    valid_fg = [s for s in measure_samples if s.get("foreground") and s.get("total_pss_kib", 0) > 0]

    fg_times = [s["measure_sec"] for s in valid_fg]
    pss_vals = [s["total_pss_mib"] for s in valid_fg]
    pd_vals = [s["private_dirty_mib"] for s in valid_fg]
    sw_vals = [s["swap_pss_mib"] for s in valid_fg]
    foot_vals = [round(s["private_dirty_mib"] + s["swap_pss_mib"], 2) for s in valid_fg]

    pss_pass_count = sum(1 for s in valid_fg if s["total_pss_kib"] <= PSS_THRESHOLD_KIB)
    pss_pass_rate = (pss_pass_count / len(valid_fg) * 100.0) if valid_fg else 0.0

    # 进程并发统计
    measure_proc_counts = [s["proc_count"] for s in measure_samples] if measure_samples else [s["proc_count"] for s in samples]
    clean_roles = {}
    for role, st in role_stats.items():
        clean_roles[role] = {k: v for k, v in st.items() if k != "had_exit"}

    ended_dt = datetime.datetime.now()
    report: Dict[str, Any] = {
        "meta": {
            "mode": args.mode,
            "started_at": started_dt.isoformat(timespec="seconds"),
            "ended_at": ended_dt.isoformat(timespec="seconds"),
            "warmup_sec": args.warmup_sec,
            "duration_sec": args.duration_sec,
            "sample_interval": args.sample_interval,
            "meminfo_interval": args.meminfo_interval,
            "screen_w": w,
            "screen_h": h,
            "screen_init": screen_state,
            "initial_main_pid": initial_main_pid,
            "aborted_reason": aborted_reason,
            **pkg_info,
        },
        "crash_detected": crash_detected or (main_pid_changes > 0),
        "crashes": crashes,
        "spike_profiles": spike_profiles,
        "zombie_events": zombie_events,
        "user_interventions": user_interventions,
        "bg_audio_results": bg_audio_results,
        "summary": {
            "warmup_samples": len(warmup_samples),
            "measure_samples": len(measure_samples),
            "valid_fg_samples": len(valid_fg),
            "pss_pass_count": pss_pass_count,
            "pss_pass_rate_pct": round(pss_pass_rate, 2),
            "total_pss_mib": compute_stats(pss_vals, fg_times),
            "private_dirty_mib": compute_stats(pd_vals, fg_times),
            "swap_pss_mib": compute_stats(sw_vals, fg_times),
            "private_dirty_plus_swap_mib": compute_stats(foot_vals, fg_times),
        },
        "gfxinfo": gfx_summary,
        "process_lifecycle": {
            "main_pid_changes": main_pid_changes,
            "total_child_spawns": sum(st["spawns"] for st in clean_roles.values()),
            "total_child_respawns": sum(st["respawns"] for st in clean_roles.values()),
            "zombie_observations": zombie_observations,
            "max_concurrent_procs": max(measure_proc_counts) if measure_proc_counts else 0,
            "avg_concurrent_procs": round(sum(measure_proc_counts) / len(measure_proc_counts), 2) if measure_proc_counts else 0.0,
            "roles": clean_roles,
        },
        "interactions": {
            "feed_swipes": feed_swipes,
            "high_risk_actions": len(high_risk_log),
            "high_risk_log": high_risk_log,
        },
        "recovery_events": recovery_events,
        "meminfo_snapshots": meminfo_snapshots,
        "lsposed_summary": lsp_summary,
        "samples": samples,
    }

    json_path = os.path.join(args.output_dir, "verify_report.json")
    md_path = os.path.join(args.output_dir, "verify_report.md")
    with open(json_path, "w", encoding="utf-8") as jf:
        json.dump(report, jf, ensure_ascii=False, indent=2)
    with open(md_path, "w", encoding="utf-8") as mf:
        mf.write(render_markdown_report(report))

    log(f"压测完成，报告已写入: {json_path} & {md_path}")
    return 1 if report["crash_detected"] else 0


if __name__ == "__main__":
    sys.exit(main())
