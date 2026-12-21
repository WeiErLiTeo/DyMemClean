package com.dyclean.searchmid.hook

import android.content.Context
import com.dyclean.searchmid.model.LogLevel
import de.robv.android.xposed.XposedHelpers
import org.json.JSONObject
import org.luckypray.dexkit.DexKitBridge
import java.io.File
import java.lang.reflect.Method
import java.util.zip.ZipFile

data class ResolvedTargets(
    val source: String,
    val allNativeSwitchClass: String? = null,
    val allNativeSwitchMethod: String? = null,
    val cachalotEngineClass: String? = null,
    val cachalotRenderMethod: String? = null,
    val na2LoaderClass: String? = null,
    val na2LoaderMethod: String? = null,
    val generalProcessorClass: String? = null,
    val generalProcessorMethod: String? = null,
    val fallbackAssetMethod: String? = null,
    val guessPrefetchNaClass: String? = null,
    val guessPrefetchNaMethod: String? = null,
    val guessPrefetchHostClass: String? = null,
    val guessPrefetchHostMethod: String? = null,
    val globalDowngradeClass: String? = null,
    val globalDowngradeMethod: String? = null
) {
    fun toJson(): String = JSONObject().apply {
        put("source", source)
        put("allNativeSwitchClass", allNativeSwitchClass ?: "")
        put("allNativeSwitchMethod", allNativeSwitchMethod ?: "")
        put("cachalotEngineClass", cachalotEngineClass ?: "")
        put("cachalotRenderMethod", cachalotRenderMethod ?: "")
        put("na2LoaderClass", na2LoaderClass ?: "")
        put("na2LoaderMethod", na2LoaderMethod ?: "")
        put("generalProcessorClass", generalProcessorClass ?: "")
        put("generalProcessorMethod", generalProcessorMethod ?: "")
        put("fallbackAssetMethod", fallbackAssetMethod ?: "")
        put("guessPrefetchNaClass", guessPrefetchNaClass ?: "")
        put("guessPrefetchNaMethod", guessPrefetchNaMethod ?: "")
        put("guessPrefetchHostClass", guessPrefetchHostClass ?: "")
        put("guessPrefetchHostMethod", guessPrefetchHostMethod ?: "")
        put("globalDowngradeClass", globalDowngradeClass ?: "")
        put("globalDowngradeMethod", globalDowngradeMethod ?: "")
    }.toString()

    companion object {
        private fun optStr(obj: JSONObject, key: String): String? =
            obj.optString(key, "").takeIf { it.isNotBlank() }

        fun fromJson(raw: String?): ResolvedTargets? {
            if (raw.isNullOrBlank()) return null
            return runCatching {
                val o = JSONObject(raw)
                ResolvedTargets(
                    source = o.optString("source", "缓存"),
                    allNativeSwitchClass = optStr(o, "allNativeSwitchClass"),
                    allNativeSwitchMethod = optStr(o, "allNativeSwitchMethod"),
                    cachalotEngineClass = optStr(o, "cachalotEngineClass"),
                    cachalotRenderMethod = optStr(o, "cachalotRenderMethod"),
                    na2LoaderClass = optStr(o, "na2LoaderClass"),
                    na2LoaderMethod = optStr(o, "na2LoaderMethod"),
                    generalProcessorClass = optStr(o, "generalProcessorClass"),
                    generalProcessorMethod = optStr(o, "generalProcessorMethod"),
                    fallbackAssetMethod = optStr(o, "fallbackAssetMethod"),
                    guessPrefetchNaClass = optStr(o, "guessPrefetchNaClass"),
                    guessPrefetchNaMethod = optStr(o, "guessPrefetchNaMethod"),
                    guessPrefetchHostClass = optStr(o, "guessPrefetchHostClass"),
                    guessPrefetchHostMethod = optStr(o, "guessPrefetchHostMethod"),
                    globalDowngradeClass = optStr(o, "globalDowngradeClass"),
                    globalDowngradeMethod = optStr(o, "globalDowngradeMethod")
                )
            }.getOrNull()
        }
    }
}

