package net.aieat.netswissknife.app.ui.screens.portscan

import android.annotation.SuppressLint
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import net.aieat.netswissknife.app.data.AppPreferenceKeys
import net.aieat.netswissknife.app.data.RecentHostsRepository
import net.aieat.netswissknife.app.data.ToolSessionMemory
import net.aieat.netswissknife.app.data.purgeInvalidHostRecents
import net.aieat.netswissknife.app.data.validHostRecents
import net.aieat.netswissknife.app.platform.LinkInfoProvider
import net.aieat.netswissknife.app.platform.LiteralDestinationClassifier
import net.aieat.netswissknife.app.platform.OperationAvailability
import net.aieat.netswissknife.app.ui.navigation.HostTool
import net.aieat.netswissknife.app.ui.navigation.ToolDestination
import net.aieat.netswissknife.app.ui.navigation.ToolHost
import net.aieat.netswissknife.app.ui.navigation.ToolIntentCodec
import net.aieat.netswissknife.app.ui.navigation.ToolSource
import net.aieat.netswissknife.app.util.enumFromSavedName
import net.aieat.netswissknife.core.domain.PortScanDeadlineBudget
import net.aieat.netswissknife.core.domain.PortScanFlowResult
import net.aieat.netswissknife.core.domain.PortScanParams
import net.aieat.netswissknife.core.domain.PortScanPreset
import net.aieat.netswissknife.core.domain.PortScanUseCase
import net.aieat.netswissknife.core.network.ErrorCode
import net.aieat.netswissknife.core.network.ErrorInfo
import net.aieat.netswissknife.core.network.HostValidator
import net.aieat.netswissknife.core.network.MonotonicClock
import net.aieat.netswissknife.core.network.SystemMonotonicClock
import net.aieat.netswissknife.core.network.elapsedMillisSince
import net.aieat.netswissknife.core.network.operation.CancellationReason
import net.aieat.netswissknife.core.network.operation.OperationDeadlineExceededException
import net.aieat.netswissknife.core.network.operation.OperationRequirement
import net.aieat.netswissknife.core.network.operation.OperationSession
import net.aieat.netswissknife.core.network.portscan.PortScanOperationBudget
import net.aieat.netswissknife.core.network.portscan.PortScanResult
import net.aieat.netswissknife.core.network.portscan.PortScanSummary
import net.aieat.netswissknife.core.network.portscan.PortStatus
import javax.inject.Inject

object PortScanDefaults {
    const val CONCURRENCY = 50
}

/** All possible UI states for the port scanner screen. */
sealed interface PortScanUiState {
    object Idle : PortScanUiState

    data class Scanning(
        val liveResults: List<PortScanResult>,
        val scannedCount: Int,
        val totalCount: Int,
        val resolvedIp: String? = null,
        val openCount: Int = liveResults.count { it.status == PortStatus.OPEN },
        val progress: Float = if (totalCount > 0) scannedCount.toFloat() / totalCount else 0f,
    ) : PortScanUiState

    data class Finished(
        val summary: PortScanSummary,
        val completion: Completion = Completion.COMPLETE,
        /** Ports the stopped scan was asked to probe; null when the scan was not stopped early. */
        val requestedPorts: Int? = null,
    ) : PortScanUiState

    /** [message] is the developer text; the screen shows [info] through ErrorTextMapper when it is set. */
    data class Error(
        val message: String,
        val info: ErrorInfo? = null,
        val isBudgetLimit: Boolean = false,
    ) : PortScanUiState

    enum class Completion { COMPLETE, USER_STOPPED, DEADLINE }
}

/** Interval between progress emissions while probes are running; the final state is always exact. */
internal const val SCAN_UI_INTERVAL_MS = 100L
private const val SCAN_UI_INTERVAL_NANOS = SCAN_UI_INTERVAL_MS * 1_000_000L

