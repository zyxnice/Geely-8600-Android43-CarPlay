package com.shilapi.xcertplay.forensics

import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

/**
 * Outcome of one evidence read. Nothing may be reported as a zero/empty value when it was not
 * actually read: callers persist [status] next to the value so DENIED/MISSING are explicit.
 */
enum class EvidenceStatus {
    OK,
    /** The file/API exists but this identity may not read it (EACCES/EPERM/SecurityException). */
    DENIED,
    /** The file/API/field does not exist on this kernel/firmware/build. */
    MISSING,
    TIMEOUT,
    /** Produced, but not usable (unparsable, wrong socket, inconsistent). */
    INVALID,
    /** Deliberately not attempted (budget, cooldown, capability off). */
    SKIPPED,
    ERROR,
}

data class Evidence<T>(val status: EvidenceStatus, val value: T?, val detail: String = "") {
    val ok: Boolean get() = status == EvidenceStatus.OK

    companion object {
        fun <T> ok(value: T, detail: String = "") = Evidence(EvidenceStatus.OK, value, detail)
        fun <T> fail(status: EvidenceStatus, detail: String) = Evidence<T>(status, null, detail)
    }
}

/** Bounded text reads with errno-style classification; never throws. */
object EvidenceFiles {
    const val DEFAULT_LIMIT = 1024 * 1024

    fun readText(file: File, limitBytes: Int = DEFAULT_LIMIT): Evidence<String> {
        return try {
            file.inputStream().use { input ->
                val buffer = ByteArray(8192)
                val output = java.io.ByteArrayOutputStream()
                var truncated = false
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    val room = limitBytes - output.size()
                    if (count > room) {
                        output.write(buffer, 0, room.coerceAtLeast(0))
                        truncated = true
                        break
                    }
                    output.write(buffer, 0, count)
                }
                Evidence.ok(String(output.toByteArray(), Charsets.UTF_8), if (truncated) "truncated_at=$limitBytes" else "")
            }
        } catch (error: FileNotFoundException) {
            classifyMissing(file, error)
        } catch (error: SecurityException) {
            Evidence.fail(EvidenceStatus.DENIED, "security_exception")
        } catch (error: IOException) {
            Evidence.fail(errorStatus(error), error.javaClass.simpleName + ":" + (error.message ?: ""))
        }
    }

    /** FileNotFoundException on Android also wraps EACCES; distinguish by existence and message. */
    fun <T> classifyMissing(file: File, error: FileNotFoundException): Evidence<T> {
        val message = error.message ?: ""
        return when {
            message.contains("EACCES") || message.contains("EPERM") || message.contains("Permission denied") ->
                Evidence.fail(EvidenceStatus.DENIED, message)
            !file.exists() -> Evidence.fail(EvidenceStatus.MISSING, "not_found")
            else -> Evidence.fail(EvidenceStatus.DENIED, message.ifEmpty { "unreadable" })
        }
    }

    private fun errorStatus(error: IOException): EvidenceStatus {
        val message = error.message ?: ""
        return if (message.contains("EACCES") || message.contains("EPERM") || message.contains("Permission denied")) {
            EvidenceStatus.DENIED
        } else EvidenceStatus.ERROR
    }
}