object TargetResolver {
    private const val CACHE_PREFS = "dyclean_dexkit_symbol_cache"
    private const val KEY_CACHE_VER = "cached_ver_key"
    private const val KEY_CACHE_TOKEN = "cached_rescan_token"
    private const val KEY_CACHE_DATA = "cached_targets_json"

    private const val DOUYIN_40_3_0_VER_CODE = 400301L
    const val CONTAINER_INTERMEDIATE_FRAGMENT =
        "com.ss.android.ugc.aweme.discover.ui.intermediate.ContainerIntermediateFragment"
    const val SEARCH_MIDDLE_CONTENT_FRAGMENT =
        "com.ss.android.ugc.aweme.discover.ui.intermediate.SearchMiddleContentFragment"

    fun hasFastTarget(context: Context, cl: ClassLoader): Boolean {
        val verCode = HostRuntime.getHostVersionCode()
        val rescanToken = HostRuntime.config.forceRescanToken
        val verKey = "${verCode}_${HostRuntime.getHostVersionName()}"
        if (verCode == DOUYIN_40_3_0_VER_CODE && rescanToken == 0L) {
            val preset = preset40301()
            if (verifyClass(cl, preset.cachalotEngineClass) && verifyClass(cl, preset.allNativeSwitchClass)) {
                return true
            }
        }
        val prefs = context.getSharedPreferences(CACHE_PREFS, Context.MODE_PRIVATE)
        val cachedVer = prefs.getString(KEY_CACHE_VER, null)
        val cachedToken = prefs.getLong(KEY_CACHE_TOKEN, -1L)
        if (cachedVer == verKey && cachedToken == rescanToken) {
            val cached = ResolvedTargets.fromJson(prefs.getString(KEY_CACHE_DATA, null))
            if (cached != null && verifyClass(cl, cached.cachalotEngineClass)) {
                return true
            }
        }
        return false
    }

    fun resolve(context: Context, cl: ClassLoader, hostApkPath: String): ResolvedTargets {
        val verCode = HostRuntime.getHostVersionCode()
        val rescanToken = HostRuntime.config.forceRescanToken
        val verKey = "${verCode}_${HostRuntime.getHostVersionName()}"

        if (verCode == DOUYIN_40_3_0_VER_CODE && rescanToken == 0L) {
            val preset = preset40301()
            if (verifyClass(cl, preset.cachalotEngineClass) && verifyClass(cl, preset.allNativeSwitchClass)) {
                HostRuntime.log(LogLevel.INFO, "RESOLVE", "命中 40.3.0 (400301) 精确预置符号，跳过 DEX 扫描")
                return preset
            }
        }

        val prefs = context.getSharedPreferences(CACHE_PREFS, Context.MODE_PRIVATE)
        val cachedVer = prefs.getString(KEY_CACHE_VER, null)
        val cachedToken = prefs.getLong(KEY_CACHE_TOKEN, -1L)
        if (cachedVer == verKey && cachedToken == rescanToken) {
            val cached = ResolvedTargets.fromJson(prefs.getString(KEY_CACHE_DATA, null))
            if (cached != null && verifyClass(cl, cached.cachalotEngineClass)) {
                HostRuntime.log(LogLevel.INFO, "RESOLVE", "命中本地特征缓存 ($verKey)")
                return cached.copy(source = "本地缓存 ($verKey)")
            }
        }

        val start = System.currentTimeMillis()
        val scanned = runDexKitScan(context, hostApkPath)
        if (scanned != null) {
            val cost = System.currentTimeMillis() - start
            val finalTargets = mergeWithStructuralFallback(cl, scanned.copy(source = "DexKit 自动扫描 (${cost}ms)"))
            prefs.edit()
                .putString(KEY_CACHE_VER, verKey)
                .putLong(KEY_CACHE_TOKEN, rescanToken)
                .putString(KEY_CACHE_DATA, finalTargets.toJson())
                .apply()
            HostRuntime.log(LogLevel.INFO, "RESOLVE", "DexKit 特征扫描完成，耗时 ${cost}ms")
            return finalTargets
        }

        val fallback = mergeWithStructuralFallback(
            cl,
            if (verCode == DOUYIN_40_3_0_VER_CODE) preset40301().copy(source = "40.3.0 兜底符号")
            else ResolvedTargets(source = "纯反射结构定位")
        )
        HostRuntime.log(LogLevel.WARN, "RESOLVE", "DexKit 不可用，已切换为${fallback.source}")
        return fallback
    }

