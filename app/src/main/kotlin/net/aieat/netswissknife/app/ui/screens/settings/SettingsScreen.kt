package net.aieat.netswissknife.app.ui.screens.settings

import android.os.Build
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import net.aieat.netswissknife.app.BuildConfig
import net.aieat.netswissknife.app.R
import net.aieat.netswissknife.app.ui.components.ToolHeroHeader
import net.aieat.netswissknife.app.ui.screens.wifi.WifiRefreshIntervalPicker
import net.aieat.netswissknife.app.ui.theme.AppMotion

private const val LICENSE_APACHE_2 = "Apache 2.0"

object SettingsScreenTestTags {
    const val DEFAULT_CONCURRENCY_SLIDER = "settings_default_concurrency_slider"
}

@Composable
fun SettingsScreen(
    onBack: () -> Unit = {},
    viewModel: SettingsViewModel = hiltViewModel(),
) {
    BackHandler(onBack = onBack)

    val themeOverride by viewModel.themeOverride.collectAsStateWithLifecycle()
    val dynamicColor by viewModel.dynamicColor.collectAsStateWithLifecycle()
    val defaultPingCount by viewModel.defaultPingCount.collectAsStateWithLifecycle()
    val defaultTimeoutMs by viewModel.defaultTimeoutMs.collectAsStateWithLifecycle()
    val defaultConcurrency by viewModel.defaultConcurrency.collectAsStateWithLifecycle()
    val wifiRefreshIntervalMs by viewModel.wifiRefreshIntervalMs.collectAsStateWithLifecycle()

    var visible by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { visible = true }

    var visibleSections by remember { mutableIntStateOf(0) }
    LaunchedEffect(visible) {
        if (visible) {
            repeat(8) {
                delay(60L)
                visibleSections++
            }
        }
    }

    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(AppMotion.enter(300)) + slideInVertically(AppMotion.enter(300)) { it / 8 },
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            SettingsHeader(onBack = onBack)
            SettingsSectionReveal(visible = visibleSections >= 1) {
                ThemeSection(
                    themeOverride = themeOverride,
                    onThemeChange = viewModel::setThemeOverride,
                    dynamicColor = dynamicColor,
                    onDynamicColorChange = viewModel::setDynamicColor,
                )
            }
            SettingsSectionReveal(visible = visibleSections >= 2) {
                DefaultsSection(
                    pingCount = defaultPingCount,
                    timeoutMs = defaultTimeoutMs,
                    concurrency = defaultConcurrency,
                    wifiRefreshIntervalMs = wifiRefreshIntervalMs,
                    onPingCountChange = viewModel::setDefaultPingCount,
                    onTimeoutChange = viewModel::setDefaultTimeoutMs,
                    onConcurrencyChange = viewModel::setDefaultConcurrency,
                    onWifiRefreshIntervalChange = viewModel::setWifiRefreshInterval,
                )
            }
            SettingsSectionReveal(visible = visibleSections >= 3) {
                DataSection(onClearRecents = viewModel::clearAllRecentHosts)
            }
            SettingsSectionReveal(visible = visibleSections >= 4) {
                OnboardingResetSection(onReset = viewModel::resetOnboarding)
            }
            SettingsSectionReveal(visible = visibleSections >= 5) {
                AboutSection()
            }
            SettingsSectionReveal(visible = visibleSections >= 6) {
                AttributionsSection()
            }
            SettingsSectionReveal(visible = visibleSections >= 7) {
                LicensesSection()
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}

/**
 * Reveals one Settings section. The section's header and card are stacked in a column: placed straight
 * into AnimatedVisibility they would overlap, and the card would hide the header.
 */
@Composable
private fun SettingsSectionReveal(
    visible: Boolean,
    content: @Composable ColumnScope.() -> Unit,
) {
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(AppMotion.enter(250)) + slideInVertically(AppMotion.enter(250)) { it / 3 },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
    }
}

