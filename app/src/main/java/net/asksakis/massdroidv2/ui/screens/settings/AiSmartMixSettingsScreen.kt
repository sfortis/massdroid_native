package net.asksakis.massdroidv2.ui.screens.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.NetworkCheck
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.TravelExplore
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import net.asksakis.massdroidv2.data.ai.AiMixSettings
import net.asksakis.massdroidv2.data.ai.AiModel
import net.asksakis.massdroidv2.data.ai.AiProviderPreset
import net.asksakis.massdroidv2.data.ai.displayAiBaseUrl
import net.asksakis.massdroidv2.data.ai.AiReasoningEffort
import net.asksakis.massdroidv2.domain.model.QueueConfigOption
import net.asksakis.massdroidv2.ui.components.MdTextButton
import net.asksakis.massdroidv2.ui.components.QueueOptionRow
import net.asksakis.massdroidv2.ui.components.SETTINGS_ROW_INSET
import net.asksakis.massdroidv2.ui.components.SETTINGS_TEXT_INSET
import net.asksakis.massdroidv2.ui.components.SettingsChoiceRow
import net.asksakis.massdroidv2.ui.components.SettingsRow
import net.asksakis.massdroidv2.ui.components.SettingsSectionDivider
import net.asksakis.massdroidv2.ui.components.SettingsSectionHeader
import net.asksakis.massdroidv2.ui.components.SettingsSwitchRow
import net.asksakis.massdroidv2.ui.components.SettingsTone

private val MODEL_LIST_MAX_HEIGHT = 360.dp

/**
 * The AI Smart Mix page: which provider and model build the mix, and the switch that turns the
 * engine on. The switch runs the connection test and stays off when it fails, so a mix never
 * meets a configuration that was not tried.
 */
@Composable
internal fun AiSmartMixSettingsScreen(
    modifier: Modifier = Modifier,
    viewModel: AiSmartMixViewModel = hiltViewModel(),
) {
    val settings = viewModel.settings.collectAsStateWithLifecycle().value ?: return
    val test by viewModel.test.collectAsStateWithLifecycle()
    val models by viewModel.models.collectAsStateWithLifecycle()
    val turnedOffByChange by viewModel.turnedOffByChange.collectAsStateWithLifecycle()

    SettingsScreenColumn(modifier = modifier) {
        SettingsSectionHeader(
            "Engine",
            caption = "A language model picks and orders the tracks of Smart Mix, using your own provider account.",
        )
        SettingsSwitchRow(
            title = "Build Smart Mix with AI",
            icon = Icons.Default.AutoAwesome,
            checked = settings.enabled,
            onCheckedChange = viewModel::setEnabled,
            enabled = test != AiTestState.Running,
            supporting = when {
                settings.enabled -> "On. When the model cannot be reached, the classic Smart Mix plays."
                test == AiTestState.Running -> "Testing the connection"
                turnedOffByChange -> "Turned off because the provider settings changed. Turn it on to test them."
                else -> "Off. Turning it on tests the connection first."
            },
        )
        SettingsSectionDivider()
        SettingsSectionHeader("Provider")
        ProviderRows(settings, viewModel)
        ModelRow(settings, models, viewModel)
        SettingsChoiceRow(
            title = "Reasoning effort",
            icon = Icons.Default.Psychology,
            options = effortOptions(settings.preset),
            selectedValue = settings.effort.storedId,
            onSelect = { id -> AiReasoningEffort.fromStored(id)?.let(viewModel::setEffort) },
            supporting = "${settings.effort.title()}. Lower starts the music sooner and costs less; higher may order the set better.",
        )
        if (settings.preset.webSearchForm != null) {
            SettingsSwitchRow(
                title = "Search the web",
                icon = Icons.Default.TravelExplore,
                checked = settings.webSearch,
                onCheckedChange = viewModel::setWebSearch,
                supporting = "For Describe your mix only, such as new releases. The music starts later, and the provider charges for searches.",
            )
        }
        SettingsRow(
            title = "Test connection",
            icon = Icons.Default.NetworkCheck,
            supporting = test.summary(),
            tone = if (test is AiTestState.Failed) SettingsTone.DESTRUCTIVE else SettingsTone.NORMAL,
            enabled = test != AiTestState.Running,
            onClick = viewModel::testConnection,
        )
        SettingsSectionDivider()
        Text(
            text = AI_MIX_DISCLOSURE,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = SETTINGS_TEXT_INSET, end = SETTINGS_ROW_INSET, top = 12.dp),
        )
    }
}