    private fun preset40301(): ResolvedTargets = ResolvedTargets(
        source = "40.3.0 精确预置",
        allNativeSwitchClass = "X.0hHA",
        allNativeSwitchMethod = "LIZIZ",
        cachalotEngineClass = "X.0hUH",
        cachalotRenderMethod = "LJJJZ",
        na2LoaderClass = "X.0gzq",
        na2LoaderMethod = "LIZ",
        generalProcessorClass = "X.0hIb",
        generalProcessorMethod = "LIZ",
        fallbackAssetMethod = "bN",
        guessPrefetchNaClass = "X.0h7P",
        guessPrefetchNaMethod = "LJFF",
        guessPrefetchHostClass = "X.0h7L",
        guessPrefetchHostMethod = "LJIIJJI",
        globalDowngradeClass = "X.0qql",
        globalDowngradeMethod = "LIZ"
    )

    private fun verifyClass(cl: ClassLoader, name: String?): Boolean {
        if (name.isNullOrBlank()) return false
        return XposedHelpers.findClassIfExists(name, cl) != null
    }

    private fun ensureDexKitNativeLoaded(context: Context): Boolean {
        val loadedDirectly = runCatching {
            System.loadLibrary("dexkit")
            true
        }.getOrDefault(false)
        if (loadedDirectly) return true

        val apkPath = HostRuntime.modulePath
        if (apkPath.isBlank()) return false

        return runCatching {
            val outSo = File(context.codeCacheDir, "dyclean_libdexkit.so")
            ZipFile(apkPath).use { zip ->
                val entry = zip.getEntry("lib/arm64-v8a/libdexkit.so") ?: return false
                if (!outSo.exists() || outSo.length() != entry.size) {
                    zip.getInputStream(entry).use { input ->
                        outSo.outputStream().use { output -> input.copyTo(output) }
                    }
                }
            }
            System.load(outSo.absolutePath)
            true
        }.onFailure {
            HostRuntime.log(LogLevel.WARN, "RESOLVE", "提取 libdexkit.so 失败，将使用反射定位", it.message ?: "")
        }.getOrDefault(false)
    }

