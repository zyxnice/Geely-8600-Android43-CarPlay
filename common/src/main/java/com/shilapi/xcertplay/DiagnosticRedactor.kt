package com.shilapi.xcertplay

/** Diagnostics describe state transitions; protocol payloads and credentials are never exported. */
internal object DiagnosticRedactor {
    private val secret = Regex("(?i)(pass(word|phrase)?|token|private.?key|certificate|pair.?record|ssid|body=|payload=|hex=)")
    private val mac = Regex("(?i)(?<![0-9a-f])(?:[0-9a-f]{2}:){5}[0-9a-f]{2}(?![0-9a-f])")
    private val identifier = Regex("(?i)\\b[0-9a-f]{24,}\\b|\\b[0-9a-f]{8}-[0-9a-f-]{27,}\\b")
    private val address = Regex("(?<![0-9])(?:[0-9]{1,3}\\.){3}[0-9]{1,3}(?![0-9])")
    private val namedDevice = Regex("(?i)(phone|device|peer|host)?name[=:]")
    private val ipv6 = Regex("(?i)(?:[0-9a-f]{1,4}:)*[0-9a-f]{0,4}::[0-9a-f:]*(?:%[a-z0-9_.-]+)?|(?:[0-9a-f]{1,4}:){7}[0-9a-f]{1,4}")
    /**
     * Connection timing lines (ConnectionTimeline) are kept whole: fixed field names, and values that can
     * hold only labels and numbers. Without this a failure class such as CertificateException would trip
     * the keyword filter and take the whole end-of-attempt line with it. No value may contain ':', '.',
     * '=' or a space, so an address, a MAC or free text cannot be carried; a long hexadecimal run is still
     * masked. The optional prefix is the time of day the log writers put in front.
     */
    private val timing = Regex(
        "^(?:[0-9]{2}:[0-9]{2}:[0-9]{2}\\.[0-9]{3}  )?CONNECTION_TIMING" +
            "(?: (?:attempt|gen|parent|event|tMs|trigger|transport|backend|summary|outcome|totalMs|firstFrameMs|" +
            "bootToRequestMs|hostToRequestMs|homeToRequestMs|textureMs|revealMs|duplicates|failureClass|part|overlap|marks|spans|" +
            "validationMs|reused|queueToWriteUs|lossToDisplayMs)=[A-Za-z0-9_$+,-]{1,300})+$",
    )
    fun redact(line: String): String? {
        if (line.length <= 700 && timing.matches(line)) return line.replace(identifier, "[identifier]")
        if (line.contains("TRACE ") || line.contains("PHONE ") || line.contains('\n') || line.contains('\r')) return null
        if (secret.containsMatchIn(line) || namedDevice.containsMatchIn(line)) return null
        return line.replace(mac, "[address]").replace(identifier, "[identifier]")
            .replace(address, "[ip]").replace(ipv6, "[ip]").take(700)
    }
}
