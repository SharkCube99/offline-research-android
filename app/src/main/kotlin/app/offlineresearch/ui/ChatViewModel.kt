package app.offlineresearch.ui

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.offlineresearch.engine.BmoeEngine
import app.offlineresearch.engine.EngineConfig
import app.offlineresearch.engine.EngineException
import app.offlineresearch.engine.EngineMetrics
import app.offlineresearch.engine.ExitLog
import app.offlineresearch.engine.InferenceEngine
import app.offlineresearch.engine.LlamaEngine
import app.offlineresearch.engine.LlamaRanker
import app.offlineresearch.engine.MetricsLog
import app.offlineresearch.engine.RagRecord
import app.offlineresearch.engine.RunInfo
import app.offlineresearch.engine.StressTag
import app.offlineresearch.engine.SystemSnapshot
import app.offlineresearch.engine.SystemStats
import app.offlineresearch.engine.ThreadAffinity
import app.offlineresearch.profiles.AnswerMode
import app.offlineresearch.profiles.ModelProfile
import app.offlineresearch.profiles.ProfileChoice
import app.offlineresearch.profiles.ProfileStore
import app.offlineresearch.profiles.QuickProfile
import app.offlineresearch.rag.AnswerSettings
import app.offlineresearch.location.GpsLocator
import app.offlineresearch.rag.Calculator
import app.offlineresearch.rag.Gazetteer
import app.offlineresearch.rag.Place
import app.offlineresearch.rag.Position
import app.offlineresearch.rag.PromptBuilder
import app.offlineresearch.rag.Citations
import app.offlineresearch.rag.ContextBudgeter
import app.offlineresearch.rag.IndexFiles
import app.offlineresearch.rag.KeywordPlanner
import app.offlineresearch.rag.LlmPlanner
import app.offlineresearch.rag.Passage
import app.offlineresearch.rag.QueryPlanner
import app.offlineresearch.rag.RagEvent
import app.offlineresearch.rag.RagPipeline
import app.offlineresearch.rag.RagReport
import app.offlineresearch.rag.RagStage
import app.offlineresearch.rag.Reranking
import app.offlineresearch.rag.Retriever
import app.offlineresearch.rag.SourceCompressor
import app.offlineresearch.rag.SqlDatabase
import app.offlineresearch.setup.FileCatalog
import app.offlineresearch.setup.FileImporter
import app.offlineresearch.setup.ImportResult
import app.offlineresearch.setup.KnownFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import kotlin.random.Random

data class ChatMessage(
    val fromUser: Boolean,
    val text: String,
    /** The numbered sources this answer may cite; `sources[0]` is source 1. */
    val sources: List<Passage> = emptyList(),
    /** What the pipeline is doing; null once the answer is complete. */
    val stage: RagStage? = null,
    /** The best search hits, shortened; there to read while the answer is being prepared and written. */
    val previews: List<Passage> = emptyList(),
    /** How this answer was made; null for a question. */
    val mode: AnswerMode? = null,
    /** The question this answers, so that it can be asked again the other way. */
    val question: String = "",
)

sealed interface ModelStatus {
    data object Loading : ModelStatus

    data class Ready(
        val profile: String,
        /** Why this profile is active: chosen automatically, in settings, or pushed over adb. */
        val profileSource: String,
        val modelFile: String,
        val corpora: List<String>,
        /** Planner model file, or null when searching by keywords only. */
        val planner: String?,
        /** The ways a question can be answered with the files on the phone. */
        val modes: Set<AnswerMode>,
    ) : ModelStatus

    /** A file the app needs has not been pushed to the device. */
    data class Missing(val what: String, val searched: List<String>) : ModelStatus

    data class Failed(val reason: String) : ModelStatus
}

/** Copying picked files: which one, and how much of it (0 to 1) is done. */
data class ImportProgress(val name: String, val index: Int, val total: Int, val fraction: Float)