    private fun runDexKitScan(context: Context, hostApkPath: String): ResolvedTargets? {
        if (hostApkPath.isBlank() || !ensureDexKitNativeLoaded(context)) return null
        return runCatching {
            DexKitBridge.create(hostApkPath).use { bridge ->
                val renderMethod = bridge.findMethod {
                    matcher {
                        paramTypes(FeedModelHelper.FEED_MODEL_CLASS)
                        returnType = "void"
                        usingStrings("FeedContainerCore", "onRefreshResult, feedModel: ")
                    }
                }.firstOrNull()

                val na2Loader = bridge.findMethod {
                    matcher {
                        paramTypes("java.lang.String")
                        returnType = FeedModelHelper.FEED_MODEL_CLASS
                        usingStrings("SearchMiddleHelper", "read intermediate page config failed.")
                    }
                }.firstOrNull()

                val generalProc = bridge.findMethod {
                    matcher {
                        paramTypes(FeedModelHelper.FEED_MODEL_CLASS, "java.lang.String")
                        returnType = FeedModelHelper.FEED_MODEL_CLASS
                        usingStrings("schema", "channel", "bundle", "surl")
                    }
                }.firstOrNull()

                val fallbackAsset = bridge.findMethod {
                    searchPackages("com.ss.android.ugc.aweme.discover.ui.intermediate")
                    matcher {
                        declaredClass = CONTAINER_INTERMEDIATE_FRAGMENT
                        paramTypes("android.content.Context", "java.lang.String")
                        returnType = FeedModelHelper.FEED_MODEL_CLASS
                        usingStrings("read intermediate page config failed.")
                    }
                }.firstOrNull()

                val allNativeSwitch = bridge.findMethod {
                    matcher {
                        declaredClass = "com.ss.android.ugc.aweme.search.config.scene.DefaultStrategy"
                        returnType = "androidx.fragment.app.Fragment"
                    }
                }.firstOrNull()?.invokes?.firstOrNull { invoked ->
                    invoked.paramCount == 0 && invoked.returnTypeName == "boolean"
                }

                val guessPrefetchNa = bridge.findMethod {
                    matcher {
                        returnType = "boolean"
                        usingStrings("MidGuessSearchRequestNa", "begin result return prefetch, generation=")
                    }
                }.firstOrNull()

                val guessPrefetchHost = bridge.findMethod {
                    matcher {
                        returnType = "boolean"
                        paramCount = 4
                        usingStrings("fail")
                        addInvoke {
                            name = "isGuestMode"
                        }
                    }
                }.firstOrNull { m ->
                    m.paramTypeNames.any { it.contains("SearchIntermediateViewModel") }
                }

                val downgradeClass = bridge.findClass {
                    matcher {
                        addField {
                            type = "com.ss.android.ugc.aweme.degrade.experiment.SearchDegradeConfig"
                        }
                    }
                }.firstOrNull()
                val downgradeMethod = downgradeClass?.methods?.firstOrNull {
                    it.paramCount == 1 && it.paramTypeNames.firstOrNull() == "java.lang.String" && it.returnTypeName == "boolean"
                }

                ResolvedTargets(
                    source = "DexKit",
                    allNativeSwitchClass = allNativeSwitch?.declaredClassName,
                    allNativeSwitchMethod = allNativeSwitch?.name,
                    cachalotEngineClass = renderMethod?.declaredClassName,
                    cachalotRenderMethod = renderMethod?.name,
                    na2LoaderClass = na2Loader?.declaredClassName,
                    na2LoaderMethod = na2Loader?.name,
                    generalProcessorClass = generalProc?.declaredClassName,
                    generalProcessorMethod = generalProc?.name,
                    fallbackAssetMethod = fallbackAsset?.name,
                    guessPrefetchNaClass = guessPrefetchNa?.declaredClassName,
                    guessPrefetchNaMethod = guessPrefetchNa?.name,
                    guessPrefetchHostClass = guessPrefetchHost?.declaredClassName,
                    guessPrefetchHostMethod = guessPrefetchHost?.name,
                    globalDowngradeClass = downgradeMethod?.declaredClassName,
                    globalDowngradeMethod = downgradeMethod?.name
                )
            }
        }.onFailure {
            HostRuntime.recordError("RESOLVE", "DexKit 扫描异常", it)
        }.getOrNull()
    }

    private fun mergeWithStructuralFallback(cl: ClassLoader, base: ResolvedTargets): ResolvedTargets {
        var fallbackAssetMethod = base.fallbackAssetMethod
        if (fallbackAssetMethod.isNullOrBlank()) {
            val containerCls = XposedHelpers.findClassIfExists(CONTAINER_INTERMEDIATE_FRAGMENT, cl)
            val feedModelCls = XposedHelpers.findClassIfExists(FeedModelHelper.FEED_MODEL_CLASS, cl)
            if (containerCls != null && feedModelCls != null) {
                val found: Method? = containerCls.declaredMethods.firstOrNull { m ->
                    m.returnType == feedModelCls &&
                        m.parameterTypes.size == 2 &&
                        m.parameterTypes[0] == Context::class.java &&
                        m.parameterTypes[1] == String::class.java
                }
                fallbackAssetMethod = found?.name
            }
        }
        return base.copy(fallbackAssetMethod = fallbackAssetMethod)
    }
}
