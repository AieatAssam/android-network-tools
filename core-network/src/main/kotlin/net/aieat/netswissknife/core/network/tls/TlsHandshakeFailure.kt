package net.aieat.netswissknife.core.network.tls

/** Classifies a failed handshake from the provider's message; spellings differ by provider. */
internal object TlsHandshakeFailure {
    // JSSE names the alert "protocol_version"; BoringSSL prints TLSV1_ALERT_PROTOCOL_VERSION for
    // the alert and UNSUPPORTED_PROTOCOL when the server picked a version the client did not offer.
    private val protocolVersionMismatch =
        Regex("protocol_version|unsupported_protocol|not accepted by client preferences", RegexOption.IGNORE_CASE)
    private val handshakeFailureAlert =
        Regex("handshake_failure|HANDSHAKE_FAILURE_ON_CLIENT_HELLO", RegexOption.IGNORE_CASE)

    // OpenSSL/Conscrypt print WRONG_VERSION_NUMBER with underscores, Conscrypt's record parser says
    // "Unable to parse TLS packet header", and JSSE says "Unrecognized SSL message, plaintext connection?".
    private val plaintextResponse =
        Regex(
            "wrong version number|wrong_version_number|unsupported or unrecognized ssl message|" +
                "unrecognized ssl message|plaintext connection|unable to parse tls packet header|unknown protocol",
            RegexOption.IGNORE_CASE,
        )

    /**
     * A plain-text server (for example port 80 answering HTTP) answers the ClientHello with bytes
     * that are not a TLS record.
     */
    fun isPlaintextResponse(failure: Throwable): Boolean = failure.anyMessageMatches(plaintextResponse)

    /** The server answered the hello with a handshake_failure alert. */
    fun isHandshakeRejection(failure: Throwable): Boolean = failure.anyMessageMatches(handshakeFailureAlert)

    /**
     * The peers share no TLS version: the server sent a protocol_version alert, or it chose a
     * version this client did not offer and the provider gave up locally.
     */
    fun isProtocolVersionMismatch(failure: Throwable): Boolean = failure.anyMessageMatches(protocolVersionMismatch)

    private fun Throwable.anyMessageMatches(pattern: Regex): Boolean {
        val chain = generateSequence(this) { it.cause }.take(MAX_CAUSE_DEPTH)
        return chain.any { pattern.containsMatchIn(it.message.orEmpty()) }
    }

    private const val MAX_CAUSE_DEPTH = 16
}