data class ChatUiState(
    val status: ModelStatus = ModelStatus.Loading,
    val messages: List<ChatMessage> = emptyList(),
    val generating: Boolean = false,
    val metrics: EngineMetrics? = null,
    /** Memory, page faults and heat after the last answer. */
    val system: SystemSnapshot? = null,
    val profileChoice: ProfileChoice = ProfileChoice.AUTO,
    val totalRamGb: Double = 0.0,
    /** A profile.json pushed over adb is overriding the choice above. */
    val pushedOverride: Boolean = false,
    /** "3 of 20" while a stress test runs. */
    val stressProgress: String? = null,
    /** What the user picked beside the question box; see [ModelStatus.Ready.modes] for what is possible. */
    val mode: AnswerMode = AnswerMode.CAREFUL,
    val importing: ImportProgress? = null,
    /** What became of each file picked last time. */
    val importResults: List<ImportResult> = emptyList(),
) {
    /** The picked mode where the files for it are there, else the one that works. */
    val activeMode: AnswerMode
        get() = (status as? ModelStatus.Ready)?.modes?.let { if (mode in it) mode else it.firstOrNull() } ?: mode
}

class ChatViewModel(application: Application) : AndroidViewModel(application) {

    private val nativeLibDir = application.applicationInfo.nativeLibraryDir
    private val llamaAnswerer: InferenceEngine = LlamaEngine(nativeLibDir, "llama-answerer")

    /** Replaced when the profile names a different engine. */
    private var answerer: InferenceEngine = llamaAnswerer
    private val plannerEngine: InferenceEngine = LlamaEngine(nativeLibDir, "llama-planner")
    private val ranker = LlamaRanker(nativeLibDir)
    private val profiles = ProfileStore(application)
    private val gps = GpsLocator(application)

    // About 30,000 cities; read on first use, off the main thread.
    private val gazetteer: Gazetteer by lazy {
        getApplication<Application>().assets.open(CITIES_ASSET).bufferedReader().use(Gazetteer::read)
    }

    /** A position given by a script (--es gps "lat,lon") instead of the receiver, for the next question only; used by the benchmark. */
    @Volatile
    private var scriptedPosition: Position? = null

    fun setScriptedPosition(position: Position?) {
        scriptedPosition = position
    }

    /** True when a question about "here" can be answered only after the user allows location. */
    fun needsLocationPermission(question: String): Boolean =
        scriptedPosition == null && !gps.hasPermission() && app.offlineresearch.rag.Here.asksAbout(question)

    private suspend fun locate(): Place? {
        val position = scriptedPosition ?: gps.current()
        if (position == null) {
            Log.w(MetricsLog.TAG, "no position: permission missing, location off, or no fix in time")
            return null
        }
        return withContext(Dispatchers.Default) { gazetteer.nearest(position) }
    }
    private val logDir = application.getExternalFilesDir(null)?.let { File(it, "logs") }
    private val metricsLog = MetricsLog(logDir)
    private val appVersion: String =
        application.packageManager.getPackageInfo(application.packageName, 0).versionName ?: "unknown"

    private val _state = MutableStateFlow(
        ChatUiState(profileChoice = profiles.choice, totalRamGb = profiles.totalRamBytes() / 1e9, mode = profiles.mode),
    )
    val state: StateFlow<ChatUiState> = _state.asStateFlow()

    private var profile: ModelProfile? = null

    /** One pipeline for each way of answering that the files on the phone allow. Empty while loading. */
    private var pipelines: Map<AnswerMode, RagPipeline> = emptyMap()
    private var plannerName = KEYWORDS
    private var indexes: Map<String, SqlDatabase> = emptyMap()
    private var pendingQuestion: Pair<String, AnswerMode?>? = null
    private var pendingStress: Int? = null
    private var work: Job? = null
    private var loading: Job? = null
    private var importJob: Job? = null
    private var priming: Job? = null

    /** The modes whose answer rules have been read since the models were loaded. */
    private val primed = mutableSetOf<AnswerMode>()

    init {
        // Why did the previous run end? Only Android knows, and only afterwards.
        viewModelScope.launch(Dispatchers.IO) { ExitLog.recordNew(application, logDir) }
        loadModel()
    }