@Composable
private fun ProviderRows(settings: AiMixSettings, viewModel: AiSmartMixViewModel) {
    var editingUrl by rememberSaveable { mutableStateOf(false) }
    var editingKey by rememberSaveable { mutableStateOf(false) }

    SettingsChoiceRow(
        title = "Provider",
        icon = Icons.Default.Cloud,
        options = PRESET_OPTIONS,
        selectedValue = settings.preset.storedId,
        onSelect = { id -> viewModel.setPreset(AiProviderPreset.fromStored(id)) },
    )
    if (settings.preset == AiProviderPreset.CUSTOM) {
        SettingsRow(
            title = "Server address",
            icon = Icons.Default.Link,
            supporting = settings.baseUrl.ifBlank { "Not set. For example http://192.168.1.10:11434/v1" }.let(::displayAiBaseUrl),
            onClick = { editingUrl = true },
        )
    }
    SettingsRow(
        title = "API key",
        icon = Icons.Default.Key,
        supporting = when {
            settings.hasApiKey -> "Stored on this device"
            settings.preset == AiProviderPreset.CUSTOM -> "Not set. A local server may not need one. A key is sent over https:// only."
            else -> "Not set"
        },
        onClick = { editingKey = true },
    )

    if (editingUrl) {
        TextEntryDialog(
            title = "Server address",
            label = "Base URL, including /v1. Another server removes the stored key.",
            initial = settings.baseUrl,
            secret = false,
            onSave = { viewModel.setBaseUrl(it); editingUrl = false },
            onDismiss = { editingUrl = false },
        )
    }
    if (editingKey) {
        TextEntryDialog(
            title = "API key",
            label = if (settings.hasApiKey) "New key (empty removes the stored one)" else "Key",
            initial = "",
            secret = true,
            onSave = { viewModel.setApiKey(it); editingKey = false },
            onDismiss = { editingKey = false },
        )
    }
}

@Composable
private fun ModelRow(settings: AiMixSettings, models: AiModelListState, viewModel: AiSmartMixViewModel) {
    var choosing by rememberSaveable { mutableStateOf(false) }
    SettingsRow(
        title = "Model",
        icon = Icons.Default.Tune,
        supporting = settings.modelId.ifBlank { "Not chosen" },
        onClick = { choosing = true },
    )
    if (choosing) {
        ModelDialog(
            state = models,
            selected = settings.modelId,
            onLoad = viewModel::loadModels,
            onSelect = { viewModel.setModel(it); choosing = false },
            onDismiss = { choosing = false },
        )
    }
}

/**
 * The model picker. The list comes from the provider and can hold hundreds of entries, so a
 * text field filters it. A typed name that is not in the list can be used as it is, which is
 * the only way on a server that publishes no list.
 */
