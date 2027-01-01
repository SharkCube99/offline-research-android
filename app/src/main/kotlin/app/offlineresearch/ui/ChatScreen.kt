package app.offlineresearch.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import android.Manifest
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.offlineresearch.engine.EngineMetrics
import app.offlineresearch.engine.SystemSnapshot
import app.offlineresearch.profiles.AnswerMode
import app.offlineresearch.profiles.ProfileChoice
import app.offlineresearch.profiles.ProfileSelector
import app.offlineresearch.rag.AnswerPart
import app.offlineresearch.rag.Citations
import app.offlineresearch.rag.Passage
import app.offlineresearch.rag.RagStage
import app.offlineresearch.setup.ImportResult
import java.util.Locale

/** Where the browser gets the app's files; the app itself has no network permission. */
private const val DOWNLOAD_PAGE = "https://www.offr.world/get"

/**
 * Which sources the panel shows, and which one to open on. Passages shown while
 * the answer is being prepared are not [numbered]: an answer's [1] is another list.
 */
private data class OpenSources(val sources: List<Passage>, val selected: Int, val numbered: Boolean = true)

@Composable
fun ChatScreen(viewModel: ChatViewModel) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    var draft by rememberSaveable { mutableStateOf("") }
    var openSources by remember { mutableStateOf<OpenSources?>(null) }
    var showSettings by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val ready = state.status is ModelStatus.Ready
    // A question about "near me" needs the position. Android's own dialog asks
    // the first time; whatever the reply, the question is then sent.
    var awaitingPermission by remember { mutableStateOf<String?>(null) }
    val askForLocation = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        awaitingPermission?.let { viewModel.send(it) }
        awaitingPermission = null
    }
    val pickFiles = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments(), viewModel::importFiles)
    // Any type: Android does not know .gguf or .db, and the files are checked when they are copied.
    val addFiles = { pickFiles.launch(arrayOf("*/*")) }

    // An answer takes minutes. If the screen times out, Android moves the app to
    // the background, where it gets less CPU and is the first to be killed.
    val view = LocalView.current
    val busy = state.generating || state.importing != null
    LaunchedEffect(busy) { view.keepScreenOn = busy }

    // Follow the reply as it streams in, until the reader scrolls away to read a
    // passage above it; scrolling back to the end, or asking again, follows again.
    var follow by remember { mutableStateOf(true) }
    LaunchedEffect(listState) {
        listState.interactionSource.interactions.collect { if (it is DragInteraction.Start) follow = false }
    }
    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress to listState.canScrollForward }
            .collect { (moving, more) -> if (!moving && !more) follow = true }
    }
    val last = state.messages.lastOrNull()
    LaunchedEffect(state.messages.size) { follow = true }
    // The finished answer grows once more: its warning, its buttons and the figures below the list.
    LaunchedEffect(state.messages.size, last?.text?.length, last?.previews?.size, last?.stage, busy, state.metrics) {
        if (follow && state.messages.isNotEmpty()) listState.scrollToItem(state.messages.lastIndex, Int.MAX_VALUE)
    }

    Scaffold(modifier = Modifier.fillMaxSize().imePadding()) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding).padding(horizontal = 12.dp)) {
            StatusLine(
                state.status,
                state.stressProgress,
                importing = state.importing != null,
                onAddFiles = addFiles,
                onRetry = viewModel::loadModel,
                onSettings = { showSettings = true },
            )
            ImportStatus(state.importing, state.importResults, onStop = viewModel::stopImport)

            LazyColumn(
                state = listState,
                modifier = Modifier.weight(1f).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                itemsIndexed(state.messages) { index, message ->
                    if (message.fromUser) {
                        QuestionBubble(message.text)
                    } else {
                        AnswerBubble(
                            message,
                            latest = index == state.messages.lastIndex,
                            onOpenSources = { selected -> openSources = OpenSources(message.sources, selected) },
                            onOpenPreview = { selected -> openSources = OpenSources(message.previews, selected, numbered = false) },
                            onAskCarefully = { viewModel.send(message.question, AnswerMode.CAREFUL) }
                                .takeIf { !busy && AnswerMode.CAREFUL in state.modes() },
                        )
                    }
                }
            }

            state.metrics?.let { MetricsLine(it, state.system) }
            if (state.modes().size > 1) ModePicker(state.activeMode, enabled = !busy, onMode = viewModel::setMode)

            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    modifier = Modifier.weight(1f),
                    enabled = ready && state.importing == null,
                    placeholder = { Text("Ask a question") },
                    maxLines = 4,
                )
                if (state.generating) {
                    OutlinedButton(onClick = viewModel::stop) { Text("Stop") }
                } else {
                    Button(
                        onClick = {
                            if (viewModel.needsLocationPermission(draft)) {
                                awaitingPermission = draft
                                askForLocation.launch(
                                    arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
                                )
                            } else {
                                viewModel.send(draft)
                            }
                            draft = ""
                        },
                        enabled = ready && state.importing == null && draft.isNotBlank(),
                    ) { Text("Send") }
                }
            }
        }
    }

    openSources?.let { open ->
        SourcesPanel(open, onDismiss = { openSources = null })
    }
    if (showSettings) {
        SettingsDialog(
            state = state,
            onChoice = viewModel::setProfileChoice,
            onAddFiles = {
                showSettings = false
                addFiles()
            },
            onStress = {
                showSettings = false
                viewModel.runStress()
            },
            onDismiss = { showSettings = false },
        )
    }
}

