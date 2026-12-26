package com.dyclean.searchmid.root

import android.content.Context
import androidx.compose.runtime.Immutable
import com.dyclean.searchmid.model.LogEntry
import com.dyclean.searchmid.model.LogLevel
import com.dyclean.searchmid.provider.ModuleRepository
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

@Immutable
data class RootTelemetrySnapshot(
    val checked: Boolean = false,
    val rootGranted: Boolean = false,
    val kernelVersion: String = "",
    val douyinPid: Int = 0,
    val pssMb: Int = 0,
    val privateDirtyMb: Int = 0,
    val swapPssMb: Int = 0,
    val javaHeapMb: Int = 0,
    val nativeHeapMb: Int = 0,
    val viewsCount: Int = 0,
    val activitiesCount: Int = 0,
    val auxProcessCount: Int = 0,
    val auxProcessPssMb: Int = 0,
    val auxProcessSummary: String = "",
    val lastActionSummary: String = "",
    val updatedAt: Long = 0L
)

data class RootTrimOutcome(
    val success: Boolean,
    val message: String,
    val beforeTotalMb: Int = 0,
    val afterTotalMb: Int = 0,
    val deltaMb: Int = 0,
    val killedAuxCount: Int = 0
)

/**
 * Root 辅助协同引擎（v6.8.0）：
 * 严格只在 DySearchClean 本体进程（com.dyclean.searchmid）内执行 su，绝不在抖音进程内调用 su，零风控风险。
 * 职责：
 * 1. 读取抖音真实内核账本（/proc/<pid>/smaps_rollup + dumpsys meminfo + 寄生子进程占用）；
 * 2. 退后台或手动触发时：下发官方 am send-trim-memory COMPLETE + 精准清理抖音寄生子进程（严禁触碰主进程）；
 * 3. 一键放行 ColorOS / Oplus 对 BridgeContentProvider 的后台拦截；
 * 4. 一键安全重启抖音生效。
 */
object RootAssistEngine {
    private const val DOUYIN_PKG = "com.ss.android.ugc.aweme"
    private const val MODULE_PKG = "com.dyclean.searchmid"
    private const val AUTO_TRIM_COOLDOWN_MS = 60_000L
    private const val CMD_TIMEOUT_SECONDS = 8L

    private val trimInFlight = AtomicBoolean(false)
    private val lastAutoTrimAtMs = AtomicLong(0L)

    @Volatile
    private var lastActionMessage: String = ""

    private data class ShellResult(
        val exitCode: Int,
        val stdout: String
    )

    private fun resolveSuBinary(): String {
        val candidates = arrayOf("/system/bin/su", "/sbin/su", "/system/xbin/su", "/debug_ramdisk/su")
        for (p in candidates) {
            if (java.io.File(p).canExecute()) return p
        }
        return "su"
    }

    private fun runRootCommand(script: String, timeoutSec: Long = CMD_TIMEOUT_SECONDS): ShellResult {
        return runCatching {
            // 用内核侧 timeout -k 1 托管子 shell，并经 stdin 传入脚本，避免命令行里包含包名被误匹配，
            // 同时彻底杜绝 Java 侧 destroyForcibly 只杀 su 壳而遗留孤儿 root sh/tr 进程。
            val innerTimeout = timeoutSec.coerceAtLeast(2L)
            val proc = ProcessBuilder(
                resolveSuBinary(),
                "-c",
                "timeout -k 1 $innerTimeout /system/bin/sh"
            )
                .redirectErrorStream(true)
                .start()

            runCatching {
                proc.outputStream.bufferedWriter().use { bw ->
                    bw.write(script)
                    bw.write("\nexit\n")
                    bw.flush()
                }
            }

            val out = StringBuilder()
            val readerThread = Thread {
                runCatching {
                    BufferedReader(InputStreamReader(proc.inputStream)).use { br ->
                        var line: String?
                        while (br.readLine().also { line = it } != null) {
                            out.append(line).append('\n')
                        }
                    }
                }
            }.apply { isDaemon = true; start() }

            val finished = proc.waitFor(innerTimeout + 2L, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                return ShellResult(-1, "TIMEOUT")
            }
            readerThread.join(1000L)
            ShellResult(proc.exitValue(), out.toString())
        }.getOrElse { err ->
            ShellResult(-1, err.message ?: "EXEC_ERROR")
        }
    }

