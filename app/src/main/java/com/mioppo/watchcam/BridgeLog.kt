package com.mioppo.watchcam

import android.util.Log
import io.github.libxposed.api.XposedModule

object BridgeLog {
    private const val DEBUG = false

    @Volatile
    var module: XposedModule? = null

    fun d(tag: String, msg: String) {
        if (!DEBUG) return
        val m = module
        if (m != null) {
            m.log(Log.DEBUG, tag, msg)
        } else {
            Log.d(tag, msg)
        }
    }

    fun i(tag: String, msg: String) {
        val m = module
        if (m != null) {
            m.log(Log.INFO, tag, msg)
        } else {
            Log.i(tag, msg)
        }
    }

    fun e(tag: String, msg: String, tr: Throwable? = null) {
        val m = module
        if (m != null) {
            if (tr != null) m.log(Log.ERROR, tag, msg, tr) else m.log(Log.ERROR, tag, msg)
        } else {
            if (tr != null) Log.e(tag, msg, tr) else Log.e(tag, msg)
        }
    }
}
