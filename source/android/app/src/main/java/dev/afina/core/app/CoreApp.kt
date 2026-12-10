package dev.afina.core.app

import android.app.Application
import dev.afina.core.i18n.AppLanguage

class CoreApp : Application() {
    companion object {
        lateinit var runtime: AssistantRuntime
            private set
    }

    override fun onCreate() {
        super.onCreate()
        runtime = AssistantRuntime(this)
        AppLanguage.init(runtime.store.getSetting("ui_language"))
    }
}
