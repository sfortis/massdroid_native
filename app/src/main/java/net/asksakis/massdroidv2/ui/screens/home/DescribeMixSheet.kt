package net.asksakis.massdroidv2.ui.screens.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material3.AssistChip
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import net.asksakis.massdroidv2.domain.recommendation.ai.MAX_MIX_REQUEST_CHARS
import net.asksakis.massdroidv2.domain.recommendation.ai.cutWhole
import net.asksakis.massdroidv2.domain.recommendation.ai.sanitizeMixRequest
import net.asksakis.massdroidv2.ui.components.MdButton
import net.asksakis.massdroidv2.ui.components.MdIconButton
import net.asksakis.massdroidv2.ui.components.SheetDefaults
import net.asksakis.massdroidv2.ui.components.rememberVoiceInput

/** The length from which the field counts its characters; before it the limit is far away. */
private const val COUNTER_FROM_CHARS = MAX_MIX_REQUEST_CHARS - 50

/** One is shown in the empty field each time the sheet opens: a mood, an era, an occasion, an artist, a length. */
private val EXAMPLES = listOf(
    "calm music for a rainy evening",
    "80s synth pop, but not the big hits",
    "something upbeat for cooking",
    "artists similar to Massive Attack",
    "instrumental music to focus on work",
    "two hours of soul for a dinner with friends",
    "more like the track that is playing"
)

/** The examples for a provider whose model can look into the listener's own library and listening. */
private val EXAMPLES_WITH_LIBRARY = EXAMPLES + listOf(
    "my recently added tracks",
    "songs like the ones I played yesterday"
)

/**
 * Asks what the listener wants to hear, for a described AI mix. The last requests that built a
 * mix are offered below the field; a tap puts one into it, ready to be changed.
 * [startWithVoice] opens the voice input at once instead of the keyboard. The spoken words still wait
 * in the field for Create mix, because a misheard request would cost a paid answer.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DescribeMixSheet(
    recentRequests: List<String>,
    looksUpLibrary: Boolean,
    startWithVoice: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit
) {
    var field by rememberSaveable(stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue("")) }
    val example = rememberSaveable { (if (looksUpLibrary) EXAMPLES_WITH_LIBRARY else EXAMPLES).random() }
    val focusRequester = remember { FocusRequester() }
    val canCreate = sanitizeMixRequest(field.text).isNotEmpty()
    // Spoken words join what is already in the field, so a request can be typed and then extended.
    val startVoice = rememberVoiceInput(prompt = "What do you want to hear?") { heard ->
        val text = cutWhole(listOf(field.text.trim(), heard).filter { it.isNotEmpty() }.joinToString(" "), MAX_MIX_REQUEST_CHARS)
        field = TextFieldValue(text, TextRange(text.length))
    }

    // Saved, so that a rotation does not start listening again.
    var voiceOwed by rememberSaveable { mutableStateOf(startWithVoice) }

    ModalBottomSheet(
        sheetMaxWidth = SheetDefaults.maxWidth(),
        onDismissRequest = onDismiss,
        sheetState = SheetDefaults.sheetState(),
        containerColor = SheetDefaults.containerColor()
    ) {
        LaunchedEffect(Unit) {
            if (!startWithVoice || startVoice == null) {
                focusRequester.requestFocus()
            } else if (voiceOwed) {
                voiceOwed = false
                startVoice()
            }
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .imePadding()
                .padding(start = 20.dp, end = 20.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            SheetDefaults.HeaderTitle(text = "Describe your mix")
            // Only this part scrolls, so the button stays above the keyboard on a small screen.
            Column(
                modifier = Modifier
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                OutlinedTextField(
                    value = field,
                    onValueChange = { field = it.copy(text = cutWhole(it.text, MAX_MIX_REQUEST_CHARS)) },
                    placeholder = { Text("For example: $example") },
                    supportingText = if (field.text.length >= COUNTER_FROM_CHARS) {
                        { Text("${field.text.length} / $MAX_MIX_REQUEST_CHARS") }
                    } else {
                        null
                    },
                    trailingIcon = startVoice?.let { start ->
                        {
                            MdIconButton(onClick = start) {
                                Icon(Icons.Default.Mic, contentDescription = "Describe by voice")
                            }
                        }
                    },
                    minLines = 3,
                    maxLines = 5,
                    shape = MaterialTheme.shapes.medium,
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.Sentences,
                        imeAction = ImeAction.Go
                    ),
                    keyboardActions = KeyboardActions(onGo = { if (canCreate) onConfirm(field.text) }),
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(focusRequester)
                )
                RecentRequests(recentRequests) { field = TextFieldValue(it, TextRange(it.length)) }
                Text(
                    text = "Your text is sent to the AI provider. The last five requests are kept on this device.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            MdButton(
                onClick = { onConfirm(field.text) },
                enabled = canCreate,
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Default.AutoAwesome, contentDescription = null, modifier = Modifier.padding(end = 8.dp))
                Text("Create mix")
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RecentRequests(requests: List<String>, onPick: (String) -> Unit) {
    if (requests.isEmpty()) return
    Column {
        Text(
            text = "Recent",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            requests.forEach { request ->
                AssistChip(
                    onClick = { onPick(request) },
                    label = { Text(request, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    leadingIcon = { Icon(Icons.Default.History, contentDescription = null) }
                )
            }
        }
    }
}
