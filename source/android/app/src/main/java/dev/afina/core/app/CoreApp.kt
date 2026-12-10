package dev.afina.core.app

import android.app.Application

class CoreApp : Application() {
    companion object {
        lateinit var runtime: AssistantRuntime
            private set
    }

    override fun onCreate() {
        super.onCreate()
        runtime = AssistantRuntime(this)
    }
}
