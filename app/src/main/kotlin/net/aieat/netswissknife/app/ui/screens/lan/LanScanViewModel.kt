package net.aieat.netswissknife.app.ui.screens.lan

import android.annotation.SuppressLint
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.aieat.netswissknife.app.R
import net.aieat.netswissknife.app.data.AppPreferenceDefaults
import net.aieat.netswissknife.app.data.AppPreferenceKeys
import net.aieat.netswissknife.app.data.RecentHostsRepository
import net.aieat.netswissknife.app.data.ToolSessionMemory
import net.aieat.netswissknife.app.platform.LinkInfoProvider
import net.aieat.netswissknife.app.platform.NetworkErrorKind
import net.aieat.netswissknife.app.platform.NetworkStatus
import net.aieat.netswissknife.app.platform.NetworkStatusProvider
import net.aieat.netswissknife.app.platform.NoOpNetworkStatusProvider
import net.aieat.netswissknife.app.platform.toNetworkErrorKind
import net.aieat.netswissknife.app.ui.i18n.ErrorTextMapper
import net.aieat.netswissknife.app.ui.i18n.UiText
import net.aieat.netswissknife.app.ui.navigation.ToolMacAddress
import net.aieat.netswissknife.app.util.AppLogger
import net.aieat.netswissknife.core.domain.LanScanFlowResult
import net.aieat.netswissknife.core.domain.LanScanParams
import net.aieat.netswissknife.core.domain.LanScanUseCase
import net.aieat.netswissknife.core.network.SystemMonotonicClock
import net.aieat.netswissknife.core.network.elapsedMillisSince
import net.aieat.netswissknife.core.network.lan.LanHost
import net.aieat.netswissknife.core.network.lan.LanQuickPorts
import net.aieat.netswissknife.core.network.lan.LanScanDiagnostic
import net.aieat.netswissknife.core.network.lan.LanScanOperationBudget
import net.aieat.netswissknife.core.network.lan.LanScanSummary
import net.aieat.netswissknife.core.network.lan.LocalSubnet
import net.aieat.netswissknife.core.network.lan.SubnetUtils
import net.aieat.netswissknife.core.network.operation.CancellationReason
import net.aieat.netswissknife.core.network.operation.OperationBudget
import net.aieat.netswissknife.core.network.operation.OperationDeadlineExceededException
import net.aieat.netswissknife.core.network.operation.OperationRequirement
import net.aieat.netswissknife.core.network.operation.OperationSession
import javax.inject.Inject
import kotlin.coroutines.coroutineContext

private const val TAG = "LanScanViewModel"

/** Last-resort starter range used only when Android cannot report the active LAN subnet. */
@Suppress("kotlin:S1313") // Documented fallback range.
private const val DEFAULT_LAN_SUBNET = "192.168.1.0/24"

/** Broadest prefix the scanner accepts; validation rejects anything wider. */
private const val MIN_SCANNABLE_PREFIX = 16

/** Accepted form ranges; values outside them get the validator's field errors instead. */
private const val MIN_SCAN_TIMEOUT_MS = 100
private const val MAX_SCAN_TIMEOUT_MS = 10_000
private const val MAX_SCAN_CONCURRENCY = 500
private val SCAN_TIMEOUT_RANGE_MS = MIN_SCAN_TIMEOUT_MS..MAX_SCAN_TIMEOUT_MS
private val SCAN_CONCURRENCY_RANGE = 1..MAX_SCAN_CONCURRENCY

/** Cleartext HTTP ports, in preference order, that the scanner probes. */
private val HTTP_PROBE_CANDIDATES = listOf(80, 8080)

/** Cadence of live list updates while hosts are being found. Final states are never throttled. */
private const val LIVE_PUBLISH_INTERVAL_MS = 100L
private const val NANOS_PER_MILLI = 1_000_000L

/**
 * The cleartext HTTP port the HTTP action should probe: the first candidate that was open,
 * or null when no web port answered, so the action is not offered.
 */
internal fun preferredHttpProbePort(openPorts: Collection<Int>): Int? =
    HTTP_PROBE_CANDIDATES
        .firstOrNull { it in LanQuickPorts.ports && it in openPorts }

/** Compatibility facade for the budget shared with the repository's no-session path. */
internal object LanScanTimeBudget {
    const val HARD_CEILING_MILLIS = LanScanOperationBudget.HARD_CEILING_MILLIS

    fun estimate(
        targetCount: Int,
        timeoutMs: Int,
        concurrency: Int,
        enableNameProbes: Boolean = true,
    ) = LanScanOperationBudget.estimate(targetCount, timeoutMs, concurrency, enableNameProbes)
}

private fun Throwable.hasDeadlineFailure(): Boolean {
    val seen = mutableSetOf<Throwable>()
    var current: Throwable? = this
    while (current != null && seen.add(current)) {
        if (current is OperationDeadlineExceededException) return true
        current = current.cause
    }
    return false
}

