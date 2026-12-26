package com.dyclean.searchmid.provider

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import com.dyclean.searchmid.root.RootAssistEngine

class BridgeContentProvider : ContentProvider() {
    companion object {
        const val METHOD_BATCH_SYNC = "batch_sync"
        const val KEY_BATCH_LOGS_JSON = "batch_logs_json"
    }

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val ctx = context ?: return Bundle.EMPTY
        val result = Bundle()
        when (method) {
            BridgeContract.METHOD_GET_CONFIG -> {
                result.putString(BridgeContract.KEY_CONFIG_JSON, ModuleRepository.loadConfig(ctx).toJson())
            }

            BridgeContract.METHOD_SET_CONFIG -> {
                val json = extras?.getString(BridgeContract.KEY_CONFIG_JSON) ?: arg
                if (!json.isNullOrBlank()) {
                    ModuleRepository.saveConfigJson(ctx, json)
                }
            }

            BridgeContract.METHOD_APPEND_LOG -> {
                val json = extras?.getString(BridgeContract.KEY_LOG_JSON) ?: arg
                if (!json.isNullOrBlank()) {
                    ModuleRepository.appendLogJson(ctx, json)
                }
            }

            METHOD_BATCH_SYNC -> {
                val cfgJson = extras?.getString(BridgeContract.KEY_CONFIG_JSON)
                if (!cfgJson.isNullOrBlank()) {
                    ModuleRepository.saveConfigJson(ctx, cfgJson)
                }
                val statusJson = extras?.getString(BridgeContract.KEY_STATUS_JSON)
                if (!statusJson.isNullOrBlank()) {
                    ModuleRepository.saveStatusJson(ctx, statusJson)
                }
                val logsJson = extras?.getString(KEY_BATCH_LOGS_JSON)
                if (!logsJson.isNullOrBlank()) {
                    ModuleRepository.appendLogsBatch(ctx, logsJson)
                }
                // 单次 IPC 顺带返回服务端最新配置供宿主 LWW 合并
                result.putString(BridgeContract.KEY_CONFIG_JSON, ModuleRepository.loadConfig(ctx).toJson())
            }

            BridgeContract.METHOD_GET_LOGS -> {
                result.putString(BridgeContract.KEY_LOGS_JSON, ModuleRepository.readLogsAsJsonArrayString(ctx))
            }

            BridgeContract.METHOD_CLEAR_LOGS -> {
                ModuleRepository.clearLogs(ctx)
            }

            BridgeContract.METHOD_UPDATE_STATUS -> {
                val json = extras?.getString(BridgeContract.KEY_STATUS_JSON) ?: arg
                if (!json.isNullOrBlank()) {
                    ModuleRepository.saveStatusJson(ctx, json)
                }
            }

            BridgeContract.METHOD_GET_STATUS -> {
                result.putString(BridgeContract.KEY_STATUS_JSON, ModuleRepository.loadStatus(ctx).toJson())
            }

            BridgeContract.METHOD_ROOT_BG_TRIM -> {
                val appCtx = ctx.applicationContext ?: ctx
                val reason = arg?.takeIf { it.isNotBlank() } ?: "退后台协同"
                if (ModuleRepository.loadConfig(appCtx).rootAssistEnabled) {
                    Thread({
                        runCatching {
                            RootAssistEngine.executeAssistTrim(appCtx, reason, bypassCooldown = false)
                        }
                    }, "DyClean-RootBgTrim").apply { isDaemon = true }.start()
                    result.putBoolean("scheduled", true)
                }
            }
        }
        return result
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