/** SavedStateHandle keys for the port scan form inputs; they survive process death and rotation. */
private const val PORT_PRESET_KEY = "portPreset"
private const val PORT_START_KEY = "portStartPort"
private const val PORT_END_KEY = "portEndPort"
private const val PORT_TIMEOUT_KEY = "portTimeoutMs"
private const val PORT_CONCURRENCY_KEY = "portConcurrency"
private const val PORT_AGGRESSIVE_KEY = "portAggressiveProbes"

/** [ToolSessionMemory] slot holding the last port scan form and its finished result. */
private const val PORT_SESSION_KEY = "portScanSession"

/**
 * The port scan form and its last finished result, kept in [ToolSessionMemory] when the tool is
 * left. A result is restored only while the restored host still matches the one it scanned.
 */
internal data class PortScanSessionSnapshot(
    val host: String,
    val preset: PortScanPreset,
    val startPort: String,
    val endPort: String,
    val timeoutMs: Int,
    val concurrency: Int,
    val aggressiveProbes: Boolean,
    val finished: PortScanUiState.Finished?,
)

@HiltViewModel
class PortScanViewModel
    @Inject
    constructor(
        private val portScanUseCase: PortScanUseCase,
        private val dataStore: DataStore<Preferences>,
        private val recentHostsRepository: RecentHostsRepository,
        // Hilt supplies the owner-backed handle at runtime; this empty default supports direct unit tests.
        @param:SuppressLint("VisibleForTests")
        private val savedStateHandle: SavedStateHandle = SavedStateHandle(),
        private val monotonicClock: MonotonicClock = SystemMonotonicClock,
        private val linkInfoProvider: LinkInfoProvider = LinkInfoProvider({ true }, { true }),
        private val sessionMemory: ToolSessionMemory = ToolSessionMemory(),
    ) : ViewModel() {
        companion object {
            private const val HANDOFF_CONSUMED_KEY = "portsHandoffConsumed"
            private const val HANDOFF_SOURCE_KEY = "portsHandoffSource"
            private const val EDITED_HOST_KEY = "editedHost"
        }

        private val rawIntentArgument = savedStateHandle.get<String>("intent")
        private val hasIntentArgument = rawIntentArgument != null
        private val decodedIntent = rawIntentArgument?.let(ToolIntentCodec::decode)
        private val intentHost =
            (decodedIntent?.destination as? ToolDestination.HostTarget)
                ?.takeIf { it.tool == HostTool.PORTS }
        private val routeHost = savedStateHandle.get<String>("host")
        private val routeArgumentsMatch =
            !hasIntentArgument || (
                intentHost != null &&
                    (routeHost == null || ToolHost.parse(routeHost)?.canonical == intentHost.host.canonical)
            )

        /** True when an invalid typed route has not yet been replaced by a valid user edit. */
        private val _hasInvalidHandoff =
            MutableStateFlow(
                hasIntentArgument && !routeArgumentsMatch && savedStateHandle.get<Boolean>("handoffRecovered") != true,
            )
        val hasInvalidHandoff: StateFlow<Boolean> = _hasInvalidHandoff.asStateFlow()

        private val inboundIntent = decodedIntent.takeIf { routeArgumentsMatch }
        private val _sourceContext =
            MutableStateFlow(
                if (savedStateHandle.get<Boolean>(HANDOFF_CONSUMED_KEY) == true) {
                    savedStateHandle
                        .get<String>(HANDOFF_SOURCE_KEY)
                        ?.let { wireName ->
                            ToolSource.entries.singleOrNull { it.wireName == wireName }
                        }?.takeIf { inboundIntent?.source == it }
                } else {
                    inboundIntent?.source
                },
            )

        /** Context for a prefilled handoff, retained only while its form value is retained. */
        val sourceContext: ToolSource? get() = _sourceContext.value
        val sourceContextState: StateFlow<ToolSource?> = _sourceContext.asStateFlow()

        // Restore inputs before the defaults: a SavedStateHandle value (process death) wins over the
        // snapshot kept when the tool was left, and both win over the DataStore defaults in init.
        private val restoredSession: PortScanSessionSnapshot? =
            sessionMemory.get<PortScanSessionSnapshot>(PORT_SESSION_KEY)
        private val restoredTimeoutMs: Int? =
            savedStateHandle.get<Int>(PORT_TIMEOUT_KEY) ?: restoredSession?.timeoutMs
        private val restoredConcurrency: Int? =
            savedStateHandle.get<Int>(PORT_CONCURRENCY_KEY) ?: restoredSession?.concurrency

        private val _uiState = MutableStateFlow<PortScanUiState>(PortScanUiState.Idle)
        val uiState: StateFlow<PortScanUiState> = _uiState.asStateFlow()

        // ── Form state ────────────────────────────────────────────────────────────

        private val _host = MutableStateFlow("")
        val host: StateFlow<String> = _host.asStateFlow()

        private val _selectedPreset =
            MutableStateFlow(
                enumFromSavedName(savedStateHandle.get<String>(PORT_PRESET_KEY), PortScanPreset.entries)
                    ?: restoredSession?.preset
                    ?: PortScanPreset.COMMON,
            )
        val selectedPreset: StateFlow<PortScanPreset> = _selectedPreset.asStateFlow()

        private val _startPort =
            MutableStateFlow(savedStateHandle.get<String>(PORT_START_KEY) ?: restoredSession?.startPort ?: "1")
        val startPort: StateFlow<String> = _startPort.asStateFlow()

        private val _endPort =
            MutableStateFlow(savedStateHandle.get<String>(PORT_END_KEY) ?: restoredSession?.endPort ?: "1024")
        val endPort: StateFlow<String> = _endPort.asStateFlow()

        private val _timeoutMs = MutableStateFlow(restoredTimeoutMs ?: 2000)
        val timeoutMs: StateFlow<Int> = _timeoutMs.asStateFlow()

        private val _concurrency = MutableStateFlow(restoredConcurrency ?: PortScanDefaults.CONCURRENCY)
        val concurrency: StateFlow<Int> = _concurrency.asStateFlow()

        private val _aggressiveProbes =
            MutableStateFlow(
                savedStateHandle.get<Boolean>(PORT_AGGRESSIVE_KEY) ?: restoredSession?.aggressiveProbes ?: true,
            )
        val aggressiveProbes: StateFlow<Boolean> = _aggressiveProbes.asStateFlow()

        val recentHosts: StateFlow<List<String>> =
            recentHostsRepository
                .getRecents(AppPreferenceKeys.RECENT_PORTS_HOSTS)
                .validHostRecents()
                .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

        init {
            viewModelScope.launch {
                recentHostsRepository.purgeInvalidHostRecents(AppPreferenceKeys.RECENT_PORTS_HOSTS)
            }
        }

        private var scanJob: Job? = null
        private var scanStartedAtNanos: Long? = null
        private var scanOperationSession: OperationSession? = null

        /** Host the running scan was started with; partial results and reports use it, not the form. */
        private var scanHost: String = ""

        /** Every result received by the running scan, kept outside the UI state so no emission can drop one. */
        private val scanResults = mutableListOf<PortScanResult>()
        private var scanOpenCount = 0
        private var scanScannedCount = 0
        private var scanUiEmitNanos = 0L
        private var scanUiFlushJob: Job? = null

        init {
            val handoffConsumed = savedStateHandle.get<Boolean>(HANDOFF_CONSUMED_KEY) == true
            val restoredEdit = savedStateHandle.get<String>(EDITED_HOST_KEY)
            if (handoffConsumed) {
                // Navigation keeps route arguments across recreation; once consumed,
                // the saved form snapshot is authoritative, including an intentional blank.
                _host.value = restoredEdit.orEmpty()
            } else {
                // Back and return brings no route argument, so the host left behind is the fallback.
                val initialHost =
                    when {
                        restoredEdit != null -> restoredEdit
                        _hasInvalidHandoff.value -> null
                        hasIntentArgument -> intentHost?.host?.value
                        else -> routeHost ?: restoredSession?.host?.takeIf { it.isNotBlank() }
                    }
                initialHost?.let { host ->
                    _host.value = host
                    savedStateHandle[EDITED_HOST_KEY] = host
                }
                _sourceContext.value?.let { source ->
                    savedStateHandle[HANDOFF_SOURCE_KEY] = source.wireName
                } ?: savedStateHandle.remove<String>(HANDOFF_SOURCE_KEY)
                savedStateHandle[HANDOFF_CONSUMED_KEY] = true
            }
            // A finished result is shown again only for the host it scanned.
            restoredSession?.takeIf { it.host == _host.value }?.finished?.let { _uiState.value = it }
            viewModelScope.launch {
                val prefs = dataStore.data.first()
                if (restoredTimeoutMs == null) {
                    _timeoutMs.value = prefs[AppPreferenceKeys.DEFAULT_TIMEOUT_MS] ?: 2_000
                }
                if (restoredConcurrency == null) {
                    _concurrency.value =
                        (prefs[AppPreferenceKeys.DEFAULT_CONCURRENCY] ?: PortScanDefaults.CONCURRENCY)
                            .coerceIn(1, 500)
                }
            }
        }

        // ── User actions ──────────────────────────────────────────────────────────

        fun onHostChange(value: String) {
            // The clear icon routes through onHostChange(""); do not discard a
            // handoff while its scan still owns an active operation session.
            // The host of a running scan is fixed; the field is also disabled on screen.
            if (_uiState.value is PortScanUiState.Scanning || (value.isEmpty() && scanOperationSession != null)) {
                return
            }
            _host.value = value
            savedStateHandle[EDITED_HOST_KEY] = value
            // A finished or failed result describes the previous host; do not leave it on screen.
            if (_uiState.value !is PortScanUiState.Scanning && _uiState.value !is PortScanUiState.Idle) {
                _uiState.value = PortScanUiState.Idle
            }
            if (value.isEmpty()) {
                _sourceContext.value = null
                savedStateHandle.remove<String>(HANDOFF_SOURCE_KEY)
                savedStateHandle[HANDOFF_CONSUMED_KEY] = true
            }
            if (_hasInvalidHandoff.value && HostValidator.normalize(value) != null) {
                savedStateHandle["handoffRecovered"] = true
                _hasInvalidHandoff.value = false
            }
        }

        /** Clear a supplied handoff while recording the blank form as the consumed state. */
        fun clearPrefill() {
            if (scanOperationSession != null || _uiState.value is PortScanUiState.Scanning) return
            _host.value = ""
            _sourceContext.value = null
            savedStateHandle[EDITED_HOST_KEY] = ""
            savedStateHandle.remove<String>(HANDOFF_SOURCE_KEY)
            savedStateHandle[HANDOFF_CONSUMED_KEY] = true
        }

        fun onPresetChange(preset: PortScanPreset) {
            dropBudgetRefusal()
            _selectedPreset.value = preset
            savedStateHandle[PORT_PRESET_KEY] = preset.name
        }

        fun onStartPortChange(value: String) {
            dropBudgetRefusal()
            _startPort.value = value
            savedStateHandle[PORT_START_KEY] = value
        }

        fun onEndPortChange(value: String) {
            dropBudgetRefusal()
            _endPort.value = value
            savedStateHandle[PORT_END_KEY] = value
        }

        fun onTimeoutChange(value: Int) {
            dropBudgetRefusal()
            _timeoutMs.value = value
            savedStateHandle[PORT_TIMEOUT_KEY] = value
        }

        fun onConcurrencyChange(value: Int) {
            dropBudgetRefusal()
            _concurrency.value = value.coerceIn(1, 500)
            savedStateHandle[PORT_CONCURRENCY_KEY] = _concurrency.value
        }

        /** A budget refusal describes the inputs that caused it, so it is dropped once they change. */
        private fun dropBudgetRefusal() {
            val state = _uiState.value
            if (state is PortScanUiState.Error && state.isBudgetLimit) _uiState.value = PortScanUiState.Idle
        }

        fun onAggressiveProbesChange(value: Boolean) {
            _aggressiveProbes.value = value
            savedStateHandle[PORT_AGGRESSIVE_KEY] = value
        }

        fun removeRecentHost(host: String) {
            viewModelScope.launch {
                recentHostsRepository.removeRecent(AppPreferenceKeys.RECENT_PORTS_HOSTS, host)
            }
        }

        fun clearRecentHosts() {
            viewModelScope.launch {
                recentHostsRepository.clearAll(AppPreferenceKeys.RECENT_PORTS_HOSTS)
            }
        }

        fun onClear() {
            cancelScan(CancellationReason.USER_STOP)
            scanJob?.cancel()
            cancelScanProgressFlush()
            scanStartedAtNanos = null
            _uiState.value = PortScanUiState.Idle
        }

        fun onStopScan() {
            val session = scanOperationSession ?: return
            cancelPreservingExpiredDeadline(session, CancellationReason.USER_STOP)
            when (session.cancellationReason) {
                CancellationReason.DEADLINE_EXCEEDED -> Unit

                // Let the winning deadline publish its terminal state.
                null -> Unit

                // The operation already finished; let its queued Complete event reach the UI.
                else -> finishPartialScan()
            }
        }

        /**
         * Stops socket probes when the screen leaves the foreground. A configuration change
         * (rotation, theme or density change) also pauses the Activity, but the ViewModel and its
         * scan survive it, so the caller passes [configurationChange] and the scan keeps going.
         */
        fun onLifecyclePause(configurationChange: Boolean = false) {
            if (configurationChange) return
            val session = scanOperationSession ?: return
            cancelPreservingExpiredDeadline(session, CancellationReason.LIFECYCLE_PAUSE)
            when (session.cancellationReason) {
                CancellationReason.DEADLINE_EXCEEDED -> Unit
                null -> Unit
                else -> finishPartialScan()
            }
        }

        /** Give an elapsed monotonic deadline its first-wins reason before Stop/Pause can claim it. */
        private fun cancelPreservingExpiredDeadline(
            session: OperationSession,
            requestedReason: CancellationReason,
        ) {
            val reason =
                try {
                    session.budget.throwIfExpired()
                    requestedReason
                } catch (_: OperationDeadlineExceededException) {
                    CancellationReason.DEADLINE_EXCEEDED
                }
            session.cancel(reason)
        }

        private fun cancelScan(reason: CancellationReason) {
            scanOperationSession?.let { session ->
                scanOperationSession = null
                session.cancel(reason)
            }
        }

        private fun finishPartialScan() {
            val current = _uiState.value
            if (current is PortScanUiState.Scanning) {
                cancelScanProgressFlush()
                val startedAtNanos = scanStartedAtNanos ?: monotonicClock.nowNanos()
                val partial =
                    partialSummary(
                        host = scanHost,
                        resolvedIp = current.resolvedIp,
                        results = scanResults.toList(),
                        durationMs = monotonicClock.elapsedMillisSince(startedAtNanos),
                    )
                scanStartedAtNanos = null
                _uiState.value =
                    PortScanUiState.Finished(
                        summary = partial,
                        completion = PortScanUiState.Completion.USER_STOPPED,
                        requestedPorts = current.totalCount.takeIf { it > 0 },
                    )
            }
        }

        private fun partialSummary(
            host: String,
            resolvedIp: String?,
            results: List<PortScanResult>,
            durationMs: Long,
        ): PortScanSummary =
            PortScanSummary(
                host = host,
                resolvedIp = resolvedIp,
                scannedPorts = results.map { it.port },
                openPorts = results.count { it.status == PortStatus.OPEN },
                closedPorts = results.count { it.status == PortStatus.CLOSED },
                filteredPorts = results.count { it.status == PortStatus.FILTERED },
                scanDurationMs = durationMs,
                results = results.sortedBy { it.port },
            )

        /** Publishes the running scan's state now, using the results collected so far. */
        private fun publishScanProgress() {
            cancelScanProgressFlush()
            emitScanProgress()
        }

        /**
         * Publishes at most one progress state per [SCAN_UI_INTERVAL_MS]. A result that arrives inside
         * the window is published by a trailing job, so a slow final probe never leaves the count stale.
         */
        private fun scheduleScanProgress() {
            val sinceLastNanos = monotonicClock.nowNanos() - scanUiEmitNanos
            if (sinceLastNanos >= SCAN_UI_INTERVAL_NANOS) {
                publishScanProgress()
                return
            }
            if (scanUiFlushJob != null) return
            val remainingMs = ((SCAN_UI_INTERVAL_NANOS - sinceLastNanos) / 1_000_000L).coerceAtLeast(1L)
            scanUiFlushJob =
                viewModelScope.launch {
                    delay(remainingMs)
                    scanUiFlushJob = null
                    emitScanProgress()
                }
        }

        private fun emitScanProgress() {
            val current = _uiState.value as? PortScanUiState.Scanning ?: return
            scanUiEmitNanos = monotonicClock.nowNanos()
            _uiState.value =
                PortScanUiState.Scanning(
                    liveResults = scanResults.toList(),
                    scannedCount = scanScannedCount,
                    totalCount = current.totalCount,
                    resolvedIp = current.resolvedIp,
                    openCount = scanOpenCount,
                )
        }

        private fun cancelScanProgressFlush() {
            scanUiFlushJob?.cancel()
            scanUiFlushJob = null
        }

        @Suppress("kotlin:S3776")
        fun startScan() {
            cancelScan(CancellationReason.USER_STOP)
            scanJob?.cancel()
            cancelScanProgressFlush()
            val normalizedHost = HostValidator.normalize(_host.value)
            val hostForScan = normalizedHost ?: _host.value.trim()
            if (normalizedHost != null) _host.value = normalizedHost
            val requirement =
                OperationAvailability.requirementFor(
                    LiteralDestinationClassifier.target(hostForScan),
                )
            if (requirement == OperationRequirement.LOCAL_NETWORK &&
                !linkInfoProvider.localNetworkPermissionAllowed()
            ) {
                scanStartedAtNanos = null
                _uiState.value =
                    PortScanUiState.Error(
                        message = "Local network permission denied",
                        info = ErrorInfo(ErrorCode.LOCAL_NETWORK_PERMISSION_DENIED),
                    )
                return
            }

            val params =
                PortScanParams(
                    host = hostForScan,
                    preset = _selectedPreset.value,
                    startPort = _startPort.value.toIntOrNull() ?: 1,
                    endPort = _endPort.value.toIntOrNull() ?: 1024,
                    timeoutMs = _timeoutMs.value,
                    concurrency = _concurrency.value,
                    aggressiveProbes = _aggressiveProbes.value,
                )

            val plan =
                PortScanDeadlineBudget.plan(
                    preset = _selectedPreset.value,
                    startPort = _startPort.value.toIntOrNull(),
                    endPort = _endPort.value.toIntOrNull(),
                    timeoutMs = params.timeoutMs,
                    concurrency = params.concurrency,
                )
            val totalPorts = plan?.portCount ?: 0

            // The form disables Scan while the plan exceeds the limit; this guard covers any other entry point.
            if (plan != null && plan.exceedsLimit && params.timeoutMs in 100..30_000) {
                scanStartedAtNanos = null
                _uiState.value =
                    PortScanUiState.Error(
                        message = PortScanOperationBudget.OVER_CEILING_MESSAGE,
                        isBudgetLimit = true,
                    )
                return
            }

            scanStartedAtNanos = monotonicClock.nowNanos()
            scanHost = hostForScan
            scanResults.clear()
            scanOpenCount = 0
            scanScannedCount = 0
            _uiState.value =
                PortScanUiState.Scanning(
                    liveResults = emptyList(),
                    scannedCount = 0,
                    totalCount = totalPorts,
                )

            val operationSession = portScanUseCase.newSession(params)
            scanOperationSession = operationSession
            scanJob =
                viewModelScope.launch {
                    var recentSaved = false
                    try {
                        portScanUseCase(params, operationSession).collect { result ->
                            if (scanOperationSession !== operationSession) return@collect
                            when (result) {
                                is PortScanFlowResult.Started -> {
                                    _uiState.value =
                                        PortScanUiState.Scanning(
                                            liveResults = emptyList(),
                                            scannedCount = 0,
                                            totalCount = result.totalCount,
                                            resolvedIp = result.resolvedIp,
                                        )
                                    emitScanProgress()
                                }

                                is PortScanFlowResult.ValidationError -> {
                                    cancelScanProgressFlush()
                                    scanStartedAtNanos = null
                                    _uiState.value = PortScanUiState.Error(result.message, info = result.info)
                                }

                                is PortScanFlowResult.PortScanned -> {
                                    scanResults.add(result.result)
                                    if (result.result.status == PortStatus.OPEN) scanOpenCount++
                                    scanScannedCount = result.scannedCount
                                    scheduleScanProgress()
                                    if (!recentSaved && normalizedHost != null) {
                                        saveRecentHostAfterResult(normalizedHost)
                                        recentSaved = true
                                    }
                                }

                                is PortScanFlowResult.ScanComplete -> {
                                    cancelScanProgressFlush()
                                    scanStartedAtNanos = null
                                    _uiState.value = PortScanUiState.Finished(result.summary)
                                }
                            }
                        }
                        publishScanProgress()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: OperationDeadlineExceededException) {
                        if (scanOperationSession !== operationSession) return@launch
                        cancelScanProgressFlush()
                        val startedAtNanos = scanStartedAtNanos ?: monotonicClock.nowNanos()
                        val partial =
                            partialSummary(
                                host = scanHost,
                                resolvedIp = (_uiState.value as? PortScanUiState.Scanning)?.resolvedIp,
                                results = scanResults.toList(),
                                durationMs = monotonicClock.elapsedMillisSince(startedAtNanos),
                            )
                        scanStartedAtNanos = null
                        _uiState.value =
                            PortScanUiState.Finished(
                                summary = partial,
                                completion = PortScanUiState.Completion.DEADLINE,
                            )
                    } catch (e: Exception) {
                        if (scanOperationSession !== operationSession) return@launch
                        cancelScanProgressFlush()
                        scanStartedAtNanos = null
                        _uiState.value =
                            PortScanUiState.Error(
                                message = "Scan failed: ${e.message ?: "Unknown error"}",
                            )
                    } finally {
                        if (scanOperationSession === operationSession) scanOperationSession = null
                    }
                }
        }

        private fun saveRecentHostAfterResult(host: String) {
            viewModelScope.launch {
                try {
                    recentHostsRepository.addRecent(AppPreferenceKeys.RECENT_PORTS_HOSTS, host)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Recents are best-effort and must not interrupt a running scan.
                }
            }
        }

        override fun onCleared() {
            cancelScan(CancellationReason.LIFECYCLE_PAUSE)
            // A scan still running when the tool is left is kept as the stopped-early result it became.
            finishPartialScan()
            sessionMemory.put(
                PORT_SESSION_KEY,
                PortScanSessionSnapshot(
                    host = _host.value,
                    preset = _selectedPreset.value,
                    startPort = _startPort.value,
                    endPort = _endPort.value,
                    timeoutMs = _timeoutMs.value,
                    concurrency = _concurrency.value,
                    aggressiveProbes = _aggressiveProbes.value,
                    finished = _uiState.value as? PortScanUiState.Finished,
                ),
            )
        }
    }