@Composable
private fun SettingsHeader(onBack: () -> Unit) {
    val backDescription = stringResource(R.string.action_back)
    ToolHeroHeader(
        title = stringResource(R.string.settings_screen_title),
        subtitle = stringResource(R.string.settings_screen_subtitle),
        icon = Icons.Default.Settings,
        iconContent = {
            IconButton(
                onClick = onBack,
                modifier =
                    Modifier
                        .size(52.dp)
                        .semantics { contentDescription = backDescription },
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                )
            }
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ThemeSection(
    themeOverride: String,
    onThemeChange: (String) -> Unit,
    dynamicColor: Boolean,
    onDynamicColorChange: (Boolean) -> Unit,
) {
    SectionHeader(stringResource(R.string.settings_theme_section))

    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = stringResource(R.string.settings_theme_label),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val options = listOf("SYSTEM", "LIGHT", "DARK")
            val labels =
                listOf(
                    stringResource(R.string.settings_theme_system),
                    stringResource(R.string.settings_theme_light),
                    stringResource(R.string.settings_theme_dark),
                )
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                options.forEachIndexed { index, option ->
                    SegmentedButton(
                        selected = themeOverride == option,
                        onClick = { onThemeChange(option) },
                        shape = SegmentedButtonDefaults.itemShape(index = index, count = options.size),
                    ) {
                        Text(labels[index])
                    }
                }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                HorizontalDivider()
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.settings_dynamic_color_label),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            text = stringResource(R.string.settings_dynamic_color_subtitle),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = dynamicColor,
                        onCheckedChange = onDynamicColorChange,
                    )
                }
            }
        }
    }
}

@Composable
private fun DefaultsSection(
    pingCount: Int,
    timeoutMs: Int,
    concurrency: Int,
    wifiRefreshIntervalMs: Long?,
    onPingCountChange: (Int) -> Unit,
    onTimeoutChange: (Int) -> Unit,
    onConcurrencyChange: (Int) -> Unit,
    onWifiRefreshIntervalChange: (Long?) -> Unit,
) {
    SectionHeader(stringResource(R.string.settings_defaults_section))

    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            SliderSetting(
                value = pingCount,
                steps = SettingSteps.PING_COUNT,
                label = { stringResource(R.string.settings_ping_count_label, it) },
                valueText = { it.toString() },
                usage = stringResource(R.string.settings_ping_count_usage),
                onValueCommit = onPingCountChange,
            )
            SliderSetting(
                value = timeoutMs,
                steps = SettingSteps.TIMEOUT_MS,
                label = { stringResource(R.string.settings_timeout_label, it) },
                valueText = { stringResource(R.string.settings_timeout_value, it) },
                usage = stringResource(R.string.settings_timeout_usage),
                onValueCommit = onTimeoutChange,
            )
            SliderSetting(
                value = concurrency,
                steps = SettingSteps.CONCURRENCY,
                label = { stringResource(R.string.settings_concurrency_label, it) },
                valueText = { it.toString() },
                usage = stringResource(R.string.settings_concurrency_usage),
                onValueCommit = onConcurrencyChange,
                testTag = SettingsScreenTestTags.DEFAULT_CONCURRENCY_SLIDER,
            )
            Text(
                stringResource(R.string.settings_wifi_refresh_interval_label),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            WifiRefreshIntervalPicker(
                selectedIntervalMs = wifiRefreshIntervalMs,
                onSelected = onWifiRefreshIntervalChange,
            )
        }
    }
}

/**
 * A default that steps through [steps], with tick marks, the current value above and the range below.
 * The thumb follows the finger and the preference is written once, when the finger lifts.
 */
