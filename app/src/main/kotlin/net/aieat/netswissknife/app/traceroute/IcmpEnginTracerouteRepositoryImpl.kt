package net.aieat.netswissknife.app.traceroute

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.withTimeoutOrNull
import me.impa.icmpenguin.ProbeType
import me.impa.icmpenguin.trace.PortStrategy
import me.impa.icmpenguin.trace.ProbeSize
import me.impa.icmpenguin.trace.Response
import me.impa.icmpenguin.trace.SimpleTracer
import net.aieat.netswissknife.core.network.operation.OperationDeadlineExceededException
import net.aieat.netswissknife.core.network.operation.OperationRunner
import net.aieat.netswissknife.core.network.operation.OperationSession
import net.aieat.netswissknife.core.network.traceroute.HopResult
import net.aieat.netswissknife.core.network.traceroute.HopStatus
import net.aieat.netswissknife.core.network.traceroute.TraceCompletion
import net.aieat.netswissknife.core.network.traceroute.TracerouteOperation
import net.aieat.netswissknife.core.network.traceroute.TracerouteProbeType
import net.aieat.netswissknife.core.network.traceroute.TracerouteRepository

/**
 * [TracerouteRepository] implementation powered by the **icmpenguin** library.
 *
 * Unlike the legacy binary-based approach, icmpenguin uses low-level ICMP/UDP sockets
 * via JNI and does not depend on the `traceroute` or `tracepath` system binaries.
 * This makes it work reliably on Android 16+ where those binaries have been removed.
 *
 * Coroutine integration: [SimpleTracer.trace] returns a cold [Flow] that emits one
 * [me.impa.icmpenguin.trace.HopStatus] per TTL level. We map and emit each numeric [HopResult]
 * immediately; optional reverse-DNS and GeoIP enrichment is coordinated by the domain use case.
 */
class IcmpEnginTracerouteRepositoryImpl(
    private val nativeTraceFactory: (
        String,
        Int,
        Int,
        Int,
        TracerouteProbeType,
        Int,
        Int,
    ) -> Flow<HopResult> = ::nativeTrace,
    private val hostResolver: TracerouteHostResolver = BoundedTracerouteHostResolver(),
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    /** Addresses of this device, used to recognise replies that never left it. */
    private val localAddresses: () -> Set<String> = ::currentDeviceAddresses,
) : TracerouteRepository {
    override fun trace(
        host: String,
        maxHops: Int,
        timeoutMs: Int,
        probesPerHop: Int,
        probeType: TracerouteProbeType,
        packetSize: Int,
    ): Flow<HopResult> =
        flow {
            emitAll(
                trace(
                    host,
                    maxHops,
                    timeoutMs,
                    probesPerHop,
                    probeType,
                    packetSize,
                    TracerouteOperation.newSession(maxHops, timeoutMs, probesPerHop),
                ),
            )
        }.flowOn(dispatcher)

    @Suppress("kotlin:S3776")
    override fun trace(
        host: String,
        maxHops: Int,
        timeoutMs: Int,
        probesPerHop: Int,
        probeType: TracerouteProbeType,
        packetSize: Int,
        operationSession: OperationSession,
    ): Flow<HopResult> =
        channelFlow {
            OperationRunner.runOrJoin(operationSession) {
                val remainingMillis = operationSession.budget.remainingTimeoutMillis()
                if (operationSession.budget.hasDeadline && remainingMillis <= 0L) {
                    throw OperationDeadlineExceededException()
                }
                val resolutionBudgetMillis =
                    if (operationSession.budget.hasDeadline) {
                        minOf(MAX_HOSTNAME_RESOLUTION_WAIT_MILLIS, remainingMillis)
                    } else {
                        MAX_HOSTNAME_RESOLUTION_WAIT_MILLIS
                    }
                val resolvedHost =
                    withTimeoutOrNull(resolutionBudgetMillis) {
                        hostResolver.resolve(host, operationSession)
                    } ?: run {
                        operationSession.budget.throwIfExpired()
                        throw TracerouteHostResolutionTimeoutException()
                    }
                currentCoroutineContext().ensureActive()
                operationSession.budget.throwIfExpired()
                val nativeConcurrency =
                    nativeTraceConcurrency(
                        probesPerHop,
                        operationSession.budget.maxConcurrentProbes,
                    )
                val nativeFlow =
                    try {
                        nativeTraceFactory(
                            resolvedHost,
                            maxHops,
                            timeoutMs,
                            probesPerHop,
                            probeType,
                            packetSize,
                            nativeConcurrency,
                        )
                    } catch (_: LinkageError) {
                        throw NativeTracerouteUnavailableException()
                    }
                val deviceAddresses = localAddresses()
                operationSession.concurrencyLimiter.withPermits(nativeConcurrency) {
                    nativeFlow
                        .catch { failure ->
                            if (failure is LinkageError) throw NativeTracerouteUnavailableException()
                            throw failure
                        }.map { hop ->
                            hop.copy(resolvedDestinationIp = resolvedHost.takeIf(String::isNotBlank))
                        }.untilTraceFinishes(probesPerHop, deviceAddresses)
                        .collect { hop ->
                            currentCoroutineContext().ensureActive()
                            operationSession.budget.throwIfExpired()
                            this@channelFlow.send(hop)
                        }
                }
            }
        }.flowOn(dispatcher)
}

