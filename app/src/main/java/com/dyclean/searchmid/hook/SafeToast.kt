package com.dyclean.searchmid.hook

import android.os.Handler
import android.os.Looper
import android.widget.Toast
import java.util.concurrent.atomic.AtomicLong

object SafeToast {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lastToastAt = AtomicLong(0L)

    @Volatile
    private var activeToast: Toast? = null

    fun show(message: String, force: Boolean = false) {
        val ctx = HostRuntime.appContext ?: return
        if (!force && !HostRuntime.config.debugToastEnabled) return
        val now = System.currentTimeMillis()
        if (!force && now - lastToastAt.get() < 1200L) return
        lastToastAt.set(now)

        mainHandler.post {
            runCatching {
                activeToast?.cancel()
                val toast = Toast.makeText(ctx, message, Toast.LENGTH_SHORT)
                activeToast = toast
                toast.show()
            }
        }
    }
}