@Composable
private fun SliderSetting(
    value: Int,
    steps: SettingSteps,
    label: @Composable (Int) -> String,
    valueText: @Composable (Int) -> String,
    usage: String,
    onValueCommit: (Int) -> Unit,
    testTag: String? = null,
) {
    var position by remember(value, steps) { mutableIntStateOf(steps.indexOf(value)) }
    val shownLabel = label(steps.shownValue(value, position))
    Column {
        Text(
            text = shownLabel,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Slider(
            value = position.toFloat(),
            onValueChange = { position = steps.indexOf(steps.valueAt(it)) },
            onValueChangeFinished = { onValueCommit(steps.values[position]) },
            valueRange = 0f..steps.lastIndex.toFloat(),
            steps = steps.sliderSteps,
            modifier =
                Modifier
                    .fillMaxWidth()
                    .semantics {
                        contentDescription = shownLabel
                    }.then(testTag?.let { Modifier.testTag(it) } ?: Modifier),
        )
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(
                text = valueText(steps.min),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = valueText(steps.max),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Text(
            text = usage,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun DataSection(onClearRecents: () -> Unit) {
    var showConfirmDialog by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val clearedMessage = stringResource(R.string.settings_clear_recents_done)

    SectionHeader(stringResource(R.string.settings_data_section))

    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = stringResource(R.string.settings_clear_recents_label),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = stringResource(R.string.settings_clear_recents_subtitle),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Button(
                onClick = { showConfirmDialog = true },
                colors =
                    ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    ),
            ) {
                Icon(Icons.Default.Delete, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.settings_clear_recents_button))
            }
        }
    }

    if (showConfirmDialog) {
        AlertDialog(
            onDismissRequest = { showConfirmDialog = false },
            title = { Text(stringResource(R.string.settings_clear_recents_confirm_title)) },
            text = { Text(stringResource(R.string.settings_clear_recents_confirm_message)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        onClearRecents()
                        showConfirmDialog = false
                        Toast.makeText(context, clearedMessage, Toast.LENGTH_SHORT).show()
                    },
                    colors =
                        ButtonDefaults.textButtonColors(
                            contentColor = MaterialTheme.colorScheme.error,
                        ),
                ) {
                    Text(stringResource(R.string.settings_clear_recents_confirm_button))
                }
            },
            dismissButton = {
                TextButton(onClick = { showConfirmDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
}

@Composable
private fun OnboardingResetSection(onReset: () -> Unit) {
    var showConfirmDialog by remember { mutableStateOf(false) }

    SectionHeader(stringResource(R.string.settings_guide_section))

    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = stringResource(R.string.settings_reset_onboarding_label),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = stringResource(R.string.settings_reset_onboarding_subtitle),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedButton(onClick = { showConfirmDialog = true }) {
                Text(stringResource(R.string.settings_reset_onboarding_button))
            }
        }
    }

    if (showConfirmDialog) {
        AlertDialog(
            onDismissRequest = { showConfirmDialog = false },
            title = { Text(stringResource(R.string.settings_reset_onboarding_confirm_title)) },
            text = { Text(stringResource(R.string.settings_reset_onboarding_confirm_message)) },
            confirmButton = {
                TextButton(onClick = {
                    onReset()
                    showConfirmDialog = false
                }) {
                    Text(stringResource(R.string.settings_reset_onboarding_confirm_button))
                }
            },
            dismissButton = {
                TextButton(onClick = { showConfirmDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
}

@Composable
private fun AboutSection() {
    val uriHandler = LocalUriHandler.current
    val sourceCodeUrl = stringResource(R.string.settings_source_code_link)
    val privacyPolicyUrl = stringResource(R.string.settings_privacy_policy_link)

    SectionHeader(stringResource(R.string.settings_about_section))

    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column {
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.settings_version_label),
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    text = BuildConfig.VERSION_NAME,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
            AboutLinkRow(
                label = stringResource(R.string.settings_source_code_label),
                linkText = stringResource(R.string.settings_source_code_url),
                onClick = { uriHandler.openUri(sourceCodeUrl) },
            )
            HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
            AboutLinkRow(
                label = stringResource(R.string.settings_privacy_policy_label),
                linkText = stringResource(R.string.settings_privacy_policy_link_text),
                onClick = { uriHandler.openUri(privacyPolicyUrl) },
            )
        }
    }
}

@Composable
private fun AboutLinkRow(
    label: String,
    linkText: String,
    onClick: () -> Unit,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .clickable(onClick = onClick)
                .heightIn(min = 48.dp)
                .padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = linkText,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
                textDecoration = TextDecoration.Underline,
            )
            Icon(
                imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                contentDescription = null,
                modifier = Modifier.size(14.dp),
                tint = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

private data class AttributionSource(
    val titleRes: Int,
    val bodyRes: Int,
    val linkRes: List<Int>,
)

private val ATTRIBUTION_SOURCES =
    listOf(
        AttributionSource(
            titleRes = R.string.settings_attribution_speedtest_title,
            bodyRes = R.string.settings_attribution_speedtest_body,
            linkRes = listOf(R.string.settings_attribution_speedtest_url),
        ),
        AttributionSource(
            titleRes = R.string.settings_attribution_ipify_title,
            bodyRes = R.string.settings_attribution_ipify_body,
            linkRes =
                listOf(
                    R.string.settings_attribution_ipify_ipv4_url,
                    R.string.settings_attribution_ipify_ipv6_url,
                ),
        ),
        AttributionSource(
            titleRes = R.string.settings_attribution_geoip_title,
            bodyRes = R.string.settings_attribution_geoip_body,
            linkRes =
                listOf(
                    R.string.settings_attribution_ipinfo_url,
                    R.string.settings_attribution_ipwho_url,
                    R.string.settings_attribution_ipapi_url,
                ),
        ),
        AttributionSource(
            titleRes = R.string.settings_attribution_whois_title,
            bodyRes = R.string.settings_attribution_whois_body,
            linkRes =
                listOf(
                    R.string.settings_attribution_rdap_url,
                    R.string.settings_attribution_whois_iana_url,
                    R.string.settings_attribution_whois_arin_url,
                ),
        ),
    )

@Composable
private fun AttributionsSection() {
    SectionHeader(stringResource(R.string.settings_attributions_section))

    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp)) {
            ATTRIBUTION_SOURCES.forEachIndexed { index, source ->
                if (index > 0) {
                    HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))
                }
                AttributionEntry(source)
            }
            HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))
            // Base map of the Traceroute route map: bundled, offline, public domain. Shown once for all sources.
            NaturalEarthAttribution(
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun AttributionEntry(source: AttributionSource) {
    val uriHandler = LocalUriHandler.current
    Column {
        Text(
            text = stringResource(source.titleRes),
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = stringResource(source.bodyRes),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        source.linkRes.forEach { linkRes ->
            val url = stringResource(linkRes)
            Row(
                modifier =
                    Modifier
                        .clickable { uriHandler.openUri(url) }
                        .heightIn(min = 48.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = url,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    textDecoration = TextDecoration.Underline,
                )
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                    contentDescription = null,
                    modifier = Modifier.size(14.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
}

private data class LibraryInfo(
    val name: String,
    val license: String,
    val copyright: String? = null,
)

private val THIRD_PARTY_LIBRARIES =
    listOf(
        LibraryInfo("AndroidX and Jetpack Compose", LICENSE_APACHE_2),
        LibraryInfo("AndroidX DataStore", LICENSE_APACHE_2),
        LibraryInfo("Dagger Hilt", LICENSE_APACHE_2),
        LibraryInfo("Kotlin Coroutines", LICENSE_APACHE_2),
        LibraryInfo("Kotlinx Serialization", LICENSE_APACHE_2),
        LibraryInfo("OkHttp (local fork)", LICENSE_APACHE_2),
        LibraryInfo("Okio", LICENSE_APACHE_2),
        LibraryInfo("dnsjava", "BSD 3-Clause", DNSJAVA_COPYRIGHT),
        LibraryInfo("SNMP4J", LICENSE_APACHE_2),
        LibraryInfo("icmpenguin", LICENSE_APACHE_2),
    )

@Composable
private fun LicensesSection() {
    SectionHeader(stringResource(R.string.settings_licenses_section))

    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(vertical = 8.dp)) {
            Text(
                text = stringResource(R.string.settings_licenses_subtitle),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
            HorizontalDivider(modifier = Modifier.padding(top = 8.dp))
            THIRD_PARTY_LIBRARIES.forEachIndexed { index, lib ->
                LibraryRow(lib)
                if (index < THIRD_PARTY_LIBRARIES.lastIndex) {
                    HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                }
            }
        }
    }
}

@Composable
private fun LibraryRow(lib: LibraryInfo) {
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = lib.name,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Surface(
                color = MaterialTheme.colorScheme.secondaryContainer,
                shape = RoundedCornerShape(4.dp),
            ) {
                Text(
                    text = lib.license,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                )
            }
        }
        if (lib.copyright != null) {
            Text(
                text = lib.copyright,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
@Suppress("FunctionNaming", "ktlint:standard:function-naming")
private fun SectionHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onBackground,
    )
}

private const val DNSJAVA_COPYRIGHT = "Copyright (c) 1998-2024, Brian Wellington and the dnsjava contributors"
