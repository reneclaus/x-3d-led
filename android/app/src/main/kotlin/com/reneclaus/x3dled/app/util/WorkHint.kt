package com.reneclaus.x3dled.app.util

import android.content.Context
import android.os.Build
import android.os.PerformanceHintManager
import android.os.Process
import android.util.Log

/**
 * A performance hint session for the calling thread (DECISIONS.md G7): the thread reports how long
 * each unit of work took against [targetNs], so the system keeps it on cores fast enough to finish
 * in time instead of guessing from load. Null below Android 12 or where the system has none.
 */
class WorkHint private constructor(
    /** A [PerformanceHintManager.Session] (typed Any: the class is missing below Android 12). */
    private val session: Any
) {
    fun report(ns: Long) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || ns <= 0) return
        runCatching { (session as PerformanceHintManager.Session).reportActualWorkDuration(ns) }
    }

    fun close() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        runCatching { (session as PerformanceHintManager.Session).close() }
    }

    companion object {
        private const val TAG = "WorkHint"

        /** A session for the calling thread, or null. Call it on the thread doing the work. */
        fun forThisThread(context: Context, targetNs: Long): WorkHint? {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
            return runCatching {
                val m = context.getSystemService(PerformanceHintManager::class.java) ?: return null
                val s = m.createHintSession(intArrayOf(Process.myTid()), targetNs) ?: return null
                if (Build.VERSION.SDK_INT >= 35) s.setPreferPowerEfficiency(false)
                WorkHint(s)
            }.onFailure { Log.w(TAG, "no performance hint session", it) }.getOrNull()
        }
    }
}