    /**
     * 一次 su 调用批量采集：Root 授权状态、内核版本、抖音主进程 smaps_rollup、meminfo 摘要与所有寄生子进程。
     */
    fun probeTelemetry(): RootTelemetrySnapshot {
        val script = """
            ID_OUT=${'$'}(id -u 2>/dev/null || echo -1)
            echo "UID=${'$'}ID_OUT"
            echo "KERNEL=${'$'}(uname -r 2>/dev/null)"
            MAIN_PID=""
            AUX_CNT=0
            AUX_PSS_KB=0
            AUX_NAMES=""
            while read -r pid cmd; do
              [ -n "${'$'}pid" ] || continue
              case "${'$'}cmd" in
                ${DOUYIN_PKG})
                  MAIN_PID="${'$'}pid"
                  ;;
                ${DOUYIN_PKG}:*)
                  AUX_CNT=${'$'}((AUX_CNT + 1))
                  apss=${'$'}(timeout 1 grep -m1 '^Pss:' "/proc/${'$'}pid/smaps_rollup" 2>/dev/null | awk '{print ${'$'}2}')
                  AUX_PSS_KB=${'$'}((AUX_PSS_KB + ${'$'}{apss:-0}))
                  short=${'$'}{cmd#${DOUYIN_PKG}}
                  if [ -z "${'$'}AUX_NAMES" ]; then AUX_NAMES="${'$'}short"; else AUX_NAMES="${'$'}AUX_NAMES,${'$'}short"; fi
                  ;;
              esac
            done <<EOF_PS
${'$'}(timeout 2 ps -A -o PID,ARGS 2>/dev/null | awk '${'$'}2 == "${DOUYIN_PKG}" || index(${'$'}2, "${DOUYIN_PKG}:") == 1 {print ${'$'}1, ${'$'}2}')
EOF_PS
            echo "MAIN_PID=${'$'}{MAIN_PID:-0}"
            echo "AUX_CNT=${'$'}AUX_CNT"
            echo "AUX_PSS_KB=${'$'}AUX_PSS_KB"
            echo "AUX_NAMES=${'$'}AUX_NAMES"
            if [ -n "${'$'}MAIN_PID" ] && [ -r "/proc/${'$'}MAIN_PID/smaps_rollup" ]; then
              grep -E '^(Pss|Private_Dirty|SwapPss):' "/proc/${'$'}MAIN_PID/smaps_rollup" 2>/dev/null
              dumpsys meminfo "${'$'}MAIN_PID" 2>/dev/null | grep -E 'Native Heap|Dalvik Heap|Views:|Activities:' | head -n 10
            fi
        """.trimIndent()

        val res = runRootCommand(script)
        if (res.exitCode != 0 && !res.stdout.contains("UID=0")) {
            return RootTelemetrySnapshot(
                checked = true,
                rootGranted = false,
                lastActionSummary = lastActionMessage,
                updatedAt = System.currentTimeMillis()
            )
        }

        var uidZero = false
        var kernel = ""
        var mainPid = 0
        var pssKb = 0L
        var pdKb = 0L
        var swapKb = 0L
        var javaKb = 0L
        var nativeKb = 0L
        var views = 0
        var activities = 0
        var auxCount = 0
        var auxPssKb = 0L
        var auxNames = ""

        res.stdout.lineSequence().forEach { rawLine ->
            val line = rawLine.trim()
            when {
                line == "UID=0" -> uidZero = true
                line.startsWith("KERNEL=") -> kernel = line.removePrefix("KERNEL=").trim()
                line.startsWith("MAIN_PID=") -> mainPid = line.removePrefix("MAIN_PID=").toIntOrNull() ?: 0
                line.startsWith("AUX_CNT=") -> auxCount = line.removePrefix("AUX_CNT=").toIntOrNull() ?: 0
                line.startsWith("AUX_PSS_KB=") -> auxPssKb = line.removePrefix("AUX_PSS_KB=").toLongOrNull() ?: 0L
                line.startsWith("AUX_NAMES=") -> auxNames = line.removePrefix("AUX_NAMES=").trim()
                line.startsWith("Pss:") -> pssKb = parseFirstNumber(line.removePrefix("Pss:"))
                line.startsWith("Private_Dirty:") -> pdKb = parseFirstNumber(line.removePrefix("Private_Dirty:"))
                line.startsWith("SwapPss:") -> swapKb = parseFirstNumber(line.removePrefix("SwapPss:"))
                line.startsWith("Native Heap") && nativeKb == 0L -> nativeKb = parseFirstNumber(line.removePrefix("Native Heap"))
                line.startsWith("Dalvik Heap") && javaKb == 0L -> javaKb = parseFirstNumber(line.removePrefix("Dalvik Heap"))
                line.startsWith("Views:") -> views = parseFirstNumber(line.removePrefix("Views:")).toInt()
                line.contains("Activities:") -> {
                    val idx = line.indexOf("Activities:")
                    if (idx >= 0) {
                        activities = parseFirstNumber(line.substring(idx + "Activities:".length)).toInt()
                    }
                }
            }
        }

        return RootTelemetrySnapshot(
            checked = true,
            rootGranted = uidZero,
            kernelVersion = kernel,
            douyinPid = mainPid,
            pssMb = (pssKb / 1024L).toInt(),
            privateDirtyMb = (pdKb / 1024L).toInt(),
            swapPssMb = (swapKb / 1024L).toInt(),
            javaHeapMb = (javaKb / 1024L).toInt(),
            nativeHeapMb = (nativeKb / 1024L).toInt(),
            viewsCount = views,
            activitiesCount = activities,
            auxProcessCount = auxCount,
            auxProcessPssMb = (auxPssKb / 1024L).toInt(),
            auxProcessSummary = auxNames,
            lastActionSummary = lastActionMessage,
            updatedAt = System.currentTimeMillis()
        )
    }

