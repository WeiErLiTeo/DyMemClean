package com.dyclean.searchmid.provider

import android.net.Uri

object BridgeContract {
    const val AUTHORITY = "com.dyclean.searchmid.bridge"
    val URI: Uri = Uri.parse("content://$AUTHORITY")

    const val METHOD_GET_CONFIG = "get_config"
    const val METHOD_SET_CONFIG = "set_config"
    const val METHOD_APPEND_LOG = "append_log"
    const val METHOD_GET_LOGS = "get_logs"
    const val METHOD_CLEAR_LOGS = "clear_logs"
    const val METHOD_UPDATE_STATUS = "update_status"
    const val METHOD_GET_STATUS = "get_status"
    const val METHOD_ROOT_BG_TRIM = "root_bg_trim"

    const val KEY_CONFIG_JSON = "config_json"
    const val KEY_LOG_JSON = "log_json"
    const val KEY_LOGS_JSON = "logs_json"
    const val KEY_STATUS_JSON = "status_json"
}
