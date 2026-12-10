package dev.afina.core.security

import dev.afina.core.model.AuthLevel
import dev.afina.core.model.AuthenticatedPrincipal
import dev.afina.core.model.IdentityStatus
import dev.afina.core.model.Role
import dev.afina.core.storage.CoreStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale

data class LoginResult(
    val sessionId: String,
    val token: String,
    val expiresAt: Long,
    val userId: String,
    val role: Role,
    val authLevel: AuthLevel,
)

data class DeviceRegistration(val deviceId: String, val token: String, val expiresAt: Long)

/** A short, one-time code shown on the server for pairing a new client. */
data class PairingCode(val code: String, val expiresAt: Long)

/**
 * Device and user authentication. Device tokens identify a transport endpoint;
 * only a PIN-authenticated user token carries USER assurance. A short-lived
 * STRONG token is issued by step-up re-authentication.
 */
class AuthService(private val store: CoreStore) {

    companion object {
        private const val PAIRING_TTL_MS = 120_000L
        private const val PAIRING_MAX_ATTEMPTS = 5
    }

    private val pairingRandom = SecureRandom()

    /**
     * Generates a fresh 6-digit one-time code. Every call invalidates the
     * previous code, so the screen always shows the only code that can be used.
     * The plaintext is never stored; only its SHA-256 hash and expiry are kept.
     */
    fun newPairingCode(ttlMs: Long = PAIRING_TTL_MS): PairingCode {
        val code = String.format(Locale.US, "%06d", pairingRandom.nextInt(1_000_000))
        val expiresAt = System.currentTimeMillis() + ttlMs
        store.setSetting("pairing_code_hash", sha256(code))
        store.setSetting("pairing_code_expires", expiresAt.toString())
        store.setSetting("pairing_code_attempts", "0")
        return PairingCode(code, expiresAt)
    }

    /** Registers the server's own loopback endpoint without a pairing code. */
    fun registerLocalDevice(name: String): DeviceRegistration {
        val (device, token) = store.createDevice(name.take(64).ifBlank { "local" }, null, Role.USER)
        return DeviceRegistration(device.deviceId, token, System.currentTimeMillis() + 30L * 24 * 3600 * 1000)
    }

    fun registerDevice(name: String, code: String): DeviceRegistration? {
        val expected = store.getSetting("pairing_code_hash").orEmpty()
        if (expected.isBlank()) return null
        val now = System.currentTimeMillis()
        val expiresAt = store.getSetting("pairing_code_expires")?.toLongOrNull() ?: 0L
        if (now > expiresAt) {
            clearPairingCode()
            return null
        }
        val attempts = store.getSetting("pairing_code_attempts")?.toIntOrNull() ?: 0
        if (attempts >= PAIRING_MAX_ATTEMPTS) {
            clearPairingCode()
            return null
        }
        store.setSetting("pairing_code_attempts", (attempts + 1).toString())
        val digits = code.filter { it.isDigit() }
        if (digits.length != 6) return null
        if (!MessageDigest.isEqual(expected.toByteArray(), sha256(digits).toByteArray())) return null
        clearPairingCode()
        val (device, token) = store.createDevice(name.take(64).ifBlank { "device" }, null, Role.USER)
        return DeviceRegistration(device.deviceId, token, System.currentTimeMillis() + 30L * 24 * 3600 * 1000)
    }

    private fun clearPairingCode() {
        store.setSetting("pairing_code_hash", "")
        store.setSetting("pairing_code_expires", "")
        store.setSetting("pairing_code_attempts", "0")
    }

    fun authenticate(token: String): AuthenticatedPrincipal? {
        val rec = store.authenticateToken(token) ?: return null
        val device = rec.deviceId?.let { store.getDevice(it) } ?: return null
        return when (rec.kind) {
            "device" -> AuthenticatedPrincipal(
                deviceId = device.deviceId,
                userId = null,
                role = device.role,
                authLevel = AuthLevel.DEVICE,
                tokenKind = "device",
                tokenExpiresAt = rec.expiresAt,
            )
            "user", "strong" -> {
                val userId = rec.userId ?: return null
                val user = store.getUser(userId) ?: return null
                AuthenticatedPrincipal(
                    deviceId = device.deviceId,
                    userId = userId,
                    role = user.role,
                    authLevel = if (rec.kind == "strong") AuthLevel.STRONG else AuthLevel.USER,
                    tokenKind = rec.kind,
                    tokenExpiresAt = rec.expiresAt,
                )
            }
            else -> null
        }
    }

    fun login(userId: String, pin: String, principal: AuthenticatedPrincipal): LoginResult? {
        if (principal.authLevel != AuthLevel.DEVICE) return null
        val (attempts, lockUntil) = store.lockState(userId)
        if (lockUntil > System.currentTimeMillis()) return null
        val ok = store.verifyPin(userId, pin)
        if (!ok) {
            store.recordFailedLogin(userId)
            return null
        }
        store.clearFailedLogin(userId)
        val user = store.getUser(userId) ?: return null
        store.setDeviceOwnerIfEmpty(principal.deviceId, userId)
        val session = store.createSession(principal.deviceId, userId, IdentityStatus.RECOGNIZED, AuthLevel.USER)
        val token = store.newToken("user", userId, principal.deviceId, user.role, 8L * 3600 * 1000)
        return LoginResult(session.sessionId, token, session.expiresAt, userId, user.role, AuthLevel.USER)
    }

    fun stepUp(principal: AuthenticatedPrincipal, pin: String): String? {
        if (principal.authLevel != AuthLevel.USER && principal.authLevel != AuthLevel.STRONG) return null
        val userId = principal.userId ?: return null
        if (!store.verifyPin(userId, pin)) {
            store.recordFailedLogin(userId)
            return null
        }
        store.clearFailedLogin(userId)
        val user = store.getUser(userId) ?: return null
        return store.newToken("strong", userId, principal.deviceId, user.role, 5 * 60 * 1000)
    }

    fun rotate(principal: AuthenticatedPrincipal, token: String): String? = store.rotateToken(token)

    fun logout(token: String) = store.revokeToken(token)

    fun requireAdmin(principal: AuthenticatedPrincipal): Boolean =
        principal.role == Role.ADMIN && principal.authLevel in setOf(AuthLevel.USER, AuthLevel.STRONG)

    private fun sha256(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
}
