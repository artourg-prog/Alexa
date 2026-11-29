package com.tailorshop.counter

import android.app.Application
import android.app.Activity
import android.os.Bundle
import android.os.SystemClock
import com.tailoring24.diagnostics.OperationTrace

/** Same app and screens; bounded local diagnostic journal shared by foreground and queue jobs. */
class SofiaApp : Application() {
    private var lastReview = 0L
    override fun onCreate() {
        super.onCreate()
        OperationTrace.init(this)
        WifiDiagnostics.resume(this)
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStopped(a: Activity) {
                val now = SystemClock.elapsedRealtime()
                if (lastReview == 0L || now - lastReview >= 300_000) {
                    lastReview = now
                    OperationTrace.report { }
                }
            }
            override fun onActivityCreated(a: Activity, b: Bundle?) { }
            override fun onActivityStarted(a: Activity) { }
            override fun onActivityResumed(a: Activity) { WifiDiagnostics.foreground=true }
            override fun onActivityPaused(a: Activity) { WifiDiagnostics.foreground=false }
            override fun onActivitySaveInstanceState(a: Activity, b: Bundle) { }
            override fun onActivityDestroyed(a: Activity) { }
        })
    }
}