enum class LanHostSortOrder { IP, LATENCY, HOSTNAME, VENDOR, OPEN_PORTS }

/** All possible UI states for the LAN scanner screen. */
sealed interface LanScanUiState {
    object Idle : LanScanUiState

    data class Scanning(
        val hosts: List<LanHost>,
        val scannedCount: Int,
        val totalCount: Int,
        val uncertainCount: Int = 0,
        val uncertainDiagnostics: List<LanScanDiagnostic> = emptyList(),
        val progress: Float = if (totalCount > 0) scannedCount.toFloat() / totalCount else 0f,
        val expandedHostIp: String? = null,
        /** Whether this device can read MAC addresses; set by the scan's first event, before any host. */
        val macResolutionSupported: Boolean = true,
    ) : LanScanUiState

    data class Canceling(
        val summary: LanScanSummary,
    ) : LanScanUiState

    data class Canceled(
        val summary: LanScanSummary,
        val expandedHostIp: String? = null,
        val showDiagnostics: Boolean = false,
    ) : LanScanUiState

    data class Finished(
        val summary: LanScanSummary,
        val expandedHostIp: String? = null,
        val showDiagnostics: Boolean = false,
        val partial: Boolean = false,
        val timeLimitReached: Boolean = false,
    ) : LanScanUiState

    data class Error(
        val message: String,
        val networkErrorKind: NetworkErrorKind = NetworkErrorKind.GENERAL,
        val isBudgetLimit: Boolean = false,
        /** A smaller range around this device that fits the scan limit, offered after a budget error. */
        val suggestedSubnet: String? = null,
        /** What the error card shows. [message] stays as the diagnostic copy. */
        val text: UiText = UiText.Plain(message),
    ) : LanScanUiState
}

/**
 * Returns [state] with [ip] expanded. A host that is already expanded keeps the same state
 * instance, and states that have no host list are returned unchanged.
 */
internal fun expandHostState(
    state: LanScanUiState,
    ip: String,
): LanScanUiState =
    when (state) {
        is LanScanUiState.Scanning -> if (state.expandedHostIp == ip) state else state.copy(expandedHostIp = ip)
        is LanScanUiState.Finished -> if (state.expandedHostIp == ip) state else state.copy(expandedHostIp = ip)
        is LanScanUiState.Canceled -> if (state.expandedHostIp == ip) state else state.copy(expandedHostIp = ip)
        else -> state
    }

sealed interface LanNavEvent {
    data class NavigateToPorts(
        val host: String,
    ) : LanNavEvent

    data class NavigateToPing(
        val host: String,
    ) : LanNavEvent

    data class NavigateToHttp(
        val host: String,
        val port: Int,
    ) : LanNavEvent

    data class NavigateToTls(
        val host: String,
        val port: Int,
    ) : LanNavEvent

    data class NavigateToWakeOnLan(
        val mac: ToolMacAddress,
    ) : LanNavEvent
}

/** SavedStateHandle keys for the LAN form inputs; they survive process death and rotation. */
private const val LAN_SUBNET_KEY = "lanSubnet"
private const val LAN_TIMEOUT_KEY = "lanTimeoutMs"
private const val LAN_CONCURRENCY_KEY = "lanConcurrency"
private const val LAN_RESULT_VIEW_KEY = "lanResultView"

/** [ToolSessionMemory] slot holding the last LAN form inputs and terminal result. */
private const val LAN_SESSION_KEY = "lanSession"

/**
 * The LAN form and its last terminal result, kept in [ToolSessionMemory] when the tool is left.
 * [state] is always Finished, Canceled or Idle; a scan that was still running is kept as the
 * stopped-early result it became.
 */
internal data class LanScanSessionSnapshot(
    val subnet: String,
    val timeoutMs: Int,
    val concurrency: Int,
    val state: LanScanUiState,
    val resultView: LanResultView = LanResultView.DEFAULT,
)

/** The hosts found so far in [current], as a summary of a scan that is stopping early. */
private fun lanPartialSummary(
    subnet: String,
    current: LanScanUiState.Scanning,
    durationMs: Long,
): LanScanSummary {
    val hosts = current.hosts
    return LanScanSummary(
        subnet = subnet,
        totalScanned = current.scannedCount,
        aliveHosts = hosts.size,
        scanDurationMs = durationMs,
        hosts = hosts,
        uncertainHosts = current.uncertainDiagnostics,
        uncertainCount = current.uncertainCount,
    )
}

/**
 * The early size warning for well-formed [params] that would exceed the scan ceiling, with this
 * device's /24 as a suggestion when that fits. Null when the scan may start.
 */
