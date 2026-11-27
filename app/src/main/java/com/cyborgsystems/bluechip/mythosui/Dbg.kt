package com.cyborgsystems.bluechip.mythosui

import android.util.Log

/**
 * Connection events and disconnect reasons: adb logcat -s MythosUI (debug builds only).
 * The message is a lambda, so in release builds not even its text is built or kept.
 */
object Dbg {
    inline fun i(msg: () -> String) { if (BuildConfig.DEBUG) Log.i("MythosUI", msg()) }
}