    /**
     * Root 协同内存回收：
     * 1. 先检测退后台音频（DBgPlayService / media_session PLAYING / 活跃 AudioTrack），若活跃则直接跳过 COMPLETE 与子进程清理；
     * 2. 下发系统 am send-trim-memory COMPLETE；
     * 3. 仅对确认白名单无用后台后缀（:diskclean / :bm / :smp / :push / :pushservice）做精准兜底清理，严禁无差别 kill -9 :*；
     * 4. 对比前后真实 Private_Dirty + SwapPss 净降并记录模块日志。
     */
    fun executeAssistTrim(
        ctx: Context,
        reason: String,
        bypassCooldown: Boolean = false
    ): RootTrimOutcome {
        val now = System.currentTimeMillis()
        if (!bypassCooldown && now - lastAutoTrimAtMs.get() < AUTO_TRIM_COOLDOWN_MS) {
            return RootTrimOutcome(false, "Root 协同回收冷却中")
        }
        if (!trimInFlight.compareAndSet(false, true)) {
            return RootTrimOutcome(false, "Root 协同回收执行中")
        }
        return try {
            val before = probeTelemetry()
            if (!before.rootGranted) {
                return RootTrimOutcome(false, "未获得 Root 授权，请在 Magisk/KernelSU 放行")
            }
            if (before.douyinPid <= 0) {
                return RootTrimOutcome(false, "抖音当前未运行")
            }

            // 退后台听声门控：检测到 DBgPlayService 或活跃媒体播放时立即跳过 COMPLETE 与子进程清理
            val audioCheckScript = """
                BG_AUDIO=0
                if timeout 2 dumpsys activity services ${DOUYIN_PKG} 2>/dev/null | grep -q "DBgPlayService"; then
                  BG_AUDIO=1
                elif timeout 2 dumpsys media_session 2>/dev/null | grep -A 8 "${DOUYIN_PKG}" | grep -Eq "state=PlaybackState \{state=3|state=PLAYING"; then
                  BG_AUDIO=1
                elif timeout 2 dumpsys audio 2>/dev/null | grep -i "${DOUYIN_PKG}" | grep -Eq "state:started|PLAYER_STATE_STARTED"; then
                  BG_AUDIO=1
                fi
                echo "BG_AUDIO=${'$'}BG_AUDIO"
            """.trimIndent()
            val audioRes = runRootCommand(audioCheckScript, timeoutSec = 5L)
            val bgAudioActive = audioRes.stdout.lineSequence()
                .any { it.trim() == "BG_AUDIO=1" }
            if (bgAudioActive) {
                val skipMsg = "检测到后台音频播放活跃，已跳过 am send-trim-memory COMPLETE 与子进程清理"
                lastActionMessage = skipMsg
                return RootTrimOutcome(
                    success = true,
                    message = skipMsg,
                    beforeTotalMb = before.privateDirtyMb + before.swapPssMb + before.auxProcessPssMb,
                    afterTotalMb = before.privateDirtyMb + before.swapPssMb + before.auxProcessPssMb,
                    deltaMb = 0,
                    killedAuxCount = 0
                )
            }

            val beforeTotalMb = before.privateDirtyMb + before.swapPssMb + before.auxProcessPssMb

            val trimScript = """
                am send-trim-memory ${DOUYIN_PKG} COMPLETE 2>/dev/null || true
                KILLED=0
                while read -r pid cmd; do
                  [ -n "${'$'}pid" ] || continue
                  case "${'$'}cmd" in
                    ${DOUYIN_PKG}:diskclean|${DOUYIN_PKG}:bm|${DOUYIN_PKG}:smp|${DOUYIN_PKG}:push|${DOUYIN_PKG}:pushservice)
                      kill -9 "${'$'}pid" 2>/dev/null && KILLED=${'$'}((KILLED + 1))
                      ;;
                  esac
                done <<EOF_AUX
${'$'}(timeout 2 ps -A -o PID,ARGS 2>/dev/null | awk 'index(${'$'}2, "${DOUYIN_PKG}:") == 1 {print ${'$'}1, ${'$'}2}')
EOF_AUX
                echo "KILLED_AUX=${'$'}KILLED"
                sleep 1
            """.trimIndent()

            val execRes = runRootCommand(trimScript, timeoutSec = 10L)
            val killedAux = execRes.stdout.lineSequence()
                .firstOrNull { it.trim().startsWith("KILLED_AUX=") }
                ?.trim()
                ?.removePrefix("KILLED_AUX=")
                ?.toIntOrNull() ?: 0

            val after = probeTelemetry()
            val afterTotalMb = after.privateDirtyMb + after.swapPssMb + after.auxProcessPssMb
            val deltaMb = (beforeTotalMb - afterTotalMb).coerceAtLeast(0)

            lastAutoTrimAtMs.set(System.currentTimeMillis())
            val summary = "真实净降 ${deltaMb}MB (${beforeTotalMb}→${afterTotalMb}MB) | 清理白名单后台子进程 ${killedAux} 个"
            lastActionMessage = summary

            runCatching {
                val entry = LogEntry(
                    timestamp = System.currentTimeMillis(),
                    level = LogLevel.HIT,
                    tag = "ROOT",
                    summary = "Root 协同回收完成 ($reason)",
                    detail = "$summary | PSS=${after.pssMb}MB | Dirty=${after.privateDirtyMb}MB | ZRAM=${after.swapPssMb}MB"
                )
                ModuleRepository.appendLogJson(ctx, entry.toJsonObject().toString())
            }

            RootTrimOutcome(
                success = true,
                message = summary,
                beforeTotalMb = beforeTotalMb,
                afterTotalMb = afterTotalMb,
                deltaMb = deltaMb,
                killedAuxCount = killedAux
            )
        } finally {
            trimInFlight.set(false)
        }
    }

