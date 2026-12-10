package dev.afina.core.setup

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

internal class DownloadHttpException(val status: Int) : Exception("HTTP $status")

internal fun <T> readHttps(address: String, read: (InputStream) -> T): T {
    var url = URL(address)
    repeat(5) {
        require(url.protocol == "https") { "HTTPS required" }
        val connection = url.openConnection() as HttpURLConnection
        connection.connectTimeout = 15_000
        connection.readTimeout = 45_000
        connection.instanceFollowRedirects = false
        try {
            when (val status = connection.responseCode) {
                200 -> return connection.inputStream.use(read)
                301, 302, 303, 307, 308 -> {
                    val location = checkNotNull(connection.getHeaderField("Location"))
                    url = URL(url, location)
                }
                else -> throw DownloadHttpException(status)
            }
        } finally {
            connection.disconnect()
        }
    }
    error("Too many redirects")
}

internal suspend fun saveVerified(
    target: File,
    size: Long,
    sha256: String,
    transfer: (save: (InputStream) -> Unit) -> Unit,
    progress: (Long) -> Unit = {},
) {
    require(size > 0 && sha256.matches(Regex("[0-9a-f]{64}")))
    val context = currentCoroutineContext()
    val directory = checkNotNull(target.parentFile)
    directory.mkdirs()
    val temp = File.createTempFile("download-", ".part", directory)
    try {
        transfer { input ->
            val digest = MessageDigest.getInstance("SHA-256")
            var received = 0L
            temp.outputStream().buffered().use { out ->
                val buffer = ByteArray(128 * 1024)
                while (true) {
                    context.ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    received += count
                    check(received <= size) { "Размер файла больше указанного в манифесте" }
                    digest.update(buffer, 0, count)
                    out.write(buffer, 0, count)
                    progress(received)
                }
            }
            check(received == size) { "Файл скачан не полностью" }
            val actualHash = digest.digest().joinToString("") { "%02x".format(it) }
            check(actualHash == sha256) { "Контрольная сумма файла не совпала" }
        }
        check(temp.renameTo(target)) { "Не удалось сохранить файл" }
    } finally {
        temp.delete()
    }
}