private fun ChatUiState.modes(): Set<AnswerMode> = (status as? ModelStatus.Ready)?.modes.orEmpty()

/** Quick or careful, for the next question. Both models are loaded, so switching costs nothing. */
@Composable
private fun ModePicker(mode: AnswerMode, enabled: Boolean, onMode: (AnswerMode) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        for ((choice, label) in listOf(AnswerMode.QUICK to "Quick", AnswerMode.CAREFUL to "Careful")) {
            FilterChip(selected = mode == choice, onClick = { onMode(choice) }, enabled = enabled, label = { Text(label) })
        }
        Text(
            if (mode == AnswerMode.QUICK) "Small model, sooner, more mistakes" else "Large model, slower, better answers",
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.weight(1f),
        )
    }
}

/** The two steps that put models and library on the phone without a computer. */
@Composable
private fun AddFilesSteps(enabled: Boolean, onAddFiles: () -> Unit) {
    val browser = LocalUriHandler.current
    val small = MaterialTheme.typography.bodySmall
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("1. Download the files in your browser. This app has no internet access.", style = small)
        // No browser on the phone is the only way this fails; the address is then there to type.
        Button(onClick = { runCatching { browser.openUri(DOWNLOAD_PAGE) } }) { Text("Open download page") }
        Text(DOWNLOAD_PAGE, style = small, fontFamily = FontFamily.Monospace)
        Text("2. Add them here. Pick all the downloaded files at once.", style = small)
        Button(onClick = onAddFiles, enabled = enabled) { Text("Add downloaded files") }
    }
}

/** Progress of a copy, then what became of each file. */
@Composable
private fun ImportStatus(importing: ImportProgress?, results: List<ImportResult>, onStop: () -> Unit) {
    if (importing == null && results.isEmpty()) return
    val small = MaterialTheme.typography.bodySmall
    Column(modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
        results.forEach { result ->
            val good = result is ImportResult.Added || result is ImportResult.AlreadyThere
            Text(importMessage(result), style = small, color = if (good) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error)
        }
        if (importing != null) {
            Text(
                // No name yet: waiting for a model load to end before the first file.
                if (importing.name.isEmpty()) {
                    "Getting ready to add files…"
                } else {
                    String.format(Locale.US, "Adding %d of %d: %s (%.0f%%)", importing.index, importing.total, importing.name, importing.fraction * 100)
                },
                style = small,
            )
            LinearProgressIndicator(progress = { importing.fraction }, modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp))
            OutlinedButton(onClick = onStop) { Text("Stop") }
        } else if (results.any { it is ImportResult.Added }) {
            Text("You can now delete the copies in your Downloads folder to free space.", style = small)
        }
    }
}