private fun lanOverCeilingError(
    params: LanScanParams,
    localIp: String?,
): LanScanUiState.Error? {
    fun exceeds(cidr: String) = lanExceedsScanCeiling(cidr, params.timeoutMs, params.concurrency)
    val wellFormed = params.timeoutMs in SCAN_TIMEOUT_RANGE_MS && params.concurrency in SCAN_CONCURRENCY_RANGE
    if (!wellFormed || !exceeds(params.subnet)) return null
    return LanScanUiState.Error(
        LanScanOperationBudget.OVER_CEILING_MESSAGE,
        isBudgetLimit = true,
        suggestedSubnet =
            LocalSubnet
                .hostSlice(params.subnet, localIp)
                ?.takeIf { it != params.subnet && !exceeds(it) },
    )
}

/**
 * True when [cidr] would exceed the hard scan ceiling at [timeoutMs] and [concurrency]. Prefixes
 * broader than /16 fail ordinary validation, so they count as oversized here.
 */
private fun lanExceedsScanCeiling(
    cidr: String,
    timeoutMs: Int,
    concurrency: Int,
): Boolean {
    if (!SubnetUtils.isValidCidr(cidr)) {
        val prefix = cidr.substringAfter('/', "").trim().toIntOrNull()
        return prefix != null && prefix < MIN_SCANNABLE_PREFIX && LocalSubnet.hostSlice(cidr, null) != null
    }
    val params =
        LanScanParams(
            subnet = cidr,
            timeoutMs = timeoutMs.coerceIn(SCAN_TIMEOUT_RANGE_MS),
            concurrency = concurrency.coerceIn(SCAN_CONCURRENCY_RANGE),
        )
    return LanScanTimeBudget
        .estimate(
            targetCount = SubnetUtils.parseSubnet(params.subnet).size,
            timeoutMs = params.timeoutMs,
            concurrency = params.concurrency,
            enableNameProbes = params.enableNameProbes,
        ).exceedsHardCeiling
}