/**
 * Passes hops until [TraceCompletion] says the route is complete (every TTL up to the destination has
 * reported, or every reply came from this device). Probes for TTLs past the destination are dropped.
 */
private fun Flow<HopResult>.untilTraceFinishes(
    probesPerHop: Int,
    deviceAddresses: Set<String>,
): Flow<HopResult> =
    flow {
        val completion = TraceCompletion(probesPerHop, deviceAddresses)
        emitAll(
            transformWhile { hop ->
                if (completion.accept(hop)) emit(hop)
                !completion.isFinished
            },
        )
    }

/** Stable failure when the bounded hostname lookup reaches its independent time limit. */
class TracerouteHostResolutionTimeoutException : Exception("Hostname lookup timed out")

private fun nativeTrace(
    host: String,
    maxHops: Int,
    timeoutMs: Int,
    probesPerHop: Int,
    probeType: TracerouteProbeType,
    packetSize: Int,
    concurrency: Int,
): Flow<HopResult> {
    val icmpProbeType =
        when (probeType) {
            TracerouteProbeType.ICMP -> ProbeType.ICMP
            TracerouteProbeType.UDP -> ProbeType.UDP
        }
    val probeSize = if (packetSize == 0) ProbeSize.MtuDiscovery else ProbeSize.Static(packetSize)
    val tracer =
        SimpleTracer(
            host = host,
            probeType = icmpProbeType,
            timeout = timeoutMs,
            maxHops = maxHops,
            probesPerHop = probesPerHop,
            concurrency = concurrency,
            portStrategy = PortStrategy.Sequential(),
            probeSize = probeSize,
        )
    return tracer.trace().map(::mapNativeHop)
}

/** Preserve each probe slot so the UI can distinguish replies from timeouts. */
internal fun mapNativeHop(icmpHop: me.impa.icmpenguin.trace.HopStatus): HopResult {
    // A TTL can have replies from multiple routers. Keep the responder selection separate
    // from destination evidence: icmpenguin's isLast identifies a destination response.
    val ip = icmpHop.ips.firstOrNull()
    val probeRttsMs =
        icmpHop.probes.map { response ->
            (response as? Response.Success)?.timeUsec?.toLong()?.div(1_000L)
        }
    val status = if (ip != null) HopStatus.SUCCESS else HopStatus.TIMEOUT
    return HopResult(
        hopNumber = icmpHop.num,
        ip = ip,
        hostname = null,
        rtTimeMs = probeRttsMs.firstOrNull { it != null },
        status = status,
        probeRttsMs = probeRttsMs,
        destinationReached = icmpHop.isLast,
    )
}

/** Reserve one session slot for concurrent enrichment when the budget has room for both. */
internal fun nativeTraceConcurrency(
    probesPerHop: Int,
    sessionLimit: Int,
): Int =
    minOf(
        probesPerHop.coerceAtLeast(1),
        nativeSessionConcurrency(sessionLimit),
        TracerouteOperation.MAX_CONCURRENT_PROBES,
    )

private fun nativeSessionConcurrency(sessionLimit: Int): Int {
    val normalizedLimit = sessionLimit.coerceAtLeast(1)
    return if (normalizedLimit > 1) normalizedLimit - 1 else 1
}

/** A stable, user-displayable failure when the optional JNI traceroute engine cannot load. */
class NativeTracerouteUnavailableException :
    Exception(
        "Native traceroute engine is unavailable on this device.",
    )
