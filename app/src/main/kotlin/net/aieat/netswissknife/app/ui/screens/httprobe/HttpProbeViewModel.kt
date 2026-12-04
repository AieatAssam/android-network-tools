package net.aieat.netswissknife.app.ui.screens.httprobe

import android.annotation.SuppressLint
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import net.aieat.netswissknife.app.data.AppPreferenceKeys
import net.aieat.netswissknife.app.data.RecentHostsRepository
import net.aieat.netswissknife.app.data.ToolSessionMemory
import net.aieat.netswissknife.app.platform.NetworkStatus
import net.aieat.netswissknife.app.platform.NetworkStatusProvider
import net.aieat.netswissknife.app.platform.NoOpNetworkStatusProvider
import net.aieat.netswissknife.app.ui.navigation.HostTool
import net.aieat.netswissknife.app.ui.navigation.ToolDestination
import net.aieat.netswissknife.app.ui.navigation.ToolHost
import net.aieat.netswissknife.app.ui.navigation.ToolIntentCodec
import net.aieat.netswissknife.app.ui.navigation.ToolSource
import net.aieat.netswissknife.core.domain.HttpProbeParams
import net.aieat.netswissknife.core.domain.HttpProbeUseCase
import net.aieat.netswissknife.core.domain.validateHttpProbeUrl
import net.aieat.netswissknife.core.network.ErrorInfo
import net.aieat.netswissknife.core.network.NetworkResult
import net.aieat.netswissknife.core.network.httprobe.CrossOriginEntityReplay
import net.aieat.netswissknife.core.network.httprobe.CurlExporter
import net.aieat.netswissknife.core.network.httprobe.HttpMethod
import net.aieat.netswissknife.core.network.httprobe.HttpProbeBlockedRedirectException
import net.aieat.netswissknife.core.network.httprobe.HttpProbeOperation
import net.aieat.netswissknife.core.network.httprobe.HttpProbeResult
import net.aieat.netswissknife.core.network.operation.CancellationReason
import net.aieat.netswissknife.core.network.operation.OperationSession
import java.util.UUID
import javax.inject.Inject

data class HeaderEntry(
    val key: String = "",
    val value: String = "",
)

data class PendingEntityReplayApproval(
    val runId: String,
    val approvalId: String,
    val destinationUrl: String,
    val method: HttpMethod,
    val statusCode: Int,
)

data class BlockedHttpRedirectWarning(
    val sourceUrl: String,
    val destinationUrl: String,
    val statusCode: Int,
    val location: String,
)

data class HttpProbeUiState(
    val url: String = "",
    val method: HttpMethod = HttpMethod.GET,
    val customHeaders: List<HeaderEntry> = emptyList(),
    val body: String = "",
    val followRedirects: Boolean = true,
    val isLoading: Boolean = false,
    val isCanceling: Boolean = false,
    val isCanceled: Boolean = false,
    val result: HttpProbeResult? = null,
    val error: String? = null,
    /** Typed cause of [error], so the screen can show localized copy. */
    val errorInfo: ErrorInfo? = null,
    val blockedRedirectWarning: BlockedHttpRedirectWarning? = null,
    val pendingEntityReplayApproval: PendingEntityReplayApproval? = null,
    val selectedTab: Int = 0,
    val headersExpanded: Boolean = false,
    val prettyJson: Boolean = false,
    /** True when [result] was restored from session memory, which keeps no request headers or body. */
    val resultFromSession: Boolean = false,
)

/** [ToolSessionMemory] slot for the HTTP Probe URL, method, redirect flag and last finished result. */
private const val HTTP_SESSION_KEY = "httpProbeSession"

/**
 * What HTTP Probe keeps when the tool is left: the URL, method, redirect flag and the last finished
 * result. Request headers and the request body are never kept (they can hold tokens), so the result is
 * stored without them; see [forSessionMemory].
 */
internal data class HttpProbeSessionSnapshot(
    val url: String,
    val method: HttpMethod,
    val followRedirects: Boolean,
    val result: HttpProbeResult?,
)

/** Drops the request headers (entered and sent), body and replay callback before a result is kept in memory. */
internal fun HttpProbeResult.forSessionMemory(): HttpProbeResult =
    copy(
        request =
            request.copy(
                headers = emptyList(),
                body = null,
                approveCrossOriginEntityReplay = null,
            ),
        sentRequestHeaders = emptyList(),
    )