@HiltViewModel
class LanScanViewModel
    @Inject
    constructor(
        private val lanScanUseCase: LanScanUseCase,
        private val dataStore: DataStore<Preferences>,
        private val recentHostsRepository: RecentHostsRepository,
        private val linkInfoProvider: LinkInfoProvider? = null,
        networkStatusProvider: NetworkStatusProvider = NoOpNetworkStatusProvider,
        // Hilt supplies the owner-backed handle at runtime; this empty default supports direct unit tests.
        @param:SuppressLint("VisibleForTests")
        private val savedStateHandle: SavedStateHandle = SavedStateHandle(),
        private val sessionMemory: ToolSessionMemory = ToolSessionMemory(),
    ) : ViewModel() {
        val networkStatus: StateFlow<NetworkStatus> = networkStatusProvider.status

        // Restore order matters. Inputs come first: the SavedStateHandle (process death) wins, then
        // the activity-held snapshot (Back and return). Restored values override both the detected
        // subnet in refreshSubnet() and the DataStore defaults loaded in settingsLoad.
        private val restoredSession: LanScanSessionSnapshot? =
            sessionMemory.get<LanScanSessionSnapshot>(LAN_SESSION_KEY)
        private val restoredSubnet: String? =
            savedStateHandle.get<String>(LAN_SUBNET_KEY) ?: restoredSession?.subnet
        private val restoredTimeoutMs: Int? =
            savedStateHandle.get<Int>(LAN_TIMEOUT_KEY) ?: restoredSession?.timeoutMs
        private val restoredConcurrency: Int? =
            savedStateHandle.get<Int>(LAN_CONCURRENCY_KEY) ?: restoredSession?.concurrency

        private val restoredResultView: LanResultView =
            LanResultView.fromStoredName(
                savedStateHandle.get<String>(LAN_RESULT_VIEW_KEY) ?: restoredSession?.resultView?.name,
            )

        // A result is restored only for the subnet it was produced from.
        private val restoredResult: LanScanUiState? =
            restoredSession?.takeIf { it.subnet == restoredSubnet }?.state

        private val _uiState = MutableStateFlow<LanScanUiState>(restoredResult ?: LanScanUiState.Idle)
        val uiState: StateFlow<LanScanUiState> = _uiState.asStateFlow()

        // ── Form state ────────────────────────────────────────────────────────────

        private val _subnet = MutableStateFlow(restoredSubnet.orEmpty())
        val subnet: StateFlow<String> = _subnet.asStateFlow()

        private val _timeoutMs =
            MutableStateFlow(
                (restoredTimeoutMs ?: AppPreferenceDefaults.TIMEOUT_MS).coerceIn(100, 10_000),
            )
        val timeoutMs: StateFlow<Int> = _timeoutMs.asStateFlow()

        private val _concurrency = MutableStateFlow(restoredConcurrency ?: 50)
        val concurrency: StateFlow<Int> = _concurrency.asStateFlow()

        private val _isSubnetLoading = MutableStateFlow(false)
        val isSubnetLoading: StateFlow<Boolean> = _isSubnetLoading.asStateFlow()

        private val _gatewayIp = MutableStateFlow<String?>(null)
        val gatewayIp: StateFlow<String?> = _gatewayIp.asStateFlow()

        private val _subnetNarrowedFrom = MutableStateFlow<String?>(null)

        /** The detected network when it was too large to scan and the default was narrowed. */
        val subnetNarrowedFrom: StateFlow<String?> = _subnetNarrowedFrom.asStateFlow()

        private var concurrencyEdited = restoredConcurrency != null
        private val _concurrencyRaisedFrom = MutableStateFlow<Int?>(null)

        /** The saved concurrency when it was raised so the detected subnet fits the scan limit. */
        val concurrencyRaisedFrom: StateFlow<Int?> = _concurrencyRaisedFrom.asStateFlow()

        /** This device's IPv4 address from the last detection, used to pick a local /24. */
        private var localIp: String? = null
        private var settingsLoad: Job? = null

        private val navigationEventsChannel = Channel<LanNavEvent>(Channel.BUFFERED)
        val navigationEvents = navigationEventsChannel.receiveAsFlow()

        private val _searchQuery = MutableStateFlow("")
        val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

        private val _hostSortOrder = MutableStateFlow(LanHostSortOrder.IP)
        val hostSortOrder: StateFlow<LanHostSortOrder> = _hostSortOrder.asStateFlow()

        private val _hostFilter = MutableStateFlow(LanHostFilter.All)
        val hostFilter: StateFlow<LanHostFilter> = _hostFilter.asStateFlow()

        private val _resultView = MutableStateFlow(restoredResultView)

        /** List or map for the finished device list. The choice is kept when the tool is left. */
        val resultView: StateFlow<LanResultView> = _resultView.asStateFlow()

        val recentSubnets: StateFlow<List<String>>

        private var scanJob: Job? = null
        private var scanOperationSession: OperationSession? = null
        private var pendingCancellation: PendingCancellation? = null
        private var scanStartNanos: Long = 0L

        private data class PendingCancellation(
            val session: OperationSession,
            val summary: LanScanSummary,
            val reason: CancellationReason,
            val expandedHostIp: String?,
        )

        internal var operationSessionFactory: (LanScanParams) -> OperationSession = { params ->
            val estimateMillis =
                if (SubnetUtils.isValidCidr(params.subnet) &&
                    params.timeoutMs in 100..10_000 && params.concurrency in 1..500
                ) {
                    LanScanTimeBudget
                        .estimate(
                            targetCount = SubnetUtils.parseSubnet(params.subnet).size,
                            timeoutMs = params.timeoutMs,
                            concurrency = params.concurrency,
                            enableNameProbes = params.enableNameProbes,
                        ).timeoutMillis
                } else {
                    // Invalid requests still need to reach the use case's ordinary validation path.
                    OperationBudget.DEFAULT_INTERACTIVE_TIMEOUT_MILLIS
                }
            OperationSession(
                OperationBudget.start(
                    requirement = OperationRequirement.LOCAL_NETWORK,
                    timeoutMillis = estimateMillis,
                    maxConcurrentProbes = params.concurrency.coerceIn(1, 500),
                ),
            )
        }

        init {
            // ViewModelStore closes registered resources before cancelling viewModelScope.
            // Register first so the active operation records a typed lifecycle reason before
            // scope cancellation unwinds its collector.
            addCloseable(
                "lan-scan-operation",
                AutoCloseable {
                    cancelScan(CancellationReason.LIFECYCLE_PAUSE)
                },
            )
            recentSubnets =
                recentHostsRepository
                    .getRecents(AppPreferenceKeys.RECENT_LAN_SUBNETS)
                    .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
            settingsLoad =
                viewModelScope.launch {
                    val prefs = dataStore.data.first()
                    // A restored input keeps its value; the DataStore default applies only to a fresh form.
                    if (restoredTimeoutMs == null) {
                        _timeoutMs.value =
                            (prefs[AppPreferenceKeys.DEFAULT_TIMEOUT_MS] ?: AppPreferenceDefaults.TIMEOUT_MS)
                                .coerceIn(100, 10_000)
                    }
                    if (restoredConcurrency == null) {
                        _concurrency.value = prefs[AppPreferenceKeys.DEFAULT_CONCURRENCY] ?: 50
                    }
                    _hostSortOrder.value = prefs[AppPreferenceKeys.LAN_HOST_SORT_ORDER]
                        ?.let { stored -> runCatching { LanHostSortOrder.valueOf(stored) }.getOrNull() }
                        ?: LanHostSortOrder.IP
                    _hostFilter.value = LanHostFilter.fromStoredName(prefs[AppPreferenceKeys.LAN_HOST_FILTER])
                }
            refreshSubnet()
        }

        // ── User actions ──────────────────────────────────────────────────────────

        fun onSubnetChange(value: String) {
            setSubnet(value)
            _subnetNarrowedFrom.value = null
        }

        private fun setSubnet(value: String) {
            clearInputError()
            _subnet.value = value
            savedStateHandle[LAN_SUBNET_KEY] = value
        }

        /** Replaces the subnet with [subnet], typically a suggested slice, and starts scanning it. */
        fun scanSubnet(subnet: String) {
            onSubnetChange(subnet)
            startScan()
        }

        fun onTimeoutChange(value: Int) {
            clearInputError()
            _timeoutMs.value = value
            savedStateHandle[LAN_TIMEOUT_KEY] = value
        }

        fun onConcurrencyChange(value: Int) {
            clearInputError()
            concurrencyEdited = true
            _concurrencyRaisedFrom.value = null
            _concurrency.value = value
            savedStateHandle[LAN_CONCURRENCY_KEY] = value
        }

        /** An error card describes the inputs that produced it, so it goes once they change. */
        private fun clearInputError() {
            if (_uiState.value is LanScanUiState.Error) _uiState.value = LanScanUiState.Idle
        }

        fun onSearchQueryChange(value: String) {
            _searchQuery.value = value
        }

        fun onResultViewChange(view: LanResultView) {
            setResultView(view)
        }

        private fun setResultView(view: LanResultView) {
            _resultView.value = view
            savedStateHandle[LAN_RESULT_VIEW_KEY] = view.name
        }

        fun onHostSortOrderChange(value: LanHostSortOrder) {
            _hostSortOrder.value = value
            viewModelScope.launch { dataStore.edit { it[AppPreferenceKeys.LAN_HOST_SORT_ORDER] = value.name } }
        }

        fun onHostFilterChange(value: LanHostFilter) {
            _hostFilter.value = value
            viewModelScope.launch { dataStore.edit { it[AppPreferenceKeys.LAN_HOST_FILTER] = value.name } }
        }

        /** Replaces the subnet with the one detected from the active network. */
        fun detectSubnet() {
            setSubnet("")
            refreshSubnet()
        }

        /** Detects the current subnet from active network interfaces on an IO thread. */
        fun refreshSubnet() {
            viewModelScope.launch {
                _isSubnetLoading.value = true
                try {
                    // Run on IO – NetworkInterface reads from /proc/net, which is blocking I/O.
                    // All AppLogger calls are also inside withContext(IO) to avoid disk writes on
                    // the main thread (which can trigger StrictMode violations on some devices).
                    val detected =
                        withContext(Dispatchers.IO) {
                            AppLogger.d(TAG, "refreshSubnet: starting subnet detection")
                            val linkInfo = linkInfoProvider?.getLinkInfo()
                            _gatewayIp.value = linkInfo?.gatewayIp
                            localIp = linkInfo?.localIp ?: LocalSubnet.deviceAddress()
                            (linkInfo?.cidr ?: SubnetUtils.getCurrentSubnet()).also { result ->
                                AppLogger.i(TAG, "refreshSubnet: detected subnet = $result")
                            }
                        }
                    // The size check depends on the saved timeout and concurrency.
                    settingsLoad?.join()
                    if (_subnet.value.isBlank()) {
                        applyDetectedSubnet(detected ?: DEFAULT_LAN_SUBNET)
                    }
                } catch (e: Exception) {
                    withContext(Dispatchers.IO) {
                        AppLogger.e(TAG, "refreshSubnet: failed to detect subnet", e)
                    }
                    if (_subnet.value.isBlank()) {
                        setSubnet(DEFAULT_LAN_SUBNET)
                    }
                } finally {
                    _isSubnetLoading.value = false
                }
            }
        }

        /**
         * Uses [detected] as the default subnet, or this device's /24 inside it when the whole
         * network could not be scanned within the time limit at the current settings.
         */
        private fun applyDetectedSubnet(detected: String) {
            val slice =
                LocalSubnet
                    .hostSlice(detected, localIp)
                    ?.takeIf { it != detected && exceedsScanCeiling(detected) }
            val subnet = slice ?: detected
            if (!concurrencyEdited && exceedsScanCeiling(subnet)) raiseConcurrencyToFit(subnet)
            setSubnet(subnet)
            _subnetNarrowedFrom.value = detected.takeIf { slice != null }
        }

        /** A fresh form whose saved concurrency cannot scan [subnet] in time gets the lowest value that can. */
        private fun raiseConcurrencyToFit(subnet: String) {
            val saved = _concurrency.value
            val raised =
                lanConcurrencyToFit(SubnetUtils.parseSubnet(subnet).size, _timeoutMs.value, saved) ?: return
            _concurrency.value = raised
            savedStateHandle[LAN_CONCURRENCY_KEY] = raised
            _concurrencyRaisedFrom.value = saved
        }

        private fun exceedsScanCeiling(cidr: String): Boolean {
            val timeoutMs = _timeoutMs.value
            return lanExceedsScanCeiling(cidr, timeoutMs, _concurrency.value)
        }

        fun removeRecentSubnet(subnet: String) {
            viewModelScope.launch {
                recentHostsRepository.removeRecent(AppPreferenceKeys.RECENT_LAN_SUBNETS, subnet)
            }
        }

        fun clearRecentSubnets() {
            viewModelScope.launch {
                recentHostsRepository.clearAll(AppPreferenceKeys.RECENT_LAN_SUBNETS)
            }
        }

        @Suppress("kotlin:S3776")
        fun startScan() {
            // Do not overlap a new scan with an operation that is still releasing resources.
            if (scanJob?.isCompleted == false) return
            // Search is scoped to a completed result set; a fresh scan starts unfiltered.
            _searchQuery.value = ""
            val liveHosts = mutableListOf<LanHost>()
            val uncertainDiagnostics = mutableListOf<LanScanDiagnostic>()
            scanStartNanos = SystemMonotonicClock.nowNanos()

            val params =
                LanScanParams(
                    subnet = _subnet.value,
                    timeoutMs = _timeoutMs.value,
                    concurrency = _concurrency.value,
                    gatewayIp = _gatewayIp.value,
                    localIp = localIp,
                )

            // Preserve the normal validator's field-specific errors for malformed values. Only
            // well-formed ranges get the early size warning, including prefixes broader than /16.
            lanOverCeilingError(params, localIp)?.let { error ->
                _uiState.value = error
                return
            }

            _uiState.value =
                LanScanUiState.Scanning(
                    hosts = emptyList(),
                    scannedCount = 0,
                    totalCount = 0,
                )

            discardLive()
            val operationSession = operationSessionFactory(params)
            scanOperationSession = operationSession
            scanJob =
                viewModelScope.launch {
                    withContext(Dispatchers.IO) {
                        AppLogger.i(TAG, "startScan: subnet=${params.subnet} timeoutMs=${params.timeoutMs} concurrency=${params.concurrency}")
                    }
                    var savedToRecents = false
                    try {
                        lanScanUseCase(params, operationSession).collect { result ->
                            // A cancelled scan may finish late in a non-cooperative dependency. Only
                            // the currently owned operation is allowed to publish state or recents.
                            if (scanOperationSession !== operationSession) return@collect
                            when (result) {
                                is LanScanFlowResult.ScanStarted -> {
                                    stageLive(
                                        liveBase().copy(macResolutionSupported = result.macResolutionSupported),
                                        immediate = true,
                                    )
                                }

                                is LanScanFlowResult.ValidationError -> {
                                    AppLogger.w(TAG, "startScan: validation error – ${result.message}")
                                    discardLive()
                                    _uiState.value =
                                        LanScanUiState.Error(
                                            result.message,
                                            text = ErrorTextMapper.map(result.info, result.message),
                                        )
                                }

                                is LanScanFlowResult.HostFound -> {
                                    AppLogger.d(TAG, "startScan: host found – ip=${result.host.ip} ping=${result.host.pingTimeMs}ms ports=${result.host.openPorts}")
                                    // Save to recents only on first host found — avoids persisting
                                    // subnets that immediately fail validation.
                                    if (!savedToRecents) {
                                        savedToRecents = true
                                        recentHostsRepository.addRecent(
                                            AppPreferenceKeys.RECENT_LAN_SUBNETS,
                                            params.subnet,
                                        )
                                    }
                                    liveHosts.add(result.host)
                                    stageLive(
                                        liveBase().copy(
                                            hosts = liveHosts.toList(),
                                            scannedCount = result.scannedCount,
                                            totalCount = result.totalCount,
                                            uncertainCount = result.uncertainCount,
                                            uncertainDiagnostics = uncertainDiagnostics.toList(),
                                        ),
                                    )
                                }

                                is LanScanFlowResult.ScanProgress -> {
                                    result.diagnostic?.let(uncertainDiagnostics::add)
                                    stageLive(
                                        liveBase().copy(
                                            scannedCount = result.scannedCount,
                                            totalCount = result.totalCount,
                                            uncertainCount = result.uncertainCount,
                                            uncertainDiagnostics = uncertainDiagnostics.toList(),
                                        ),
                                    )
                                }

                                is LanScanFlowResult.ScanComplete -> {
                                    AppLogger.i(TAG, "startScan: scan complete – scanned=${result.summary.totalScanned} alive=${result.summary.aliveHosts} duration=${result.summary.scanDurationMs}ms")
                                    discardLive()
                                    _uiState.value =
                                        LanScanUiState.Finished(
                                            result.summary,
                                            expandedHostIp =
                                                (_uiState.value as? LanScanUiState.Scanning)?.expandedHostIp,
                                        )
                                }
                            }
                        }
                    } catch (e: CancellationException) {
                        if (operationSession.cancellationReason != CancellationReason.DEADLINE_EXCEEDED) throw e
                        if (scanOperationSession !== operationSession) return@launch
                        _uiState.value = partialDeadlineResult(liveHosts, uncertainDiagnostics)
                    } catch (e: Exception) {
                        if (scanOperationSession !== operationSession) return@launch
                        if (e.hasDeadlineFailure() || operationSession.cancellationReason == CancellationReason.DEADLINE_EXCEEDED) {
                            _uiState.value = partialDeadlineResult(liveHosts, uncertainDiagnostics)
                            return@launch
                        }
                        AppLogger.e(TAG, "startScan: unexpected exception during scan", e)
                        _uiState.value =
                            LanScanUiState.Error(
                                e.message ?: e.javaClass.simpleName,
                                e.toNetworkErrorKind(),
                                text = UiText.Res(R.string.lan_error_unexpected),
                            )
                    } finally {
                        if (scanOperationSession === operationSession) {
                            scanOperationSession = null
                            discardLive()
                        }
                        if (scanJob === coroutineContext[Job]) scanJob = null
                        pendingCancellation?.takeIf { it.session === operationSession }?.let { pending ->
                            pendingCancellation = null
                            _uiState.value =
                                when (
                                    pending.session.cancellationReason ?: pending.reason
                                ) {
                                    CancellationReason.USER_STOP -> {
                                        LanScanUiState.Canceled(
                                            pending.summary,
                                            expandedHostIp = pending.expandedHostIp,
                                        )
                                    }

                                    CancellationReason.DEADLINE_EXCEEDED -> {
                                        LanScanUiState.Finished(
                                            pending.summary,
                                            expandedHostIp = pending.expandedHostIp,
                                            partial = true,
                                            timeLimitReached = true,
                                        )
                                    }

                                    else -> {
                                        LanScanUiState.Finished(
                                            pending.summary,
                                            expandedHostIp = pending.expandedHostIp,
                                            partial = true,
                                        )
                                    }
                                }
                        }
                    }
                }
        }

        /** Latest scan snapshot. Live list updates are throttled; final states always publish at once. */
        private var liveScanning: LanScanUiState.Scanning? = null
        private var livePublishJob: Job? = null
        private var lastLivePublishNanos = 0L

        private fun liveBase(): LanScanUiState.Scanning =
            liveScanning
                ?: (_uiState.value as? LanScanUiState.Scanning)
                ?: LanScanUiState.Scanning(hosts = emptyList(), scannedCount = 0, totalCount = 0)

        private fun stageLive(
            next: LanScanUiState.Scanning,
            immediate: Boolean = false,
        ) {
            liveScanning = next
            val intervalNanos = LIVE_PUBLISH_INTERVAL_MS * NANOS_PER_MILLI
            val sinceLastNanos = SystemMonotonicClock.nowNanos() - lastLivePublishNanos
            when {
                immediate || sinceLastNanos >= intervalNanos -> {
                    flushLive()
                }

                livePublishJob == null -> {
                    livePublishJob =
                        viewModelScope.launch {
                            delay(((intervalNanos - sinceLastNanos) / NANOS_PER_MILLI).coerceAtLeast(1L))
                            livePublishJob = null
                            flushLive()
                        }
                }
            }
        }

        /** Publishes the staged snapshot, keeping whatever expansion the user set on the visible state. */
        private fun flushLive() {
            val staged = liveScanning ?: return
            val visible = _uiState.value as? LanScanUiState.Scanning ?: return
            _uiState.value = staged.copy(expandedHostIp = visible.expandedHostIp)
            lastLivePublishNanos = SystemMonotonicClock.nowNanos()
        }

        private fun discardLive() {
            livePublishJob?.cancel()
            livePublishJob = null
            liveScanning = null
        }

        private fun partialDeadlineResult(
            hosts: List<LanHost>,
            diagnostics: List<LanScanDiagnostic>,
        ): LanScanUiState.Finished {
            flushLive()
            val current = _uiState.value as? LanScanUiState.Scanning
            val summary =
                partialSummaryOf(
                    current ?: LanScanUiState.Scanning(hosts.toList(), 0, 0, diagnostics.size, diagnostics.toList()),
                )
            return LanScanUiState.Finished(
                summary,
                expandedHostIp = current?.expandedHostIp,
                partial = true,
                timeLimitReached = true,
            )
        }

        fun onStopScan() {
            AppLogger.i(TAG, "onStopScan: cancelling scan job")
            cancelWithPartial(CancellationReason.USER_STOP)
        }

        /**
         * Pauses active probing when the LAN tool leaves the foreground. A configuration change
         * (rotation, theme or density change) also stops the Activity, but the ViewModel and its
         * scan survive it, so the caller passes [configurationChange] and the scan keeps going.
         */
        fun onLifecyclePause(configurationChange: Boolean = false) {
            if (configurationChange) return
            cancelWithPartial(CancellationReason.LIFECYCLE_PAUSE)
        }

        /**
         * Back first collapses an expanded host row so the scan results stay on screen. Returns
         * false when no row is expanded, and Back then leaves the tool as usual.
         */
        fun collapseExpandedHost(): Boolean {
            val collapsed = collapseHostState(_uiState.value)
            if (collapsed == null) return false
            _uiState.value = collapsed
            return true
        }

        /** The hosts found so far, as a summary of a scan that is being stopped early. */
        private fun partialSummaryOf(current: LanScanUiState.Scanning): LanScanSummary {
            val durationMs = SystemMonotonicClock.elapsedMillisSince(scanStartNanos)
            return lanPartialSummary(_subnet.value, current, durationMs)
        }

        private fun cancelWithPartial(reason: CancellationReason) {
            flushLive()
            val current = _uiState.value as? LanScanUiState.Scanning ?: return
            val session = scanOperationSession
            val job = scanJob
            val partial = partialSummaryOf(current)
            if (session == null || job == null || job.isCompleted) {
                _uiState.value =
                    if (reason == CancellationReason.USER_STOP) {
                        LanScanUiState.Canceled(partial, expandedHostIp = current.expandedHostIp)
                    } else {
                        LanScanUiState.Finished(partial, expandedHostIp = current.expandedHostIp, partial = true)
                    }
                return
            }

            pendingCancellation =
                PendingCancellation(
                    session = session,
                    summary = partial,
                    reason = session.cancellationReason ?: reason,
                    expandedHostIp = current.expandedHostIp,
                )
            scanOperationSession = null
            _uiState.value = LanScanUiState.Canceling(partial)
            session.cancel(reason)
            job.cancel()
        }

        fun onClear() {
            AppLogger.d(TAG, "onClear")
            pendingCancellation = null
            cancelScan(CancellationReason.USER_STOP)
            scanJob?.cancel()
            _searchQuery.value = ""
            _uiState.value = LanScanUiState.Idle
        }

        fun onToggleHostExpanded(ip: String) {
            _uiState.value = toggleHostState(_uiState.value, ip) ?: return
        }

        /**
         * Expands [ip] for a map or list jump. Unlike [onToggleHostExpanded] it never collapses the host.
         * The device row exists only in the list, so a reveal from the map switches to the list.
         */
        fun onRevealHost(ip: String) {
            _uiState.value = expandHostState(_uiState.value, ip)
            setResultView(_resultView.value.afterReveal())
        }

        fun onToggleDiagnostics() {
            _uiState.value = toggleDiagnosticsState(_uiState.value) ?: return
        }

        fun onScanPorts(host: String) {
            navigationEventsChannel.trySend(LanNavEvent.NavigateToPorts(host))
        }

        fun onPingHost(host: String) {
            navigationEventsChannel.trySend(LanNavEvent.NavigateToPing(host))
        }

        fun onProbeHttp(
            host: String,
            port: Int,
        ) {
            navigationEventsChannel.trySend(LanNavEvent.NavigateToHttp(host, port))
        }

        fun onInspectTls(
            host: String,
            port: Int,
        ) {
            navigationEventsChannel.trySend(LanNavEvent.NavigateToTls(host, port))
        }

        fun onWakeDevice(macAddress: String) {
            ToolMacAddress.parse(macAddress)?.let { mac ->
                navigationEventsChannel.trySend(LanNavEvent.NavigateToWakeOnLan(mac))
            }
        }

        private fun cancelScan(reason: CancellationReason) {
            scanOperationSession?.let { session ->
                scanOperationSession = null
                session.cancel(reason)
            }
        }

        /**
         * The state to keep when the tool is left. It matches the terminal state the scan reaches on
         * its own: a pause or a deadline finishes as a partial result, and only a user Stop stays
         * Canceled. A scan the pause is already stopping takes its reason from [pendingCancellation].
         */
        private fun stateToKeepOnLeave(): LanScanUiState {
            flushLive()
            val pending = pendingCancellation
            return when (val current = _uiState.value) {
                is LanScanUiState.Finished, is LanScanUiState.Canceled -> {
                    current
                }

                is LanScanUiState.Canceling -> {
                    val reason = pending?.let { it.session.cancellationReason ?: it.reason }
                    stoppingScanStateToKeep(current.summary, reason, pending?.expandedHostIp)
                }

                is LanScanUiState.Scanning -> {
                    LanScanUiState.Finished(
                        partialSummaryOf(current),
                        expandedHostIp = current.expandedHostIp,
                        partial = true,
                    )
                }

                else -> {
                    LanScanUiState.Idle
                }
            }
        }

        override fun onCleared() {
            // Read the kept state first: clearing pendingCancellation drops the reason a pause recorded.
            val stateToKeep = stateToKeepOnLeave()
            pendingCancellation = null
            cancelScan(CancellationReason.LIFECYCLE_PAUSE)
            sessionMemory.put(
                LAN_SESSION_KEY,
                LanScanSessionSnapshot(
                    subnet = _subnet.value,
                    timeoutMs = _timeoutMs.value,
                    concurrency = _concurrency.value,
                    state = stateToKeep,
                    resultView = _resultView.value,
                ),
            )
        }
    }