private fun importMessage(result: ImportResult): String = when (result) {
    is ImportResult.Added -> "Added ${result.name}"
    is ImportResult.AlreadyThere -> "${result.name} was already there"
    is ImportResult.NotOurs -> "${result.name} is not one of this app's files"
    is ImportResult.WrongSize -> String.format(
        Locale.US,
        "%s is not complete (%.0f of %.0f MB). Let the browser finish the download, then add it again.",
        result.name, result.have / 1e6, result.want / 1e6,
    )
    is ImportResult.Damaged -> "${result.name} is damaged. Download it again."
    is ImportResult.NoSpace -> String.format(
        Locale.US, "%s needs %.1f GB free while it is copied; %.1f GB is free.", result.name, result.need / 1e9, result.free / 1e9,
    )
    is ImportResult.Failed -> "${result.name} could not be added: ${result.reason}"
}

@Composable
private fun SettingsDialog(
    state: ChatUiState,
    onChoice: (ProfileChoice) -> Unit,
    onAddFiles: () -> Unit,
    onStress: () -> Unit,
    onDismiss: () -> Unit,
) {
    val small = MaterialTheme.typography.bodySmall
    val auto = ProfileSelector.assetFor(ProfileChoice.AUTO, (state.totalRamGb * 1e9).toLong()).removeSuffix(".json")
    val labels = listOf(
        ProfileChoice.AUTO to String.format(Locale.US, "Automatic (%.1f GB RAM: %s)", state.totalRamGb, auto),
        ProfileChoice.LOW to "Low (4B model)",
        ProfileChoice.HIGH to "High (35B model, 3B active)",
        ProfileChoice.FAST to "Fast (7.9B model, 1.3B active)",
    )
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Settings") },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                Text("Model profile", fontWeight = FontWeight.Bold)
                labels.forEach { (choice, label) ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .selectable(
                                selected = state.profileChoice == choice,
                                enabled = !state.generating && state.importing == null,
                                onClick = { onChoice(choice) },
                            ),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = state.profileChoice == choice, onClick = null, enabled = !state.generating)
                        Text(label, modifier = Modifier.padding(start = 8.dp, top = 10.dp, bottom = 10.dp))
                    }
                }
                if (state.pushedOverride) {
                    Text("A profile.json pushed over adb is active and overrides this choice.", style = small)
                }
                Text("Changing the profile reloads the models.", style = small)
                Text("Models and library", fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 12.dp, bottom = 4.dp))
                AddFilesSteps(enabled = !state.generating && state.importing == null, onAddFiles = onAddFiles)
                OutlinedButton(
                    onClick = onStress,
                    enabled = state.status is ModelStatus.Ready && !state.generating,
                    modifier = Modifier.padding(top = 12.dp),
                ) { Text("Run stress test (${ChatViewModel.DEFAULT_STRESS_COUNT} questions)") }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

