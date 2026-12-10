package dev.afina.core.security

import dev.afina.core.model.*
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PermissionManagerTest {
    private val pm = PermissionManager()
    private fun principal(role: Role, auth: AuthLevel, user: String? = null, device: String = "dev_a") =
        AuthenticatedPrincipal(device, user, role, auth, "user", System.currentTimeMillis() + 60_000)

    @Test fun defaultDenyUnknownResource() {
        val d = pm.check(principal(Role.USER, AuthLevel.USER, "alice"), null, Operation.READ,
            ResourceRef("mystery"))
        assertFalse(d.allowed)
    }

    @Test fun personalDataIsOwnerOnlyEvenForAdmin() {
        val admin = principal(Role.ADMIN, AuthLevel.USER, "admin")
        assertFalse(pm.check(admin, null, Operation.READ,
            ResourceRef("personal_memory", ownerUserId = "alice")).allowed)
        assertTrue(pm.check(admin, null, Operation.READ,
            ResourceRef("personal_memory", ownerUserId = "admin")).allowed)
    }

    @Test fun guestCannotReadFamilyOrPersonal() {
        val guest = principal(Role.GUEST, AuthLevel.DEVICE)
        assertFalse(pm.check(guest, null, Operation.READ, ResourceRef("shopping_family")).allowed)
        assertFalse(pm.check(guest, null, Operation.READ,
            ResourceRef("shopping_personal", ownerUserId = "alice")).allowed)
        assertTrue(pm.check(guest, null, Operation.READ, ResourceRef("public")).allowed)
    }

    @Test fun voicePersonalAlwaysNeedsConfirmation() {
        val voice = principal(Role.USER, AuthLevel.VOICE, "alice")
        val d = pm.check(voice, null, Operation.READ,
            ResourceRef("shopping_personal", ownerUserId = "alice"))
        assertFalse(d.allowed)
        assertTrue(d.requiresConfirmation)
    }

    @Test fun voiceFamilyReadAndWriteNeedConfirmation() {
        val voice = principal(Role.USER, AuthLevel.VOICE, "alice")
        val read = pm.check(voice, null, Operation.READ, ResourceRef("shopping_family"))
        assertFalse(read.allowed)
        assertTrue(read.requiresConfirmation)
        val write = pm.check(voice, null, Operation.WRITE, ResourceRef("shopping_family"))
        assertFalse(write.allowed)
        assertTrue(write.requiresConfirmation)
    }

    @Test fun deviceTokensCannotReadPersonalData() {
        val device = principal(Role.USER, AuthLevel.DEVICE)
        assertFalse(pm.check(device, null, Operation.READ,
            ResourceRef("personal_memory", ownerUserId = "alice")).allowed)
        assertTrue(pm.check(device, null, Operation.EXECUTE,
            ResourceRef("device_volume", deviceId = "dev_a")).allowed)
    }

    @Test fun otherUsersDeviceVolumeDeniedUnlessAdmin() {
        val alice = principal(Role.USER, AuthLevel.USER, "alice")
        assertFalse(pm.check(alice, null, Operation.EXECUTE,
            ResourceRef("device_volume", deviceId = "dev_b", targetUserId = "bob")).allowed)
        val admin = principal(Role.ADMIN, AuthLevel.USER, "admin")
        assertTrue(pm.check(admin, null, Operation.EXECUTE,
            ResourceRef("device_volume", deviceId = "dev_b", targetUserId = "bob")).allowed)
    }

    @Test fun diagnosticsRequiresAdminUser() {
        assertFalse(pm.check(principal(Role.USER, AuthLevel.USER, "alice"), null,
            Operation.READ, ResourceRef("diagnostics")).allowed)
        assertTrue(pm.check(principal(Role.ADMIN, AuthLevel.USER, "admin"), null,
            Operation.READ, ResourceRef("diagnostics")).allowed)
        assertFalse(pm.check(principal(Role.ADMIN, AuthLevel.DEVICE, "admin"), null,
            Operation.READ, ResourceRef("diagnostics")).allowed)
    }

    @Test fun spoofedIdentityDenied() {
        val d = pm.check(principal(Role.USER, AuthLevel.VOICE, "alice"), IdentityStatus.SUSPECTED_SPOOF,
            Operation.READ, ResourceRef("shopping_personal", ownerUserId = "alice"))
        assertFalse(d.allowed)
    }
}
