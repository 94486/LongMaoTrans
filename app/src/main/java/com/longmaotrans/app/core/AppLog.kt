package com.longmaotrans.app.core

import android.content.Context
import android.util.Log
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object AppLog {
    private const val TAG = "LongMaoTrans"
    private const val MAX_LOG_BYTES = 512L * 1024L

    private var logFile: File? = null
    private var crashFile: File? = null

    fun init(context: Context) {
        logFile = File(context.filesDir, "app.log")
        crashFile = File(context.filesDir, "crash_last.txt")
    }

    fun i(msg: String) {
        Log.i(TAG, msg)
        append("I", msg)
    }

    fun w(msg: String) {
        Log.w(TAG, msg)
        append("W", msg)
    }

    fun e(msg: String, t: Throwable? = null) {
        Log.e(TAG, msg, t)
        append("E", msg + (t?.let { " | " + it.message } ?: ""))
    }

    @Synchronized
    private fun append(level: String, msg: String) {
        val f = logFile ?: return
        try {
            if (f.length() > MAX_LOG_BYTES) f.delete()
            val ts = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
            f.appendText("$ts $level $msg\n")
        } catch (_: Throwable) {
        }
    }

    fun installCrashHandler(context: Context) {
        init(context)
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val sw = StringWriter()
                throwable.printStackTrace(PrintWriter(sw))
                val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
                val body = "time=$ts\nthread=${thread.name}\n${throwable.javaClass.name}: ${throwable.message}\n$sw"
                crashFile?.let { cf ->
                    try {
                        cf.writeText(body)
                    } catch (_: Throwable) {
                    }
                }
                append("F", "Uncaught in ${thread.name}\n$sw")
            } catch (_: Throwable) {
            }
            prev?.uncaughtException(thread, throwable)
        }
    }
}
