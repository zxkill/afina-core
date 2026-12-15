package dev.afina.core.observability

import dev.afina.core.model.AuthLevel
import dev.afina.core.model.AuthenticatedPrincipal
import dev.afina.core.model.CoreRequest
import dev.afina.core.model.CoreResult
import dev.afina.core.model.CoreStatus
import dev.afina.core.model.InputType
import dev.afina.core.model.Role
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.UUID

class DialogLogTest {
    private fun tempDir() = File(
        System.getProperty("java.io.tmpdir"),
        "afina-dialog-log-${UUID.randomUUID()}",
    )

    private fun request() = CoreRequest(
        requestId = "req-1",
        correlationId = "req-1",
        sessionId = "session-1",
        deviceId = "device",
        principal = AuthenticatedPrincipal("device", "owner", Role.USER, AuthLevel.STRONG, "user", Long.MAX_VALUE),
        speakerIdentity = null,
        authenticationLevel = AuthLevel.STRONG,
        effectiveUserId = "owner",
        inputType = InputType.AUDIO,
        content = "какая почта",
        timestamp = 1_700_000_000_000L,
        locale = "ru-RU",
        timezone = "UTC",
        origin = "wake",
        capabilities = emptySet(),
        executionDeadline = Long.MAX_VALUE,
    )

    @Test fun recordsSpokenTurnsAndConfirmations() {
        val dir = tempDir()
        try {
            val log = DialogLog(dir, clock = { 1_700_000_000_000L })
            log.recordTurn(
                request(),
                CoreResult(
                    requestId = "req-1",
                    status = CoreStatus.OK,
                    text = "Непрочитанных: 2. Список на экране.",
                    displayText = "1. Письмо",
                    route = "email.summary",
                    sessionId = "session-1",
                    effectiveUserId = "owner",
                ),
            )
            log.recordConfirm(
                "conf-1",
                true,
                CoreResult(requestId = "req-2", status = CoreStatus.OK, text = "Готово, я удалила 2 письма."),
            )
            val lines = log.logFile().readLines()
            assertEquals(2, lines.size)
            val first = Json.parseToJsonElement(lines[0]).jsonObject
            assertEquals("2023-11-14T22:13:20Z", first["ts"]!!.jsonPrimitive.content)
            assertEquals("turn", first["kind"]!!.jsonPrimitive.content)
            assertEquals("какая почта", first["request"]!!.jsonPrimitive.content)
            assertEquals("Непрочитанных: 2. Список на экране.", first["reply"]!!.jsonPrimitive.content)
            assertEquals("1. Письмо", first["displayText"]!!.jsonPrimitive.content)
            assertEquals("email.summary", first["route"]!!.jsonPrimitive.content)
            assertEquals("AUDIO", first["inputType"]!!.jsonPrimitive.content)
            val second = Json.parseToJsonElement(lines[1]).jsonObject
            assertEquals("confirm", second["kind"]!!.jsonPrimitive.content)
            assertEquals("true", second["approved"]!!.jsonPrimitive.content)
            assertEquals("Готово, я удалила 2 письма.", second["reply"]!!.jsonPrimitive.content)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun rotatesTheDialogLog() {
        val dir = tempDir()
        try {
            val log = DialogLog(dir, clock = { 1_700_000_000_000L }, maxBytes = 10)
            log.recordTurn(request(), CoreResult(requestId = "req-1", status = CoreStatus.OK, text = "ответ"))
            log.recordTurn(request(), CoreResult(requestId = "req-2", status = CoreStatus.OK, text = "ответ"))
            assertTrue(File(dir, DialogLog.FILE_NAME + ".1").isFile)
            assertEquals(1, log.logFile().readLines().size)
        } finally {
            dir.deleteRecursively()
        }
    }
}
