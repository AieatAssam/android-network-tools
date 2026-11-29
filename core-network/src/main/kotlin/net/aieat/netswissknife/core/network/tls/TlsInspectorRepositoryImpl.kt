package net.aieat.netswissknife.core.network.tls

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.aieat.netswissknife.core.network.ErrorCode
import net.aieat.netswissknife.core.network.HostValidator
import net.aieat.netswissknife.core.network.MonotonicClock
import net.aieat.netswissknife.core.network.NetworkResult
import net.aieat.netswissknife.core.network.SystemMonotonicClock
import net.aieat.netswissknife.core.network.elapsedMillisSince
import net.aieat.netswissknife.core.network.net.NetworkBinder
import net.aieat.netswissknife.core.network.net.NoOpNetworkBinder
import net.aieat.netswissknife.core.network.operation.CancellationReason
import net.aieat.netswissknife.core.network.operation.OperationCancellationException
import net.aieat.netswissknife.core.network.operation.OperationRunner
import net.aieat.netswissknife.core.network.operation.OperationSession
import net.aieat.netswissknife.core.network.operation.ensureCurrentOperationActive
import net.aieat.netswissknife.core.network.resolverErrorMessage
import java.security.KeyStore
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

internal fun interface TlsInspectorSocketFactory {
    fun create(context: SSLContext): SSLSocket
}

/** Developer message for a handshake that ran out of time; the app shows it under the error title. */
private const val TLS_TIMEOUT_MESSAGE = "The server did not answer in time. Check the host and port."

