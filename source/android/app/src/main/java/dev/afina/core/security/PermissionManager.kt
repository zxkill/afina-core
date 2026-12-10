package dev.afina.core.security

import dev.afina.core.model.*

/**
 * Central permission manager. Every memory, skill, tool and device operation
 * goes through this class; the default answer is deny. Roles and identity
 * assurance are separate: an ADMIN token does not grant access to another
 * user's private memory, and a RECOGNIZED voice is only VOICE assurance.
 */
class PermissionManager {

    fun check(
        principal: AuthenticatedPrincipal,
        identityStatus: IdentityStatus?,
        operation: Operation,
        resource: ResourceRef,
    ): PermissionDecision {
        if (principal.authLevel == AuthLevel.NONE) return deny("no_authentication")
        if (identityStatus == IdentityStatus.SUSPECTED_SPOOF) return deny("suspected_spoof")

        return when (resource.type) {
            "public" -> allow("public_resource")

            "personal_memory", "shopping_personal", "reminder", "personal_profile" -> {
                if (principal.role == Role.GUEST) return deny("guest_no_personal_data")
                val owner = resource.ownerUserId ?: principal.userId ?: return deny("no_owner")
                if (principal.userId == null) return deny("user_required")
                if (owner != principal.userId) return deny("not_owner")
                if (principal.authLevel == AuthLevel.DEVICE) return deny("user_authentication_required")
                if (principal.authLevel == AuthLevel.VOICE) {
                    return confirm("voice_requires_client_confirmation")
                }
                if (operation == Operation.DELETE && resource.risk >= Risk.HIGH &&
                    principal.authLevel != AuthLevel.STRONG
                ) {
                    return confirm("critical_delete_requires_step_up")
                }
                allow("owner")
            }

            "family_memory", "shopping_family" -> {
                if (principal.role == Role.GUEST) return deny("guest_no_family_data")
                if (principal.userId == null) return deny("user_required")
                if (principal.authLevel == AuthLevel.DEVICE) return deny("user_authentication_required")
                if (principal.authLevel == AuthLevel.VOICE) {
                    return confirm("voice_requires_client_confirmation")
                }
                if (operation == Operation.DELETE && principal.authLevel != AuthLevel.STRONG) {
                    return confirm("critical_delete_requires_step_up")
                }
                allow("registered_user")
            }

            "assistant_memory" -> {
                if (principal.role == Role.GUEST) return deny("guest_no_assistant_memory")
                if (principal.authLevel == AuthLevel.VOICE) return confirm("voice_requires_client_confirmation")
                if (operation == Operation.DELETE && principal.authLevel != AuthLevel.STRONG) {
                    return confirm("critical_delete_requires_step_up")
                }
                allow("assistant_space")
            }

            "device_volume", "device_status" -> {
                if (resource.deviceId != null && resource.deviceId != principal.deviceId) {
                    val owner = resource.targetUserId
                    if (principal.role != Role.ADMIN && (owner == null || owner != principal.userId)) {
                        return deny("device_not_owned_by_user")
                    }
                }
                // Volume is low risk and does not expose personal data.
                if (principal.authLevel == AuthLevel.NONE) return deny("no_authentication")
                allow("permitted_device")
            }

            "diagnostics" -> {
                if (principal.role != Role.ADMIN) return deny("admin_only")
                if (principal.authLevel !in setOf(AuthLevel.USER, AuthLevel.STRONG)) return deny("user_auth_required")
                allow("admin")
            }

            "admin" -> {
                if (principal.role != Role.ADMIN) return deny("admin_only")
                if (principal.authLevel !in setOf(AuthLevel.USER, AuthLevel.STRONG)) return deny("user_auth_required")
                if (resource.risk >= Risk.HIGH && principal.authLevel != AuthLevel.STRONG) {
                    return confirm("high_risk_admin_requires_step_up")
                }
                allow("admin")
            }

            "llm" -> {
                if (principal.role == Role.GUEST && resource.risk >= Risk.MEDIUM) {
                    return deny("guest_llm_scope")
                }
                allow("llm_allowed")
            }

            "tool" -> {
                if (principal.role == Role.GUEST && resource.risk >= Risk.MEDIUM) {
                    return deny("guest_tool_denied")
                }
                if (principal.authLevel == AuthLevel.VOICE && resource.risk >= Risk.MEDIUM) {
                    return confirm("voice_tool_requires_confirmation")
                }
                allow("tool")
            }

            else -> deny("unknown_resource")
        }
    }

    fun require(
        principal: AuthenticatedPrincipal,
        identityStatus: IdentityStatus?,
        operation: Operation,
        resource: ResourceRef,
    ): PermissionDecision = check(principal, identityStatus, operation, resource)

    private fun allow(reason: String) = PermissionDecision(true, false, reason)
    private fun confirm(reason: String) = PermissionDecision(false, true, reason)
    private fun deny(reason: String) = PermissionDecision(false, false, reason)
}