@HiltViewModel
class HttpProbeViewModel
    @Inject
    constructor(
        private val useCase: HttpProbeUseCase,
        private val recentHostsRepository: RecentHostsRepository,
        private val networkStatusProvider: NetworkStatusProvider = NoOpNetworkStatusProvider,
        // Hilt supplies the owner-backed handle at runtime; this empty default supports direct unit tests.
        @param:SuppressLint("VisibleForTests")
        private val savedStateHandle: SavedStateHandle = SavedStateHandle(),
        private val sessionMemory: ToolSessionMemory = ToolSessionMemory(),
    ) : ViewModel() {
        private val restoredSession: HttpProbeSessionSnapshot? =
            sessionMemory.get<HttpProbeSessionSnapshot>(HTTP_SESSION_KEY)

        private val routeHost = savedStateHandle.get<String>("host")
        private val rawIntentArgument = savedStateHandle.get<String>("intent")
        private val typedIntent = rawIntentArgument?.let(ToolIntentCodec::decode)
        private val handoffTarget =
            (typedIntent?.destination as? ToolDestination.HostTarget)
                ?.takeIf { target ->
                    target.tool == HostTool.HTTP && target.port != null &&
                        routeHost != null && ToolHost.parse(routeHost)?.canonical == target.host.canonical
                }
        private val _hasInvalidHandoff =
            MutableStateFlow(
                (rawIntentArgument != null || routeHost != null) && handoffTarget == null &&
                    savedStateHandle.get<Boolean>(HANDOFF_RECOVERED_KEY) != true,
            )
        val hasInvalidHandoff: StateFlow<Boolean> = _hasInvalidHandoff.asStateFlow()
        private val _sourceContext =
            MutableStateFlow(
                if (savedStateHandle.get<Boolean>(HANDOFF_CONSUMED_KEY) == true) {
                    savedStateHandle
                        .get<String>(HANDOFF_SOURCE_KEY)
                        ?.let { wireName ->
                            ToolSource.entries.singleOrNull { it.wireName == wireName }
                        }?.takeIf { handoffTarget != null && typedIntent?.source == it }
                } else {
                    handoffTarget?.let { typedIntent?.source }
                },
            )
        val sourceContext: ToolSource? get() = _sourceContext.value
        val sourceContextState: StateFlow<ToolSource?> = _sourceContext.asStateFlow()

        // A handoff (route or intent) wins over the URL kept when the tool was left; a kept result is shown
        // only for the URL it was produced from.
        private val initialUrl: String =
            if (savedStateHandle.get<Boolean>(HANDOFF_CONSUMED_KEY) == true) {
                savedStateHandle.get<String>(EDITED_URL_KEY).orEmpty()
            } else {
                savedStateHandle.get<String>(EDITED_URL_KEY)
                    ?: if (_hasInvalidHandoff.value) {
                        ""
                    } else {
                        handoffTarget?.let(::httpUrlForTarget)
                            ?: restoredSession?.takeIf { handoffTarget == null }?.url.orEmpty()
                    }
            }

        private val _uiState =
            MutableStateFlow(
                HttpProbeUiState(
                    url = initialUrl,
                    method = restoredSession?.method ?: HttpMethod.GET,
                    followRedirects = restoredSession?.followRedirects ?: true,
                    result = restoredSession?.takeIf { it.url == initialUrl }?.result,
                    resultFromSession = restoredSession?.takeIf { it.url == initialUrl }?.result != null,
                ),
            )
        val uiState: StateFlow<HttpProbeUiState> = _uiState.asStateFlow()
        val networkStatus: StateFlow<NetworkStatus> = networkStatusProvider.status

        private data class ActiveReplayDecision(
            val runId: String,
            val approvalId: String,
            val decision: CompletableDeferred<Boolean>,
        )

        private var activeReplayDecision: ActiveReplayDecision? = null
        private var operationSession: OperationSession? = null

        /**
         * Set by Cancel for the current request. Once it is set, whatever the call returns (a result,
         * an error such as a timeout, or a cancellation) the request ends as canceled, not as that outcome.
         */
        private var userStopRequested = false

        init {
            if (savedStateHandle.get<Boolean>(HANDOFF_CONSUMED_KEY) != true) {
                // NavBackStackEntry arguments remain present after recreation. Snapshot the
                // initial form and provenance once so a later clear/edit cannot be replaced
                // by the original handoff route.
                savedStateHandle[EDITED_URL_KEY] = _uiState.value.url
                _sourceContext.value?.let { source ->
                    savedStateHandle[HANDOFF_SOURCE_KEY] = source.wireName
                } ?: savedStateHandle.remove<String>(HANDOFF_SOURCE_KEY)
                savedStateHandle[HANDOFF_CONSUMED_KEY] = true
            }
            addCloseable(
                LIFECYCLE_CLOSEABLE_KEY,
                AutoCloseable {
                    cancelRequest(CancellationReason.LIFECYCLE_PAUSE)
                },
            )
        }

        val recentHosts: StateFlow<List<String>> =
            flow {
                recentHostsRepository.sanitizeRecents(
                    AppPreferenceKeys.RECENT_HTTP_HOSTS,
                    ::safeHttpRecentOrigin,
                )
                emitAll(recentHostsRepository.getRecents(AppPreferenceKeys.RECENT_HTTP_HOSTS))
            }.map { entries -> entries.mapNotNull(::safeHttpRecentOrigin).distinct().take(5) }
                .catch { error ->
                    if (error is CancellationException) throw error
                    emit(emptyList())
                }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

        fun onUrlChange(url: String) {
            if (!updateRequestInput { it.copy(url = url) }) return
            savedStateHandle[EDITED_URL_KEY] = url
            // Once the user edits the URL it is no longer the handed-off destination, so the provenance
            // label would be stale.
            _sourceContext.value = null
            savedStateHandle.remove<String>(HANDOFF_SOURCE_KEY)
            if (_hasInvalidHandoff.value && validateHttpProbeUrl(url) == null) {
                savedStateHandle[HANDOFF_RECOVERED_KEY] = true
                _hasInvalidHandoff.value = false
            }
        }

        /** Clears the incoming handoff and its provenance; the blank URL survives recreation. */
        fun clearPrefill() {
            if (_uiState.value.isLoading) return
            _sourceContext.value = null
            savedStateHandle.remove<String>(HANDOFF_SOURCE_KEY)
            savedStateHandle[HANDOFF_CONSUMED_KEY] = true
            onUrlChange("")
        }

        fun onMethodChange(method: HttpMethod) {
            updateRequestInput { it.copy(method = method) }
        }

        fun onBodyChange(body: String) {
            updateRequestInput { it.copy(body = body) }
        }

        fun onFollowRedirectsToggle() {
            updateRequestInput { it.copy(followRedirects = !it.followRedirects) }
        }

        fun onTabSelected(tab: Int) = _uiState.update { it.copy(selectedTab = tab) }

        fun onPrettyJsonToggle() = _uiState.update { it.copy(prettyJson = !it.prettyJson) }

        /** Returns a shell-safe command for the current successful request, if one is available. */
        fun copyAsCurl(): String? {
            val state = _uiState.value
            if (state.resultFromSession) return null
            return state.result?.let { CurlExporter.build(it.request) }
        }

        fun respondToEntityReplayApproval(
            runId: String,
            approvalId: String,
            approved: Boolean,
        ) {
            val active = activeReplayDecision ?: return
            val pending = _uiState.value.pendingEntityReplayApproval
            if (active.runId != runId || active.approvalId != approvalId || pending == null ||
                pending.runId != runId || pending.approvalId != approvalId
            ) {
                return
            }
            active.decision.complete(approved)
        }

        fun onToggleHeadersExpanded() {
            if (_uiState.value.isLoading) return
            _uiState.update { it.copy(headersExpanded = !it.headersExpanded) }
        }

        fun addHeader() {
            updateRequestInput { it.copy(customHeaders = it.customHeaders + HeaderEntry(), headersExpanded = true) }
        }

        fun removeHeader(index: Int) {
            updateRequestInput {
                it.copy(customHeaders = it.customHeaders.toMutableList().also { list -> list.removeAt(index) })
            }
        }

        fun updateHeaderKey(
            index: Int,
            key: String,
        ) {
            updateRequestInput { state ->
                val updated = state.customHeaders.toMutableList()
                updated[index] = updated[index].copy(key = key)
                state.copy(customHeaders = updated)
            }
        }

        fun updateHeaderValue(
            index: Int,
            value: String,
        ) {
            updateRequestInput { state ->
                val updated = state.customHeaders.toMutableList()
                updated[index] = updated[index].copy(value = value)
                state.copy(customHeaders = updated)
            }
        }

        fun removeRecentHost(host: String) {
            viewModelScope.launch {
                recentHostsRepository.removeRecent(AppPreferenceKeys.RECENT_HTTP_HOSTS, host)
            }
        }

        fun clearRecentHosts() {
            viewModelScope.launch {
                recentHostsRepository.clearAll(AppPreferenceKeys.RECENT_HTTP_HOSTS)
            }
        }

        @Suppress("kotlin:S3776")
        fun send() {
            val state = _uiState.value
            if (state.url.isBlank() || state.isLoading) return

            safeHttpRecentOrigin(state.url)?.let { safeOrigin ->
                viewModelScope.launch {
                    recentHostsRepository.addRecent(AppPreferenceKeys.RECENT_HTTP_HOSTS, safeOrigin)
                }
            }
            _uiState.update {
                it.copy(
                    isLoading = true,
                    isCanceling = false,
                    isCanceled = false,
                    result = null,
                    resultFromSession = false,
                    error = null,
                    errorInfo = null,
                    blockedRedirectWarning = null,
                    selectedTab = 0,
                )
            }
            val runId = UUID.randomUUID().toString()
            val session = HttpProbeOperation.newInteractiveSession()
            operationSession = session
            userStopRequested = false

            viewModelScope.launch {
                val headers =
                    state.customHeaders
                        .filter { it.key.isNotBlank() }
                        .map { it.key.trim() to it.value.trim() }

                try {
                    val result =
                        useCase(
                            HttpProbeParams(
                                url = state.url.trim(),
                                method = state.method,
                                headers = headers,
                                body = state.body.takeIf { it.isNotBlank() && state.method.supportsBody },
                                followRedirects = state.followRedirects,
                                approveCrossOriginEntityReplay = { replay ->
                                    val approvalId = UUID.randomUUID().toString()
                                    val decision = CompletableDeferred<Boolean>()
                                    val active = ActiveReplayDecision(runId, approvalId, decision)
                                    activeReplayDecision = active
                                    _uiState.update { current ->
                                        current.copy(
                                            pendingEntityReplayApproval =
                                                PendingEntityReplayApproval(
                                                    runId = runId,
                                                    approvalId = approvalId,
                                                    destinationUrl = replay.destinationUrl,
                                                    method = replay.method,
                                                    statusCode = replay.statusCode,
                                                ),
                                        )
                                    }
                                    try {
                                        decision.await()
                                    } finally {
                                        if (activeReplayDecision == active) activeReplayDecision = null
                                        _uiState.update { current ->
                                            val pending = current.pendingEntityReplayApproval
                                            if (pending?.runId == runId && pending.approvalId == approvalId) {
                                                current.copy(pendingEntityReplayApproval = null)
                                            } else {
                                                current
                                            }
                                        }
                                    }
                                },
                            ),
                            session,
                        )

                    _uiState.update { current ->
                        if (userStopRequested) return@update current.canceled()
                        when (result) {
                            is NetworkResult.Success -> {
                                current.copy(
                                    isLoading = false,
                                    isCanceling = false,
                                    isCanceled = false,
                                    result = result.data,
                                    blockedRedirectWarning = null,
                                    pendingEntityReplayApproval = null,
                                    selectedTab = 0,
                                )
                            }

                            is NetworkResult.Error -> {
                                val blocked = result.cause as? HttpProbeBlockedRedirectException
                                current.copy(
                                    isLoading = false,
                                    isCanceling = false,
                                    isCanceled = false,
                                    pendingEntityReplayApproval = null,
                                    error = result.message.takeUnless { blocked != null },
                                    errorInfo = result.info.takeUnless { blocked != null },
                                    blockedRedirectWarning =
                                        blocked?.let {
                                            BlockedHttpRedirectWarning(
                                                sourceUrl = it.sourceUrl,
                                                destinationUrl = it.destinationUrl,
                                                statusCode = it.statusCode,
                                                location = it.location,
                                            )
                                        },
                                )
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    if (userStopRequested || session.cancellationReason == CancellationReason.USER_STOP) {
                        _uiState.update { it.canceled() }
                    }
                    throw e
                } catch (e: Exception) {
                    val detail =
                        e.message?.trim().takeUnless { it.isNullOrEmpty() }
                            ?: e::class.simpleName
                            ?: "Unknown request error"
                    _uiState.update {
                        // A transport error reported after Cancel (for example an IOException from a
                        // cancelled call) is still the user's cancel, not a failure.
                        if (userStopRequested) return@update it.canceled()
                        it.copy(
                            isLoading = false,
                            isCanceling = false,
                            isCanceled = false,
                            pendingEntityReplayApproval = null,
                            error = "Request failed: $detail",
                            errorInfo = null,
                        )
                    }
                } finally {
                    if (operationSession === session) operationSession = null
                }
            }
        }

        fun cancel() {
            val state = _uiState.value
            if (!state.isLoading || state.isCanceling) return
            userStopRequested = true
            _uiState.update { it.copy(isCanceling = true) }
            cancelRequest(CancellationReason.USER_STOP)
        }

        private fun HttpProbeUiState.canceled(): HttpProbeUiState =
            copy(
                isLoading = false,
                isCanceling = false,
                isCanceled = true,
                result = null,
                error = null,
                errorInfo = null,
                blockedRedirectWarning = null,
                pendingEntityReplayApproval = null,
            )

        private fun cancelRequest(reason: CancellationReason) {
            operationSession?.let { session ->
                operationSession = null
                runCatching { session.cancel(reason) }
            }
        }

        /** Applies a real request-parameter edit only while idle and discards output for old input. */
        private fun updateRequestInput(transform: (HttpProbeUiState) -> HttpProbeUiState): Boolean {
            while (true) {
                val current = _uiState.value
                if (current.isLoading) return false
                val updated = transform(current)
                if (updated == current) return false
                val next =
                    updated.copy(
                        isCanceling = false,
                        isCanceled = false,
                        result = null,
                        resultFromSession = false,
                        error = null,
                        errorInfo = null,
                        blockedRedirectWarning = null,
                        pendingEntityReplayApproval = null,
                        selectedTab = 0,
                    )
                if (_uiState.compareAndSet(current, next)) return true
            }
        }

        override fun onCleared() {
            cancelRequest(CancellationReason.LIFECYCLE_PAUSE)
            // A request still running is cancelled and not kept as running; headers and body are never kept.
            val state = _uiState.value
            val kept = state.result?.takeIf { !state.isLoading && !state.isCanceling }
            sessionMemory.put(
                HTTP_SESSION_KEY,
                HttpProbeSessionSnapshot(
                    url = state.url,
                    method = state.method,
                    followRedirects = state.followRedirects,
                    result = kept?.forSessionMemory(),
                ),
            )
        }

        private companion object {
            const val LIFECYCLE_CLOSEABLE_KEY = "http_probe_operation_lifecycle"
            const val EDITED_URL_KEY = "editedHttpUrl"
            const val HANDOFF_CONSUMED_KEY = "httpHandoffConsumed"
            const val HANDOFF_SOURCE_KEY = "httpHandoffSource"
            const val HANDOFF_RECOVERED_KEY = "handoffRecovered"
        }
    }

/**
 * The URL prefilled from a mDNS or LAN handoff. 443 and 8443 are the conventional TLS ports and get
 * https (443 uses the default port in the URL); every other port, such as plain-HTTP 80 or 8080,
 * gets http. The screen warns before a plain-HTTP request is sent.
 */
private const val HTTPS_DEFAULT_PORT = 443
private const val HTTPS_ALTERNATE_PORT = 8443
private const val HTTP_DEFAULT_PORT = 80

internal fun httpUrlForTarget(target: ToolDestination.HostTarget): String {
    val host =
        target.host.canonical.let { canonical ->
            val address = canonical.removeSurrounding("[", "]")
            if (':' in address) "[${address.replace("%", "%25")}]" else address
        }
    return when (val port = requireNotNull(target.port).value) {
        HTTPS_DEFAULT_PORT -> "https://$host/"
        HTTPS_ALTERNATE_PORT -> "https://$host:$HTTPS_ALTERNATE_PORT/"
        HTTP_DEFAULT_PORT -> "http://$host/"
        else -> "http://$host:$port/"
    }
}