    /**
     * 用 Root 一键放行 ColorOS / Oplus 对模块 BridgeContentProvider 的后台拦截，
     * 解决抖音与 DySearchClean 本体断联问题。
     */
    fun whitelistBridgeForSystem(ctx: Context): Boolean {
        val script = """
            dumpsys deviceidle whitelist +${MODULE_PKG} >/dev/null 2>&1 || true
            cmd appops set ${MODULE_PKG} RUN_IN_BACKGROUND allow >/dev/null 2>&1 || true
            cmd appops set ${MODULE_PKG} RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1 || true
            cmd appops set ${MODULE_PKG} START_FOREGROUND allow >/dev/null 2>&1 || true
            echo "WHITELIST_OK"
        """.trimIndent()
        val res = runRootCommand(script)
        val ok = res.stdout.contains("WHITELIST_OK")
        if (ok) {
            lastActionMessage = "已放行系统后台桥接白名单"
            runCatching {
                ModuleRepository.appendLogJson(
                    ctx,
                    LogEntry(
                        timestamp = System.currentTimeMillis(),
                        level = LogLevel.INFO,
                        tag = "ROOT",
                        summary = "系统后台桥接白名单已放行",
                        detail = "deviceidle + appops(RUN_IN_BACKGROUND/RUN_ANY_IN_BACKGROUND) 已放行 $MODULE_PKG"
                    ).toJsonObject().toString()
                )
            }
        }
        return ok
    }

    /**
     * 一键安全重启抖音（改配置后立即生效）。
     */
    fun restartDouyin(): Boolean {
        val script = """
            am force-stop ${DOUYIN_PKG}
            sleep 0.5
            monkey -p ${DOUYIN_PKG} -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1
            echo "RESTART_OK"
        """.trimIndent()
        val res = runRootCommand(script)
        val ok = res.stdout.contains("RESTART_OK")
        if (ok) {
            lastActionMessage = "已安全重启抖音"
        }
        return ok
    }

    private fun parseFirstNumber(text: String): Long {
        var num = 0L
        var started = false
        for (c in text) {
            if (c in '0'..'9') {
                num = num * 10L + (c - '0')
                started = true
            } else if (started) {
                break
            }
        }
        return num
    }
}