    fun loadModel() {
        if (_state.value.generating || _state.value.importing != null) return
        profile = null
        pipelines = emptyMap()
        _state.update {
            it.copy(status = ModelStatus.Loading, profileChoice = profiles.choice, pushedOverride = profiles.hasPushedOverride())
        }
        // Only one load at a time: a second request (a profile change arriving
        // while the first load runs) replaces the first.
        loading?.cancel()
        priming?.cancel()
        loading = viewModelScope.launch {
            val status = try {
                load()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(MetricsLog.TAG, "load failed", e)
                ModelStatus.Failed(e.message ?: e.toString())
            }
            val ready = status is ModelStatus.Ready
            _state.update {
                it.copy(
                    status = status,
                    metrics = if (ready) engineFor(it.copy(status = status).activeMode).metrics() else null,
                    system = if (ready) SystemStats.snapshot(getApplication()) else null,
                )
            }
            if (ready) {
                prime()
                pendingStress?.let { runStress(it) } ?: pendingQuestion?.let { (question, mode) -> send(question, mode) }
            }
            pendingQuestion = null
            pendingStress = null
        }
    }

    /**
     * Has the model read the answer rules now, while the user is still typing.
     * They are the same for every question and make up about half of a prompt.
     */
    private fun prime(mode: AnswerMode = _state.value.activeMode) {
        // Only the mode in use: two models reading at once would slow each other.
        if (mode in primed) return
        priming = viewModelScope.launch { readRules(mode) }
    }

    /** Reads the answer rules for [mode] into its model, or restores them from the saved file. Once per load. */
    private suspend fun readRules(mode: AnswerMode) {
        val active = profile ?: return
        if (mode !in pipelines || !primed.add(mode)) return
        try {
            val start = System.currentTimeMillis()
            if (mode == AnswerMode.QUICK) {
                // Three sentences; not worth a file.
                plannerEngine.prime(PromptBuilder.system(active.planner?.promptSuffix.orEmpty(), ownKnowledge = false, short = true))
            } else {
                val rules = PromptBuilder.system(active.promptSuffix, active.ownKnowledge, active.answerRules == "short")
                answerer.prime(rules, withContext(Dispatchers.IO) { savedRules(active, rules) })
            }
            Log.i(MetricsLog.TAG, "answer rules ($mode) ready in ${System.currentTimeMillis() - start} ms")
        } catch (e: CancellationException) {
            primed.remove(mode)
            throw e
        } catch (e: Exception) {
            Log.w(MetricsLog.TAG, "reading the answer rules ahead failed: ${e.message}")
        }
    }

    private fun engineFor(mode: AnswerMode): InferenceEngine = if (mode == AnswerMode.QUICK) plannerEngine else answerer

    /** Picks how the next questions are answered. Both models are already loaded, so nothing has to reload. */
    fun setMode(mode: AnswerMode) {
        if (mode == _state.value.mode) return
        profiles.mode = mode
        _state.update { it.copy(mode = mode) }
        if (!_state.value.generating) prime()
    }

    /**
     * The file that holds the model's state after reading [rules]. Its name is a
     * digest of everything that state depends on, so a changed model, setting,
     * prompt or app version gets a new file; files under other names are stale
     * and removed. It lives in the cache directory, which Android may empty.
     */
    private fun savedRules(active: ModelProfile, rules: String): File? {
        val model = profiles.findModel(active.modelFile) ?: return null
        val dir = getApplication<Application>().cacheDir
        val key = listOf(appVersion, model.name, model.length(), model.lastModified(), active.contextSize, active.chatTemplate, rules)
        val digest = MessageDigest.getInstance("SHA-256").digest(key.joinToString("\n").toByteArray())
        val file = File(dir, SAVED_RULES_PREFIX + digest.take(8).joinToString("") { "%02x".format(it) } + ".state")
        dir.listFiles { other -> other.name.startsWith(SAVED_RULES_PREFIX) && other.name != file.name }?.forEach { it.delete() }
        return file
    }

