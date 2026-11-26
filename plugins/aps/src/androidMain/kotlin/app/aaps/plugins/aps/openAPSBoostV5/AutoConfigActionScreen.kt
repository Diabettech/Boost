package app.aaps.plugins.aps.openAPSBoostV5

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import app.aaps.core.keys.interfaces.TextRef
import app.aaps.core.ui.CoreUiStrings
import app.aaps.core.ui.compose.AapsSpacing
import app.aaps.core.ui.compose.AapsTopAppBar
import app.aaps.core.ui.compose.dialogs.OkCancelDialog
import app.aaps.core.ui.compose.stringResource
import app.aaps.plugins.aps.ApsStrings
import kotlinx.coroutines.launch
import java.text.DecimalFormat

/** A value on the screen: a number setting or an on/off setting. */
internal sealed interface RerunValue {
    data class Number(val value: Double) : RerunValue
    data class Switch(val on: Boolean) : RerunValue
}

/** One setting: its value now and the value the action sets. [held] marks a raise the TBR guard holds back. */
internal data class RerunRow(val title: TextRef, val now: RerunValue, val new: RerunValue, val held: Boolean)

/** What the screen shows. Every state but [Ready] with applied, and [Failed], means nothing was changed. */
internal sealed interface RerunState {
    data object Loading : RerunState
    data class Ready(val rows: List<RerunRow>, val applied: Boolean) : RerunState
    /** Nothing is raised; Reset is still offered, because the reset it records allows a Re-run. */
    data object NothingToReset : RerunState
    data class NotAllowedYet(val daysSinceLastRun: Int) : RerunState
    data class TooLittleHistory(val days: Int, val bgReadings: Int) : RerunState
    data object Busy : RerunState
    data object Downloading : RerunState
    data object Failed : RerunState
}

/** The texts that differ between Reset auto-config values and Re-run auto-config. */
internal data class AutoConfigActionTexts(
    val title: TextRef,
    val intro: TextRef,
    val apply: TextRef,
    val confirmTitle: TextRef,
    val confirm: TextRef,
    val done: TextRef
)

internal val resetTexts = AutoConfigActionTexts(
    ApsStrings.boost_autoconfig_reset_title,
    ApsStrings.boost_autoconfig_reset_intro,
    ApsStrings.boost_autoconfig_reset_apply,
    ApsStrings.boost_autoconfig_reset_confirm_title,
    ApsStrings.boost_autoconfig_reset_confirm,
    ApsStrings.boost_autoconfig_reset_done
)

internal val rerunTexts = AutoConfigActionTexts(
    ApsStrings.boost_autoconfig_rerun_title,
    ApsStrings.boost_autoconfig_rerun_intro,
    ApsStrings.boost_autoconfig_rerun_apply,
    ApsStrings.boost_autoconfig_rerun_confirm_title,
    ApsStrings.boost_autoconfig_rerun_confirm,
    ApsStrings.boost_autoconfig_rerun_done
)

/**
 * Shows what an auto-config action would set, against the values now, and applies it only after the
 * person confirms. After it is applied the "Now" column still holds the old values, which are the way back.
 */
@Composable
internal fun AutoConfigActionScreen(
    texts: AutoConfigActionTexts,
    preview: suspend () -> RerunState,
    apply: suspend () -> RerunState,
    onBack: () -> Unit
) {
    var state by remember { mutableStateOf<RerunState>(RerunState.Loading) }
    var confirm by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) { state = preview() }

    Scaffold(
        topBar = {
            AapsTopAppBar(
                title = { Text(stringResource(texts.title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.Filled.Close, contentDescription = stringResource(CoreUiStrings.close))
                    }
                }
            )
        }
    ) { paddingValues ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = AapsSpacing.extraLarge, vertical = AapsSpacing.medium),
            verticalArrangement = Arrangement.spacedBy(AapsSpacing.medium)
        ) {
            when (val s = state) {
                RerunState.Loading -> Text(stringResource(ApsStrings.boost_autoconfig_rerun_loading))

                RerunState.NothingToReset -> {
                    Text(stringResource(ApsStrings.boost_autoconfig_reset_nothing))
                    // Still offered: the reset it records is what allows a Re-run before the 5 days.
                    Button(onClick = { confirm = true }, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(texts.apply))
                    }
                }

                is RerunState.NotAllowedYet -> Text(stringResource(ApsStrings.boost_autoconfig_rerun_not_yet, s.daysSinceLastRun))
                RerunState.Busy             -> Text(stringResource(ApsStrings.boost_autoconfig_rerun_busy))
                RerunState.Downloading      -> Text(stringResource(ApsStrings.boost_autoconfig_rerun_downloading))
                RerunState.Failed           -> Text(stringResource(ApsStrings.boost_autoconfig_rerun_failed))

                is RerunState.TooLittleHistory -> Text(
                    stringResource(
                        ApsStrings.boost_autoconfig_rerun_too_little,
                        s.days, BoostV5AutoConfig.MIN_DAYS, s.bgReadings, BoostV5AutoConfig.MIN_BG_READINGS
                    )
                )

                is RerunState.Ready -> {
                    Text(stringResource(if (s.applied) texts.done else texts.intro), style = MaterialTheme.typography.bodyMedium)
                    RerunTable(s.rows)
                    if (s.rows.any { it.held }) {
                        Text(stringResource(ApsStrings.boost_autoconfig_rerun_held), style = MaterialTheme.typography.bodySmall)
                    }
                    if (!s.applied) {
                        Button(onClick = { confirm = true }, modifier = Modifier.fillMaxWidth()) {
                            Text(stringResource(texts.apply))
                        }
                    }
                }
            }
        }
    }

    if (confirm) {
        OkCancelDialog(
            title = stringResource(texts.confirmTitle),
            message = stringResource(texts.confirm),
            onConfirm = {
                confirm = false
                state = RerunState.Loading
                scope.launch { state = apply() }
            },
            onDismiss = { confirm = false }
        )
    }
}

@Composable
private fun RerunTable(rows: List<RerunRow>) {
    val number = remember { DecimalFormat("0.##") }

    @Composable
    fun shown(v: RerunValue) = when (v) {
        is RerunValue.Number -> number.format(v.value)
        is RerunValue.Switch -> stringResource(if (v.on) ApsStrings.boost_autoconfig_rerun_on else ApsStrings.boost_autoconfig_rerun_off)
    }
    Column(verticalArrangement = Arrangement.spacedBy(AapsSpacing.small)) {
        Row(modifier = Modifier.fillMaxWidth()) {
            Text("", modifier = Modifier.weight(2f))
            Text(stringResource(ApsStrings.boost_autoconfig_rerun_now), modifier = Modifier.weight(1f), fontWeight = FontWeight.Bold)
            Text(stringResource(ApsStrings.boost_autoconfig_rerun_new), modifier = Modifier.weight(1f), fontWeight = FontWeight.Bold)
        }
        rows.forEach { r ->
            Row(modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(r.title), modifier = Modifier.weight(2f), style = MaterialTheme.typography.bodyMedium)
                Text(shown(r.now), modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                Text(
                    if (r.held) stringResource(ApsStrings.boost_autoconfig_rerun_held_value, shown(r.new)) else shown(r.new),
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyMedium
                )
            }
        }
    }
}
