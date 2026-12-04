package net.aieat.netswissknife.core.network.whois

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import net.aieat.netswissknife.core.network.MonotonicClock
import net.aieat.netswissknife.core.network.SystemMonotonicClock
import net.aieat.netswissknife.core.network.elapsedMillisSince
import net.aieat.netswissknife.core.network.operation.CancellationReason
import net.aieat.netswissknife.core.network.operation.OperationCancellationException
import net.aieat.netswissknife.core.network.operation.OperationDeadlineExceededException
import net.aieat.netswissknife.core.network.operation.OperationId
import net.aieat.netswissknife.core.network.operation.OperationBudget
import net.aieat.netswissknife.core.network.operation.OperationRunner
import net.aieat.netswissknife.core.network.operation.OperationSession
import net.aieat.netswissknife.core.network.operation.ensureCurrentOperationActive
import net.aieat.netswissknife.core.network.ErrorCode
import net.aieat.netswissknife.core.network.NetworkResult
import net.aieat.netswissknife.core.network.traceroute.ReservedRanges
import java.io.IOException
import java.net.Socket

private const val TIMEOUT_RANGE_MESSAGE = "Timeout must be between 500 ms and 30 000 ms"
private const val CONNECTION_FAILED_MESSAGE = "Connection failed"

class WhoisRepositoryImpl @JvmOverloads constructor(
    private val resolver: WhoisHostResolver = InetAddressWhoisHostResolver,
    private val socketFactory: WhoisSocketFactory = WhoisSocketFactory { Socket() },
    private val clock: MonotonicClock = SystemMonotonicClock,
    /** Null keeps legacy callers and tests on the WHOIS-only path. Production opts in explicitly. */
    private val rdapClient: RdapClient? = null,
) : WhoisRepository {

    private val _hopProgress = MutableSharedFlow<WhoisHop>(extraBufferCapacity = 16)
    override val hopProgress: SharedFlow<WhoisHop> = _hopProgress.asSharedFlow()

    override suspend fun lookup(query: String, timeoutMs: Int): NetworkResult<WhoisResult> =
        lookup(query, timeoutMs, WhoisProtocol.AUTO)

    override suspend fun lookup(
        query: String,
        timeoutMs: Int,
        protocol: WhoisProtocol,
    ): NetworkResult<WhoisResult> {
        if (query.isBlank()) return NetworkResult.error(ErrorCode.QUERY_BLANK, developerMessage = "Query must not be blank")
        if (timeoutMs !in 500..30_000) return NetworkResult.error(
            ErrorCode.TIMEOUT_OUT_OF_RANGE,
            developerMessage = TIMEOUT_RANGE_MESSAGE,
            args = listOf(500, 30_000),
        )
        return lookup(query, timeoutMs, WhoisOperation.newSession(timeoutMs, clock), protocol)
    }

    override suspend fun lookup(
        query: String,
        timeoutMs: Int,
        operationSession: OperationSession,
    ): NetworkResult<WhoisResult> = lookup(query, timeoutMs, operationSession, WhoisProtocol.AUTO)

    @Suppress("kotlin:S3776")
    override suspend fun lookup(
        query: String,
        timeoutMs: Int,
        operationSession: OperationSession,
        protocol: WhoisProtocol,
    ): NetworkResult<WhoisResult> {
        if (timeoutMs < 500) return NetworkResult.error(
            ErrorCode.TIMEOUT_OUT_OF_RANGE,
            developerMessage = TIMEOUT_RANGE_MESSAGE,
            args = listOf(500, 30_000),
        )
        if (timeoutMs > 30_000) return NetworkResult.error(
            ErrorCode.TIMEOUT_OUT_OF_RANGE,
            developerMessage = TIMEOUT_RANGE_MESSAGE,
            args = listOf(500, 30_000),
        )
        val normalizedQuery = WhoisQueryTypeDetector.normalize(query)
            ?: return NetworkResult.error(
                ErrorCode.WHOIS_INVALID_QUERY,
                developerMessage = "Enter a valid domain, IP address, or ASN without spaces",
            )
        if (protocol == WhoisProtocol.RDAP && rdapClient == null) {
            return NetworkResult.error(ErrorCode.WHOIS_UNAVAILABLE, developerMessage = "RDAP is unavailable")
        }

        val session = operationSession
        val responseBudget = WhoisResponseBudget(session.budget.maxResponseBytes)
        return try {
            // A chain contains at most three hops. Keep each socket operation bounded
            // by timeoutMs and cap the whole lookup at three such timeouts. OperationRunner
            // shares this monotonic total deadline and preserves parent cancellation.
            OperationRunner.run(session) {
                withContext(Dispatchers.IO) {
                    val start = clock.nowNanos()
                    var rdapFallbackReason: String? = null
                    if (protocol != WhoisProtocol.WHOIS && rdapClient != null) {
                        val rdapResult = tryRdapLookup(
                            client = rdapClient,
                            query = if (normalizedQuery.type == WhoisQueryType.DOMAIN) {
                                extractRegistrableDomain(normalizedQuery.value)
                            } else normalizedQuery.value,
                            resultQuery = normalizedQuery.value,
                            queryType = normalizedQuery.type,
                            start = start,
                            budget = session.budget,
                            operationId = session.budget.operationId,
                            responseBudget = responseBudget,
                            allowFallback = protocol == WhoisProtocol.AUTO,
                            onFallback = { rdapFallbackReason = it },
                        )
                        if (rdapResult != null) return@withContext rdapResult
                    }
                    if (protocol == WhoisProtocol.RDAP) {
                        return@withContext NetworkResult.error(
                            ErrorCode.WHOIS_NO_RESULT,
                            developerMessage = "RDAP lookup returned no result",
                        )
                    }
                    val whoisResult =
                        when (normalizedQuery.type) {
                            WhoisQueryType.DOMAIN -> {
                                performDomainLookup(
                                    normalizedQuery.value,
                                    timeoutMs,
                                    start,
                                    session.budget,
                                    session.budget.operationId,
                                    responseBudget,
                                )
                            }

                            WhoisQueryType.IPV4, WhoisQueryType.IPV6, WhoisQueryType.ASN -> {
                                performIpAsnLookup(
                                    normalizedQuery.value,
                                    normalizedQuery.type,
                                    timeoutMs,
                                    start,
                                    session.budget,
                                    session.budget.operationId,
                                    responseBudget,
                                )
                            }
                        }
                    // Auto mode: keep the RDAP error visible when WHOIS answered instead.
                    val reason = rdapFallbackReason
                    val successful = whoisResult as? NetworkResult.Success
                    if (reason != null && successful != null) {
                        NetworkResult.Success(successful.data.copy(rdapFallbackReason = reason))
                    } else {
                        whoisResult
                    }
                }
            }
        } catch (e: OperationDeadlineExceededException) {
            NetworkResult.error(
                ErrorCode.WHOIS_LOOKUP_FAILED,
                developerMessage = "WHOIS lookup exceeded its total deadline",
                cause = e,
            )
        } catch (e: OperationCancellationException) {
            if (e.reason == CancellationReason.DEADLINE_EXCEEDED) {
                NetworkResult.error(
                    ErrorCode.WHOIS_LOOKUP_FAILED,
                    developerMessage = "WHOIS lookup exceeded its total deadline",
                    cause = e,
                )
            } else if (e.reason == CancellationReason.PARENT_CANCELLED && e.cause is CancellationException) {
                // OperationRunner records cancellation from a blocking adapter as a
                // parent reason; retain the adapter's original cancellation contract.
                val originalCancellation = e.cause as CancellationException
                throw originalCancellation
            } else {
                throw e
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            NetworkResult.error(
                ErrorCode.WHOIS_LOOKUP_FAILED,
                developerMessage = e.message ?: "WHOIS lookup failed",
                cause = e,
            )
        }
    }

    /** Returns a mapped success, or null when ordinary RDAP failures should use WHOIS. */
    @Suppress("kotlin:S107", "kotlin:S3776")
    private suspend fun tryRdapLookup(
        onFallback: (String) -> Unit,
        client: RdapClient,
        query: String,
        resultQuery: String,
        queryType: WhoisQueryType,
        start: Long,
        budget: OperationBudget,
        operationId: OperationId,
        responseBudget: WhoisResponseBudget,
        allowFallback: Boolean,
    ): NetworkResult<WhoisResult>? {
        budget.throwIfExpired()
        val lookup = try {
            client.lookup(query, queryType) { bodyBytes -> responseBudget.consume(bodyBytes) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (deadline: OperationDeadlineExceededException) {
            throw deadline
        } catch (budgetExceeded: WhoisResponseBudgetExceededException) {
            throw budgetExceeded
        } catch (tooLarge: RdapResponseTooLargeException) {
            throw tooLarge
        } catch (failure: RdapHttpException) {
            budget.throwIfExpired()
            ensureCurrentOperationActive()
            if (!allowFallback) throw failure
            onFallback(rdapFailureReason(failure))
            return null
        } catch (failure: Exception) {
            // The operation runner cancels this suspended exchange when its shared deadline
            // expires. Check explicitly as well before allowing fallback to consume that time.
            budget.throwIfExpired()
            ensureCurrentOperationActive()
            if (!allowFallback) throw failure
            onFallback(rdapFailureReason(failure))
            return null
        }

        budget.throwIfExpired()
        ensureCurrentOperationActive()
        if (lookup is RdapLookupResult.Unsupported) {
            budget.throwIfExpired()
            ensureCurrentOperationActive()
            if (!allowFallback) throw IOException("RDAP record was not found")
            onFallback("RDAP has no record for this query")
            return null
        }

        lookup as RdapLookupResult.Found
        val elapsed = clock.elapsedMillisSince(start)
        val mapped = try {
            RdapMapper.map(
                rawJson = lookup.rawJson,
                query = resultQuery,
                queryType = queryType,
                serverHost = lookup.finalResponseHost,
                queryTimeMs = elapsed,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (deadline: OperationDeadlineExceededException) {
            throw deadline
        } catch (failure: Exception) {
            budget.throwIfExpired()
            ensureCurrentOperationActive()
            if (!allowFallback) throw failure
            onFallback(rdapFailureReason(failure))
            return null
        }

        val hop = mapped.hops.single().copy(operationId = operationId)
        ensureCurrentOperationActive()
        _hopProgress.emit(hop)
        return NetworkResult.Success(mapped.copy(hops = listOf(hop)))
    }

    @Suppress("kotlin:S3776")
    private suspend fun performDomainLookup(
        domain: String,
        timeoutMs: Int,
        overallStart: Long,
        budget: OperationBudget,
        operationId: OperationId,
        responseBudget: WhoisResponseBudget,
    ): NetworkResult<WhoisResult> {
        // Strip subdomains — WHOIS registries only know about the registrable domain (eTLD+1)
        val registrableDomain = extractRegistrableDomain(domain)
        val hops = mutableListOf<WhoisHop>()

        // Hop 1 — IANA
        val ianaHop = try {
            queryServer(IANA_SERVER, registrableDomain, timeoutMs, budget, responseBudget)
        } catch (e: CancellationException) {
            throw e
        } catch (e: OperationDeadlineExceededException) {
            throw e
        } catch (e: WhoisResponseBudgetExceededException) {
            throw e
        } catch (e: Exception) {
            return NetworkResult.error(
                ErrorCode.WHOIS_LOOKUP_FAILED,
                developerMessage = "IANA lookup failed: ${e.message}",
                cause = e,
            )
        }
        val ianaReferral = WhoisResponseParser.parseReferral(ianaHop.second)
        val hop1 = WhoisHop(
            server = WhoisServer(IANA_SERVER, WhoisServerRole.IANA),
            rawResponse = ianaHop.second,
            queryTimeMs = ianaHop.first,
            referral = ianaReferral,
            operationId = operationId,
        )
        hops.add(hop1)
        ensureCurrentOperationActive()
        _hopProgress.emit(hop1)

        // Hop 2 — TLD Registry
        val registryHost = ianaReferral
            ?: getTldFallback(registrableDomain)
            ?: return buildDomainResult(domain, WhoisQueryType.DOMAIN, hops, overallStart)

        val registryHop = try {
            queryServer(registryHost, registrableDomain, timeoutMs, budget, responseBudget)
        } catch (e: CancellationException) {
            throw e
        } catch (e: OperationDeadlineExceededException) {
            throw e
        } catch (e: WhoisResponseBudgetExceededException) {
            throw e
        } catch (e: Exception) {
            val failedHop = WhoisHop(
                server = WhoisServer(registryHost, WhoisServerRole.REGISTRY),
                rawResponse = "",
                queryTimeMs = 0L,
                referral = null,
                error = e.message ?: CONNECTION_FAILED_MESSAGE,
                operationId = operationId,
            )
            hops.add(failedHop)
            ensureCurrentOperationActive()
            _hopProgress.emit(failedHop)
            return buildDomainResult(domain, WhoisQueryType.DOMAIN, hops, overallStart)
        }
        // IANA holds no registrar record. Asking it again only repeats the TLD entry, so the
        // registry record stays the source for the domain.
        val registrarReferral = WhoisResponseParser.parseRegistrarWhoisServer(registryHop.second)
        val registrarWhoisServer = registrarReferral?.takeUnless { it.equals(IANA_SERVER, ignoreCase = true) }
        val hop2 = WhoisHop(
            server = WhoisServer(registryHost, WhoisServerRole.REGISTRY),
            rawResponse = registryHop.second,
            queryTimeMs = registryHop.first,
            referral = registrarWhoisServer,
            operationId = operationId,
        )
        hops.add(hop2)
        ensureCurrentOperationActive()
        _hopProgress.emit(hop2)

        // Hop 3 — Registrar
        if (registrarWhoisServer != null) {
            val registrarHop = try {
                queryServer(registrarWhoisServer, registrableDomain, timeoutMs, budget, responseBudget)
            } catch (e: CancellationException) {
                throw e
            } catch (e: OperationDeadlineExceededException) {
                throw e
            } catch (e: WhoisResponseBudgetExceededException) {
                throw e
            } catch (e: Exception) {
                val failedHop = WhoisHop(
                    server = WhoisServer(registrarWhoisServer, WhoisServerRole.REGISTRAR),
                    rawResponse = "",
                    queryTimeMs = 0L,
                    referral = null,
                    error = e.message ?: CONNECTION_FAILED_MESSAGE,
                    operationId = operationId,
                )
                hops.add(failedHop)
                ensureCurrentOperationActive()
                _hopProgress.emit(failedHop)
                return buildDomainResult(domain, WhoisQueryType.DOMAIN, hops, overallStart)
            }
            val hop3 = WhoisHop(
                server = WhoisServer(registrarWhoisServer, WhoisServerRole.REGISTRAR),
                rawResponse = registrarHop.second,
                queryTimeMs = registrarHop.first,
                referral = null,
                operationId = operationId,
            )
            hops.add(hop3)
            ensureCurrentOperationActive()
            _hopProgress.emit(hop3)
        }

        return buildDomainResult(domain, WhoisQueryType.DOMAIN, hops, overallStart)
    }

    private suspend fun performIpAsnLookup(
        query: String,
        queryType: WhoisQueryType,
        timeoutMs: Int,
        overallStart: Long,
        budget: OperationBudget,
        operationId: OperationId,
        responseBudget: WhoisResponseBudget,
    ): NetworkResult<WhoisResult> {
        val hops = mutableListOf<WhoisHop>()

        // Hop 1 — ARIN
        val arinHop = try {
            queryServer(ARIN_SERVER, query, timeoutMs, budget, responseBudget)
        } catch (e: CancellationException) {
            throw e
        } catch (e: OperationDeadlineExceededException) {
            throw e
        } catch (e: WhoisResponseBudgetExceededException) {
            throw e
        } catch (e: Exception) {
            return NetworkResult.error(
                ErrorCode.WHOIS_LOOKUP_FAILED,
                developerMessage = "ARIN lookup failed: ${e.message}",
                cause = e,
            )
        }
        val referral = WhoisResponseParser.parseRirReferral(arinHop.second)
        val hop1 = WhoisHop(
            server = WhoisServer(ARIN_SERVER, WhoisServerRole.RIR),
            rawResponse = arinHop.second,
            queryTimeMs = arinHop.first,
            referral = referral,
            operationId = operationId,
        )
        hops.add(hop1)
        ensureCurrentOperationActive()
        _hopProgress.emit(hop1)

        // Hop 2 — Referred RIR (if any)
        if (referral != null && referral != ARIN_SERVER) {
            val referralHop = try {
                queryServer(referral, query, timeoutMs, budget, responseBudget)
            } catch (e: CancellationException) {
                throw e
            } catch (e: OperationDeadlineExceededException) {
                throw e
            } catch (e: WhoisResponseBudgetExceededException) {
                throw e
            } catch (e: Exception) {
                val failedHop = WhoisHop(
                    server = WhoisServer(referral, WhoisServerRole.RIR),
                    rawResponse = "",
                    queryTimeMs = 0L,
                    referral = null,
                    error = e.message ?: CONNECTION_FAILED_MESSAGE,
                    operationId = operationId,
                )
                hops.add(failedHop)
                ensureCurrentOperationActive()
                _hopProgress.emit(failedHop)
                return buildIpResult(query, queryType, hops, overallStart)
            }
            val hop2 = WhoisHop(
                server = WhoisServer(referral, WhoisServerRole.RIR),
                rawResponse = referralHop.second,
                queryTimeMs = referralHop.first,
                referral = null,
                operationId = operationId,
            )
            hops.add(hop2)
            ensureCurrentOperationActive()
            _hopProgress.emit(hop2)
        }

        return buildIpResult(query, queryType, hops, overallStart)
    }

    /** Only resolved public-global destinations may receive an untrusted WHOIS referral. */
    internal fun isDisallowedReferralAddress(address: java.net.InetAddress): Boolean =
        !ReservedRanges.isPublicGlobalLiteral(address.hostAddress)

    private suspend fun queryServer(
        host: String,
        query: String,
        timeoutMs: Int,
        budget: OperationBudget,
        responseBudget: WhoisResponseBudget,
    ): Pair<Long, String> {
        // OperationBudget performs an overflow-safe ceiling conversion. Adding a
        // rounding constant to a saturated Long.MAX_VALUE deadline would overflow
        // and turn a large but valid remaining budget into a negative socket timeout.
        val remainingMs = budget.remainingTimeoutMillis()
        if (remainingMs <= 0L) throw OperationDeadlineExceededException()
        // A positive remaining sub-millisecond deadline rounds up to 1 ms. Reject
        // zero because Socket.connect(timeout = 0) means "no timeout" in the JDK API.
        val remainingTimeoutMs = remainingMs
            .coerceAtMost(Int.MAX_VALUE.toLong())
            .toInt()
        ensureCurrentOperationActive()
        return WhoisBlockingTransport.query(
            host = host,
            query = query,
            port = WHOIS_PORT,
            timeoutMs = minOf(timeoutMs, remainingTimeoutMs),
            resolver = resolver,
            socketFactory = socketFactory,
            isDisallowedAddress = ::isDisallowedReferralAddress,
            responseBudget = responseBudget,
            clock = clock,
        )
    }

    private fun buildDomainResult(
        query: String,
        queryType: WhoisQueryType,
        hops: List<WhoisHop>,
        overallStart: Long
    ): NetworkResult<WhoisResult> {
        // The registry record is authoritative for the domain's lifecycle, status, name servers
        // and DNSSEC. The IANA step only describes the TLD, so it must not supply those fields.
        // A registrar record, when one answered, supplies registrar and registrant contact data.
        val successful = hops.filter { it.error == null && it.rawResponse.isNotBlank() }
        val registryRecord =
            successful.lastOrNull { it.server.role == WhoisServerRole.REGISTRY }?.rawResponse
                ?: successful.lastOrNull { it.server.role != WhoisServerRole.IANA }?.rawResponse
                ?: ""
        val contactRecord =
            successful.lastOrNull { it.server.role == WhoisServerRole.REGISTRAR }?.rawResponse
                ?: registryRecord
        val p = WhoisResponseParser
        val domainName = p.parseDomainName(registryRecord)
        return NetworkResult.Success(
            WhoisResult(
                query = query,
                queryType = queryType,
                hops = hops,
                domainName = domainName,
                notRegistered = isUnregisteredDomain(successful.map { it.rawResponse }, domainName),
                registrar = p.parseRegistrar(contactRecord),
                registrarUrl = p.parseRegistrarUrl(contactRecord),
                registeredOn = p.parseRegisteredOn(registryRecord),
                expiresOn = p.parseExpiresOn(registryRecord),
                updatedOn = p.parseUpdatedOn(registryRecord),
                nameServers = p.parseNameServers(registryRecord),
                statusCodes = p.parseStatusCodes(registryRecord),
                registrantOrg = p.parseRegistrantOrg(contactRecord),
                registrantCountry = p.parseRegistrantCountry(contactRecord),
                dnssec = p.parseDnssec(registryRecord),
                netName = null,
                netRange = null,
                orgName = null,
                country = null,
                totalQueryTimeMs = clock.elapsedMillisSince(overallStart),
            ),
        )
    }

    private fun buildIpResult(
        query: String,
        queryType: WhoisQueryType,
        hops: List<WhoisHop>,
        overallStart: Long,
    ): NetworkResult<WhoisResult> {
        val lastResponse = hops.lastOrNull { it.error == null }?.rawResponse ?: ""
        val p = WhoisResponseParser
        return NetworkResult.Success(
            WhoisResult(
                query = query,
                queryType = queryType,
                hops = hops,
                domainName = null,
                registrar = null,
                registrarUrl = null,
                registeredOn = null,
                expiresOn = null,
                updatedOn = null,
                nameServers = emptyList(),
                statusCodes = emptyList(),
                registrantOrg = null,
                registrantCountry = null,
                dnssec = null,
                netName = p.parseNetName(lastResponse),
                netRange = p.parseNetRange(lastResponse),
                orgName = p.parseOrgName(lastResponse),
                country = p.parseCountry(lastResponse),
                totalQueryTimeMs = clock.elapsedMillisSince(overallStart),
            ),
        )
    }

    /**
     * Selects the domain boundary relevant to registry WHOIS queries.
     * PRIVATE PSL rules are excluded because they describe hosted tenants,
     * not domains registered with the TLD registry.
     */
    internal fun extractRegistrableDomain(domain: String): String = PublicSuffix.domainForWhois(domain)

    private fun getTldFallback(domain: String): String? {
        val parts = domain.lowercase(java.util.Locale.ROOT).split('.')
        if (parts.size < 2) return null
        val tld = parts.last()
        val twoLevel = if (parts.size >= 3) "${parts[parts.size - 2]}.$tld" else null
        // Check two-level TLD first
        if (twoLevel != null) {
            TLD_FALLBACK[twoLevel]?.let { return it }
        }
        return TLD_FALLBACK[tld]
    }

    companion object {
        private const val WHOIS_PORT = 43
        private const val MAX_HOPS = 3
        private const val IANA_SERVER = "whois.iana.org"
        private const val ARIN_SERVER = "whois.arin.net"

        private val TLD_FALLBACK =
            mapOf(
                "com" to "whois.verisign-grs.com",
                "net" to "whois.verisign-grs.com",
                "org" to "whois.pir.org",
                "io" to "whois.nic.io",
                "co.uk" to "whois.nic.uk",
                "uk" to "whois.nic.uk",
                "de" to "whois.denic.de",
                "fr" to "whois.nic.fr",
                "edu" to "whois.educause.edu",
                "app" to "whois.nic.google",
                "dev" to "whois.nic.google",
            )
    }
}

/** The RDAP error shown when WHOIS answers instead of RDAP. */
private fun rdapFailureReason(failure: Throwable): String {
    val message = failure.message?.takeIf { it.isNotBlank() }
    return message ?: "RDAP request failed"
}