    /** Picks the profile to use from now on and reloads the models with it. */
    fun setProfileChoice(choice: ProfileChoice) {
        if (_state.value.generating || choice == profiles.choice) return
        profiles.choice = choice
        loadModel()
    }

    private suspend fun load(): ModelStatus {
        val loaded = withContext(Dispatchers.IO) { profiles.load() }
        val active = loaded.profile
        Log.i(MetricsLog.TAG, "profile: ${active.name} (${loaded.source})")
        val model = withContext(Dispatchers.IO) { profiles.findModel(active.modelFile) }
        val plannerFile = active.planner?.let { planner ->
            withContext(Dispatchers.IO) { profiles.findModel(planner.modelFile) }
        }
        val oneModel = active.planner != null && active.planner.modelFile == active.modelFile
        // The planner's model can answer by itself, so the app is useful before the large model is there.
        val quick = active.quick?.takeIf { plannerFile != null && !oneModel }
        if (model == null && quick == null) {
            val small = active.planner?.modelFile?.takeIf { active.quick != null && !oneModel }
            return ModelStatus.Missing(
                (if (small != null) "AI model: $small for quick answers, or " else "AI model: ") +
                    "${active.modelFile} (profile ${active.name}, ${loaded.source})",
                profiles.modelDirs().map { it.absolutePath },
            )
        }
        val indexFiles = withContext(Dispatchers.IO) { IndexFiles.find(profiles.indexDirs()) }
        if (indexFiles.isEmpty()) {
            return ModelStatus.Missing("Library: at least one knowledge file (*.db)", profiles.indexDirs().map { it.absolutePath })
        }

        fun config(contextSize: Int) = EngineConfig(
            contextSize = contextSize,
            batchSize = active.batchSize,
            threads = active.threads,
            batchThreads = active.batchThreads,
            useMmap = active.useMmap,
            useMlock = active.useMlock,
            repack = active.repack,
            chatTemplate = active.chatTemplate,
            threadAffinity = if (active.threadAffinity == "fastest") ThreadAffinity.FASTEST else ThreadAffinity.NONE,
        )
        // Free the old models first: two answerers do not fit in memory at once.
        plannerEngine.unload()
        answerer.unload()
        primed.clear()
        answerer = when (active.engine) {
            // Android only lets an app run programs from its native library
            // directory, so the engine is packaged there under a library's name.
            "bmoe" -> BmoeEngine("$nativeLibDir/libbmoe-cli.so", active.engineArgs, active.think)
            else -> llamaAnswerer
        }
        if (model != null) {
            answerer.load(model.absolutePath, config(active.contextSize))
            Log.i(MetricsLog.TAG, "system info: ${answerer.systemInfo()}")
        } else {
            Log.w(MetricsLog.TAG, "model ${active.modelFile} not found; quick answers only")
        }

        // The planner is optional: without its model file, search uses the question's keywords.
        val planner: QueryPlanner = if (active.planner != null && oneModel && active.engine != "bmoe") {
            // One model does both jobs: nothing more to load, and no second model in memory.
            LlmPlanner(answerer, active.planner.promptSuffix, active.assistantPrefix)
        } else if (active.planner != null && plannerFile != null) {
            plannerEngine.load(plannerFile.absolutePath, config(active.planner.contextSize))
            LlmPlanner(plannerEngine, active.planner.promptSuffix)
        } else {
            if (active.planner != null) Log.w(MetricsLog.TAG, "planner model ${active.planner.modelFile} not found; using keywords")
            KeywordPlanner
        }
        plannerName = plannerFile?.name ?: KEYWORDS

        // The reranker is optional too: without its file, search's own order stands.
        val reranking = withContext(Dispatchers.IO) {
            ranker.unload()
            val wanted = active.reranker ?: return@withContext null
            val file = profiles.findModel(wanted.modelFile)
            if (file == null) {
                Log.w(MetricsLog.TAG, "reranker model ${wanted.modelFile} not found; search order is used as it is")
                return@withContext null
            }
            ranker.load(file.absolutePath, wanted.contextSize, if (wanted.threads > 0) wanted.threads else active.batchThreads)
            Reranking(ranker, wanted.candidates, wanted.keep)
        }

        indexes.values.forEach { it.close() }
        indexes = withContext(Dispatchers.IO) { IndexFiles.open(indexFiles) }
        Log.i(MetricsLog.TAG, "index: ${indexFiles.map { "${it.key} (${it.value.length() / 1_000_000} MB)" }}, planner: $plannerName")

        profile = active
        val compressor = SourceCompressor(active.retrievalBudgetTokens, active.sourcePassages)
        val retriever = Retriever(indexes)
        val careful = RagPipeline(
            planner = planner,
            retriever = retriever,
            selector = if (active.compressSources) {
                compressor
            } else {
                ContextBudgeter(active.retrievalBudgetTokens, countTokens = answerer::countTokens)
            },
            answerer = answerer,
            settings = AnswerSettings(
                promptSuffix = active.promptSuffix,
                maxTokens = active.maxTokens,
                temperature = active.temperature,
                topK = active.topK,
                topP = active.topP,
                presencePenalty = active.presencePenalty,
                ownKnowledge = active.ownKnowledge,
                shortRules = active.answerRules == "short",
                assistantPrefix = active.assistantPrefix,
            ),
            seed = Random::nextInt,
            previews = compressor::previews,
            locate = ::locate,
            reranking = reranking,
        )
        pipelines = buildMap {
            if (model != null) put(AnswerMode.CAREFUL, careful)
            if (quick != null) put(AnswerMode.QUICK, quickPipeline(active, quick, retriever))
        }
        return ModelStatus.Ready(
            active.name, loaded.source, (model ?: plannerFile)!!.name, indexFiles.keys.toList(), plannerFile?.name, pipelines.keys,
        )
    }

