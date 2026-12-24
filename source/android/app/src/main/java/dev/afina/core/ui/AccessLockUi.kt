package dev.afina.core.ui

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import android.widget.Toast
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import dev.afina.core.app.AssistantRuntime

/**
 * Invisible input blocker plus a compact unlock card. The clock and cached
 * widgets remain visible, but no dashboard control can be used while locked.
 */
@Composable
fun AccessLockOverlay(runtime: AssistantRuntime, modifier: Modifier = Modifier, opaque: Boolean = false) {
    val context = LocalContext.current
    val activity = context.findFragmentActivity()
    Box(
        modifier
            .fillMaxSize()
            .then(if (opaque) Modifier.background(Color.Black) else Modifier),
    ) {
        Box(
            Modifier
                .fillMaxSize()
                // Consume every pointer event, including drags, before children.
                .pointerInput(Unit) {
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            event.changes.forEach { it.consume() }
                        }
                    }
                },
        )
        Column(
            Modifier
                .align(Alignment.BottomCenter)
                .padding(20.dp)
                .widthIn(max = 420.dp)
                .background(Color.Black.copy(alpha = 0.92f), RoundedCornerShape(12.dp))
                .border(1.dp, Color(0xFF2A2A2A), RoundedCornerShape(12.dp))
                .padding(horizontal = 20.dp, vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(Icons.Default.Lock, contentDescription = null, tint = Color(0xFFC9A45E), modifier = Modifier.size(22.dp))
            Text("Афина заблокирована", color = Color(0xFFB0BDB4), style = androidx.compose.material3.MaterialTheme.typography.titleMedium)
            Text(
                "Команды и микрофон отключены. Часы остаются на экране.",
                color = Color(0xFF8FA69B),
                style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
            )
            Spacer(Modifier.size(4.dp))
            Button(onClick = {
                if (activity == null) {
                    Toast.makeText(context, "Не удалось открыть подтверждение", Toast.LENGTH_SHORT).show()
                } else {
                    promptUnlock(activity, runtime)
                }
            }) {
                Text("Разблокировать")
            }
        }
    }
}

fun promptUnlock(activity: FragmentActivity, runtime: AssistantRuntime) {
    val manager = BiometricManager.from(activity)
    val allowed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        BiometricManager.Authenticators.BIOMETRIC_WEAK or BiometricManager.Authenticators.DEVICE_CREDENTIAL
    } else {
        BiometricManager.Authenticators.BIOMETRIC_WEAK
    }
    var can = manager.canAuthenticate(allowed)
    if (can != BiometricManager.BIOMETRIC_SUCCESS && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        // A device with a PIN but no enrolled biometric still has a valid
        // credential fallback.
        can = manager.canAuthenticate(BiometricManager.Authenticators.DEVICE_CREDENTIAL)
    }
    if (can != BiometricManager.BIOMETRIC_SUCCESS) {
        // Android 17 devices without an enrolled biometric (or with a
        // vendor-specific BiometricPrompt limitation) still have a secure
        // lock-screen PIN. ConfirmDeviceCredential is the reliable fallback.
        val keyguard = activity.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        val intent = keyguard?.createConfirmDeviceCredentialIntent(
            "Разблокировать Афину",
            "Введите PIN или графический ключ телефона",
        )
        if (intent != null) {
            @Suppress("DEPRECATION")
            activity.startActivityForResult(intent, ACCESS_UNLOCK_REQUEST)
        } else {
            Toast.makeText(
                activity,
                "Настройте PIN, графический ключ или отпечаток телефона",
                Toast.LENGTH_LONG,
            ).show()
        }
        return
    }
    val callback = object : BiometricPrompt.AuthenticationCallback() {
        override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
            runtime.setAccessLocked(false, "biometric")
            activity.syncWake()
        }

        override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
            if (errorCode != BiometricPrompt.ERROR_NEGATIVE_BUTTON &&
                errorCode != BiometricPrompt.ERROR_USER_CANCELED &&
                errorCode != BiometricPrompt.ERROR_CANCELED
            ) {
                Toast.makeText(activity, errString, Toast.LENGTH_SHORT).show()
            }
        }
    }
    val prompt = BiometricPrompt(activity, ContextCompat.getMainExecutor(activity), callback)
    val info = BiometricPrompt.PromptInfo.Builder()
        .setTitle("Разблокировать Афину")
        .setSubtitle("Подтвердите личность, чтобы включить команды")
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        info.setAllowedAuthenticators(allowed)
    } else {
        @Suppress("DEPRECATION")
        info.setDeviceCredentialAllowed(true)
    }
    prompt.authenticate(info.build())
}

private tailrec fun Context.findFragmentActivity(): FragmentActivity? = when (this) {
    is FragmentActivity -> this
    is ContextWrapper -> baseContext.findFragmentActivity()
    else -> null
}

const val ACCESS_UNLOCK_REQUEST = 7301
