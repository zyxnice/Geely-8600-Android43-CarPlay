package com.shilapi.xcertplay.forensics

/**
 * Numeric stage codes written into [StageRing] by the AirPlay control thread.
 *
 * The control thread records only these integers plus up to three numeric arguments, so the hot
 * path never allocates strings, takes a lock, or touches storage. Names are resolved off-thread.
 * Argument meanings are documented per code and are fixed for the persisted CSV format.
 */
object ControlStage {
    /** a=local port, b=remote port, c=native tid (-1 = MISSING). */
    const val SESSION_OPEN = 1
    /** No arguments; the thread is about to block in socket read. */
    const val READ_ENTER = 2
    /** a=bytes returned (-1 = EOF), b=total bytes read so far. */
    const val READ_RETURN = 3
    /** a=plaintext bytes produced, b=undecrypted bytes left waiting for the rest of a frame. */
    const val DECRYPT = 4
    /** a=complete requests parsed, b=unparsed bytes left (a partial RTSP message). */
    const val PARSE = 5
    /** a=cseq (-1 = absent/non-numeric), b=request kind ([RequestKind]), c=body length. */
    const val HANDLER_ENTER = 6
    /** a=cseq, b=response status, c=response body length. */
    const val HANDLER_EXIT = 7
    /** a=response bytes about to be written into the buffered stream. */
    const val WRITE_ENTER = 8
    /** a=response bytes written into the buffered stream. */
    const val WRITE_EXIT = 9
    /** a=error class code ([ErrorCode]); recorded instead of WRITE_EXIT/FLUSH_EXIT. */
    const val WRITE_ERROR = 10
    /** Buffered response bytes are being pushed to the socket. */
    const val FLUSH_ENTER = 11
    const val FLUSH_EXIT = 12
    /** a=close source ([CloseReason]), b=phase when the loop ended, c=raw error class ([ErrorCode], 0 = none). */
    const val CLOSE = 13
    /** Encrypted event-channel command write (another thread). a=bytes. */
    const val EVENT_WRITE_ENTER = 14
    const val EVENT_WRITE_EXIT = 15
    /** RECORD handled: the session is active. */
    const val SESSION_ACTIVE = 16
    /** Exception thrown by the control loop. a=error class code, b=stage at the time. */
    const val LOOP_ERROR = 17

    fun name(code: Int): String = when (code) {
        SESSION_OPEN -> "SESSION_OPEN"
        READ_ENTER -> "READ_ENTER"
        READ_RETURN -> "READ_RETURN"
        DECRYPT -> "DECRYPT"
        PARSE -> "PARSE"
        HANDLER_ENTER -> "HANDLER_ENTER"
        HANDLER_EXIT -> "HANDLER_EXIT"
        WRITE_ENTER -> "WRITE_ENTER"
        WRITE_EXIT -> "WRITE_EXIT"
        WRITE_ERROR -> "WRITE_ERROR"
        FLUSH_ENTER -> "FLUSH_ENTER"
        FLUSH_EXIT -> "FLUSH_EXIT"
        CLOSE -> "CLOSE"
        EVENT_WRITE_ENTER -> "EVENT_WRITE_ENTER"
        EVENT_WRITE_EXIT -> "EVENT_WRITE_EXIT"
        SESSION_ACTIVE -> "SESSION_ACTIVE"
        LOOP_ERROR -> "LOOP_ERROR"
        else -> "UNKNOWN_$code"
    }
}

/** Where the control thread currently is; published as [ControlSessionProbe.phase]. */
object ControlPhase {
    const val NOT_STARTED = 0
    /** Blocked (or about to block) in socket read. */
    const val READ = 1
    /** Decrypting/parsing bytes already read. */
    const val PROCESS = 2
    /** Inside the request handler. */
    const val HANDLER = 3
    /** Writing a response into the buffered stream. */
    const val WRITE = 4
    /** Flushing buffered responses to the socket. */
    const val FLUSH = 5
    const val CLOSED = 6

    fun name(phase: Int): String = when (phase) {
        NOT_STARTED -> "NOT_STARTED"
        READ -> "READ"
        PROCESS -> "PROCESS"
        HANDLER -> "HANDLER"
        WRITE -> "WRITE"
        FLUSH -> "FLUSH"
        CLOSED -> "CLOSED"
        else -> "UNKNOWN_$phase"
    }
}

/** Request classes recorded instead of paths; no request content is stored. */
object RequestKind {
    const val OTHER = 0
    const val FEEDBACK = 1
    const val COMMAND = 2
    const val SETUP = 3
    const val RECORD = 4
    const val TEARDOWN = 5
    const val PAIR_SETUP = 6
    const val PAIR_VERIFY = 7
    const val AUTH_SETUP = 8
    const val INFO = 9

    fun classify(method: String, path: String): Int {
        when (method) {
            "SETUP" -> return SETUP
            "RECORD" -> return RECORD
            "TEARDOWN" -> return TEARDOWN
        }
        val lower = path.lowercase()
        return when {
            lower.endsWith("/feedback") -> FEEDBACK
            lower.endsWith("/command") -> COMMAND
            lower.endsWith("/pair-setup") -> PAIR_SETUP
            lower.endsWith("/pair-verify") -> PAIR_VERIFY
            lower.endsWith("/auth-setup") -> AUTH_SETUP
            lower.endsWith("/info") -> INFO
            else -> OTHER
        }
    }

    fun name(kind: Int): String = when (kind) {
        FEEDBACK -> "feedback"
        COMMAND -> "command"
        SETUP -> "setup"
        RECORD -> "record"
        TEARDOWN -> "teardown"
        PAIR_SETUP -> "pair-setup"
        PAIR_VERIFY -> "pair-verify"
        AUTH_SETUP -> "auth-setup"
        INFO -> "info"
        else -> "other"
    }
}

/** Coarse error classes; the exception text itself is never put into the ring. */
object ErrorCode {
    const val NONE = 0
    const val SOCKET_CLOSED = 1
    const val RESET = 2
    const val TIMEOUT = 3
    const val BROKEN_PIPE = 4
    const val EOF = 5
    const val DECRYPT = 6
    const val OTHER_IO = 7
    const val OTHER = 8

    fun classify(error: Throwable?): Int {
        if (error == null) return NONE
        val message = error.message?.lowercase() ?: ""
        return when {
            error is java.io.EOFException -> EOF
            error is java.net.SocketTimeoutException || message.contains("timed out") -> TIMEOUT
            message.contains("socket closed") -> SOCKET_CLOSED
            message.contains("reset") -> RESET
            message.contains("broken pipe") || message.contains("epipe") -> BROKEN_PIPE
            error is java.io.IOException -> OTHER_IO
            else -> OTHER
        }
    }

    fun name(code: Int): String = when (code) {
        NONE -> "none"
        SOCKET_CLOSED -> "socket_closed"
        RESET -> "reset"
        TIMEOUT -> "timeout"
        BROKEN_PIPE -> "broken_pipe"
        EOF -> "eof"
        DECRYPT -> "decrypt"
        OTHER_IO -> "io"
        else -> "other"
    }
}

/** Control-loop termination classes. */
object CloseReason {
    const val PEER_EOF = 1
    const val DECRYPT_FAILED = 2
    const val IO_ERROR = 3
    const val LOCAL_CLOSE = 4

    fun name(code: Int): String = when (code) {
        PEER_EOF -> "peer_eof"
        DECRYPT_FAILED -> "decrypt_failed"
        IO_ERROR -> "io_error"
        LOCAL_CLOSE -> "local_close"
        else -> "unknown"
    }
}