    /**
     * The planner's model answers by itself: no planning step, fewer passages,
     * shorter rules and a shorter reply. It is held to the sources, because what
     * so small a model knows by itself is the least reliable part of the app.
     */
    private fun quickPipeline(active: ModelProfile, quick: QuickProfile, retriever: Retriever): RagPipeline {
        val compressor = SourceCompressor(quick.retrievalBudgetTokens, quick.sourcePassages)
        return RagPipeline(
            planner = KeywordPlanner,
            retriever = retriever,
            selector = compressor,
            answerer = plannerEngine,
            settings = AnswerSettings(
                promptSuffix = active.planner?.promptSuffix.orEmpty(),
                maxTokens = quick.maxTokens,
                temperature = active.temperature,
                topK = active.topK,
                topP = active.topP,
                presencePenalty = active.presencePenalty,
                ownKnowledge = false,
                shortRules = true,
            ),
            seed = Random::nextInt,
            previews = compressor::previews,
            locate = ::locate,
        )
    }

    /** Asks [question] now, or as soon as loading has finished. [mode] is for this question only; null = the picked one. */
    fun ask(question: String, mode: AnswerMode? = null) {
        if (pipelines.isEmpty()) pendingQuestion = question to mode else send(question, mode)
    }

    fun send(question: String, mode: AnswerMode? = null) {
        val text = question.trim()
        if (text.isEmpty() || pipelines.isEmpty() || _state.value.generating || _state.value.importing != null) return
        val chosen = mode?.takeIf { it in pipelines } ?: _state.value.activeMode
        _state.update { it.copy(generating = true) }
        work = viewModelScope.launch {
            try {
                answer(text, null, chosen)
            } finally {
                _state.update { it.copy(generating = false) }
            }
        }
    }