@Composable
private fun ModelDialog(
    state: AiModelListState,
    selected: String,
    onLoad: () -> Unit,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var query by rememberSaveable { mutableStateOf("") }
    LaunchedEffect(Unit) { if (state == AiModelListState.Idle) onLoad() }
    val typed = query.trim()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Model") },
        text = {
            Column {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    label = { Text("Search or type a model id") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                when (state) {
                    AiModelListState.Idle, AiModelListState.Loading -> DialogNote("Loading the model list")
                    is AiModelListState.Failed -> DialogNote(state.message, error = true)
                    is AiModelListState.Loaded -> {
                        val shown = remember(state, typed) { state.models.matching(typed) }
                        if (shown.isEmpty()) {
                            DialogNote(if (typed.isEmpty()) "The provider listed no chat model. Type a model id." else "No model matches.")
                        }
                        LazyColumn(modifier = Modifier.heightIn(max = MODEL_LIST_MAX_HEIGHT)) {
                            items(shown, key = { it.id }) { model ->
                                QueueOptionRow(
                                    option = QueueConfigOption(
                                        value = model.id,
                                        title = model.id,
                                        description = listOfNotNull(
                                            "Recommended".takeIf { model.id == state.recommendedId },
                                            model.name?.takeIf { it != model.id },
                                        ).joinToString(" · ").ifEmpty { null },
                                    ),
                                    selected = model.id == selected,
                                    resolvesTo = null,
                                    onSelect = { onSelect(model.id) },
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (typed.isNotEmpty() && (state as? AiModelListState.Loaded)?.models?.any { it.id == typed } != true) {
                MdTextButton(onClick = { onSelect(typed) }) { Text("Use \"$typed\"") }
            } else {
                MdTextButton(onClick = onLoad, enabled = state != AiModelListState.Loading) { Text("Refresh") }
            }
        },
        dismissButton = { MdTextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun DialogNote(text: String, error: Boolean = false) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium,
        color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 12.dp),
    )
}

/** One text field with Save and Cancel. A [secret] value is masked and never restored after a rotation. */
@Composable
private fun TextEntryDialog(
    title: String,
    label: String,
    initial: String,
    secret: Boolean,
    onSave: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    // remember, not rememberSaveable, for a secret: saved state is written to disk by the system.
    var text by if (secret) remember { mutableStateOf(initial) } else rememberSaveable { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                label = { Text(label) },
                singleLine = true,
                visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
                keyboardOptions = KeyboardOptions(keyboardType = if (secret) KeyboardType.Password else KeyboardType.Uri),
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = { MdTextButton(onClick = { onSave(text) }) { Text("Save") } },
        dismissButton = { MdTextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

private fun List<AiModel>.matching(query: String): List<AiModel> =
    if (query.isEmpty()) {
        this
    } else {
        filter { it.id.contains(query, ignoreCase = true) || it.name?.contains(query, ignoreCase = true) == true }
    }

/**
 * Everything a mix sends to the provider. The release texts (F-Droid description, Play Data
 * safety) must say the same.
 */
private const val AI_MIX_DISCLOSURE =
    "Each mix sends this to the provider: artist names and track titles from your listening history " +
        "(titles of your local files included) and which of them you liked, the names of artists you blocked " +
        "or marked Not for me, the themes, artists and tracks of your recent AI mixes, and the day and time. " +
        "When you describe a mix, the text you type and the track that is playing are sent as well, and with OpenAI or OpenRouter the model may look up " +
        "tracks and albums of your library with their genres, which of them you liked, your playlists, and what you played and when. " +
        "With Search the web on, the provider may also send search terms taken from any of this to a search service. " +
        "When a mix needs tracks it could not find, the names, track titles and album names of those artists " +
        "from your music providers and local files are sent too. " +
        "Your Music Assistant address and account are not sent. The key is stored encrypted on this device only. " +
        "A local server with a plain http:// address is sent the same data unencrypted on that network."

private fun AiTestState.summary(): String = when (this) {
    AiTestState.Idle -> "Sends one small request with the chosen model and effort"
    AiTestState.Running -> "Testing"
    is AiTestState.Passed -> "Works. The model answered in ${"%.1f".format(elapsedMs / MS_PER_SECOND)} s."
    is AiTestState.Failed -> message
}

private fun AiReasoningEffort.title(): String = when (this) {
    AiReasoningEffort.PROVIDER_DEFAULT -> "Provider default"
    AiReasoningEffort.LOW -> "Low"
    AiReasoningEffort.MEDIUM -> "Medium"
    AiReasoningEffort.HIGH -> "High"
}

private const val MS_PER_SECOND = 1000.0

private fun effortOptions(preset: AiProviderPreset) = AiReasoningEffort.entries.map { effort ->
    QueueConfigOption(
        value = effort.storedId,
        title = effort.title(),
        description = listOfNotNull(
            "Recommended".takeIf { effort == preset.recommendedEffort },
            "Sends no effort setting. Works with every model.".takeIf { effort == AiReasoningEffort.PROVIDER_DEFAULT },
        ).joinToString(" ").ifEmpty { null },
    )
}

private val PRESET_OPTIONS = listOf(
    QueueConfigOption(AiProviderPreset.OPENAI.storedId, "OpenAI"),
    QueueConfigOption(AiProviderPreset.OPENROUTER.storedId, "OpenRouter"),
    QueueConfigOption(
        value = AiProviderPreset.CUSTOM.storedId,
        title = "Custom",
        description = "Any OpenAI-compatible server, such as Ollama, LM Studio or Groq",
    ),
)
