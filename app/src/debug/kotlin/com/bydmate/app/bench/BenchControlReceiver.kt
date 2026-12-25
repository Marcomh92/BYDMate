package com.bydmate.app.bench

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import dagger.hilt.EntryPoints

/**
 * Debug-only bench control surface (W-01), declared only in `app/src/debug/AndroidManifest.xml`
 * and therefore absent from a release APK.
 *
 * Send one command with
 * `adb shell am broadcast -a com.bydmate.app.bench.CONTROL --es cmd <name>` plus the optional
 * extras [BenchControl] documents for that command. Every command logs at least one line tagged
 * [TAG] that starts with `BENCH `, so the lab script can poll `logcat -s BenchControl`.
 */
class BenchControlReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_CONTROL) return
        val command = intent.getStringExtra(EXTRA_COMMAND)?.trim().orEmpty()
        if (command == CMD_BENCH_ARM || command == CMD_BENCH_DISARM) {
            val armed = command == CMD_BENCH_ARM
            BenchMode.setArmed(context.applicationContext, armed)
            Log.i(TAG, "BENCH armed=$armed (takes effect at the next app start)")
            return
        }
        val entryPoint = try {
            EntryPoints.get(context.applicationContext, BenchEntryPoint::class.java)
        } catch (error: RuntimeException) {
            Log.w(TAG, "BENCH error hilt-unavailable ${error.javaClass.simpleName}")
            return
        }
        BenchControl(entryPoint).execute(command, intent)
    }

    companion object {
        private const val CMD_BENCH_ARM = "bench-arm"
        private const val CMD_BENCH_DISARM = "bench-disarm"

        /** Broadcast action that carries one bench command. */
        const val ACTION_CONTROL = "com.bydmate.app.bench.CONTROL"

        /** Logcat tag of every bench line. */
        const val TAG = "BenchControl"

        /** Intent extra naming the command. */
        const val EXTRA_COMMAND = "cmd"
    }
}