    /**
     * Stress test: asks [count] bundled questions one after another. Each
     * answer is logged with its position in the run, so a run that ends early
     * (crash, low-memory kill) is visible as a missing tail.
     */
    fun runStress(count: Int = DEFAULT_STRESS_COUNT) {
        if (pipelines.isEmpty()) {
            pendingStress = count
            return
        }
        if (_state.value.generating || _state.value.importing != null) return
        val mode = _state.value.activeMode
        val questions = getApplication<Application>().assets.open(STRESS_ASSET).bufferedReader().useLines { lines ->
            lines.map { it.trim() }.filter { it.isNotEmpty() }.toList()
        }
        val total = count.coerceIn(1, questions.size)
        val run = Instant.now().toString()
        Log.i(MetricsLog.TAG, "STRESS start run=$run total=$total")
        _state.update { it.copy(generating = true, stressProgress = "0 of $total") }
        work = viewModelScope.launch {
            var completed = 0
            try {
                for (index in 1..total) {
                    _state.update { it.copy(stressProgress = "$index of $total") }
                    answer(questions[index - 1], StressTag(run, index, total), mode)
                    completed = index
                }
            } finally {
                Log.i(MetricsLog.TAG, "STRESS end run=$run completed=$completed total=$total")
                _state.update { it.copy(generating = false, stressProgress = null) }
            }
        }
    }

    /** Answers one question and logs it. Runs on the caller's coroutine; cancelling it stops the answer. */
    private suspend fun answer(question: String, stress: StressTag?, mode: AnswerMode) {
        val active = profile ?: return
        val rag = pipelines[mode] ?: return
        _state.update {
            it.copy(
                messages = it.messages + ChatMessage(true, question) +
                    ChatMessage(false, "", stage = RagStage.SEARCHING, mode = mode, question = question),
                importResults = emptyList(), // read by now, and they take room from the answer
            )
        }
        // Asked in the mode that was not picked ("Answer carefully"): its rules are read
        // while search and planner run, and the answer waits for them on the engine's thread.
        prime(mode)
        val before = SystemStats.snapshot(getApplication())
        val raw = StringBuilder()
        var sources = emptyList<Passage>()
        var report: RagReport? = null
        var failure: String? = null
        try {
            rag.answer(question).collect { event ->
                when (event) {
                    is RagEvent.Stage -> updateReply { it.copy(stage = event.stage) }
                    is RagEvent.Preview -> updateReply { it.copy(previews = event.passages) }
                    is RagEvent.Sources -> {
                        sources = event.sources
                        updateReply { it.copy(sources = event.sources) }
                    }
                    is RagEvent.Token -> {
                        raw.append(event.text)
                        val visible = Calculator.check(Citations.tidy(stripThinking(raw.toString())), complete = false)
                        updateReply { it.copy(text = visible) }
                    }
                    is RagEvent.Finished -> report = event.report
                }
            }
        } catch (e: EngineException) {
            failure = e.message
        } finally {
            // A script's position is for the one question it came with. Left in
            // place, it would answer the user's next "near me" for the wrong city.
            scriptedPosition = null
            withContext(NonCancellable) {
                val text = Calculator.check(Citations.tidy(stripThinking(raw.toString())))
                updateReply { it.copy(stage = null, text = if (failure != null) "[error] $failure" else text) }
                val after = SystemStats.snapshot(getApplication())
                val finished = report
                if (failure == null && finished != null) {
                    withContext(Dispatchers.IO) { log(active, question, text, sources, finished, before, after, stress, mode) }
                }
                _state.update { it.copy(metrics = finished?.answerer ?: it.metrics, system = after) }
            }
        }
    }

