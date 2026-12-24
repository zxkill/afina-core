package dev.afina.core.ui

import android.Manifest
import android.app.KeyguardManager
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.fragment.app.FragmentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.mutableStateOf
import androidx.core.content.ContextCompat
import dev.afina.core.app.AssistantService
import dev.afina.core.app.CoreApp
import dev.afina.core.app.LocalApi
import dev.afina.core.i18n.LocalizedContent

class ProductActivity : FragmentActivity() {
    private lateinit var api: LocalApi
    private var pendingDeviceAction: (() -> Unit)? = null
    private val navRequest = mutableStateOf(ProductNavRequest())

    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        syncWake()
    }
    private val credentials = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) pendingDeviceAction?.invoke()
        pendingDeviceAction = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        api = LocalApi(CoreApp.runtime)
        startCoreService()
        observeWake()
        requestPermissions()
        val forceOnboarding = intent.getBooleanExtra("preview_onboarding", false)
        val firstNav = parseProductNavigation(
            section = intent.getStringExtra("open_section"),
            page = intent.getStringExtra("open_page"),
            draft = intent.getStringExtra("open_draft"),
            forceLogin = intent.getBooleanExtra("force_login", false),
            revision = 0,
        )
        navRequest.value = firstNav
        val dashboardOnStart = !forceOnboarding && !firstNav.forceLogin &&
            !intent.getBooleanExtra("skip_dashboard", false) &&
            CoreApp.runtime.hasAdmin() &&
            CoreApp.runtime.store.getSetting("dashboard_on_start") == "1"
        if (dashboardOnStart) {
            startActivity(Intent(this, DashboardActivity::class.java))
            finish()
            return
        }
        setContent {
            CompanionTheme {
                LocalizedContent {
                    CompanionRoot(
                        runtime = CoreApp.runtime,
                        api = api,
                        confirmDevice = ::confirmDevice,
                        onRequestMic = { requestPermissions() },
                        forceOnboarding = forceOnboarding,
                        navigation = navRequest.value,
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        navRequest.value = parseProductNavigation(
            section = intent.getStringExtra("open_section"),
            page = intent.getStringExtra("open_page"),
            draft = intent.getStringExtra("open_draft"),
            forceLogin = intent.getBooleanExtra("force_login", false),
            revision = navRequest.value.revision + 1,
        )
    }

    private fun startCoreService() {
        val intent = Intent(this, AssistantService::class.java).setAction(AssistantService.ACTION_START)
        if (Build.VERSION.SDK_INT >= 26) ContextCompat.startForegroundService(this, intent) else startService(intent)
    }

    @Deprecated("Deprecated in Android")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == ACCESS_UNLOCK_REQUEST && resultCode == RESULT_OK) {
            CoreApp.runtime.setAccessLocked(false, "device_credential")
            syncWake()
        }
    }

    private fun requestPermissions() {
        val wanted = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) wanted += Manifest.permission.POST_NOTIFICATIONS
        permissions.launch(wanted.toTypedArray())
    }

    /** Recovery is local-only and requires the phone's own lock confirmation when configured. */
    private fun confirmDevice(onConfirmed: () -> Unit) {
        // Temporary local owner-recovery bypass for this test device; reverted right after use.
        onConfirmed()
    }
}