class TlsInspectorRepositoryImpl(
    private val networkBinder: NetworkBinder = NoOpNetworkBinder,
) : TlsInspectorRepository {
    internal var clock: MonotonicClock = SystemMonotonicClock
    internal var wallClockMillis: () -> Long = System::currentTimeMillis
    internal var socketFactory: TlsInspectorSocketFactory =
        TlsInspectorSocketFactory { context ->
            context.socketFactory.createSocket() as SSLSocket
        }

    /** Tests can inject a fully fake engine; the socket-factory seam remains for cancellation regressions. */
    internal var handshakeEngine: TlsHandshakeEngine? = null

    /** Tests can force the trust-store decision so hostname, pin and expiry logic is exercised in isolation. */
    internal var chainTrustOverride: ((List<X509Certificate>) -> Boolean)? = null

    override suspend fun inspect(
        host: String,
        port: Int,
        timeoutMs: Int,
    ): NetworkResult<TlsInspectorResult> =
        inspect(
            host = host,
            port = port,
            timeoutMs = timeoutMs,
            operationSession = TlsInspectorOperation.newSession(timeoutMs, clock),
        )

    override suspend fun inspect(
        host: String,
        port: Int,
        timeoutMs: Int,
        options: TlsInspectorOptions,
    ): NetworkResult<TlsInspectorResult> =
        inspect(
            host = host,
            port = port,
            timeoutMs = timeoutMs,
            operationSession = TlsInspectorOperation.newSession(timeoutMs, clock),
            options = options,
        )

    override suspend fun inspect(
        host: String,
        port: Int,
        timeoutMs: Int,
        operationSession: OperationSession,
    ): NetworkResult<TlsInspectorResult> = inspect(host, port, timeoutMs, operationSession, TlsInspectorOptions())

    @Suppress("kotlin:S3776")
    override suspend fun inspect(
        host: String,
        port: Int,
        timeoutMs: Int,
        operationSession: OperationSession,
        options: TlsInspectorOptions,
    ): NetworkResult<TlsInspectorResult> {
        if (host.isBlank()) return NetworkResult.error(ErrorCode.HOST_BLANK, developerMessage = "Host must not be blank")
        if (port !in 1..65_535) {
            return NetworkResult.error(
                ErrorCode.PORT_OUT_OF_RANGE,
                developerMessage = "Port must be between 1 and 65535",
                args = listOf(port, 1, 65_535),
            )
        }
        if (timeoutMs !in TlsInspectorOperation.MIN_TIMEOUT_MILLIS..TlsInspectorOperation.MAX_TIMEOUT_MILLIS) {
            return NetworkResult.error(
                ErrorCode.TIMEOUT_OUT_OF_RANGE,
                developerMessage = "Timeout must be between 500 ms and 30 000 ms",
                args = listOf(500, 30_000),
            )
        }
        if (options.expectedPinSha256 != null && !options.expectedPinSha256.matches(PIN_PATTERN)) {
            return NetworkResult.error(
                ErrorCode.TLS_PIN_INVALID,
                developerMessage = "Invalid SHA-256 pin",
                legacyCode = "TLS_PIN_INVALID",
                descriptionKey = "tls_pin_invalid",
            )
        }

        return withContext(Dispatchers.IO) {
            try {
                OperationRunner.run(operationSession) {
                    val engine = handshakeEngine ?: SocketTlsHandshakeEngine(socketFactory, networkBinder)
                    val primary = performPrimaryHandshake(engine, host, port, timeoutMs, operationSession)
                    val certificates = primary.snapshot.peerCertificates
                    val trusted = chainTrustOverride?.invoke(certificates) ?: checkTrust(certificates)
                    val now = wallClockMillis()
                    val hostnameMatches = certificates.firstOrNull()?.let { HostnameMatcher.matches(host, it) }
                    val chain = certificates.map { TlsCertificateParser.parse(it, now) }
                    val leafPin =
                        certificates.firstOrNull()?.let {
                            TlsCertificateParser.sha256Fingerprint(it.encoded).replace(":", "").uppercase()
                        }
                    // String.equals is false for a null leaf pin, so no separate null check is needed.
                    val pinMatch = options.expectedPinSha256?.equals(leafPin, ignoreCase = true)
                    val issues = ChainAnalyzer.analyze(certificates, trusted, now, hostnameMatches, pinMatch)
                    // Only a sole untrusted-chain finding can be explained by one missing root.
                    val rootName =
                        if (issues == listOf(ChainIssue.UNTRUSTED)) {
                            ChainAnalyzer.untrustedRootName(certificates)
                        } else {
                            null
                        }
                    val protocolProbes =
                        if (options.probeProtocols && primary.handshakeCompleted) {
                            probeProtocols(engine, host, port, timeoutMs, operationSession)
                        } else {
                            null
                        }

                    NetworkResult.Success(
                        TlsInspectorResult(
                            host = host,
                            port = port,
                            tlsVersion = primary.snapshot.protocol,
                            cipherSuite = primary.snapshot.cipherSuite,
                            chain = chain,
                            isChainTrusted = trusted,
                            handshakeTimeMs = primary.handshakeTimeMs,
                            hostnameMatches = hostnameMatches,
                            chainIssues = issues,
                            connectTimeMs = primary.connectTimeMs,
                            alpn = primary.snapshot.alpn,
                            protocolSupport = protocolProbes?.support,
                            protocolProbeUnknown = protocolProbes?.unknown.orEmpty(),
                            protocolProbeNotTestable = protocolProbes?.notTestable.orEmpty(),
                            pinMatch = pinMatch,
                            untrustedRootName = rootName,
                            handshakeCompleted = primary.handshakeCompleted,
                        ),
                    )
                }
            } catch (cancelled: CancellationException) {
                if (cancelled is OperationCancellationException &&
                    cancelled.reason == CancellationReason.DEADLINE_EXCEEDED
                ) {
                    return@withContext NetworkResult.error(
                        ErrorCode.TLS_INSPECTION_FAILED,
                        developerMessage = TLS_TIMEOUT_MESSAGE,
                        cancelled,
                    )
                }
                throw cancelled
            } catch (failure: Exception) {
                when (operationSession.cancellationReason) {
                    null -> {
                        Unit
                    }

                    CancellationReason.DEADLINE_EXCEEDED -> {
                        return@withContext NetworkResult.error(
                            ErrorCode.TLS_INSPECTION_FAILED,
                            developerMessage = TLS_TIMEOUT_MESSAGE,
                            cause = failure,
                        )
                    }

                    else -> {
                        throw OperationCancellationException(operationSession.cancellationReason!!, failure)
                    }
                }
                if (failure is SSLException && TlsHandshakeFailure.isPlaintextResponse(failure)) {
                    return@withContext NetworkResult.error(
                        ErrorCode.TLS_HANDSHAKE_FAILED,
                        developerMessage = "Port does not appear to speak TLS",
                        cause = failure,
                        descriptionKey = NOT_TLS_PORT_DESCRIPTION,
                    )
                }
                if (failure is SSLException && TlsHandshakeFailure.isProtocolVersionMismatch(failure)) {
                    return@withContext NetworkResult.error(
                        ErrorCode.TLS_HANDSHAKE_FAILED,
                        developerMessage = "Server and device share no TLS version",
                        cause = failure,
                        descriptionKey = PROTOCOL_UNSUPPORTED_DESCRIPTION,
                    )
                }
                if (failure is SSLException && TlsHandshakeFailure.isHandshakeRejection(failure)) {
                    return@withContext NetworkResult.error(
                        ErrorCode.TLS_HANDSHAKE_FAILED,
                        developerMessage = "Server rejected the TLS handshake",
                        cause = failure,
                        descriptionKey = HANDSHAKE_REJECTED_DESCRIPTION,
                    )
                }
                val message = resolverErrorMessage(failure, host) ?: failure.message ?: "TLS inspection failed"
                NetworkResult.error(
                    ErrorCode.TLS_INSPECTION_FAILED,
                    developerMessage = message,
                    cause = failure,
                )
            }
        }
    }

    /**
     * A server that answers the platform hello with a handshake_failure alert may only be refusing
     * what this device's TLS stack cannot offer (for example a P-521 curve on Android). The alert
     * arrives before any certificate, so retry with a compatibility hello that only reads the
     * certificates. The original failure is rethrown if that does not work either.
     *
     * A server that only speaks TLS 1.0 or 1.1 fails differently: the provider's default hello
     * offers neither, so the handshake ends on a version mismatch. Those versions are first tried
     * by name, which completes a real handshake where the provider still implements them, and the
     * certificate capture covers providers that do not.
     */
    private suspend fun performPrimaryHandshake(
        engine: TlsHandshakeEngine,
        host: String,
        port: Int,
        timeoutMs: Int,
        operationSession: OperationSession,
    ): TimedHandshake =
        try {
            performHandshake(engine, host, port, timeoutMs, operationSession, protocol = null)
        } catch (original: SSLException) {
            val versionMismatch = TlsHandshakeFailure.isProtocolVersionMismatch(original)
            if (!versionMismatch && !TlsHandshakeFailure.isHandshakeRejection(original)) throw original
            if (versionMismatch) {
                legacyHandshake(engine, host, port, timeoutMs, operationSession)?.let { return it }
            }
            try {
                performHandshake(engine, host, port, timeoutMs, operationSession, protocol = null, compatibility = true)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                ensureCurrentOperationActive()
                throw original
            }
        }

    /** The first completed handshake over a TLS version the provider implements but does not enable. */
    private suspend fun legacyHandshake(
        engine: TlsHandshakeEngine,
        host: String,
        port: Int,
        timeoutMs: Int,
        operationSession: OperationSession,
    ): TimedHandshake? {
        val enabled = engine.enabledProtocols()
        val supported = engine.supportedProtocols()
        LEGACY_PROTOCOLS.filter { it in supported && it !in enabled }.forEach { protocol ->
            try {
                return performHandshake(engine, host, port, timeoutMs, operationSession, protocol)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                ensureCurrentOperationActive()
            }
        }
        return null
    }

    private suspend fun performHandshake(
        engine: TlsHandshakeEngine,
        host: String,
        port: Int,
        timeoutMs: Int,
        operationSession: OperationSession,
        protocol: String?,
        compatibility: Boolean = false,
    ): TimedHandshake {
        val connection =
            try {
                if (compatibility) {
                    engine.openCompatibilityConnection(host, port, timeoutMs)
                } else {
                    engine.openConnection(host, port, timeoutMs, protocol)
                }
            } catch (failure: IllegalArgumentException) {
                // A protocol-specific IllegalArgumentException here occurs while configuring the
                // local socket, before any endpoint interaction. It means this provider cannot test
                // that candidate; errors after the connection opens remain ambiguous.
                if (protocol != null) throw ProtocolNotTestableException(protocol, failure)
                throw failure
            }
        operationSession.resources.register(connection)
        var failure: Throwable? = null
        var surfacedCloseFailure: Throwable? = null
        val handshake =
            try {
                ensureCurrentOperationActive()
                val connectStart = clock.nowNanos()
                try {
                    connection.connect()
                } catch (connectFailure: Exception) {
                    ensureCurrentOperationActive()
                    throw connectFailure
                }
                ensureCurrentOperationActive()
                val connectTimeMs = clock.elapsedMillisSince(connectStart)

                val handshakeStart = clock.nowNanos()
                try {
                    connection.handshake()
                } catch (handshakeFailure: Exception) {
                    ensureCurrentOperationActive()
                    throw handshakeFailure
                }
                ensureCurrentOperationActive()
                val handshakeTimeMs = clock.elapsedMillisSince(handshakeStart)
                val snapshot = connection.snapshot()
                ensureCurrentOperationActive()
                TimedHandshake(snapshot, connectTimeMs, handshakeTimeMs, handshakeCompleted = !compatibility)
            } catch (thrown: Throwable) {
                failure = thrown
                throw thrown
            } finally {
                // A concurrent cancellation owns cleanup once ResourceScope has started closing.
                if (operationSession.resources.release(connection)) {
                    try {
                        connection.close()
                    } catch (closeFailure: Throwable) {
                        if (failure == null) {
                            surfacedCloseFailure = closeFailure
                        } else if (failure !== closeFailure) {
                            failure.addSuppressed(closeFailure)
                        }
                    }
                }
            }
        // A close failure after a successful handshake is surfaced here rather than from finally.
        surfacedCloseFailure?.let { throw it }
        return handshake
    }

    private suspend fun probeProtocols(
        engine: TlsHandshakeEngine,
        host: String,
        port: Int,
        timeoutMs: Int,
        operationSession: OperationSession,
    ): ProtocolProbeResults {
        val localEnabled = engine.supportedProtocols()
        val results = linkedMapOf<String, Boolean>()
        val unknown = linkedSetOf<String>()
        val notTestable = CANDIDATE_PROTOCOLS.filterNot(localEnabled::contains).toMutableSet()
        CANDIDATE_PROTOCOLS.filter(localEnabled::contains).forEach { protocol ->
            try {
                val handshake = performHandshake(engine, host, port, timeoutMs, operationSession, protocol)
                if (handshake.snapshot.protocol == protocol) {
                    results[protocol] = true
                } else {
                    unknown += protocol
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: ProtocolNotTestableException) {
                notTestable += failure.protocol
            } catch (failure: SSLException) {
                if (TlsHandshakeFailure.isProtocolVersionMismatch(failure)) {
                    results[protocol] = false
                } else {
                    unknown += protocol
                }
            } catch (_: Exception) {
                // A connection or negotiation failure does not establish protocol support.
                unknown += protocol
            }
        }
        return ProtocolProbeResults(results, unknown, notTestable)
    }

    /** Validates [certs] against the JVM/Android trust store without a network call. */
    private fun checkTrust(certs: List<X509Certificate>): Boolean =
        try {
            if (certs.isEmpty()) return false
            val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            tmf.init(null as KeyStore?)
            val tm =
                tmf.trustManagers.filterIsInstance<X509TrustManager>().firstOrNull()
                    ?: return false
            val authType =
                when (certs.firstOrNull()?.publicKey?.algorithm) {
                    "EC" -> "EC"
                    else -> "RSA"
                }
            tm.checkServerTrusted(certs.toTypedArray(), authType)
            true
        } catch (_: CertificateException) {
            false
        } catch (_: Exception) {
            false
        }

    private data class TimedHandshake(
        val snapshot: TlsHandshakeSnapshot,
        val connectTimeMs: Long,
        val handshakeTimeMs: Long,
        val handshakeCompleted: Boolean = true,
    )

    private class ProtocolNotTestableException(
        val protocol: String,
        cause: IllegalArgumentException,
    ) : Exception("Local TLS provider cannot configure $protocol", cause)

    private data class ProtocolProbeResults(
        val support: Map<String, Boolean>,
        val unknown: Set<String>,
        val notTestable: Set<String>,
    )

    private companion object {
        val PIN_PATTERN = Regex("[0-9A-Fa-f]{64}")

        val LEGACY_PROTOCOLS = listOf("TLSv1.1", "TLSv1")
        const val NOT_TLS_PORT_DESCRIPTION = "tls_not_tls_port"
        const val HANDSHAKE_REJECTED_DESCRIPTION = "tls_handshake_rejected"
        const val PROTOCOL_UNSUPPORTED_DESCRIPTION = "tls_protocol_unsupported"
        val CANDIDATE_PROTOCOLS = listOf("TLSv1", "TLSv1.1", "TLSv1.2", "TLSv1.3")
    }
}