@Composable
private fun StatusLine(
    status: ModelStatus,
    stressProgress: String?,
    importing: Boolean,
    onAddFiles: () -> Unit,
    onRetry: () -> Unit,
    onSettings: () -> Unit,
) {
    val small = MaterialTheme.typography.bodySmall
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        when (status) {
            ModelStatus.Loading -> Text("Loading model and index…", style = small)
            is ModelStatus.Ready -> {
                Text(
                    "${status.modelFile} · profile ${status.profile} (${status.profileSource}) · " +
                        "${status.corpora.joinToString(", ")} · search: ${status.planner ?: "keywords"} · offline",
                    style = small,
                )
                if (AnswerMode.CAREFUL !in status.modes) {
                    Text("Quick answers only. Add the large model in Settings for careful ones.", style = small)
                }
                stressProgress?.let { Text("Stress test: question $it", style = small, fontWeight = FontWeight.Bold) }
            }
            is ModelStatus.Missing -> {
                Text("Set up your offline library", style = MaterialTheme.typography.titleMedium)
                AddFilesSteps(enabled = !importing, onAddFiles = onAddFiles)
                Text("Missing: ${status.what}", style = small, modifier = Modifier.padding(top = 12.dp))
                Text(
                    "With a computer: run scripts/setup.sh, or push the file with adb into one of:",
                    style = small,
                )
                SelectionContainer {
                    Text(status.searched.joinToString("\n"), style = small, fontFamily = FontFamily.Monospace)
                }
                OutlinedButton(onClick = onRetry) { Text("Check again") }
            }
            is ModelStatus.Failed -> {
                Text("Could not start: ${status.reason}", color = MaterialTheme.colorScheme.error)
                OutlinedButton(onClick = onRetry) { Text("Try again") }
            }
        }
        if (status !is ModelStatus.Loading) TextButton(onClick = onSettings) { Text("Settings") }
    }
}

@Composable
private fun QuestionBubble(text: String) {
    val colors = MaterialTheme.colorScheme
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        SelectionContainer {
            Text(
                text = text,
                color = colors.onPrimaryContainer,
                modifier = Modifier
                    .widthIn(max = 520.dp)
                    .background(colors.primaryContainer, RoundedCornerShape(12.dp))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            )
        }
    }
}

@Composable
private fun AnswerBubble(
    message: ChatMessage,
    latest: Boolean,
    onOpenSources: (selected: Int) -> Unit,
    onOpenPreview: (selected: Int) -> Unit,
    /** Null while it cannot be asked again. */
    onAskCarefully: (() -> Unit)?,
) {
    val colors = MaterialTheme.colorScheme
    val citationStyle = TextLinkStyles(SpanStyle(color = colors.primary, fontWeight = FontWeight.Bold))
    val text = buildAnnotatedString {
        for (part in Citations.parse(message.text, message.sources.size)) {
            when (part) {
                is AnswerPart.Text ->
                    if (part.bold) withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(part.text) } else append(part.text)
                is AnswerPart.Citation ->
                    withLink(LinkAnnotation.Clickable("source-${part.number}", citationStyle) { onOpenSources(part.number) }) {
                        append("[${part.number}]")
                    }
            }
        }
    }
    Column(
        modifier = Modifier
            .widthIn(max = 520.dp)
            .background(colors.surfaceVariant, RoundedCornerShape(12.dp))
            .padding(horizontal = 12.dp, vertical = 8.dp),
    ) {
        // What search found is useful at once, long before the model's first word. It
        // stays in place while the answer is written underneath, and is labelled as
        // library text so it is not mistaken for the answer. Older answers drop it:
        // their Sources button holds what the answer was made from.
        if (latest && message.previews.isNotEmpty()) {
            Text(
                "From your library · tap to read",
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Bold,
                color = colors.onSurfaceVariant,
            )
            message.previews.forEachIndexed { index, passage -> PreviewCard(passage, onClick = { onOpenPreview(index + 1) }) }
        }
        if (message.mode == AnswerMode.QUICK && text.isNotEmpty()) {
            Text("Quick answer", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, color = colors.onSurfaceVariant)
        }
        if (text.isNotEmpty()) Text(text = text, color = colors.onSurfaceVariant)
        stageLabel(message.stage, message.sources.size, message.mode)?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
        if (Citations.hasUnsourced(message.text)) {
            Text(
                "Part of this answer is the model's own knowledge, not taken from a source. It may be wrong or out of date.",
                style = MaterialTheme.typography.bodySmall,
                color = colors.error,
                modifier = Modifier.padding(top = 6.dp),
            )
        }
        // Finished, with something to say: a quick answer always says what it is.
        if (message.mode == AnswerMode.QUICK && message.stage == null && text.isNotEmpty()) {
            Text(
                "Written by the small model, which makes more mistakes. Check the sources before you rely on it.",
                style = MaterialTheme.typography.bodySmall,
                color = colors.error,
                modifier = Modifier.padding(top = 6.dp),
            )
            onAskCarefully?.let { OutlinedButton(onClick = it) { Text("Answer carefully") } }
        }
        if (message.sources.isNotEmpty()) {
            TextButton(onClick = { onOpenSources(0) }) { Text("Sources (${message.sources.size})") }
        }
    }
}

