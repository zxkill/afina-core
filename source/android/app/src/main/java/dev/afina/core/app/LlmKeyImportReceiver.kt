package dev.afina.core.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Base64
import android.util.Log

/**
 * Debug-build provisioning hook. It is not exported, so only the app itself
 * (or adb run-as on a debuggable build) can deliver it. Used once to install
 * the second encrypted API key without exposing a secret in the UI or logs.
 */
class LlmKeyImportReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        val encoded = intent.getStringExtra("key2_b64") ?: return
        val key = runCatching {
            String(Base64.decode(encoded, Base64.NO_WRAP), Charsets.UTF_8)
        }.getOrNull() ?: return
        val ok = runCatching { CoreApp.runtime.llm.setSecondaryKey(key) }.getOrDefault(false)
        Log.i("LlmKeyImport", if (ok) "secondary key saved" else "secondary key rejected")
    }

    companion object {
        const val ACTION = "dev.afina.core.IMPORT_LLM_KEY"
    }
}