    private fun log(
        active: ModelProfile,
        question: String,
        answer: String,
        sources: List<Passage>,
        report: RagReport,
        before: SystemSnapshot,
        after: SystemSnapshot,
        stress: StressTag?,
        mode: AnswerMode,
    ) {
        // A quick answer is logged as its own profile, so its speed is never averaged with the large model's.
        val quickModel = active.planner?.takeIf { mode == AnswerMode.QUICK }
        metricsLog.record(
            report.answerer,
            RunInfo(
                if (quickModel != null) "${active.name}-quick" else active.name,
                quickModel?.modelFile ?: active.modelFile,
                quickModel?.contextSize ?: active.contextSize,
                active.repack, appVersion, active.threadAffinity, active.batchSize,
            ),
            before,
            after,
            RagRecord(
                question = question,
                answer = answer,
                planner = if (quickModel != null) KEYWORDS else plannerName,
                plannerFallback = report.plannerFallback,
                queries = report.queries,
                planMs = report.planMs,
                searchMs = report.searchMs,
                rerankMs = report.rerankMs,
                totalTimeToFirstTokenMs = report.planMs + report.searchMs + report.rerankMs + (report.answerer?.timeToFirstTokenMs ?: 0.0),
                retrieved = report.retrieved,
                sources = sources.map { "${it.passageId} ${it.title}" },
                sourceChars = sources.sumOf { it.excerpt.length },
                sourceCharsFull = sources.sumOf { it.text.length },
                cited = Citations.cited(answer, sources.size),
                invalidCitations = Citations.invalid(answer, sources.size),
                notCovered = Citations.isNotCovered(answer),
                unsourced = Citations.hasUnsourced(answer),
                calculatorFixes = Regex.fromLiteral("(calculator: ").findAll(answer).count(),
                location = report.location,
            ),
            stress,
        )
    }

    /**
     * Copies files the user picked (downloaded by the browser) into the app's
     * folders, checking each, then loads what is there.
     */
    fun importFiles(uris: List<Uri>) {
        if (uris.isEmpty() || _state.value.generating || _state.value.importing != null) return
        _state.update { it.copy(importing = ImportProgress("", 1, uris.size, 0f), importResults = emptyList()) }
        importJob = viewModelScope.launch {
            var added = false
            try {
                // A load in progress may be reading the folders this is about to fill.
                loading?.join()
                val context = getApplication<Application>()
                val importer = withContext(Dispatchers.IO) {
                    FileImporter(
                        FileCatalog.parse(context.assets.open(FileCatalog.ASSET).bufferedReader().use { it.readText() }),
                        targetDir = { kind ->
                            if (kind == KnownFile.Kind.MODEL) profiles.modelDirs().first() else profiles.indexDirs().first()
                        },
                    )
                }
                uris.forEachIndexed { index, uri ->
                    val result = withContext(Dispatchers.IO) {
                        val job = currentCoroutineContext()
                        val (name, size) = describe(uri)
                        var shown = -1
                        importer.import(name, size, { context.contentResolver.openInputStream(uri) }) { copied, total ->
                            job.ensureActive()
                            val percent = (copied * 100 / total).toInt()
                            if (percent != shown) {
                                shown = percent
                                _state.update { it.copy(importing = ImportProgress(name, index + 1, uris.size, percent / 100f)) }
                            }
                        }
                    }
                    Log.i(MetricsLog.TAG, "import: $result")
                    added = added || result is ImportResult.Added
                    _state.update { it.copy(importResults = it.importResults + result) }
                }
            } finally {
                _state.update { it.copy(importing = null) }
                // Also after a stop: the files finished before it are in place.
                if (added) loadModel()
            }
        }
    }

    fun stopImport() {
        importJob?.cancel()
    }

    /** The picked file's name and its size, where the phone says. */
    private fun describe(uri: Uri): Pair<String, Long?> {
        val columns = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return getApplication<Application>().contentResolver.query(uri, columns, null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            val name = cursor.getString(0) ?: return@use null
            name to if (cursor.isNull(1)) null else cursor.getLong(1)
        } ?: ((uri.lastPathSegment ?: "file").substringAfterLast('/') to null)
    }

    /** Stops the current answer, and the stress test if one is running. */
    fun stop() {
        work?.cancel()
        plannerEngine.cancel()
        answerer.cancel()
    }

    private fun updateReply(change: (ChatMessage) -> ChatMessage) {
        _state.update { it.copy(messages = it.messages.dropLast(1) + change(it.messages.last())) }
    }

    override fun onCleared() {
        stop()
        ranker.unload()
        indexes.values.forEach { it.close() }
    }

    companion object {
        const val DEFAULT_STRESS_COUNT = 20
        private const val STRESS_ASSET = "stress_questions.txt"
        private const val CITIES_ASSET = "cities.tsv"
        private const val KEYWORDS = "keywords"
        private const val SAVED_RULES_PREFIX = "rules-"
    }
}