@Composable
private fun PreviewCard(passage: Passage, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .background(colors.surface, RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
    ) {
        Text(
            "${passage.title} · ${passage.corpus.replaceFirstChar { it.uppercase() }}",
            style = MaterialTheme.typography.labelMedium,
            color = colors.primary,
        )
        Text(
            passage.excerpt.removePrefix("${passage.title}: "),
            style = MaterialTheme.typography.bodySmall,
            maxLines = 4,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** What to show while the answer is not streaming yet. */
private fun stageLabel(stage: RagStage?, sources: Int, mode: AnswerMode?): String? = when (stage) {
    RagStage.LOCATING -> "Finding where you are (GPS, no network)…"
    RagStage.PLANNING -> "Planning searches…"
    RagStage.SEARCHING -> "Searching offline sources…"
    RagStage.THINKING -> "${if (mode == AnswerMode.QUICK) "Writing a quick answer" else "Thinking deeper"}… reading $sources ${if (sources == 1) "source" else "sources"}"
    RagStage.ANSWERING, null -> null
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SourcesPanel(open: OpenSources, onDismiss: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    // selected is a 1-based source number, or 0 for "show all from the top".
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = (open.selected - 1).coerceAtLeast(0))
    ModalBottomSheet(onDismissRequest = onDismiss) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            itemsIndexed(open.sources) { index, source ->
                val number = index + 1
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(
                            if (number == open.selected) colors.primaryContainer else colors.surfaceVariant,
                            RoundedCornerShape(12.dp),
                        )
                        .padding(12.dp),
                ) {
                    Text(if (open.numbered) "[$number] ${source.title}" else source.title, fontWeight = FontWeight.Bold)
                    Text(
                        "${source.corpus.replaceFirstChar { it.uppercase() }} · ${source.url}",
                        style = MaterialTheme.typography.labelSmall,
                    )
                    SelectionContainer {
                        Column {
                            // What the model was given, then the passage it was taken from.
                            Text(source.excerpt, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 6.dp))
                            if (source.excerpt != source.text) {
                                Text("Full passage", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 8.dp))
                                Text(source.text, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            }
        }
    }
}

/** The metrics overlay: speed of the last answer, memory, paging and heat. */
@Composable
private fun MetricsLine(metrics: EngineMetrics, system: SystemSnapshot?) {
    val lines = mutableListOf(String.format(Locale.US, "load %.1f s · %d/%d threads", metrics.loadMs / 1000.0, metrics.threads, metrics.batchThreads))
    if (metrics.generatedTokens > 0) {
        lines += String.format(
            Locale.US,
            "first token %.1f s · read %d tok at %.1f/s · write %.1f tok/s",
            metrics.timeToFirstTokenMs / 1000.0,
            metrics.promptTokens - metrics.reusedPromptTokens,
            metrics.promptTokensPerSecond,
            metrics.tokensPerSecond,
        )
    }
    if (system != null) {
        lines += String.format(
            Locale.US,
            "RSS %.2f GB (peak %.2f) · free %.2f GB · %d major faults · thermal %s",
            system.rssKb / 1e6,
            system.peakRssKb / 1e6,
            system.memAvailableKb / 1e6,
            system.majorFaults,
            system.thermal.lowercase(Locale.US),
        )
    }
    Text(
        text = lines.joinToString("\n"),
        style = MaterialTheme.typography.labelSmall,
        fontFamily = FontFamily.Monospace,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
