package com.eyue.reader

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.WorkInfo
import com.eyue.reader.data.*
import com.eyue.reader.data.Annotation
import com.eyue.reader.data.cloud.CloudBackupService
import com.eyue.reader.data.cloud.CloudDownloadCancellation
import com.eyue.reader.data.cloud.WebDavImports
import com.eyue.reader.data.cloud.WebDavProfiles
import com.eyue.reader.data.cloud.resolveCloudConnectionDraft
import com.eyue.reader.data.LegacyLocatorFiles
import com.eyue.reader.ui.prepaginateBook
import com.eyue.reader.ui.readerLayoutSpec
import com.eyue.reader.ui.removeReaderPageCaches
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collectLatest
import java.io.File

class ReaderViewModel(application: Application) : AndroidViewModel(application) {
    private val repository = LibraryRepository(application)
    private val legacyLocatorFiles = LegacyLocatorFiles(File(application.filesDir, "readium-locators"))
    private val importer = DocumentImporter(application)
    private val aiSpeechStore = AiSpeechConfigStore(application)
    private val aiSpeechSubmissionJobs = mutableMapOf<String, Job>()
    private val aiSpeechCancellationJobs = mutableMapOf<String, Job>()
    private val aiSpeechTaskPreferences = application.getSharedPreferences("ai_speech_task", 0)
    private val aiSpeechObservedWorks = aiSpeechTaskPreferences.all.mapNotNull { (key, value) ->
        if (!key.startsWith("book:")) null else runCatching {
            key.removePrefix("book:") to java.util.UUID.fromString(value as String)
        }.getOrNull()
    }.toMap().toMutableMap()
    var aiSpeechCacheRevision by mutableStateOf(0)
        private set
    var savingBookVoiceRoles by mutableStateOf(false)
        private set
    var cleaningLibrary by mutableStateOf(false)
        private set
    private var systemDark = (application.resources.configuration.uiMode and
        android.content.res.Configuration.UI_MODE_NIGHT_MASK) == android.content.res.Configuration.UI_MODE_NIGHT_YES
    private var cloudJob: Job? = null
    private val cloudUploadJobs = mutableMapOf<String, Job>()
    private val cloudBookJobs = mutableMapOf<String, Job>()
    private val cloudDownloads = mutableMapOf<String, CloudDownloadCancellation>()
    private var observedCloudUploads by mutableStateOf<Map<String, CloudTransferProgress>>(emptyMap())
    private var pendingCloudUploads by mutableStateOf<Map<String, CloudTransferProgress>>(emptyMap())
    private var cloudBookOperations by mutableStateOf<Map<String, CloudTransferProgress>>(emptyMap())
    private var cancellingCloudUploads by mutableStateOf<Set<String>>(emptySet())
    private val cloudUploadQueueMutex = Mutex()
    private var cloudGeneration = 0
    private var cloudMetadataJob: Job? = null
    private var cloudMetadataEpoch = 0
    private val cloudRestoreState = com.eyue.reader.data.cloud.CloudRestoreProgressState()
    val cloudRestoreProgress get() = cloudRestoreState.progress
    private val cloudHistory = CloudBackupHistory(application)
    private val shelfRenamePreferences = application.getSharedPreferences("shelf_renames", 0)
    private val cloudDirtyIndex = CloudDirtyBookIndex(repository)
    private var lastFileCheck = 0L
    private var cloudDirtyFilesRevision by mutableStateOf(0)
    private var openJob: Job? = null
    private var contentsJob: Job? = null
    private var sessionStarted = 0L
    private var foreground = false
    private val saves = LibrarySaveCoordinator(viewModelScope,
        currentState = { state.takeIf { storageReady } },
        writeStructure = { repository.save(it) }, writePositions = { repository.savePositions(it) },
        onSaved = {},
        onError = { message = "阅读记录保存失败：${it.message ?: "请重试"}" })
    private data class ImportRequest(val id: String, val uris: List<Uri>, val mode: LibraryMode,
        val folder: Boolean = false, val external: Boolean = false, val mimeType: String? = null,
        val requestId: String? = null, val webDavId: java.util.UUID? = null, val bookFolder: Boolean = false)
    private val importRequests = Channel<ImportRequest>(Channel.UNLIMITED)
    private var activeImportId: String? = null
    private val externalRequestIds = mutableSetOf<String>()
    private var dismissedExternalOpens by mutableStateOf<Set<String>>(emptySet())
    private var storageReady = false
    private data class ReaderViewport(val size: IntSize, val density: Density, val direction: LayoutDirection)
    private var readerViewport: ReaderViewport? = null
    private var preparingLayout = false
    private val startupAppearance = com.eyue.reader.data.StartupAppearance(application)
    val startupAppearanceReady get() = startupAppearance.available
    var state by mutableStateOf(startupAppearance.read())
        private set
    var loading by mutableStateOf(true)
        private set
    private var organizing by mutableStateOf(false)
    var editingBookIds by mutableStateOf<Set<String>>(emptySet())
        private set
    var importing: Boolean
        get() = organizing || editingBookIds.isNotEmpty()
        private set(value) { organizing = value }
    val textEditBusy: Boolean get() = organizing || activeBookId in editingBookIds
    private data class BookDraft(val baseBook: Book, val previewBook: Book,
        val annotations: List<Annotation>, val directories: List<File>)
    private var bookDrafts by mutableStateOf<Map<String, BookDraft>>(emptyMap())
    val unsavedBookIds: Set<String> get() = bookDrafts.keys
    val activeReaderBook: Book? get() = activeBookId?.let { id ->
        bookDrafts[id]?.previewBook ?: state.books.find { it.id == id }
    }
    var bookSaveProgress by mutableStateOf<Map<String, BookSaveProgress>>(emptyMap())
        private set

    fun hasBookDraft(bookId: String): Boolean = bookId in bookDrafts
    fun readerAnnotations(bookId: String): List<Annotation> = bookDrafts[bookId]?.annotations
        ?: state.annotations.filter { it.bookId == bookId }
    var rebuildingContents by mutableStateOf(false)
        private set
    var importProgress by mutableStateOf<ImportProgress?>(null)
        private set
    var pendingImports by mutableStateOf<List<PendingImport>>(emptyList())
        private set
    var pendingWebDavDownloads by mutableStateOf<List<PendingImport>>(emptyList())
        private set
    val pendingImport: PendingImport? get() = pendingImports.firstOrNull()
    val openingExternalImport: PendingImport? get() = pendingImports.firstOrNull { it.external && it.id !in dismissedExternalOpens }
    fun dismissExternalOpening() { openingExternalImport?.let { dismissedExternalOpens += it.id } }
    var pendingImportConflict by mutableStateOf<ImportBookConflict?>(null)
        private set
    private var importConflictAnswer: CompletableDeferred<Set<String>>? = null
    var duplicateImportTitle by mutableStateOf<String?>(null)
        private set
    private var duplicateImportAnswer: CompletableDeferred<Unit>? = null
    var message by mutableStateOf<String?>(null)
    var activeBookId by mutableStateOf<String?>(null)
        private set
    var mode by mutableStateOf(LibraryMode.NOVEL)
    var cloudAccount by mutableStateOf("")
        private set
    var cloudServerUrl by mutableStateOf(com.eyue.reader.data.cloud.DEFAULT_WEBDAV_SERVER)
        private set
    private var cloudIdentity by mutableStateOf<String?>(null)
    var cloudDirtyBookIds by mutableStateOf<Set<String>>(emptySet())
        private set
    var aiSpeechConfig by mutableStateOf<AiSpeechConfig?>(null)
        private set
    var aiSpeechProfiles by mutableStateOf<List<AiSpeechConfig>>(emptyList())
        private set
    var aiSpeechGenerations by mutableStateOf<Map<String, AiSpeechBatchProgress>>(emptyMap())
        private set
    val aiSpeechGeneration: AiSpeechBatchProgress? get() = aiSpeechGenerations[activeBookId]
        ?: aiSpeechGenerations.values.firstOrNull { it.running } ?: aiSpeechGenerations.values.lastOrNull()
    var pendingCloudRestore by mutableStateOf<List<com.eyue.reader.data.cloud.CloudBookInfo>?>(null)
        private set
    private var pendingRestoreMatches: Map<Pair<String, String>, CloudBookMatch> = emptyMap()
    val cloudRestoreConflicts: List<CloudRestoreConflict> get() = cloudRestoreConflicts(state, pendingCloudRestore.orEmpty(), pendingRestoreMatches)
    private var pendingRestoreIdentity: String? = null
    var pendingCloudUpload by mutableStateOf<List<com.eyue.reader.data.cloud.CloudBookInfo>?>(null)
        private set
    private var pendingUploadBookIds by mutableStateOf<Set<String>>(emptySet())
    private var pendingUploadMatches: Map<Pair<String, String>, CloudBookMatch> = emptyMap()
    private var pendingUploadIdentity: String? = null
    val cloudUploadConflicts: List<CloudRestoreConflict> get() =
        cloudUploadConflicts(state, pendingUploadBookIds, pendingCloudUpload.orEmpty(), pendingUploadMatches)
    val meteredNetwork: Boolean get() = (getApplication<Application>().getSystemService(android.content.Context.CONNECTIVITY_SERVICE)
        as android.net.ConnectivityManager).isActiveNetworkMetered
    var cloudConfigured by mutableStateOf(false)
        private set
    private var cloudOperationBusy by mutableStateOf(false)
    val cloudBusy: Boolean get() = cloudOperationBusy || cleaningLibrary
    val cloudTransfers: Map<String, CloudTransferProgress> get() = observedCloudUploads + pendingCloudUploads + cloudBookOperations +
        cancellingCloudUploads.associateWith { CloudTransferProgress("正在取消上传") }
    val cloudTransferCancellable: Boolean get() = cloudTransfers.values.any { it.cancellable }
    var cloudBookId by mutableStateOf<String?>(null)
        private set
    var cloudTaskLabel by mutableStateOf("")
        private set
    var cloudFraction by mutableStateOf<Float?>(null)
        private set
    val readerSettings: ReaderSettings get() = profileSettings(mode)

    private fun profileSettings(selectedMode: LibraryMode): ReaderSettings =
        if (selectedMode == LibraryMode.COMIC) state.comicSettings.copy(nightMode = state.settings.nightMode) else state.settings

    init {
        viewModelScope.launch {
            var checkedFilesRevision = -1
            combine(snapshotFlow { Triple(state, cloudIdentity.takeIf { cloudConfigured }, cloudDirtyFilesRevision) }, cloudHistory.changes()) { snapshot, _ -> snapshot }
                .collectLatest { (snapshot, account, filesRevision) ->
                    delay(120)
                    val dirty = if (account == null) emptySet() else withContext(Dispatchers.IO) {
                        val job = kotlinx.coroutines.currentCoroutineContext()
                        cloudDirtyIndex.dirtyBookIds(snapshot, account, cloudHistory, filesRevision != checkedFilesRevision) { job.ensureActive() }
                    }
                    checkedFilesRevision = filesRevision
                    if (state === snapshot && cloudIdentity.takeIf { cloudConfigured } == account) cloudDirtyBookIds = dirty
                }
        }
        viewModelScope.launch {
            while (loading) delay(100)
            if (!storageReady) return@launch
            val finished = mutableSetOf<java.util.UUID>()
            AiSpeechAutomation.observe(getApplication()).collect { works ->
                aiSpeechTaskPreferences.getString("work", null)?.let { legacy ->
                    works.firstOrNull { it.id.toString() == legacy }?.let { info ->
                        AiSpeechAutomation.bookId(info)?.let { rememberAiSpeechWork(it, info.id) }
                    }
                    aiSpeechTaskPreferences.edit().remove("work").apply()
                }
                val updates = mutableMapOf<String, AiSpeechBatchProgress>()
                works.groupBy { AiSpeechAutomation.bookId(it) }.forEach { (bookId, bookWorks) ->
                    if (bookId == null) return@forEach
                    val active = bookWorks.firstOrNull { it.state == WorkInfo.State.RUNNING }
                        ?: bookWorks.firstOrNull { !it.state.isFinished }
                    if (active == null && aiSpeechSubmissionJobs[bookId]?.isActive == true) return@forEach
                    val observed = active ?: bookWorks.firstOrNull { it.id == aiSpeechObservedWorks[bookId] }
                    if (active != null && aiSpeechObservedWorks[bookId] != active.id) rememberAiSpeechWork(bookId, active.id)
                    if (observed != null) {
                        val raw = AiSpeechAutomation.progress(getApplication(), observed) ?: return@forEach
                        val previous = aiSpeechGenerations[bookId]
                        val updated = if (raw.cancelled && raw.total == 0 && previous != null)
                            raw.copy(completed = previous.completed, total = previous.total, chapterIndex = previous.chapterIndex,
                                chapterTitle = previous.chapterTitle, chapterCompleted = previous.chapterCompleted, chapterTotal = previous.chapterTotal,
                                selectedChapters = previous.selectedChapters, completedChapters = previous.completedChapters,
                                chapterProgress = previous.chapterProgress) else raw
                        if (updated.completed != previous?.completed || updated.running != previous?.running) aiSpeechCacheRevision++
                        updates[bookId] = updated
                    }
                }
                aiSpeechGenerations = aiSpeechGenerations + updates
                works.filter { it.state.isFinished && finished.add(it.id) }.forEach {
                    aiSpeechCacheRevision++
                    if (it.id == aiSpeechObservedWorks[AiSpeechAutomation.bookId(it)] && it.state == WorkInfo.State.FAILED) {
                        message = it.outputData.getString(AiSpeechAutomation.KEY_ERROR) ?: "AI 语音转化失败，请重试"
                    }
                }
            }
        }
        viewModelScope.launch {
            val loaded = runCatching {
                val original = withContext(Dispatchers.IO) { repository.load() }
                val recovery = LocalSourceReloads(application)
                val recovered = withContext(Dispatchers.IO) { recovery.recover(original) }
                localSourceScanIssues = recovery.recoveryIssues.toMap()
                val upgraded = importer.upgradeInlineBooks(recovered)
                if (upgraded != original) withContext(Dispatchers.IO) {
                    repository.save(upgraded)
                    val retained = upgraded.books.flatMap { book -> listOfNotNull(book.sourcePath, book.coverPath) +
                        book.chapters.flatMap { chapter -> listOfNotNull(chapter.textPath) + chapter.inlineImages.map { it.path } +
                            chapter.pages.flatMap { listOfNotNull(it.path, it.textPath) }
                        }
                    }.filterNot { it.startsWith("content:") }.map { File(it).canonicalPath }.toSet()
                    val owned = File(application.filesDir, "books").canonicalFile.toPath()
                    original.books.flatMap { it.chapters }.mapNotNull { it.textPath }.distinct().forEach { path ->
                        val file = File(path).canonicalFile
                        if (file.path !in retained && file.toPath().startsWith(owned)) file.delete()
                    }
                }
                withContext(Dispatchers.IO) {
                    removeUnusedEditDirectories(upgraded)
                    upgraded.books.forEach { LocalSourceReloads(application).finish(it, upgraded.annotations) }
                }
                upgraded
            }
            if (loaded.isFailure) {
                message = loaded.exceptionOrNull()?.message ?: "无法读取本地书架"
                loading = false
                return@launch
            }
            val originalState = loaded.getOrThrow().withResolvedTheme(systemDark)
            startupAppearance.save(originalState)
            saves.initialize(loaded.getOrThrow())
            state = originalState.copy(settings = originalState.settings.ensureActiveAppearanceProfile(),
                comicSettings = originalState.comicSettings.ensureActiveAppearanceProfile())
            message = (importer.lastImportErrors + importer.lastImportWarnings).takeIf { it.isNotEmpty() }?.joinToString("\n")
            storageReady = true
            if (state != originalState) persistNow()
            val prefs = application.getSharedPreferences("onboarding", 0)
            if (!prefs.getBoolean("demo_seeded", false)) {
                if (state.books.isEmpty()) {
                    state = state.copy(books = repository.createDemoBooks())
                    persistNow()
                }
                prefs.edit().putBoolean("demo_seeded", true).apply()
            }
            loading = false
            scanLocalSources()
            backupOnForeground()
            runCatching { refreshAiSpeechConfiguration() }
                .onFailure { message = "AI 语音配置无法读取，请重新保存" }
        }
        viewModelScope.launch {
            while (loading) delay(100)
            if (!storageReady) return@launch
            val completed = mutableSetOf<java.util.UUID>()
            var first = true
            CloudBackupAutomation.uploads(getApplication()).collect { uploads ->
                observedCloudUploads = uploads.filterNot { it.state.isFinished }.mapNotNull { work ->
                    CloudBackupAutomation.bookId(work)?.let { id -> id to CloudTransferProgress(
                        work.progress.getString(CloudBackupAutomation.KEY_STAGE)
                            ?: if (work.runAttemptCount > 0) "网络中断，等待重试" else "等待联网上传",
                        work.progress.getFloat(CloudBackupAutomation.KEY_FRACTION, -1f).takeIf { it >= 0 }, true) }
                }.toMap()
                uploads.filter { it.state.isFinished && completed.add(it.id) }.forEach { upload ->
                    if (!first) {
                        val title = state.books.find { it.id == CloudBackupAutomation.bookId(upload) }?.title
                        if (title != null && upload.state == WorkInfo.State.FAILED) {
                            if (upload.outputData.getBoolean(CloudBackupAutomation.KEY_CONFLICT, false)) viewModelScope.launch {
                                while (cloudBusy) delay(100)
                                state.books.find { it.id == CloudBackupAutomation.bookId(upload) }?.let(::uploadCloudBook)
                            } else message = upload.outputData.getString(CloudBackupAutomation.KEY_ERROR) ?: "云端上传未完成，请稍后重试"
                        }
                    }
                }
                first = false
                val account = cloudIdentity.takeIf { cloudConfigured } ?: return@collect
                val merged = cloudBackupHistoryState(state) { cloudHistory.backupAt(account, it) }
                if (merged != state) { state = merged; persistNow() }
            }
        }
        viewModelScope.launch {
            val seen = mutableSetOf<java.util.UUID>()
            val completedDownloads = mutableSetOf<java.util.UUID>()
            val reportedFailures = mutableSetOf<java.util.UUID>()
            var first = true
            androidx.work.WorkManager.getInstance(application)
                .getWorkInfosByTagFlow(WebDavImports.TAG).collect { downloads ->
                    val scanReady = first || downloads.filter { it.state == WorkInfo.State.SUCCEEDED }
                        .map { it.id }.let(completedDownloads::addAll)
                    if (first) reportedFailures += downloads.filter { it.state.isFinished }.map { it.id }
                    first = false
                    pendingWebDavDownloads = downloads.filter { !it.state.isFinished }.mapNotNull { work ->
                        val name = work.progress.getString(WebDavImports.NAME) ?: return@mapNotNull null
                        val mode = LibraryMode.valueOf(work.progress.getString(WebDavImports.MODE) ?: return@mapNotNull null)
                        val fraction = work.progress.getFloat(WebDavImports.FRACTION, -1f).takeIf { it in 0f..1f }
                        PendingImport(name.substringBeforeLast('.'), mode, ImportProgress("正在下载", fraction = fraction),
                            id = work.id.toString())
                    }
                    downloads.filter { it.state == WorkInfo.State.FAILED && reportedFailures.add(it.id) }.forEach {
                        message = it.outputData.getString(WebDavImports.ERROR) ?: "网盘图书下载失败"
                    }
                    while (loading) delay(100)
                    if (storageReady && scanReady) {
                        val ready = withContext(Dispatchers.IO) { WebDavImports.ready(application) }
                        for (file in ready) if (seen.add(file.id))
                            enqueueImport(listOf(Uri.fromFile(file.file)), file.mode, webDavId = file.id)
                    }
                }
        }
        viewModelScope.launch {
            for (request in importRequests) {
                while (loading || importing || rebuildingContents || cleaningLibrary || savingBookVoiceRoles) delay(100)
                if (!storageReady) {
                    pendingImports = pendingImports.filterNot { it.id == request.id }
                    message = "书架未能加载，无法导入文件"
                    continue
                }
                activeImportId = request.id
                importing = true
                pendingImports = pendingImports.map { if (it.id == request.id) it.copy(queued = false) else it }
                try {
                    processImport(request)
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    message = error.message ?: "导入失败，请确认文件可读取"
                } finally {
                    request.webDavId?.let { id ->
                        if (kotlinx.coroutines.currentCoroutineContext().isActive) withContext(Dispatchers.IO) {
                            WebDavImports.directory(application, id).deleteRecursively()
                        }
                    }
                    importing = false
                    updateImportProgress(null)
                    pendingImports = pendingImports.filterNot { it.id == request.id }
                    activeImportId = null
                    dismissedExternalOpens -= request.id
                }
            }
        }
    }

    fun openExternalFiles(uris: List<Uri>, mimeType: String? = null, requestId: String? = null) {
        if (uris.isEmpty() || (requestId != null && !externalRequestIds.add(requestId))) return
        val extension = uris.first().lastPathSegment.orEmpty().substringAfterLast('.').lowercase()
        val selectedMode = when {
            mimeType?.startsWith("image/") == true -> LibraryMode.COMIC
            extension in setOf("mobi", "epub", "txt") || mimeType in setOf("application/x-mobipocket-ebook", "application/epub+zip", "text/plain") -> LibraryMode.NOVEL
            else -> mode
        }
        enqueueImport(uris, selectedMode, external = true, mimeType = mimeType, requestId = requestId)
    }

    fun setReaderViewport(size: IntSize, density: Density, direction: LayoutDirection) {
        if (size.width > 0 && size.height > 0) readerViewport = ReaderViewport(size, density, direction)
    }

    private fun updateImportProgress(progress: ImportProgress?) {
        importProgress = progress
        pendingImports = pendingImports.map { if (it.id == activeImportId) it.copy(progress = progress) else it }
    }

    private fun enqueueImport(uris: List<Uri>, selectedMode: LibraryMode, folder: Boolean = false,
                              external: Boolean = false, mimeType: String? = null, requestId: String? = null,
                              webDavId: java.util.UUID? = null, bookFolder: Boolean = false) {
        if (uris.isEmpty()) return
        val id = java.util.UUID.randomUUID().toString()
        val sources = uris.distinct()
        val title = if (sources.size == 1) sources.single().lastPathSegment?.substringAfterLast('/')
            ?.substringAfterLast(':')?.substringBeforeLast('.')?.ifBlank { null } ?: "正在读取文件"
            else "导入 ${sources.size} 个文件"
        pendingImports = pendingImports + PendingImport(title, selectedMode, id = id, queued = true, total = sources.size, external = external)
        if (importRequests.trySend(ImportRequest(id, sources, selectedMode, folder, external, mimeType, requestId, webDavId, bookFolder)).isFailure)
            pendingImports = pendingImports.filterNot { it.id == id }
    }

    private suspend fun beginImport(uris: List<Uri>) {
        if (uris.size == 1) {
            val uri = uris.single()
            val title = withContext(Dispatchers.IO) {
                runCatching {
                    getApplication<Application>().contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                        if (cursor.moveToFirst()) cursor.getString(0) else null
                    }
                }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/')?.substringAfterLast(':') ?: "正在读取文件"
            }
            pendingImports = pendingImports.map { if (it.id == activeImportId) it.copy(title = title.substringBeforeLast('.').ifBlank { title }) else it }
        }
    }

    private suspend fun processImport(request: ImportRequest) {
        val application = getApplication<Application>()
        val completedBookId = request.requestId?.let { requestId -> withContext(Dispatchers.IO) {
            val prefs = application.getSharedPreferences("external_open", 0)
            if (prefs.getString("request_id", null) == requestId) prefs.getString("book_id", null) else null
        } }
        state.books.find { it.id == completedBookId }?.let { open(it); return }
        if (request.external && request.uris.size == 1) {
            val known = withContext(Dispatchers.IO) {
                identicalExternalBook(application, state.books, request.uris.single())
            }
            if (known != null) {
                val retained = withContext(Dispatchers.IO) { retainExternalBookSource(application, known, request.uris.single()) }
                changed(state.copy(books = state.books.map { if (it.id == known.id) retained else it }))
                if (request.id !in dismissedExternalOpens) open(retained)
                return
            }
        }
        beginImport(request.uris)
        // A fresh importer keeps errors, warnings and progress scoped to this batch, including during font/metadata work.
        val taskImporter = DocumentImporter(application)
        val progressJob = viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            taskImporter.progress.collect { if (activeImportId == request.id && !preparingLayout) updateImportProgress(it) }
        }
        val notices = mutableListOf<String>()
        val importedBatch = mutableListOf<Book>()
        var lookup = if (!request.external && request.webDavId == null) ImportBookLookup(application, state.books) else null
        suspend fun flushImportBatch() {
            if (importedBatch.isEmpty()) return
            val batch = importedBatch.toList()
            withContext(NonCancellable + Dispatchers.Main) {
                // Publish the whole conflict-free run together, then reset the identity index for the new shelf.
                state = state.copy(books = state.books + batch)
                importedBatch.clear()
                saves.cancelPending()
                persistNow()
                lookup = ImportBookLookup(application, state.books)
            }
        }
        var completed = 0
        suspend fun acceptBook(imported: Book) = withContext(Dispatchers.Main) {
            val incoming = when {
                request.webDavId != null -> imported.copy(sourceUri = null)
                imported.format == BookFormat.IMAGES -> imported.copy(mode = LibraryMode.COMIC)
                else -> imported
            }
            try {
                val compareContents = request.external || request.webDavId != null
                val candidates = if (compareContents) emptyList() else lookup?.candidates(incoming).orEmpty()
                val book = if (!compareContents && candidates.isEmpty()) {
                    // Let the process-level cleanup own this book before layout preparation can be canceled.
                    importedBatch += incoming
                    lookup?.add(incoming)
                    if (!request.external) notices += prepareImportedBooks(listOf(incoming))
                    incoming
                } else {
                    // A duplicate or conflict is a transaction boundary; keep the question and prior books in order.
                    flushImportBatch()
                    acceptImportedBook(incoming, notices, prepareLayout = !compareContents, compareContents = compareContents).also {
                        lookup = ImportBookLookup(application, state.books)
                    }
                }
                completed++
                pendingImports = pendingImports.map { if (it.id == request.id) it.copy(mode = book?.mode ?: incoming.mode, completed = completed,
                    total = if (request.bookFolder) maxOf(completed, taskImporter.progress.value?.total ?: it.total) else it.total) else it }
                if (completed == 1 && book != null) {
                    if (activeBookId == null && mode == request.mode) mode = book.mode
                    if (request.external && request.id !in dismissedExternalOpens) {
                        request.requestId?.let { requestId -> withContext(Dispatchers.IO) {
                            application.getSharedPreferences("external_open", 0).edit()
                                .putString("request_id", requestId).putString("book_id", book.id).commit()
                        } }
                        open(book)
                    }
                }
            } finally {
                if (state.books.none { it.id == incoming.id } && importedBatch.none { it.id == incoming.id }) {
                    withContext(NonCancellable + Dispatchers.IO) {
                        repository.removeBookFiles(incoming)
                        LocalSourceChanges(application).discard(incoming.id)
                    }
                }
            }
        }
        try {
            if (request.bookFolder) taskImporter.importFolderBooks(request.uris.single(), request.mode, state.settings.chapterRule, ::acceptBook)
            else if (request.folder) acceptBook(taskImporter.importFolder(request.uris.single(), state.settings.chapterRule))
            else {
                // Preserve multi-file ordering and the importer's image grouping.
                val info = request.uris.singleOrNull()?.let { uri -> withContext(Dispatchers.IO) {
                    documentSourceFileInfo(application, uri.toString())
                } }
                val existing = state.books.firstOrNull { !request.external && request.webDavId == null && !it.cloudOnly && info?.bytes != null &&
                    it.sourceFileName == info.name && it.sourceFileBytes == info.bytes }
                if (existing != null) acceptBook(existing)
                else taskImporter.importFiles(request.uris, request.mode, state.settings.chapterRule, request.mimeType,
                    forceCopy = request.external || request.webDavId != null, onBookImported = ::acceptBook)
            }
            flushImportBatch()
            notices += taskImporter.lastImportErrors + if (request.external) emptyList() else taskImporter.lastImportWarnings
            message = notices.takeIf { it.isNotEmpty() }?.joinToString("\n")
        } finally {
            if (importedBatch.isNotEmpty()) {
                val abandoned = importedBatch.toList()
                importedBatch.clear()
                withContext(NonCancellable + Dispatchers.IO) {
                    val changes = LocalSourceChanges(application)
                    abandoned.forEach { book ->
                        repository.removeBookFiles(book)
                        changes.discard(book.id)
                    }
                }
            }
            progressJob.cancelAndJoin()
        }
    }

    fun resolveImportConflict(keepIds: Set<String>) {
        val conflict = pendingImportConflict ?: return
        val allowed = conflict.existing.map { it.id }.toSet() + conflict.incoming.id
        if (keepIds.isNotEmpty() && allowed.containsAll(keepIds)) importConflictAnswer?.complete(keepIds)
    }

    fun acknowledgeDuplicateImport() { duplicateImportAnswer?.complete(Unit) }

    private suspend fun acceptImportedBook(incoming: Book, notices: MutableList<String>, prepareLayout: Boolean = true,
        compareContents: Boolean = false): Book? {
        try {
            val identified = withContext(Dispatchers.IO) {
                state.books.map { if (it.sourceFileName != null && it.sourceFileName != incoming.sourceFileName) it
                    else hydrateBookSourceIdentity(getApplication(), it) }
            }.filter { known -> state.books.any { it.id == known.id } }
            val same = if (compareContents) withContext(Dispatchers.IO) {
                (incoming.sourcePath ?: incoming.sourceUri)?.let {
                    identicalExternalBook(getApplication(), identified, Uri.parse(it), incoming.sourceFileName)
                }
            } else identified.firstOrNull { !it.cloudOnly && cloudBookSourceMatch(it, incoming) == CloudBookMatch.SAME }
            if (same != null) {
                if (compareContents) return state.books.find { it.id == same.id }
                val answer = CompletableDeferred<Unit>()
                duplicateImportAnswer = answer
                duplicateImportTitle = same.title
                try { answer.await() } finally { duplicateImportTitle = null; duplicateImportAnswer = null }
                return state.books.find { it.id == same.id }
            }
            val candidates = importBookCandidates(identified, incoming)
            var selected = setOf(incoming.id)
            if (candidates.isNotEmpty()) {
                val answer = CompletableDeferred<Set<String>>()
                importConflictAnswer = answer
                pendingImportConflict = ImportBookConflict(incoming, candidates)
                selected = try { answer.await() } finally {
                    pendingImportConflict = null
                    importConflictAnswer = null
                }
            }
            val keepIncoming = incoming.id in selected
            val discardedIds = candidates.filterNot { it.id in selected }.map { it.id }
            require(discardedIds.none(::hasBookDraft)) { "同名书籍有未保存修改，请先保存或放弃后再重新导入" }
            if (!keepIncoming && discardedIds.isEmpty()) return state.books.firstOrNull { it.id in selected && !it.cloudOnly }
            if (keepIncoming && prepareLayout) notices += prepareImportedBooks(listOf(incoming))
            for (id in discardedIds) {
                stopAiSpeechConversion(id)
                stopCloudUploadSubmission(id)
            }
            cloudOperationMutex.withBooks(discardedIds) {
                require(keepIncoming || state.books.any { it.id in selected }) { "所选书籍已变化，请重新导入" }
                // Commit the selected copies together before deleting any old private files.
                withContext(NonCancellable) {
                    val discarded = state.books.filter { it.id in discardedIds }
                    if (discarded.isNotEmpty()) cloudMetadataEpoch++
                    if (activeBookId in discardedIds) close()
                    state = state.copy(books = state.books.filterNot { it.id in discardedIds } +
                        if (keepIncoming) listOf(incoming) else emptyList(),
                        annotations = state.annotations.filterNot { it.bookId in discardedIds })
                    saves.cancelPending()
                    persistNow()
                    withContext(Dispatchers.IO) { discarded.forEach { book ->
                        CloudBackupService(getApplication()).discardPendingUpload(book.id)
                        repository.removeBookFiles(book)
                        removeReaderPageCaches(getApplication(), book.id)
                        AiSpeechCache(getApplication()).clear(book.id)
                        LocalSourceChanges(getApplication()).discard(book.id)
                    } }
                }
            }
            return if (keepIncoming) incoming else state.books.firstOrNull { it.id in selected && !it.cloudOnly }
        } finally {
            if (state.books.none { it.id == incoming.id }) withContext(NonCancellable + Dispatchers.IO) {
                repository.removeBookFiles(incoming)
                LocalSourceChanges(getApplication()).discard(incoming.id)
            }
        }
    }

    private suspend fun prepareImportedBooks(books: List<Book>): List<String> {
        val novels = books.filter { it.mode == LibraryMode.NOVEL && it.format in setOf(BookFormat.TXT, BookFormat.EPUB, BookFormat.MOBI) &&
            !(it.format in setOf(BookFormat.EPUB, BookFormat.MOBI) && (!it.sourcePath.isNullOrBlank() || !it.sourceUri.isNullOrBlank())) &&
            profileSettings(it.mode).readingMode != ReadingMode.SCROLL }
        if (novels.isEmpty()) return emptyList()
        preparingLayout = true
        val notices = mutableListOf<String>()
        try {
            // A cold external open can finish parsing before the first screen measurement.
            repeat(10) { if (readerViewport == null) delay(100) }
            val viewport = readerViewport ?: return listOf("已导入，阅读区域尚未就绪，首次打开时完成排版")
            novels.forEachIndexed { index, book ->
                val settings = profileSettings(book.mode)
                updateImportProgress(ImportProgress("预排版", book.title, index, novels.size, 0f))
                try {
                    prepaginateBook(getApplication(), book, settings,
                        readerLayoutSpec(settings, viewport.density, viewport.direction, viewport.size, getApplication())) { fraction ->
                        withContext(Dispatchers.Main) {
                            updateImportProgress(ImportProgress("预排版", book.title, index, novels.size, fraction))
                        }
                    }
                    updateImportProgress(ImportProgress("预排版", book.title, index + 1, novels.size, 1f))
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    notices += "《${book.title}》已导入，但预排版失败：${error.message.orEmpty()}"
                }
            }
        } finally {
            preparingLayout = false
            updateImportProgress(null)
        }
        return notices
    }

    private fun changed(newState: LibraryState) {
        if (storageReady && (newState.appTheme != state.appTheme || newState.themeMode != state.themeMode || newState.einkMode != state.einkMode)) startupAppearance.save(newState)
        state = newState
        saves.schedule()
    }

    private fun referencedBookPaths(book: Book): List<String> = listOfNotNull(book.sourcePath, book.coverPath) +
        book.chapters.flatMap { chapter -> listOfNotNull(chapter.textPath, chapter.lazySourcePath) +
            chapter.inlineImages.map { it.path } + chapter.sourceFootnotes.mapNotNull { it.imagePath } +
            chapter.pages.flatMap { listOfNotNull(it.path, it.textPath) } }

    private fun removeUnusedEditDirectories(snapshot: LibraryState) {
        val retained = snapshot.books.flatMap(::referencedBookPaths).map { File(it).absoluteFile.toPath() }
        File(getApplication<Application>().filesDir, "books").listFiles()?.filter { it.isDirectory }?.forEach { bookDirectory ->
            bookDirectory.listFiles()?.filter { it.isDirectory && it.name.startsWith("edit-") }?.forEach { directory ->
                val path = directory.absoluteFile.toPath()
                if (retained.none { it.startsWith(path) }) directory.deleteRecursively()
            }
        }
    }

    override fun onCleared() {
        val directories = bookDrafts.values.flatMap { it.directories }
        viewModelScope.coroutineContext[Job]?.invokeOnCompletion {
            val retained = state.books.flatMap(::referencedBookPaths).map { File(it).absoluteFile.toPath() }
            directories.filter { directory -> retained.none { it.startsWith(directory.absoluteFile.toPath()) } }
                .forEach { it.deleteRecursively() }
        }
        super.onCleared()
    }

    private suspend fun persistNow() {
        saves.persistNow()
        val ids = shelfRenamePreferences.getStringSet("pending_titles", emptySet()).orEmpty()
        val retained = state.books.filter { it.cloudOnly && it.id in ids }.map { it.id }.toSet()
        if (retained != ids) shelfRenamePreferences.edit().putStringSet("pending_titles", retained).apply()
    }

    private fun preserveRenamedPlaceholderTitles(restored: LibraryState): LibraryState {
        val ids = shelfRenamePreferences.getStringSet("pending_titles", emptySet()).orEmpty()
        val names = state.books.filter { it.cloudOnly && it.id in ids }.associate { it.id to it.title }
        if (names.isEmpty()) return restored
        return restored.copy(books = restored.books.map { book ->
            names[book.id]?.takeIf { book.cloudOnly }?.let { book.copy(title = it) } ?: book
        })
    }

    fun flush() {
        val elapsed = if (sessionStarted > 0) (System.currentTimeMillis() - sessionStarted) / 1000 else 0
        if (sessionStarted > 0) sessionStarted = System.currentTimeMillis()
        if (elapsed > 0) state = state.copy(readingSeconds = state.readingSeconds + elapsed)
        saves.flush()
    }

    fun pauseSession() {
        foreground = false
        flush()
        sessionStarted = 0L
    }

    fun resumeSession() {
        val returning = !foreground
        foreground = true
        if (returning && !loading) scanLocalSources()
        if (activeBookId != null && sessionStarted == 0L) sessionStarted = System.currentTimeMillis()
        if (returning && !loading) viewModelScope.launch { backupOnForeground() }
    }

    fun open(requested: Book) {
        val book = state.books.firstOrNull { it.id == requested.id } ?: return
        if (book.id in pendingSourceReloadIds || LocalSourceReloads(getApplication()).hasPending(book)) {
            pendingSourceReloadIds = pendingSourceReloadIds + book.id
            if (activeBookId == book.id) close()
            openJob?.cancel()
            openJob = viewModelScope.launch {
                applySourceReload(book.id)
                openJob = null
                state.books.firstOrNull { it.id == book.id }?.let(::openAvailableBook)
            }
            return
        }
        if (book.cloudOnly) { message = "《${book.title}》还未下载，请点击云端图标下载"; return }
        openJob?.cancel()
        openJob = null
        if (!book.sourceLinked) {
            openAvailableBook(book)
            return
        }
        openJob = viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { requireBookSourceAvailable(getApplication(), book) }
                openJob = null
                openAvailableBook(book)
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                message = error.message ?: "源文件无法读取，请重新选择"
            }
        }
    }

    private fun openAvailableBook(book: Book) {
        close()
        mode = book.mode
        activeBookId = book.id
        sessionStarted = if (foreground) System.currentTimeMillis() else 0L
        changed(state.copy(books = state.books.map { if (it.id == book.id) book.copy(lastReadAt = System.currentTimeMillis()) else it }))
        if (book.format == BookFormat.EPUB && book.mode == LibraryMode.NOVEL && book.publicationContents == null &&
            (!book.sourcePath.isNullOrBlank() || !book.sourceUri.isNullOrBlank())) {
            contentsJob = viewModelScope.launch {
                try {
                    val outlined = importer.withPublicationContents(book)
                    if (activeBookId == book.id) changed(state.copy(books = state.books.map { current ->
                        if (current.id == book.id && current.contentVersion == book.contentVersion &&
                            current.chapters.map { it.id } == book.chapters.map { it.id }) current.copy(publicationContents = outlined.publicationContents)
                        else current
                    }))
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    message = "原书目录读取失败：${error.message ?: error.javaClass.simpleName}"
                }
            }
        }
    }

    fun close() {
        contentsJob?.cancel()
        contentsJob = null
        openJob?.cancel()
        openJob = null
        val closedId = activeBookId
        if (activeBookId != null) flush()
        activeBookId = null
        if (closedId in pendingSourceReloadIds) viewModelScope.launch { applySourceReload(requireNotNull(closedId)) }
        sessionStarted = 0L
        if (closedId != null && storageReady && cloudConfigured && state.cloudAutoBackup &&
            state.books.any { it.id == closedId && it.cloudEnabled && !it.cloudOnly }) viewModelScope.launch {
            try {
                persistNow()
                CloudBackupAutomation.bookClosed(getApplication(), state, cloudConfigured, closedId)
            } catch (cancelled: CancellationException) { throw cancelled }
              catch (failure: Exception) { message = failure.message ?: "自动备份检查失败" }
        }
    }

    fun progress(chapter: Int, page: Int, offset: Int, progress: Float, bookId: String? = activeBookId,
                 imagePath: String? = null) {
        val id = bookId ?: return
        if (id != activeBookId) return
        fun positioned(book: Book) = book.copy(chapterIndex = chapter, pageIndex = page, characterOffset = offset,
            progress = progress.coerceIn(0f, 1f), lastReadAt = System.currentTimeMillis(), positionImagePath = imagePath)
        val draft = bookDrafts[id]
        if (draft != null) bookDrafts = bookDrafts + (id to draft.copy(previewBook = positioned(draft.previewBook)))
        else changed(state.copy(books = state.books.map { if (it.id == id) positioned(it) else it }))
    }

    fun settings(settings: ReaderSettings) = applySettings(settings, mode)

    fun resetReaderSettings(selectedMode: LibraryMode = mode) {
        changed(state.resetReaderPreferences(selectedMode).withResolvedTheme(systemDark))
    }

    fun updateSystemTheme(dark: Boolean) {
        systemDark = dark
        val resolved = state.withResolvedTheme(dark)
        if (resolved != state) state = resolved
    }

    fun setThemeMode(theme: ThemeMode) {
        if (!storageReady) return
        changed(state.copy(themeMode = theme).withResolvedTheme(systemDark))
    }

    fun setAppTheme(theme: AppThemeStyle) {
        if (storageReady) changed(state.copy(appTheme = theme))
    }

    fun setEinkMode(enabled: Boolean) {
        if (storageReady) changed(state.copy(einkMode = enabled))
    }

    fun setTabletDualPage(enabled: Boolean) {
        if (storageReady) changed(state.copy(tabletDualPage = enabled))
    }

    var localSourceChangedIds by mutableStateOf<Set<String>>(emptySet())
        private set
    var localSourceScanIssues by mutableStateOf<Map<String, String>>(emptyMap())
        private set
    var sourceAuthorizations by mutableStateOf<Map<String, Boolean>>(emptyMap())
        private set
    var scanningLocalSources by mutableStateOf(false)
        private set
    var reloadingSourceIds by mutableStateOf<Set<String>>(emptySet())
        private set
    var pendingSourceReloadIds by mutableStateOf<Set<String>>(emptySet())
        private set
    private var sourceScanJob: Job? = null
    private var sourceAccessJob: Job? = null
    private var sourceWatchJob: Job? = null
    private var sourceScanGeneration = 0
    fun setScannedBooks(ids: Set<String>) {
        changed(state.copy(scannedBookIds = ids.intersect(state.books.filterNot { it.cloudOnly || it.isDemo }.map { it.id }.toSet())))
        scanLocalSources()
    }
    fun setAutoReloadSources(enabled: Boolean) {
        if (!storageReady || !state.scanLocalChanges) return
        changed(state.copy(autoReloadSources = enabled))
        sourceWatchJob?.cancel(); sourceWatchJob = null
        scanLocalSources()
    }
    fun grantScanSource(bookId: String, uri: Uri) = grantScanSources(setOf(bookId), listOf(uri))
    fun grantScanSources(ids: Set<String>, uris: List<Uri>) {
        if (uris.isEmpty()) return
        val books = state.books.filter { it.id in ids && !it.cloudOnly && !it.isDemo }
        viewModelScope.launch {
            try {
                val work = kotlinx.coroutines.currentCoroutineContext()
                val matches = withContext(Dispatchers.IO) { localSourceGrantMatches(getApplication(), books, uris) { work.ensureActive() } }
                require(matches.isNotEmpty()) { "所选文件中未找到对应原书；同名文件有歧义时请逐本授权" }
                changed(state.copy(books = state.books.map { book -> matches[book.id]?.let { book.copy(sourceUri = it.toString()) } ?: book }))
                persistNow()
                scanLocalSources()
                val missing = books.filter { it.id !in matches }
                if (missing.isNotEmpty()) message = "以下书籍未能匹配原文件：" + missing.joinToString("、") { it.title }
            } catch (cancelled: CancellationException) { throw cancelled }
              catch (failure: Exception) { message = failure.message ?: "无法读取源文件" }
        }
    }
    fun setScanLocalChanges(enabled: Boolean) {
        if (!storageReady) return
        changed(state.copy(scanLocalChanges = enabled, autoReloadSources = enabled && state.autoReloadSources))
        sourceWatchJob?.cancel(); sourceWatchJob = null
        sourceScanJob?.cancel(); scanningLocalSources = false
        scanLocalSources()
    }
    fun scanLocalSourcesNow() = scanLocalSources(force = true)
    fun refreshSourceAccess() {
        sourceAccessJob?.cancel()
        sourceAccessJob = viewModelScope.launch {
            val books = state.books.filterNot { it.cloudOnly || it.isDemo }
            sourceAuthorizations = withContext(Dispatchers.IO) { books.associate { it.id to localSourceAuthorized(getApplication(), it) } }
        }
    }
    private fun scanLocalSources(force: Boolean = false) {
        refreshSourceAccess()
        if (state.sourceScanMode == SourceScanMode.AUTO && sourceWatchJob?.isActive != true) sourceWatchJob = viewModelScope.launch {
            while (true) { delay(30_000); if (foreground && sourceScanJob?.isActive != true) scanLocalSources() }
        }
        val generation = ++sourceScanGeneration
        sourceScanJob?.cancel()
        if (!state.scanLocalChanges) { localSourceChangedIds = emptySet(); localSourceScanIssues = emptyMap(); scanningLocalSources = false; return }
        val books = state.books.filter { it.id in state.scannedBookIds && !it.cloudOnly && !it.isDemo }
        scanningLocalSources = true
        sourceScanJob = viewModelScope.launch {
            try {
                localSourceChangedIds = localSourceChangedIds.intersect(books.map { it.id }.toSet())
                localSourceScanIssues = localSourceScanIssues.filterKeys { id -> books.any { it.id == id } }
                val scanner = LocalSourceChanges(getApplication())
                for (book in books) {
                    if (book.id in editingBookIds || book.id in cloudTransfers || hasBookDraft(book.id) && !state.autoReloadSources) continue
                    try {
                        if (withContext(Dispatchers.IO) { LocalSourceReloads(getApplication()).hasPending(book) })
                            pendingSourceReloadIds = pendingSourceReloadIds + book.id
                        val modified = withContext(Dispatchers.IO) {
                            val work = kotlinx.coroutines.currentCoroutineContext()
                            scanner.changed(book, incremental = !force) { ImportWorkPriority.checkpoint { work.ensureActive() } }
                        }
                        if (state.books.none { it.id == book.id && it.contentVersion == book.contentVersion && it.sourceUri == book.sourceUri }) continue
                        localSourceChangedIds = if (modified) localSourceChangedIds + book.id else localSourceChangedIds - book.id
                        localSourceScanIssues = localSourceScanIssues - book.id
                        if (modified && state.autoReloadSources) prepareSourceReload(book.id)
                        else if (book.id in pendingSourceReloadIds && activeBookId != book.id) applySourceReload(book.id)
                    } catch (cancelled: CancellationException) { throw cancelled }
                      catch (failure: Exception) { localSourceScanIssues = localSourceScanIssues + (book.id to (failure.message ?: "源文件扫描失败")) }
                }
            } finally { if (generation == sourceScanGeneration) scanningLocalSources = false }
        }
    }
    fun reloadLocalSource(book: Book) {
        viewModelScope.launch { prepareSourceReload(book.id) }
    }
    private suspend fun prepareSourceReload(id: String) {
        if (id in reloadingSourceIds || id in editingBookIds || id in cloudTransfers) return
        reloadingSourceIds = reloadingSourceIds + id
        try {
            cloudOperationMutex.withBook(id) {
                val current = state.books.firstOrNull { it.id == id } ?: return@withBook
                withContext(Dispatchers.IO) { LocalSourceReloads(getApplication()).prepare(current, state.settings.chapterRule) }
                pendingSourceReloadIds = pendingSourceReloadIds + id
                localSourceChangedIds = localSourceChangedIds - id
            }
            if (activeBookId != id) applySourceReload(id)
        } catch (cancelled: CancellationException) { throw cancelled }
          catch (failure: Exception) { localSourceScanIssues = localSourceScanIssues + (id to (failure.message ?: "源文件同步失败")) }
        finally { reloadingSourceIds = reloadingSourceIds - id }
    }
    private suspend fun applySourceReload(id: String) {
        try {
            cloudOperationMutex.withBook(id) {
                if (activeBookId == id) return@withBook
                val current = state.books.firstOrNull { it.id == id } ?: return@withBook
                val records = state.annotations.filter { it.bookId == id }
                val store = LocalSourceReloads(getApplication())
                val result = withContext(Dispatchers.IO) {
                    store.pending(current)?.let { prepared ->
                        val merged = store.merge(current, prepared)
                        merged to records.associate { it.id to store.annotation(current, merged, it) }
                    }
                } ?: run {
                    pendingSourceReloadIds = pendingSourceReloadIds - id
                    withContext(Dispatchers.IO) { store.finish(current, state.annotations) }
                    return@withBook
                }
                withContext(NonCancellable) {
                    val previous = state
                    state = state.copy(books = state.books.map { if (it.id == id) result.first else it },
                        annotations = state.annotations.map { row -> result.second[row.id]?.takeIf { records.contains(row) } ?: row })
                    saves.cancelPending()
                    try { persistNow() } catch (failure: Exception) { state = previous; throw failure }
                    bookDrafts = bookDrafts - id
                    pendingSourceReloadIds = pendingSourceReloadIds - id
                    localSourceScanIssues = localSourceScanIssues - id
                    withContext(Dispatchers.IO) {
                        store.finish(result.first, state.annotations)
                        removeReaderPageCaches(getApplication(), id)
                        AiSpeechCache(getApplication()).clear(id)
                    }
                }
            }
        } catch (cancelled: CancellationException) { throw cancelled }
          catch (failure: Exception) { localSourceScanIssues = localSourceScanIssues + (id to (failure.message ?: "源文件同步失败")) }
    }

    fun setShowRecentReading(enabled: Boolean) {
        if (storageReady) changed(state.copy(showRecentReading = enabled))
    }

    fun setHideCoverIcons(hidden: Boolean) {
        if (storageReady) changed(state.copy(hideCoverIcons = hidden))
    }

    fun toggleNightMode() = setThemeMode(if (state.settings.nightMode) ThemeMode.LIGHT else ThemeMode.DARK)

    private fun applySettings(settings: ReaderSettings, selectedMode: LibraryMode) {
        val savedSettings = settings.autosaveAppearanceProfile()
        val theme = if (settings.nightMode == state.settings.nightMode) state.themeMode
            else if (settings.nightMode) ThemeMode.DARK else ThemeMode.LIGHT
        val updated = if (selectedMode == LibraryMode.COMIC) state.copy(comicSettings = savedSettings,
            settings = state.settings.copy(nightMode = settings.nightMode)) else state.copy(settings = savedSettings,
            comicSettings = state.comicSettings.copy(nightMode = settings.nightMode))
        changed(updated.copy(themeMode = theme).withResolvedTheme(systemDark))
    }
    fun annotate(annotation: Annotation) {
        val draft = bookDrafts[annotation.bookId]
        if (draft != null) bookDrafts = bookDrafts + (annotation.bookId to draft.copy(annotations = draft.annotations + annotation))
        else changed(state.copy(annotations = state.annotations + annotation))
    }

    fun deleteAnnotation(id: String) {
        val saved = state.annotations.firstOrNull { it.id == id }
        val draft = bookDrafts.values.find { pending -> pending.annotations.any { it.id == id } }
        if (draft != null) bookDrafts = bookDrafts + (draft.baseBook.id to draft.copy(annotations = draft.annotations.filterNot { it.id == id }))
        else {
            changed(state.copy(annotations = state.annotations.filterNot { it.id == id }))
            if (saved != null) viewModelScope.launch {
                try { legacyLocatorFiles.removeAnnotation(saved.bookId, id) }
                catch (error: CancellationException) { throw error }
                catch (error: Exception) { message = "EPUB 批注位置清理失败：${error.message ?: "请重试"}" }
            }
        }
    }

    fun createGroup(name: String) = createShelfGroup(name, null)

    fun createSubgroup(parentId: String, name: String) = createShelfGroup(name, parentId)

    private fun createShelfGroup(name: String, parentId: String?) {
        if (parentId != null && state.groups.none { it.id == parentId && it.mode == mode && it.parentId == null }) return
        val value = groupName(name, mode, parentId) ?: return
        changed(state.copy(groups = state.groups + ShelfGroup(value, mode, parentId = parentId)))
    }

    fun renameGroup(id: String, name: String) {
        val group = state.groups.find { it.id == id && it.mode == mode } ?: return
        val value = groupName(name, group.mode, group.parentId, id) ?: return
        changed(state.copy(groups = state.groups.map { if (it.id == id) it.copy(name = value) else it }))
    }

    private fun groupName(name: String, selectedMode: LibraryMode, parentId: String?, exceptId: String? = null): String? {
        val value = name.trim()
        if (value.isEmpty()) { message = "请输入分组名称"; return null }
        if (state.groups.any { it.mode == selectedMode && it.parentId == parentId && it.id != exceptId && it.name == value }) {
            message = "当前层级已有同名分组"; return null
        }
        return value
    }

    fun deleteGroup(id: String) {
        if (state.groups.none { it.id == id && it.mode == mode }) return
        val removed = state.groups.filter { it.id == id || it.parentId == id }.mapTo(mutableSetOf()) { it.id }
        changed(state.copy(groups = state.groups.filterNot { it.id in removed },
            books = state.books.map { if (it.groupId in removed) it.copy(groupId = null) else it }))
    }

    fun reorderGroup(id: String, targetId: String) {
        val groups = state.groups.reorderShelfGroup(mode, id, targetId)
        if (groups !== state.groups) changed(state.copy(groups = groups))
    }

    fun moveBookToGroup(bookId: String, groupId: String?) = moveBooksToGroup(listOf(bookId), groupId)

    fun moveBooksToGroup(bookIds: List<String>, groupId: String?) {
        val ids = bookIds.toSet()
        val selected = state.books.filter { it.id in ids }
        if (selected.isEmpty()) return
        if (groupId != null && state.groups.none { group -> group.id == groupId && selected.all { it.mode == group.mode } }) {
            message = "请选择书籍所属模式的分组"; return
        }
        changed(state.copy(books = state.books.map { if (it.id in ids) it.copy(groupId = groupId) else it }))
    }

    fun setBookTags(bookId: String, tags: List<String>) {
        val normalized = normalizeShelfTags(tags)
        changed(state.copy(books = state.books.map { if (it.id == bookId) it.copy(tags = normalized) else it }))
    }

    fun setBookCover(bookId: String, uri: Uri) {
        viewModelScope.launch {
            try {
                cloudOperationMutex.withBook(bookId) {
                    val book = state.books.find { it.id == bookId && !it.cloudOnly } ?: return@withBook
                    val context = getApplication<Application>()
                    val path = importReaderBackground(context, uri, bookCoverDirectory(context, bookId))
                    val latest = state.books.find { it.id == bookId && !it.cloudOnly }
                    if (latest == null) { withContext(Dispatchers.IO) { File(path).delete() }; return@withBook }
                    changed(state.copy(books = state.books.map {
                        if (it.id == bookId) it.copy(coverPath = path, customCover = true) else it
                    }))
                    persistNow()
                    withContext(Dispatchers.IO) {
                        latest.coverPath?.let(::File)?.takeIf { it.canonicalFile.parentFile == bookCoverDirectory(context, bookId) }?.delete()
                    }
                }
            } catch (error: CancellationException) { throw error }
              catch (error: Exception) { message = error.message ?: "封面保存失败" }
        }
    }

    fun renameBook(bookId: String, title: String): Boolean = renameBook(bookId, title, null)

    private fun renameBook(bookId: String, title: String, sourceOverride: String?): Boolean {
        if (!storageReady) return false
        val value = title.trim()
        if (value.isEmpty()) { message = "请输入书籍名称"; return false }
        if (value in setOf(".", "..") || value.any { it in "/\\\u0000\r\n" }) {
            message = "书籍名称不能包含斜杠或换行"; return false
        }
        val currentBook = state.books.find { it.id == bookId } ?: return false
        val keepPrivateSource = currentBook.sourcePath?.let { documentFile(it)?.canonicalPath?.startsWith(
            getApplication<Application>().filesDir.canonicalPath + File.separator) } == true
        val book = if (sourceOverride == null) currentBook else currentBook.copy(sourceUri = sourceOverride,
            sourcePath = currentBook.sourcePath.takeIf { keepPrivateSource }, sourceLinked = !keepPrivateSource)
        if (bookId in editingBookIds || hasBookDraft(bookId)) {
            message = "请先保存或放弃这本书的正文修改，再重命名"; return false
        }
        if (value != book.title || !book.cloudOnly && !book.isDemo) {
            if (bookId in cloudTransfers || organizing || cloudBusy) {
                message = "请等待本书当前操作完成后再重命名"; return false
            }
            if (book.cloudOnly) {
                val ids = shelfRenamePreferences.getStringSet("pending_titles", emptySet()).orEmpty() + book.id
                shelfRenamePreferences.edit().putStringSet("pending_titles", ids).apply()
            }
            if (book.cloudOnly || book.isDemo) {
                changed(state.copy(books = state.books.map { if (it.id == bookId) it.copy(title = value) else it }))
            } else {
                editingBookIds = editingBookIds + bookId
                viewModelScope.launch {
                    val rename = BookSourceRename(getApplication(), book, if (sourceOverride == null) emptySet() else
                        setOfNotNull(currentBook.sourceUri, currentBook.sourcePath.takeUnless { keepPrivateSource }))
                    try {
                        cloudOperationMutex.withBook(bookId) {
                            withContext(NonCancellable) {
                                val updated = withContext(Dispatchers.IO) { rename.apply(value) }
                                val previous = state
                                state = state.copy(books = state.books.map { if (it.id == bookId) updated.copy(
                                    chapterIndex = it.chapterIndex, characterOffset = it.characterOffset,
                                    pageIndex = it.pageIndex, progress = it.progress, lastReadAt = it.lastReadAt) else it },
                                    annotations = state.annotations.map { annotation ->
                                        if (annotation.bookId == bookId && annotation.imagePath != null) annotation.copy(imagePath =
                                            when (annotation.imagePath) {
                                                currentBook.sourcePath -> updated.sourcePath ?: updated.sourceUri
                                                currentBook.sourceUri -> updated.sourceUri
                                                else -> annotation.imagePath
                                            }) else annotation
                                    })
                                saves.cancelPending()
                                try { persistNow() } catch (error: Exception) { state = previous; throw error }
                            }
                        }
                    } catch (error: Exception) {
                        try { withContext(NonCancellable + Dispatchers.IO) { rename.rollback() } }
                        catch (recovery: Exception) { message = recovery.message; return@launch }
                        if (error is CancellationException) throw error
                        if (error is SourceRenameFolderRequiredException) {
                            val name = withContext(Dispatchers.IO) { documentSourceFileInfo(getApplication(), error.source)?.name }
                                ?: book.sourceFileName
                            if (name == null) message = "无法确认原文件名，请重新导入后再重命名"
                            else pendingSourceRenameFolder = SourceRenameFolderRequest(bookId, value, error.source, name)
                        } else if (error is SourceWritePermissionRequiredException) {
                            pendingSourceRename = bookId to value
                            pendingSourceWriteUri = error.source
                            message = "请重新选择这本书的原文件，授予重命名权限"
                        } else message = error.message ?: "源文件重命名失败，书架名称未修改"
                    } finally { editingBookIds = editingBookIds - bookId }
                }
            }
        }
        return true
    }

    fun deleteBook(book: Book) = removeBook(book, false)

    suspend fun removalCloudBytes(books: List<Book>): Map<String, Long> = withContext(Dispatchers.IO) {
        val service = CloudBackupService(getApplication())
        val account = service.identity() ?: return@withContext emptyMap()
        val ids = books.associate { it.id to cloudHistory.cloudBookId(account, it.id) }
        val sizes = service.bookStorageBytes(ids.values.toSet())
        ids.mapNotNull { (id, remote) -> sizes[remote]?.let { id to it } }.toMap()
    }

    fun removeBooksWithOriginal(books: List<Book>, cloudIds: Set<String>, removeOriginal: Boolean) {
        removeBooks(books, cloudIds.isNotEmpty(), removeOriginal, cloudIds)
    }

    fun removeBooks(books: List<Book>, removeCloud: Boolean) = removeBooks(books, removeCloud, false, null)

    private fun removeBooks(books: List<Book>, removeCloud: Boolean, removeOriginal: Boolean, cloudIds: Set<String>?) {
        val ids = books.map { it.id }.toSet()
        val selected = state.books.filter { it.id in ids }
        if (selected.isEmpty()) return
        if (selected.any { hasBookDraft(it.id) }) { message = "所选书籍有未保存修改，请先保存或放弃后再批量删除"; return }
        if (loading || rebuildingContents || cleaningLibrary || cloudBusy ||
            selected.any { it.id in editingBookIds || it.id in cloudTransfers }) {
            message = "所选书籍仍在处理中，请完成或取消后再批量删除"; return
        }
        if (removeCloud && selected.any { it.cloudEnabled || it.cloudOnly } && !cloudConfigured) { message = "请先配置云端备份"; return }
        selected.forEach { removeBook(it, cloudIds?.contains(it.id) ?: (removeCloud && (it.cloudEnabled || it.cloudOnly)), removeOriginal) }
    }

    fun removeBook(book: Book, removeCloud: Boolean) = removeBook(book, removeCloud, false)

    private fun removeBook(book: Book, removeCloud: Boolean, removeOriginal: Boolean) {
        if (hasBookDraft(book.id)) { message = "请先保存或放弃这本书的修改"; return }
        if (book.id in editingBookIds || book.id in cloudTransfers) { message = "请等待或取消这本书的当前操作后再移除"; return }
        if (state.books.none { it.id == book.id }) return
        cloudMetadataEpoch++
        if (removeCloud) {
            val allowMetered = meteredNetwork
            cloudOperation(book.id, "移除《${book.title}》及云端备份", beforeLock = {
                stopAiSpeechConversion(book.id)
                stopCloudUploadSubmission(book.id)
            }) { service ->
                require(!meteredNetwork || allowMetered) { "网络已切换为计费网络，请重新确认" }
                service.deleteBook(service.identity()?.let { cloudHistory.cloudBookId(it, book.id) } ?: book.id)
                service.identity()?.let { account -> withContext(Dispatchers.IO) { cloudHistory.forget(account, book.id) } }
                if (removeOriginal) withContext(Dispatchers.IO) { deleteBookOriginal(getApplication(), book) }
                removeLocalBook(book)
            }
        } else {
            cloudBookOperations = cloudBookOperations + (book.id to CloudTransferProgress("正在移除书籍"))
            val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
                try {
                    stopAiSpeechConversion(book.id)
                    stopCloudUploadSubmission(book.id)
                    cloudOperationMutex.withBook(book.id) {
                        if (removeOriginal) withContext(Dispatchers.IO) { deleteBookOriginal(getApplication(), book) }
                        removeLocalBook(book)
                    }
                }
                catch (error: CancellationException) { throw error }
                catch (error: Exception) { message = error.message ?: "移除书籍失败" }
                finally {
                    cloudBookJobs.remove(book.id)
                    cloudBookOperations = cloudBookOperations - book.id
                }
            }
            cloudBookJobs[book.id] = job
            job.start()
        }
    }

    private suspend fun removeLocalBook(book: Book) {
        CloudBackupAutomation.cancelUpload(getApplication(), book.id)
        openJob?.cancel()
        openJob = null
        if (activeBookId == book.id) close()
        state = state.copy(books = state.books.filterNot { it.id == book.id },
            annotations = state.annotations.filterNot { it.bookId == book.id })
        saves.cancelPending()
        persistNow()
        withContext(Dispatchers.IO) {
            CloudBackupService(getApplication()).discardPendingUpload(book.id)
            repository.removeBookFiles(book)
            removeReaderPageCaches(getApplication(), book.id)
            AiSpeechCache(getApplication()).clear(book.id)
        }
    }

    fun clearHistory() = changed(state.copy(books = state.books.map { it.copy(lastReadAt = 0) }))

    private suspend fun backupOnForeground() {
        refreshCloudConfiguration()
        val account = cloudIdentity ?: return
        if (!cloudConfigured || !storageReady || !state.cloudAutoBackup) return
        persistNow()
        val snapshot = state
        val candidates = withContext(Dispatchers.IO) {
            val job = kotlinx.coroutines.currentCoroutineContext()
            cloudDirtyIndex.dirtyBookIds(snapshot, account, cloudHistory) {
                ImportWorkPriority.checkpoint { job.ensureActive() }
            }
        }
        if (candidates.isNotEmpty() && account == cloudIdentity && state.cloudAutoBackup)
            CloudBackupAutomation.foreground(getApplication(), state, true, candidates)
    }

    private suspend fun refreshCloudConfiguration() {
        try {
            val service = CloudBackupService(getApplication())
            val (account, server, identity) = withContext(Dispatchers.IO) {
                Triple(service.account(), service.serverUrl(), service.identity())
            }
            cloudAccount = account.orEmpty()
            cloudServerUrl = server ?: com.eyue.reader.data.cloud.DEFAULT_WEBDAV_SERVER
            val now = android.os.SystemClock.elapsedRealtime()
            if (identity != cloudIdentity || !cloudConfigured || now - lastFileCheck >= 3_600_000L) {
                lastFileCheck = now
                cloudDirtyFilesRevision++
            }
            cloudIdentity = identity
            cloudConfigured = account != null
            if (identity != null) {
                val before = state
                if (state.cloudIdentity != null && state.cloudIdentity != identity) {
                    val removed = state.books.filter { it.cloudOnly }.map { it.id }.toSet()
                    state = state.copy(books = state.books.filterNot { it.cloudOnly }.map {
                        it.copy(cloudEnabled = false, cloudBackupAt = 0)
                    }, annotations = state.annotations.filterNot { it.bookId in removed }, cloudIdentity = identity)
                } else state = state.copy(cloudIdentity = identity)
                val merged = cloudBackupHistoryState(state) { cloudHistory.backupAt(identity, it) }
                state = merged
                if (state != before) persistNow()
            }
            CloudBackupAutomation.configure(getApplication(), cloudConfigured && state.cloudAutoBackup, state.cloudAutoBackupMetered)
            val error = cloudHistory.error()
            if (error != null) { message = "自动备份未完成：$error"; cloudHistory.error(null) }
        } catch (error: CancellationException) { throw error }
          catch (error: Exception) {
            cloudConfigured = false
            CloudBackupAutomation.configure(getApplication(), false)
            message = error.message ?: "备份配置无法读取，请重新填写连接信息"
        }
    }

    private fun cloudOperation(bookId: String? = null, label: String,
        allowImport: Boolean = false,
        downloadTitle: String? = null,
        downloadCancellation: CloudDownloadCancellation? = null,
        beforeLock: suspend (CloudBackupService) -> Unit = {}, action: suspend (CloudBackupService) -> Unit) {
        if (cloudBusy) return
        if (bookId != null && cloudBookJobs.containsKey(bookId)) return
        if (!loading && !storageReady) { message = "书架未能加载，无法备份或还原，请先处理本地书架错误"; return }
        if (loading || rebuildingContents || importing && bookId == null && !allowImport) { message = "请等待当前文件整理完成"; return }
        if (bookId != null && state.books.none { it.id == bookId }) return
        if (bookId != null && hasBookDraft(bookId)) { message = "请先保存或放弃这本书的修改，再进行云端操作"; return }
        if (bookId != null && (bookId in editingBookIds || organizing && activeImportId == null && activeBookId == bookId)) {
            message = "请等待这本书编辑完成"; return
        }
        cloudMetadataEpoch++
        val requestedIdentity = cloudIdentity
        val generation = if (bookId == null) ++cloudGeneration else cloudGeneration
        if (bookId == null) {
            cloudOperationBusy = true
            cloudBookId = null
            cloudTaskLabel = label
            cloudFraction = null
        } else {
            if (downloadCancellation != null) cloudDownloads[bookId] = downloadCancellation
            cloudBookOperations = cloudBookOperations + (bookId to CloudTransferProgress(label, cancellable = downloadCancellation != null))
        }
        val notification = downloadTitle?.let { BookTransferNotification(getApplication(), "download-$bookId", downloading = true) }
        lateinit var job: Job
        val service = CloudBackupService(getApplication(), onProgress = { progress ->
            if (downloadTitle != null && downloadCancellation?.cancelled != true) notification?.update(downloadTitle, progress.stage, progress.fraction)
            viewModelScope.launch {
                if (bookId != null && cloudBookJobs[bookId] === job && downloadCancellation?.cancelled != true) {
                    cloudBookOperations = cloudBookOperations + (bookId to CloudTransferProgress(progress.stage, progress.fraction,
                        downloadCancellation?.canCancel() == true))
                } else if (bookId == null && cloudOperationBusy && cloudGeneration == generation) {
                    cloudTaskLabel = progress.stage
                    cloudFraction = progress.fraction
                }
            }
        })
        job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                beforeLock(service)
                if (bookId == null) cloudOperationMutex.withLock { action(service) }
                else cloudOperationMutex.withBooks(listOf(bookId, requestedIdentity?.let { cloudHistory.cloudBookId(it, bookId) } ?: bookId)) {
                    require(withContext(Dispatchers.IO) { service.identity() } == requestedIdentity) { "备份配置已更改，请重新操作这本书" }
                    action(service)
                }
            }
            catch (error: CancellationException) {
                if (downloadCancellation?.cancelled != true) throw error
                message = "已取消《$downloadTitle》的下载"
            }
            catch (error: Exception) {
                message = if (downloadCancellation?.cancelled == true) "已取消《$downloadTitle》的下载"
                    else error.message ?: "云端操作未完成，请稍后重试"
            }
            finally {
                notification?.close()
                if (bookId == null) {
                    cloudOperationBusy = false
                    cloudBookId = null
                    cloudTaskLabel = ""
                    cloudFraction = null
                    cloudJob = null
                } else {
                    cloudDownloads.remove(bookId)
                    cloudBookJobs.remove(bookId)
                    cloudBookOperations = cloudBookOperations - bookId
                }
            }
        }
        if (bookId == null) cloudJob = job else cloudBookJobs[bookId] = job
        job.start()
    }

    fun saveCloudAccount(account: String, password: String, serverUrl: String, name: String) = cloudOperation(label = "保存 WebDAV 配置") {
        persistNow()
        withContext(Dispatchers.IO) {
            val profiles = WebDavProfiles(getApplication())
            val credentials = resolveCloudConnectionDraft(account, password, serverUrl,
                if (password.isBlank()) profiles.find(account, serverUrl) else null)
            profiles.save(credentials, name, activate = false)
        }
        refreshCloudConfiguration()
        persistNow()
        message = "WebDAV 配置已保存，可在切换配置中启用"
    }

    fun selectCloudProfile(id: String) = cloudOperation(label = "切换备份配置") {
        persistNow()
        CloudBackupAutomation.cancelUploads(getApplication())
        withContext(Dispatchers.IO) { WebDavProfiles(getApplication()).activate(id) }
        refreshCloudConfiguration()
    }

    fun saveS3Account(credentials: com.eyue.reader.data.cloud.CloudCredentials, name: String) =
        cloudOperation(label = "保存 S3 备份配置") {
            require(credentials.s3 != null)
            persistNow()
            withContext(Dispatchers.IO) { WebDavProfiles(getApplication()).save(credentials, name, activate = false) }
            refreshCloudConfiguration()
            persistNow()
            message = "备份配置已保存，可在列表中启用"
        }

    suspend fun testS3Connection(credentials: com.eyue.reader.data.cloud.CloudCredentials): String {
        require(credentials.s3 != null)
        CloudBackupService(getApplication()).testConnection(credentials)
        return "${if (credentials.s3?.cos == true) "COS" else "S3"} 连接成功，已验证列举、上传、读取、删除和版本保护"
    }

    fun removeCloudProfile(id: String) = cloudOperation(label = "删除备份配置") {
        persistNow()
        val active = withContext(Dispatchers.IO) { WebDavProfiles(getApplication()).list().firstOrNull { it.id == id }?.active == true }
        if (active) CloudBackupAutomation.cancelUploads(getApplication())
        withContext(Dispatchers.IO) {
            val profiles = WebDavProfiles(getApplication())
            val profile = requireNotNull(profiles.list().firstOrNull { it.id == id }) { "配置已不存在" }
            if (profile.active) profiles.disconnect()
            profiles.remove(profile)
        }
        if (active) changed(state.copy(cloudAutoBackup = false))
        refreshCloudConfiguration()
        persistNow()
        message = "已删除本机配置，云端备份保留"
    }

    fun disconnectCloud() = cloudOperation(label = "解除备份连接") {
        CloudBackupAutomation.cancelUploads(getApplication())
        withContext(Dispatchers.IO) { WebDavProfiles(getApplication()).disconnect() }
        changed(state.copy(cloudAutoBackup = false))
        refreshCloudConfiguration()
        persistNow()
        message = "已解除连接，云端已有备份保留"
    }

    fun testCloudConnection() = cloudOperation(label = "测试 WebDAV 连接") { service ->
        service.testConnection()
        message = "WebDAV 连接成功"
    }

    suspend fun testCloudDraftConnection(account: String, password: String, server: String): String {
        val credentials = withContext(Dispatchers.IO) {
            resolveCloudConnectionDraft(account, password, server,
                if (password.isBlank()) WebDavProfiles(getApplication()).find(account, server) else null)
        }
        CloudBackupService(getApplication()).testConnection(credentials)
        return "WebDAV 连接成功"
    }

    fun setCloudAutoBackup(enabled: Boolean) {
        if (!storageReady) { message = "请先等待本地书架成功加载"; return }
        if (enabled && !cloudConfigured) { message = "请先配置云端备份"; return }
        changed(state.copy(cloudAutoBackup = enabled))
        CloudBackupAutomation.configure(getApplication(), enabled && cloudConfigured, state.cloudAutoBackupMetered)
    }

    fun setCloudAutoBackupMetered(enabled: Boolean) {
        if (!storageReady) return
        changed(state.copy(cloudAutoBackupMetered = enabled))
        CloudBackupAutomation.configure(getApplication(), state.cloudAutoBackup && cloudConfigured, enabled)
    }

    fun setSpeechEngine(engine: SpeechEngine) {
        if (engine == SpeechEngine.AI && aiSpeechConfig == null) { message = "请先配置 AI 语音接口"; return }
        changed(state.copy(speechEngine = engine))
    }

    fun saveAiSpeech(url: String, key: String, model: String, voice: String, instructions: String) {
        try {
            val previous = aiSpeechConfig
            saveAiSpeechProfile(AiSpeechConfig(url.trim(), key.trim(), model.trim(), voice.trim(), instructions.trim(),
                protocol = previous?.protocol ?: SpeechApiProtocol.OPENAI,
                name = previous?.name ?: "默认配置", id = previous?.id ?: java.util.UUID.randomUUID().toString(),
                rolePromptEnabled = previous?.rolePromptEnabled ?: false))
        } catch (error: IllegalArgumentException) { message = error.message ?: "AI 语音配置未保存" }
    }

    private suspend fun refreshAiSpeechConfiguration() {
        val (current, profiles) = withContext(Dispatchers.IO) { aiSpeechStore.read() to aiSpeechStore.profiles() }
        aiSpeechConfig = current
        aiSpeechProfiles = profiles
    }

    suspend fun testAiSpeechConnection(draft: AiSpeechConfig): String {
        val config = withContext(Dispatchers.IO) { aiSpeechStore.resolve(draft) }
        val target = File(getApplication<Application>().cacheDir,
            "ai-connection-${java.util.UUID.randomUUID()}.${config.audioExtension}")
        try {
            val result = AiSpeechClient().test(config, target)
            return "已生成测试音频，耗时 ${java.lang.String.format(java.util.Locale.ROOT, "%.1f", result.elapsedMillis / 1000.0)} 秒（${(result.audioBytes + 1023) / 1024} KB）"
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { target.delete() }
        }
    }

    fun saveAiSpeechProfile(config: AiSpeechConfig) {
        viewModelScope.launch {
            try {
                val previous = aiSpeechProfiles.firstOrNull { it.id == config.id }
                if (previous != null) withContext(Dispatchers.IO) {
                    val cache = AiSpeechCache(getApplication())
                    val snapshot = state
                    snapshot.books.filter { it.mode == LibraryMode.NOVEL && !it.cloudOnly && cache.bytes(it.id) > 0 }.forEach {
                        cache.chapterCacheStatus(it, previous, snapshot.commonVoiceRoles, aiSpeechProfiles)
                    }
                }
                withContext(Dispatchers.IO) { aiSpeechStore.save(config) }
                refreshAiSpeechConfiguration()
                changed(state.copy(speechEngine = SpeechEngine.AI))
                message = "AI 语音配置已保存"
            } catch (error: CancellationException) { throw error }
              catch (error: Exception) { message = error.message ?: "AI 语音配置未保存" }
        }
    }

    fun saveAiSpeechProfileWithRoles(config: AiSpeechConfig, roleIds: Set<String>) {
        viewModelScope.launch {
            try {
                val snapshot = state
                val selected = roleIds.map { id -> snapshot.speechRoleReferences().firstOrNull { it.role.id == id } ?: error("角色已不存在，请返回列表重试") }
                val savedProfileIds = aiSpeechProfiles.map { it.id }.toSet() + config.id
                selected.firstOrNull {
                    !it.role.speechProfileId.isNullOrBlank() && it.role.speechProfileId != config.id &&
                        it.role.speechProfileId in savedProfileIds
                }?.let {
                    error("角色《${it.role.name}》已配对到其他语音配置，一个角色只能使用一个配置")
                }
                stopAllAiSpeechConversions()
                withContext(Dispatchers.IO) { aiSpeechStore.save(config) }
                fun assigned(roles: List<BookVoiceRole>) = roles.map { role ->
                    when {
                        role.id in roleIds -> role.copy(speechProfileId = config.id)
                        role.speechProfileId == config.id -> role.copy(speechProfileId = null)
                        else -> role
                    }
                }
                changed(snapshot.copy(commonVoiceRoles = assigned(snapshot.commonVoiceRoles),
                    books = snapshot.books.map { book -> if (book.voiceRoles.isEmpty()) book else book.copy(voiceRoles = assigned(book.voiceRoles)) },
                    speechEngine = SpeechEngine.AI))
                persistNow()
                refreshAiSpeechConfiguration()
                aiSpeechCacheRevision++
                message = "AI 语音配置和角色配对已保存"
            } catch (error: CancellationException) { throw error }
              catch (error: Exception) { message = error.message ?: "AI 语音配置未保存" }
        }
    }

    fun selectAiSpeechProfile(id: String) {
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { aiSpeechStore.select(id) }
                refreshAiSpeechConfiguration()
                changed(state.copy(speechEngine = SpeechEngine.AI))
            } catch (error: CancellationException) { throw error }
              catch (error: Exception) { message = error.message ?: "AI 语音配置切换失败" }
        }
    }

    fun deleteAiSpeechProfile(id: String) {
        viewModelScope.launch {
            try {
                stopAllAiSpeechConversions()
                withContext(Dispatchers.IO) { aiSpeechStore.delete(id) }
                fun unassigned(roles: List<BookVoiceRole>) = roles.map {
                    if (it.speechProfileId == id) it.copy(speechProfileId = null) else it
                }
                val updated = state.copy(commonVoiceRoles = unassigned(state.commonVoiceRoles),
                    books = state.books.map { book -> if (book.voiceRoles.isEmpty()) book else book.copy(voiceRoles = unassigned(book.voiceRoles)) })
                changed(updated)
                persistNow()
                refreshAiSpeechConfiguration()
                if (aiSpeechConfig == null) changed(state.copy(speechEngine = SpeechEngine.SYSTEM))
                aiSpeechCacheRevision++
                message = "AI 语音配置已删除"
            } catch (error: CancellationException) { throw error }
              catch (error: Exception) { message = error.message ?: "AI 语音配置删除失败" }
        }
    }

    fun setAiSpeechFallback(enabled: Boolean) = changed(state.copy(aiSpeechFallback = enabled))

    private fun rememberAiSpeechWork(bookId: String, id: java.util.UUID?) {
        if (id == null) aiSpeechObservedWorks.remove(bookId) else aiSpeechObservedWorks[bookId] = id
        aiSpeechTaskPreferences.edit().putString("book:$bookId", id?.toString()).apply()
    }

    fun generateAiSpeech(bookId: String, chapters: Set<Int>? = null) {
        if (hasBookDraft(bookId)) { message = "请先保存这本书的修改，再生成 AI 语音"; return }
        if (aiSpeechSubmissionJobs[bookId]?.isActive == true || aiSpeechCancellationJobs[bookId]?.isActive == true ||
            aiSpeechGenerations[bookId]?.running == true) { message = "本书正在转化，请先完成或取消本书任务"; return }
        if (!storageReady || loading || importing || rebuildingContents || cleaningLibrary) { message = "请等待本地书架和文件整理完成"; return }
        val book = state.books.find { it.id == bookId } ?: return
        if (book.mode != LibraryMode.NOVEL) { message = "漫画无需转化 AI 语音"; return }
        if (book.cloudOnly) { message = "请先下载书籍正文"; return }
        val config = aiSpeechConfig
        if (config == null) { message = "请先配置 AI 语音接口"; return }
        aiSpeechGenerations = aiSpeechGenerations + (book.id to AiSpeechBatchProgress(book.id, book.title))
        val submission = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                persistNow()
                rememberAiSpeechWork(book.id, AiSpeechAutomation.enqueue(getApplication(), book, config, chapters))
            } catch (error: CancellationException) {
                aiSpeechGenerations[book.id]?.let { aiSpeechGenerations = aiSpeechGenerations + (book.id to it.copy(running = false, cancelled = true)) }
                throw error
            } catch (error: Exception) {
                aiSpeechGenerations[book.id]?.let { aiSpeechGenerations = aiSpeechGenerations + (book.id to it.copy(running = false,
                    error = error.message ?: "AI 语音转化失败")) }
            } finally {
                aiSpeechSubmissionJobs.remove(book.id)
            }
        }
        aiSpeechSubmissionJobs[book.id] = submission
        submission.start()
    }

    fun cancelAiSpeechGeneration(bookId: String) {
        if (aiSpeechCancellationJobs[bookId]?.isActive == true) return
        val submission = aiSpeechSubmissionJobs[bookId]
        submission?.cancel()
        val cancellation = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                submission?.join()
                AiSpeechAutomation.cancelAndAwait(getApplication(), bookId)
                aiSpeechGenerations[bookId]?.let { aiSpeechGenerations = aiSpeechGenerations + (bookId to it.copy(running = false, cancelled = true)) }
                aiSpeechCacheRevision++
            } finally { aiSpeechCancellationJobs.remove(bookId) }
        }
        aiSpeechCancellationJobs[bookId] = cancellation
        cancellation.start()
    }

    fun cancelAiSpeechGeneration() { aiSpeechGeneration?.bookId?.let(::cancelAiSpeechGeneration) }

    internal suspend fun stopAiSpeechConversion(bookId: String) {
        aiSpeechCancellationJobs[bookId]?.join()
        aiSpeechSubmissionJobs[bookId]?.cancelAndJoin()
        AiSpeechAutomation.cancelAndAwait(getApplication(), bookId)
    }

    internal suspend fun stopAllAiSpeechConversions() {
        aiSpeechCancellationJobs.values.toList().forEach { it.join() }
        val submissions = aiSpeechSubmissionJobs.values.toList()
        submissions.forEach { it.cancel() }
        submissions.forEach { it.join() }
        AiSpeechAutomation.cancelAllAndAwait(getApplication())
    }

    fun dismissAiSpeechGeneration() {
        aiSpeechGeneration?.takeIf { !it.running }?.let {
            aiSpeechGenerations = aiSpeechGenerations - it.bookId
            rememberAiSpeechWork(it.bookId, null)
        }
    }

    fun saveBookVoiceRoles(bookId: String, roles: List<BookVoiceRole>) {
        val book = state.books.find { it.id == bookId } ?: return
        if (book.mode != LibraryMode.NOVEL || importing || loading || savingBookVoiceRoles || cleaningLibrary) return
        if (roles.map { it.id }.distinct().size != roles.size) { message = "角色记录重复，请重试"; return }
        savingBookVoiceRoles = true
        viewModelScope.launch {
            try {
                stopAiSpeechConversion(bookId)
                changed(state.copy(books = state.books.map { if (it.id == bookId) it.copy(voiceRoles = roles) else it }))
                persistNow()
                aiSpeechCacheRevision++
                message = "角色音色已保存"
            } catch (error: CancellationException) { throw error }
              catch (error: Exception) { message = error.message ?: "角色音色保存失败" }
            finally { savingBookVoiceRoles = false }
        }
    }

    fun saveCommonVoiceRoles(roles: List<BookVoiceRole>) {
        if (loading || importing || savingBookVoiceRoles || cleaningLibrary) return
        savingBookVoiceRoles = true
        viewModelScope.launch {
            try {
                stopAllAiSpeechConversions()
                changed(state.copy(commonVoiceRoles = roles))
                persistNow()
                aiSpeechCacheRevision++
                message = "通用角色已保存"
            } catch (error: CancellationException) { throw error }
              catch (error: Exception) { message = error.message ?: "通用角色保存失败" }
            finally { savingBookVoiceRoles = false }
        }
    }

    fun clearAiSpeechCache(book: Book) {
        viewModelScope.launch {
            try {
                stopAiSpeechConversion(book.id)
                withContext(Dispatchers.IO) { AiSpeechCache(getApplication()).clear(book.id) }
                aiSpeechCacheRevision++
                message = "已清理《${book.title}》的 AI 语音缓存"
            } catch (error: CancellationException) { throw error }
              catch (error: Exception) { message = error.message ?: "AI 语音缓存清理失败" }
        }
    }

    fun notifyAiSpeechCacheChanged() { aiSpeechCacheRevision++ }

    fun clearAiSpeechCaches() {
        viewModelScope.launch {
            try {
                stopAllAiSpeechConversions()
                withContext(Dispatchers.IO) {
                    val cache = AiSpeechCache(getApplication())
                    state.books.forEach { cache.clear(it.id) }
                }
                aiSpeechCacheRevision++
                message = "AI 语音缓存已清理"
            } catch (error: CancellationException) { throw error }
              catch (error: Exception) { message = error.message ?: "AI 语音缓存清理失败" }
        }
    }

    fun cleanupLibrary(kind: LibraryCleanupKind, clearCloud: Boolean) {
        if (bookDrafts.isNotEmpty()) { message = "请先保存或放弃未保存的正文修改，再清理记录"; return }
        if (cleaningLibrary || loading || importing || savingBookVoiceRoles || cloudBusy) return
        if (clearCloud && !cloudConfigured) { message = "请先配置云端备份"; return }
        val allowMetered = meteredNetwork
        val ids = state.books.map { it.id }.toSet()
        cleaningLibrary = true
        cloudMetadataEpoch++
        viewModelScope.launch {
            try {
                if (kind == LibraryCleanupKind.ROLES || kind == LibraryCleanupKind.AI_AUDIO) ids.forEach { stopAiSpeechConversion(it) }
                val account = cloudIdentity
                ids.forEach { stopCloudUploadSubmission(it) }
                cloudOperationMutex.withLock {
                    if (clearCloud && kind != LibraryCleanupKind.AI_AUDIO) {
                        val service = CloudBackupService(getApplication())
                        require(service.identity() == account) { "网盘配置已更改，请重新确认清理" }
                        ids.forEach { id ->
                            require(!meteredNetwork || allowMetered) { "网络已切换为计费网络，请重新确认" }
                            service.clearBookRecords(cloudHistory.cloudBookId(requireNotNull(account), id), kind)
                        }
                    }
                    if (kind == LibraryCleanupKind.AI_AUDIO) withContext(Dispatchers.IO) {
                        val cache = AiSpeechCache(getApplication()); ids.forEach(cache::clear)
                    }
                    if (kind == LibraryCleanupKind.ANNOTATIONS) {
                        state.annotations.filter { it.bookId in ids && it.kind != AnnotationKind.BOOKMARK }.forEach {
                            legacyLocatorFiles.removeAnnotation(it.bookId, it.id)
                        }
                    }
                    state = cleanLibraryRecords(state, kind, ids)
                    saves.cancelPending()
                    // Do not immediately upload the local-only cleanup as an automatic backup change.
                    if (account != null) withContext(Dispatchers.IO) {
                        state.books.filter { it.id in ids && it.cloudEnabled && !it.cloudOnly && !cloudHistory.automaticPaused(account, it.id) }.forEach {
                            val fingerprint = cloudBackupFingerprint(repository, state, it)
                            // Cleanup changes selected record fields; it is not a full upload of newer local progress.
                            cloudHistory.rememberAutomaticBaseline(account, it.id, fingerprint)
                        }
                    }
                    persistNow()
                }
                aiSpeechCacheRevision++
                message = if (clearCloud && kind != LibraryCleanupKind.AI_AUDIO) "本地及云端对应记录已清空" else "已完成本地清理"
            } catch (error: CancellationException) { throw error }
              catch (error: Exception) { message = error.message ?: "清理未完成，请重试" }
            finally { cleaningLibrary = false }
        }
    }

    fun uploadCloudBook(book: Book) = uploadCloudBooks(listOf(book))

    fun transferCloudBooks(books: List<Book>) {
        if (loading || rebuildingContents || !storageReady || cloudBusy) { message = "请等待书架或当前云端操作完成"; return }
        if (!cloudConfigured) { message = "请先配置云端备份"; return }
        val ids = books.map { it.id }.toSet()
        val selected = state.books.filter { it.id in ids }
        val available = selected.filter { it.id !in cloudTransfers && it.id !in editingBookIds && !hasBookDraft(it.id) }
        if (available.size != selected.size) message = "已跳过处理中或有未保存修改的书籍，其余书籍继续传输"
        uploadCloudBooks(available.filterNot { it.cloudOnly })
        available.filter { it.cloudOnly }.forEach(::downloadCloudBook)
    }

    var pendingMeteredBackupIds by mutableStateOf<Set<String>>(emptySet())
        private set
    fun cancelMeteredBackup() { pendingMeteredBackupIds = emptySet() }
    fun confirmMeteredBackup(allowed: Boolean) {
        val ids = pendingMeteredBackupIds
        pendingMeteredBackupIds = emptySet()
        if (allowed) uploadCloudBooks(state.books.filter { it.id in ids }, true)
    }
    fun uploadCloudBooks(books: List<Book>, allowMetered: Boolean? = null) {
        if (books.any { hasBookDraft(it.id) }) message = "请先保存或放弃已编辑书籍的修改，再上传该书"
        if (books.isNotEmpty() && books.all { hasBookDraft(it.id) }) return
        if (cloudBusy) return
        if (!storageReady || loading || rebuildingContents) { message = "请等待本地书架和文件整理完成"; return }
        if (!cloudConfigured) { message = "请先配置云端备份"; return }
        val selected = books.mapNotNull { target -> state.books.find { it.id == target.id && !it.cloudOnly && it.id !in cloudTransfers &&
            it.id !in editingBookIds && !hasBookDraft(it.id) && !(organizing && activeImportId == null && it.id == activeBookId) } }.distinctBy { it.id }
        val account = cloudIdentity ?: return
        if (selected.isEmpty()) return
        if (meteredNetwork && allowMetered == null) { pendingMeteredBackupIds = selected.map { it.id }.toSet(); return }
        val permittedMetered = allowMetered ?: state.cloudAutoBackupMetered
        selected.forEach { pendingCloudUploads = pendingCloudUploads + (it.id to CloudTransferProgress("检查同名云端书籍", cancellable = true)) }
        viewModelScope.launch {
            val submitted = mutableSetOf<String>()
            try {
                val service = CloudBackupService(getApplication())
                val snapshot = state
                val selectedIds = selected.map { it.id }.toSet()
                val selectedState = snapshot.copy(books = selected)
                val linked = selectedIds.map { cloudHistory.cloudBookId(account, it) }.toSet()
                // A previously detected conflict must remain visible even if the server rejected index repair.
                val verify = selectedIds.any { cloudHistory.automaticPaused(account, it) }
                var available = service.uploadCandidates(account, selected, linked, verify)
                var matches = service.restoreBookMatches(selectedState, available)
                if (!verify && cloudUploadConflicts(snapshot, selectedIds, available, matches).isNotEmpty()) {
                    // A destructive choice requires current candidates, including changes from older clients.
                    available = service.uploadCandidates(account, selected, linked, verify = true)
                    matches = service.restoreBookMatches(snapshot, available)
                }
                while (cloudBusy) delay(100)
                require(cloudIdentity == account) { "备份配置已变更，请重新上传" }
                selected.forEach { original ->
                    val book = state.books.find { it.id == original.id && !it.cloudOnly } ?: return@forEach
                    if (book.id !in pendingCloudUploads || book.id in cancellingCloudUploads) return@forEach
                    val conflicts = cloudUploadConflicts(state, setOf(book.id), available, matches)
                        .filterNot { it.remote.id == cloudHistory.cloudBookId(account, book.id) }
                    if (conflicts.isNotEmpty()) {
                        pendingUploadIdentity = account
                        pendingUploadBookIds = pendingUploadBookIds + book.id
                        pendingUploadMatches = pendingUploadMatches + matches
                        pendingCloudUpload = (pendingCloudUpload.orEmpty() + conflicts.mapNotNull { conflict ->
                            available.find { it.book.id == conflict.remote.id }
                        }).distinctBy { it.book.id }
                    } else {
                        val targetId = cloudUploadTargetId(book, available, matches, cloudHistory.cloudBookId(account, book.id))
                        withContext(Dispatchers.IO) { cloudHistory.linkBook(account, book.id, targetId) }
                        queueCloudUploads(listOf(book), account, permittedMetered)
                        submitted += book.id
                    }
                }
            } catch (error: CancellationException) { throw error }
              catch (error: Exception) { message = error.message ?: "云端上传检查失败，请重试" }
            finally { pendingCloudUploads = pendingCloudUploads - (selected.map { it.id }.toSet() - submitted) }
        }
    }

    private fun queueCloudUploads(selected: List<Book>, account: String, allowMetered: Boolean) {
        selected.forEach { book ->
            pendingCloudUploads = pendingCloudUploads + (book.id to CloudTransferProgress("准备上传《${book.title}》", cancellable = true))
            val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
                try {
                    persistNow()
                    cloudUploadQueueMutex.withLock {
                        kotlinx.coroutines.currentCoroutineContext().ensureActive()
                        require(cloudIdentity == account) { "备份配置已变更，请重新上传" }
                        // Complete this book's DB submission before its cancellation removes the task.
                        withContext(NonCancellable) { CloudBackupAutomation.upload(getApplication(), book, account, allowMetered) }
                    }
                } catch (error: CancellationException) { throw error }
                  catch (error: Exception) { message = error.message ?: "云端上传任务无法创建，请稍后重试" }
                finally {
                    cloudUploadJobs.remove(book.id)
                    pendingCloudUploads = pendingCloudUploads - book.id
                }
            }
            cloudUploadJobs[book.id] = job
            job.start()
        }
    }

    fun cancelCloudUploadConflict() {
        pendingCloudUpload = null
        pendingUploadBookIds = emptySet()
        pendingUploadMatches = emptyMap()
        pendingUploadIdentity = null
    }

    fun resolveCloudUploadSelections(selections: Map<String, CloudRestoreSelection>, allowMetered: Boolean) {
        val incoming = pendingCloudUpload ?: return
        val account = pendingUploadIdentity ?: return
        val conflicts = cloudUploadConflicts
        if (conflicts.any { conflict -> conflict.locals.any { hasBookDraft(it.id) } }) {
            message = "同名书籍有未保存修改，请先保存或放弃后再确认云端操作"; return
        }
        val resolved = try { normalizedCloudRestoreSelections(conflicts, selections) }
            catch (error: IllegalArgumentException) { message = error.message; return }
        if (meteredNetwork && !allowMetered) { message = "当前为计费网络，请确认允许流量后更新云端"; return }
        if (cloudBusy || loading || rebuildingContents || !storageReady) return
        val matches = pendingUploadMatches
        cloudOperation(label = "处理上传的同名书籍", allowImport = true) { service ->
            require(service.identity() == account) { "网盘已变化，请重新上传" }
            val retainedLocalIds = resolved.values.flatMap { it.keepLocalIds }.toSet()
            val retainedRemoteIds = resolved.filterValues { it.keepRemote }.keys
            val uploadedIds = mutableSetOf<String>()
            for (localId in retainedLocalIds) {
                require(!meteredNetwork || allowMetered) { "网络已切换为计费网络，请确认后继续上传" }
                val local = state.books.find { it.id == localId && !it.cloudOnly } ?: error("本地书籍已变化，请重新上传")
                val replace = conflicts.firstOrNull { conflict -> resolved.getValue(conflict.remote.id).let {
                    !it.keepRemote && it.keepLocalIds == setOf(local.id)
                } }?.remote?.id
                // Keeping both means the old cloud copy is read-only, including an old alias of this local book.
                val linked = cloudHistory.cloudBookId(account, local.id)
                val targetId = replace ?: linked.takeUnless { it in retainedRemoteIds } ?: local.id
                val snapshot = state
                val (uploadState, uploadBook) = cloudUploadSnapshot(snapshot, local, targetId)
                val result = service.upload(uploadState, uploadBook) {
                    require(!meteredNetwork || allowMetered) { "网络已切换为计费网络，请确认后继续上传" }
                }
                uploadedIds += targetId
                withContext(Dispatchers.IO) {
                    cloudHistory.linkBook(account, local.id, targetId)
                    cloudHistory.record(account, local.id, cloudBackupFingerprint(repository, snapshot, local), result.backupAt)
                    cloudHistory.approveCopies(account, local.id, retainedRemoteIds)
                }
                state = state.copy(books = state.books.map { if (it.id == local.id)
                    it.copy(cloudEnabled = true, cloudBackupAt = result.backupAt) else it })
            }
            // Upload every retained local copy successfully before discarding any previous backup.
            val discardedCloudIds = conflicts.filterNot { resolved.getValue(it.remote.id).keepRemote }.map { it.remote.id } +
                conflicts.flatMap { it.locals }.filterNot { it.id in retainedLocalIds }.map { cloudHistory.cloudBookId(account, it.id) }
            for (id in discardedCloudIds.distinct().filterNot { it in uploadedIds || it in retainedRemoteIds }) {
                require(!meteredNetwork || allowMetered) { "网络已切换为计费网络，请确认后继续处理" }
                service.deleteBook(id)
            }
            val restored = preserveRenamedPlaceholderTitles(applyCloudUploadSelections(state, incoming, conflicts, resolved, matches))
            val discarded = state.books.filter { local -> !local.cloudOnly && restored.books.none { it.id == local.id } }
            for (book in discarded) stopAiSpeechConversion(book.id)
            changed(restored)
            persistNow()
            fillCloudCovers(account, incoming.filter { it.book.id in retainedRemoteIds })
            withContext(Dispatchers.IO) { discarded.forEach { book ->
                cloudHistory.forget(account, book.id)
                repository.removeBookFiles(book)
                AiSpeechCache(getApplication()).clear(book.id)
            } }
        }
        // The confirmed choices belong to the job; the selection dialog is no longer needed.
        cancelCloudUploadConflict()
    }

    fun cancelCloudUpload(book: Book) {
        if (cloudTransfers[book.id]?.cancellable != true || book.id in cancellingCloudUploads) return
        val account = cloudIdentity ?: return
        cancellingCloudUploads = cancellingCloudUploads + book.id
        pendingCloudUploads = pendingCloudUploads - book.id
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { cloudHistory.pauseAutomatic(account, book.id) }
                stopCloudUploadSubmission(book.id)
                withContext(Dispatchers.IO) {
                    cloudOperationMutex.withBook(book.id) { cloudHistory.pauseAutomatic(account, book.id) }
                }
                message = "已取消《${book.title}》的上传，已确认分块保留，再次点击云图标可继续"
            } catch (error: CancellationException) { throw error }
              catch (error: Exception) { message = error.message ?: "取消上传失败，请重试" }
            finally {
                cancellingCloudUploads = cancellingCloudUploads - book.id
            }
        }
    }

    fun cancelCloudTransfer(book: Book) {
        val download = cloudDownloads[book.id]
        if (download == null) {
            cancelCloudUpload(book)
        } else if (download.cancel()) {
            cloudBookOperations = cloudBookOperations + (book.id to CloudTransferProgress("正在取消下载"))
        }
    }

    private suspend fun stopCloudUploadSubmission(bookId: String) {
        CloudBackupAutomation.cancelSubmissionAndUpload(getApplication(), bookId, cloudUploadJobs[bookId], cloudUploadQueueMutex)
    }

    fun deleteCloudBook(book: Book) = cloudOperation(book.id, "删除《${book.title}》的云端文件", beforeLock = { service ->
        val account = withContext(Dispatchers.IO) { requireNotNull(service.identity()) { "请先配置云端备份" } }
        withContext(Dispatchers.IO) { cloudHistory.pauseAutomatic(account, book.id) }
        stopCloudUploadSubmission(book.id)
    }) { service ->
        val current = state.books.find { it.id == book.id && it.cloudEnabled } ?: return@cloudOperation
        val account = withContext(Dispatchers.IO) { requireNotNull(service.identity()) { "请先配置云端备份" } }
        service.deleteBook(cloudHistory.cloudBookId(account, current.id))
        withContext(Dispatchers.IO) { cloudHistory.forget(account, current.id) }
        if (current.cloudOnly) {
            state = state.copy(books = state.books.filterNot { it.id == current.id },
                annotations = state.annotations.filterNot { it.bookId == current.id })
        } else state = state.copy(books = state.books.map {
            if (it.id == current.id) it.copy(cloudEnabled = false, cloudBackupAt = 0) else it
        })
        saves.cancelPending()
        persistNow()
        message = "《${book.title}》的云端文件已删除，本书自动备份已关闭"
    }

    fun restoreCloudBookInfo() {
        if (cloudMetadataJob?.isActive == true || cloudBusy) return
        if (loading || rebuildingContents || !storageReady) { message = "请等待本地书架和文件整理完成"; return }
        val account = cloudIdentity.takeIf { cloudConfigured } ?: run { message = "请先配置云端备份"; return }
        val epoch = cloudMetadataEpoch
        val progressToken = cloudRestoreState.begin("读取云端书架")
        cloudMetadataJob = viewModelScope.launch {
            try {
                val service = CloudBackupService(getApplication(), onProgress = { progress ->
                    viewModelScope.launch { cloudRestoreState.update(progressToken, progress) }
                })
                // Metadata reads deliberately use no transfer slot, even when all three uploads are busy.
                val info = service.list(account, includeCovers = false)
                val matches = service.restoreBookMatches(state, info)
                cloudRestoreState.update(progressToken, com.eyue.reader.data.cloud.CloudOperationProgress("核对最新云端书架"))
                var needsDecision = false
                cloudOperationMutex.withCatalog(account) {
                    val existingIds = service.catalogBookIds(account)
                    require(cloudIdentity == account && cloudMetadataEpoch == epoch && !cloudBusy && !rebuildingContents) {
                        "书架或网盘配置已变化，请重新还原书籍信息"
                    }
                    val available = info.filter { it.book.id in existingIds }
                    if (cloudRestoreConflicts(state, available, matches).isNotEmpty()) {
                        pendingRestoreIdentity = account
                        pendingRestoreMatches = matches
                        pendingCloudRestore = available
                        needsDecision = true
                    } else {
                        // Merge the current state, preserving progress and notes changed during network reads.
                        rememberCloudMatches(account, available, matches)
                        state = preserveRenamedPlaceholderTitles(resolveCloudRestoreInformation(state, available, emptyMap(), matches))
                    }
                }
                if (!needsDecision) {
                    cloudRestoreState.update(progressToken, com.eyue.reader.data.cloud.CloudOperationProgress("保存书架与阅读记录"))
                    persistNow()
                    fillCloudCovers(account, info)
                }
            } catch (error: CancellationException) { throw error }
              catch (error: Exception) { message = error.message ?: "还原云端书籍信息失败，请稍后重试" }
            finally { if (cloudRestoreState.finish(progressToken)) cloudMetadataJob = null }
        }
    }

    fun cancelCloudRestore() { pendingCloudRestore = null; pendingRestoreIdentity = null; pendingRestoreMatches = emptyMap() }

    private suspend fun rememberCloudMatches(account: String, incoming: List<com.eyue.reader.data.cloud.CloudBookInfo>,
        matches: Map<Pair<String, String>, CloudBookMatch>) {
        val linked = state.books.filterNot { it.cloudOnly }.mapNotNull { local ->
            incoming.firstOrNull { it.book.id == local.id || cloudRestoreBookMatch(local, it.book, matches) == CloudBookMatch.SAME }
                ?.let { local.id to it }
        }.toMap()
        withContext(Dispatchers.IO) { linked.forEach { (id, info) -> cloudHistory.linkBook(account, id, info.book.id) } }
        state = state.copy(books = state.books.map { local -> linked[local.id]?.let {
            local.copy(cloudEnabled = true, cloudBackupAt = maxOf(local.cloudBackupAt, it.backupAt))
        } ?: local })
    }

    fun resolveCloudRestore(choices: Map<String, CloudRestoreChoice>, allowMetered: Boolean) {
        val selections = cloudRestoreConflicts.associate { conflict -> conflict.remote.id to when (choices[conflict.remote.id] ?: CloudRestoreChoice.BOTH) {
            CloudRestoreChoice.LOCAL -> CloudRestoreSelection(conflict.locals.map { it.id }.toSet(), false)
            CloudRestoreChoice.CLOUD -> CloudRestoreSelection(conflict.locals.filter { it.id != conflict.local.id }.map { it.id }.toSet(), true)
            CloudRestoreChoice.BOTH -> CloudRestoreSelection(conflict.locals.map { it.id }.toSet(), true)
        } }
        resolveCloudRestoreSelections(selections, allowMetered)
    }

    fun resolveCloudRestoreSelections(selections: Map<String, CloudRestoreSelection>, allowMetered: Boolean) {
        val info = pendingCloudRestore ?: return
        val conflicts = cloudRestoreConflicts
        if (conflicts.any { conflict -> conflict.locals.any { hasBookDraft(it.id) } }) {
            message = "同名书籍有未保存修改，请先保存或放弃后再确认云端操作"; return
        }
        val resolved = try { cloudRestoreSelectionsForState(state, info, selections, pendingRestoreMatches) }
            catch (error: IllegalArgumentException) { message = error.message; return }
        val updatesCloud = resolved.values.any { it.keepLocalIds.size + (if (it.keepRemote) 1 else 0) == 1 }
        val keepAll = !updatesCloud && conflicts.all { conflict ->
            resolved[conflict.remote.id]?.let { it.keepRemote && it.keepLocalIds.containsAll(conflict.locals.map { local -> local.id }) } == true
        }
        if (keepAll) {
            restoreKeepingAllCloudBooks(info)
            return
        }
        if (updatesCloud && meteredNetwork && !allowMetered) { message = "当前为计费网络，请确认允许流量后更新云端"; return }
        val confirmedBookIds = state.books.map { it.id }.toSet()
        cloudOperation(label = "处理同名书籍并更新备份", allowImport = true) { service ->
            require(service.identity() == pendingRestoreIdentity) { "网盘配置已更改，请重新还原书籍信息" }
            val retainedRemoteIds = resolved.filterValues { it.keepRemote }.keys
            val uploadedTargets = mutableMapOf<String, String>()
            for (conflict in conflicts) {
                val selection = resolved.getValue(conflict.remote.id)
                val count = selection.keepLocalIds.size + if (selection.keepRemote) 1 else 0
                if (count != 1) continue
                require(!meteredNetwork || allowMetered) {
                    "网络已切换为计费网络，请确认后继续还原"
                }
                if (!selection.keepRemote) {
                        val local = state.books.find { it.id == selection.keepLocalIds.single() && !it.cloudOnly }
                            ?: error("本地书籍已变化，请重新还原书籍信息")
                        val snapshot = state
                        val targetId = uploadedTargets[local.id] ?: conflict.remote.id
                        val (uploadState, uploadBook) = cloudUploadSnapshot(snapshot, local, targetId)
                        val result = service.upload(uploadState, uploadBook) {
                            require(!meteredNetwork || allowMetered) { "网络已切换为计费网络，请确认后继续上传" }
                        }
                        uploadedTargets[local.id] = targetId
                        if (conflict.remote.id != targetId && conflict.remote.id !in retainedRemoteIds)
                            service.deleteBook(conflict.remote.id)
                        val identity = requireNotNull(service.identity())
                        withContext(Dispatchers.IO) {
                            cloudHistory.linkBook(identity, local.id, targetId)
                            cloudHistory.record(identity, local.id, cloudBackupFingerprint(repository, snapshot, local), result.backupAt)
                            if (conflict.remote.id != targetId) cloudHistory.forget(identity, conflict.remote.id)
                        }
                        state = state.copy(books = state.books.map { if (it.id == local.id) it.copy(cloudEnabled = true, cloudBackupAt = result.backupAt) else it })
                }
                for (candidate in conflict.locals.filterNot { it.id in selection.keepLocalIds }) {
                        val local = state.books.find { it.id == candidate.id } ?: continue
                        withContext(Dispatchers.IO) { cloudHistory.pauseAutomatic(requireNotNull(service.identity()), local.id) }
                        val cloudId = cloudHistory.cloudBookId(requireNotNull(service.identity()), local.id)
                        if (cloudId !in retainedRemoteIds && cloudId !in uploadedTargets.values) service.deleteBook(cloudId)
                        withContext(Dispatchers.IO) { cloudHistory.forget(requireNotNull(service.identity()), local.id) }
                }
            }
            val restored = preserveRenamedPlaceholderTitles(resolveCloudRestoreSelectionsInformation(state, info, resolved, pendingRestoreMatches,
                protectedLocalIds = state.books.map { it.id }.toSet() - confirmedBookIds))
            val discarded = state.books.filter { local -> !local.cloudOnly && restored.books.none { it.id == local.id } }
            for (book in discarded) stopAiSpeechConversion(book.id)
            changed(restored)
            persistNow()
            pendingRestoreIdentity?.let { fillCloudCovers(it, info) }
            withContext(Dispatchers.IO) { discarded.forEach { book ->
                repository.removeBookFiles(book)
                AiSpeechCache(getApplication()).clear(book.id)
            } }
            cancelCloudRestore()
        }
    }

    /** Keeping every copy changes only shelf metadata, so it must not queue behind book transfers. */
    private fun restoreKeepingAllCloudBooks(info: List<com.eyue.reader.data.cloud.CloudBookInfo>) {
        if (cloudMetadataJob?.isActive == true || cloudBusy || rebuildingContents) return
        val account = pendingRestoreIdentity ?: return
        val epoch = cloudMetadataEpoch
        val progressToken = cloudRestoreState.begin("核对最新云端书架")
        cloudMetadataJob = viewModelScope.launch {
            try {
                val service = CloudBackupService(getApplication())
                var applied = false
                cloudOperationMutex.withCatalog(account) {
                    val ids = service.catalogBookIds(account)
                    if (pendingCloudRestore !== info) return@withCatalog
                    require(cloudIdentity == account && cloudMetadataEpoch == epoch && !cloudBusy && !rebuildingContents) {
                        "书架或网盘配置已变化，请重新还原书籍信息"
                    }
                    val available = info.filter { it.book.id in ids }
                    // Rebuild from the latest shelf: a newly imported local copy must also be kept.
                    val selections = cloudRestoreConflicts(state, available, pendingRestoreMatches).associate { conflict ->
                        conflict.remote.id to CloudRestoreSelection(conflict.locals.map { it.id }.toSet(), true)
                    }
                    rememberCloudMatches(account, available, pendingRestoreMatches)
                    state = preserveRenamedPlaceholderTitles(resolveCloudRestoreSelectionsInformation(state, available, selections, pendingRestoreMatches))
                    cancelCloudRestore()
                    applied = true
                }
                if (applied) {
                    cloudRestoreState.update(progressToken, com.eyue.reader.data.cloud.CloudOperationProgress("保存书架与阅读记录"))
                    persistNow()
                    fillCloudCovers(account, info)
                }
            } catch (error: CancellationException) { throw error }
              catch (error: Exception) { message = error.message ?: "还原云端书籍信息失败，请稍后重试" }
            finally { if (cloudRestoreState.finish(progressToken)) cloudMetadataJob = null }
        }
    }

    private fun fillCloudCovers(account: String, info: List<com.eyue.reader.data.cloud.CloudBookInfo>) {
        val versions = state.books.filter { it.cloudOnly && it.coverPath == null }.associate { it.id to it.cloudBackupAt }
        val missing = info.filter { it.cloudCover != null && versions[it.book.id] == it.backupAt }
        if (missing.isEmpty()) return
        viewModelScope.launch {
            val covers = try { CloudBackupService(getApplication()).loadCloudCovers(account, missing) }
            catch (error: Exception) {
                if (error is CancellationException) throw error
                return@launch
            }
            if (cloudIdentity != account || covers.isEmpty()) return@launch
            val merged = state.books.map { book ->
                val cover = covers[book.id]
                if (cover != null && book.cloudOnly && book.coverPath == null && book.cloudBackupAt == versions[book.id])
                    book.copy(coverPath = cover) else book
            }
            if (merged != state.books) {
                state = state.copy(books = merged)
                saves.schedule()
            }
        }
    }

    fun downloadCloudBook(book: Book) {
        val cancellation = CloudDownloadCancellation()
        cloudOperation(book.id, "准备下载《${book.title}》", downloadTitle = book.title,
            downloadCancellation = cancellation) { service ->
            if (state.books.none { it.id == book.id && it.cloudOnly }) return@cloudOperation
            val restored = service.download(book.id, cancellation)
            if (state.books.none { it.id == book.id }) {
                withContext(Dispatchers.IO) { repository.removeBookFiles(restored.book) }
                return@cloudOperation
            }
            val shelfBook = state.books.first { it.id == book.id }
            val localTitle = shelfBook.title
            val localBook = if (localTitle != restored.book.title) withContext(Dispatchers.IO) {
                BookSourceRename(getApplication(), restored.book).apply(localTitle)
            } else restored.book
            val downloaded = mergeCloudDownloadedBook(state, restored.copy(book = localBook.copy(title = localTitle)))
            val backedUpBook = downloaded.books.first { it.id == book.id }
            changed(downloaded.copy(books = downloaded.books.map {
                if (it.id == book.id) it.copy(tags = shelfBook.tags,
                    groupId = shelfBook.groupId?.takeIf { group -> downloaded.groups.any { it.id == group && it.mode == shelfBook.mode } }) else it
            }, settings = downloaded.settings.ensureActiveAppearanceProfile(),
                comicSettings = downloaded.comicSettings.ensureActiveAppearanceProfile()))
            persistNow()
            val account = withContext(Dispatchers.IO) { service.identity() }
            val snapshot = state
            val downloadedBook = snapshot.books.first { it.id == book.id }
            withContext(Dispatchers.IO) { runCatching { LocalSourceChanges(getApplication()).accepted(downloadedBook) } }
            if (account != null) withContext(Dispatchers.IO) {
                // Shelf changes made on the placeholder are still pending after the original file is downloaded.
                cloudHistory.record(account, book.id, cloudBackupFingerprint(repository, snapshot,
                    backedUpBook.copy(title = restored.book.title)), restored.backupAt)
            }
        }
    }

    fun importFiles(uris: List<Uri>, selectedMode: LibraryMode) {
        enqueueImport(uris, selectedMode)
    }

    fun importFolder(uri: Uri) {
        enqueueImport(listOf(uri), LibraryMode.COMIC, folder = true)
    }

    fun importBookFolder(uri: Uri, selectedMode: LibraryMode) {
        enqueueImport(listOf(uri), selectedMode, bookFolder = true)
    }

    fun importBackground(uri: Uri, selectedMode: LibraryMode = mode) {
        viewModelScope.launch {
            try {
                val path = importReaderBackground(getApplication(), uri)
                applySettings(profileSettings(selectedMode).copy(background = ReaderBackground.IMAGE,
                    backgroundImagePath = path), selectedMode)
                message = "已应用自定义背景"
            } catch (error: CancellationException) { throw error }
              catch (error: Exception) { message = error.message ?: "背景图片导入失败" }
        }
    }

    fun importFont(uri: Uri, selectedMode: LibraryMode = mode) {
        viewModelScope.launch {
            while (loading || importing || rebuildingContents || cleaningLibrary || savingBookVoiceRoles) delay(100)
            if (!storageReady) { message = "书架未能加载，无法导入字体"; return@launch }
            importing = true
            try {
                runCatching { importer.importFont(uri) }.onSuccess { font ->
                    val settings = profileSettings(selectedMode)
                    applySettings(settings.copy(fontName = font.name, fontPath = font.path,
                        fonts = settings.fonts.filterNot { it.name == font.name } + font), selectedMode)
                    message = "已应用字体「${font.name}」"
                }.onFailure { if (it is CancellationException) throw it; message = it.message ?: "字体导入失败，请选择 TTF 或 OTF 字体" }
            } finally { importing = false }
        }
    }

    fun saveChapterRule(rule: String) = saveChapterRulePreset(
        state.settings.chapterRules.find { it.id == state.settings.activeChapterRuleId }?.copy(pattern = rule)
            ?: ChapterRulePreset(name = "自定义规则", pattern = rule))

    fun saveChapterRulePreset(preset: ChapterRulePreset) {
        if (importing || loading) return
        runCatching {
            require(preset.name.isNotBlank()) { "请输入规则名称" }
            TextParser.validateRule(preset.pattern)
        }.onFailure { message = it.message; return }
        if (preset.id == "default" && preset.pattern != DEFAULT_CHAPTER_RULE) {
            message = "默认规则保留不变，请另存为新规则"; return
        }
        val presets = state.settings.chapterRules.toMutableList()
        val index = presets.indexOfFirst { it.id == preset.id }
        if (index >= 0) presets[index] = preset.copy(name = preset.name.trim()) else presets += preset.copy(name = preset.name.trim())
        val settings = state.settings.copy(chapterRules = presets)
        if (preset.id == settings.activeChapterRuleId && preset.pattern != settings.chapterRule)
            applyChapterRule(settings.copy(chapterRule = preset.pattern))
        else changed(state.copy(settings = settings))
    }

    fun selectChapterRule(id: String) {
        if (importing || loading) return
        val preset = state.settings.chapterRules.find { it.id == id } ?: return
        val settings = state.settings.copy(activeChapterRuleId = id, chapterRule = preset.pattern)
        if (preset.pattern == state.settings.chapterRule) changed(state.copy(settings = settings)) else applyChapterRule(settings)
    }

    fun deleteChapterRule(id: String) {
        if (importing || loading) return
        if (id == "default" || id == state.settings.activeChapterRuleId) { message = "请保留默认规则，并先切换使用的规则再删除"; return }
        changed(state.copy(settings = state.settings.copy(chapterRules = state.settings.chapterRules.filterNot { it.id == id })))
    }

    private fun applyChapterRule(settings: ReaderSettings) {
        if (bookDrafts.isNotEmpty()) { message = "请先保存或放弃未保存的正文修改，再更新目录"; return }
        val rule = settings.chapterRule
        if (cloudBusy || cloudTransfers.isNotEmpty()) { message = "请等待云端上传或还原完成后再更新目录"; return }
        if (importing) return
        viewModelScope.launch {
            runCatching { TextParser.validateRule(rule) }.onSuccess {
                importing = true
                rebuildingContents = true
                try {
                    val updated = state.books.toMutableList()
                    var annotations = state.annotations
                    var failures = 0
                    updated.indices.forEach { i ->
                        if (!updated[i].cloudOnly && updated[i].mode == LibraryMode.NOVEL && updated[i].format in setOf(BookFormat.TXT, BookFormat.MOBI)) {
                            val oldBook = updated[i]
                            runCatching {
                                stopAiSpeechConversion(oldBook.id)
                                val newBook = importer.rebuildChapters(oldBook, rule)
                                val migrated = withContext(Dispatchers.IO) {
                                    val oldText = oldBook.chapters.map { chapter -> chapter.textPath?.let { File(it).readText() }.orEmpty() }
                                    val newText = newBook.chapters.map { chapter -> chapter.textPath?.let { File(it).readText() }.orEmpty() }
                                    val chapterStarts = newText.runningFold(0) { offset, text -> offset + text.length }.dropLast(1)
                                    val images = newBook.chapters.flatMapIndexed { chapter, content ->
                                        content.inlineImages.map { chapter to it }
                                    }.groupBy { it.second.path }
                                    annotations.map { annotation ->
                                        if (annotation.bookId != oldBook.id) annotation else {
                                            val position = TextParser.relocatePosition(oldText, newText,
                                                annotation.chapterIndex, annotation.characterOffset, annotation.quote)
                                            val mappedOffset = chapterStarts[position.first] + position.second
                                            val image = annotation.imagePath?.let { images[it] }?.minByOrNull { (chapter, image) ->
                                                kotlin.math.abs(chapterStarts[chapter].toLong() + image.offset - mappedOffset)
                                            }
                                            if (image != null) annotation.copy(chapterIndex = image.first, pageIndex = 0,
                                                characterOffset = image.second.offset, endOffset = image.second.offset)
                                            else relocateTextAnnotation(annotation, oldText, newText, position)
                                        }
                                    }
                                }
                                newBook to migrated
                            }.onSuccess { (newBook, migrated) -> updated[i] = newBook; annotations = migrated }
                                .onFailure { if (it is CancellationException) throw it; failures++ }
                        }
                    }
                    changed(state.copy(books = updated, annotations = annotations, settings = state.settings.copy(
                        chapterRule = rule, chapterRules = settings.chapterRules, activeChapterRuleId = settings.activeChapterRuleId)))
                    message = if (failures == 0) "目录规则已保存，TXT / MOBI 目录已重新生成" else "规则已保存；有 $failures 本未能重新生成目录"
                } finally {
                    importing = false
                    rebuildingContents = false
                }
            }.onFailure { if (it is CancellationException) throw it; message = "规则无效：${it.message}" }
        }
    }

    private data class PendingSourceSave(val bookId: String, val onSaved: () -> Unit)
    private var pendingSourceSave: PendingSourceSave? = null
    private var pendingSourceRename: Pair<String, String>? = null
    var pendingSourceRenameFolder by mutableStateOf<SourceRenameFolderRequest?>(null)
        private set
    var pendingSourceWriteUri by mutableStateOf<String?>(null)
        private set

    fun cancelSourceWrite() { pendingSourceWriteUri = null; pendingSourceSave = null; pendingSourceRename = null }

    fun cancelSourceRenameFolder() { pendingSourceRenameFolder = null }

    fun resumeSourceRenameFolder(uri: Uri) {
        val pending = pendingSourceRenameFolder ?: return
        pendingSourceRenameFolder = null
        val book = state.books.firstOrNull { it.id == pending.bookId } ?: return
        if (book.id in editingBookIds || book.id in cloudTransfers || hasBookDraft(book.id)) {
            message = "请先完成这本书的当前操作，再重命名"; return
        }
        editingBookIds = editingBookIds + book.id
        viewModelScope.launch {
            var source: String? = null
            try {
                source = withContext(Dispatchers.IO) { sourceInRenameFolder(getApplication(), book, uri, pending.sourceName) }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                message = error.message ?: "无法使用所选文件夹重命名，原文件未修改"
            } finally { editingBookIds = editingBookIds - book.id }
            source?.let { renameBook(book.id, pending.title, it) }
        }
    }

    fun resumeSourceWrite(uri: Uri) {
        pendingSourceRename?.let { (id, title) ->
            val book = state.books.firstOrNull { it.id == id } ?: return cancelSourceWrite()
            cancelSourceWrite()
            viewModelScope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        val original = book.sourcePath?.takeIf { documentFile(it)?.isFile == true }
                            ?: EbookSourceWriteback.source(book)
                        require(EbookSourceWriteback.sameDocument(getApplication(), original, uri.toString())) { "请选择同一本原文件" }
                    }
                    renameBook(id, title, uri.toString())
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    message = error.message ?: "无法获得原文件重命名权限"
                }
            }
            return
        }
        val pending = pendingSourceSave ?: return
        val draft = bookDrafts[pending.bookId] ?: return cancelSourceWrite()
        cancelSourceWrite()
        if (pending.bookId in editingBookIds || pending.bookId in cloudTransfers) {
            message = "请等待这本书的当前操作完成后再保存"; return
        }
        editingBookIds = editingBookIds + pending.bookId
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    require(EbookSourceWriteback.sameDocument(getApplication(), EbookSourceWriteback.source(draft.baseBook), uri.toString())) {
                        "请选择刚才编辑的同一本原文件，修改尚未保存"
                    }
                    EbookSourceWriteback.requireWritable(getApplication(), uri.toString())
                }
                editingBookIds = editingBookIds - pending.bookId
                saveBookDraft(pending.bookId, pending.onSaved, uri.toString())
            } catch (error: Exception) {
                editingBookIds = editingBookIds - pending.bookId
                if (error is CancellationException) throw error
                message = error.message ?: "无法获得原文件写入权限，修改尚未保存"
            }
        }
    }

    fun editTxt(chapter: Int, start: Int, end: Int, replacement: String) = editBookText(chapter, start, end, replacement)

    fun replaceBookMatch(chapter: Int, start: Int, expectedText: String, replacement: String) {
        if (expectedText.isEmpty()) return
        editBookText(chapter, start, start + expectedText.length, replacement, expectedText = expectedText)
    }

    fun replaceAllBookMatches(query: String, replacement: String) {
        if (query.trim().isEmpty()) return
        editBookText(0, 0, 0, replacement, findAll = query.trim())
    }

    private fun editBookText(chapter: Int, start: Int, end: Int, replacement: String,
        expectedText: String? = null, findAll: String? = null) {
        val book = activeReaderBook?.takeIf { it.mode == LibraryMode.NOVEL &&
            it.format in setOf(BookFormat.TXT, BookFormat.EPUB, BookFormat.MOBI) && !it.cloudOnly } ?: return
        if (organizing || cloudBusy || book.id in editingBookIds || book.id in cloudTransfers) {
            message = "请等待当前整理或本书云端操作完成后再编辑"; return
        }
        editingBookIds = editingBookIds + book.id
        viewModelScope.launch {
            var directory: File? = null
            var retained = false
            var replacementCount = 0
            try {
                cloudOperationMutex.withBook(book.id) {
                    val (updated, relocate) = withContext<Pair<Book, (Annotation) -> Annotation>>(Dispatchers.IO) {
                        val folder = File(getApplication<Application>().filesDir, "books/${book.id}/edit-${java.util.UUID.randomUUID()}")
                        check(folder.mkdirs()) { "无法准备修改后的正文" }
                        directory = folder
                        if (findAll != null) {
                            prepareEbookReplacement(book, folder, findAll, replacement).also { replacementCount = it.count }
                                .let { it.book to it.annotation }
                        } else {
                            require(chapter in book.chapters.indices) { "编辑位置无效，请重新打开文本" }
                            val current = book.chapters[chapter]
                            val text = readChapterText(current)
                            if (expectedText != null) require(start >= 0 && end <= text.length &&
                                text.substring(start, end) == expectedText) { "搜索结果已变化，请重新搜索后替换" }
                            val edit = EbookTextEdit(chapter, text, start, end, replacement)
                            val textFile = File(folder, "chapter-$chapter.txt").apply { writeText(edit.text) }
                            val cached = DeferredEbookContent.cached(current) ?: current
                            val updatedChapter = retainEditedChapterSource(cached, edit.chapter(cached, textFile.absolutePath))
                            edit.book(book, updatedChapter, DeferredEbookContent.lengthHints(book.chapters)) to edit::annotation
                        }
                    }
                    val previous = bookDrafts[book.id]
                    val annotations = previous?.annotations ?: state.annotations.filter { it.bookId == book.id }
                    bookDrafts = bookDrafts + (book.id to BookDraft(previous?.baseBook ?: book, updated,
                        annotations.map(relocate), previous?.directories.orEmpty() + requireNotNull(directory)))
                    retained = true
                    if (findAll != null) message = "已预览替换 $replacementCount 处文字，请点击右上角保存"
                }
            } catch (error: CancellationException) { throw error }
              catch (error: Exception) { message = error.message ?: "正文预览修改失败" }
            finally {
                try {
                    if (!retained) withContext(NonCancellable + Dispatchers.IO) { directory?.deleteRecursively() }
                } finally {
                    editingBookIds = editingBookIds - book.id
                }
            }
        }
    }

    fun discardBookDraft(bookId: String) {
        if (bookId in editingBookIds) return
        val draft = bookDrafts[bookId] ?: return
        bookDrafts = bookDrafts - bookId
        if (pendingSourceSave?.bookId == bookId) cancelSourceWrite()
        viewModelScope.launch(Dispatchers.IO) { draft.directories.forEach { it.deleteRecursively() } }
    }

    fun saveBookDraft(bookId: String, onSaved: () -> Unit = {}) = saveBookDraft(bookId, onSaved, null)

    private fun saveBookDraft(bookId: String, onSaved: () -> Unit, sourceOverride: String?) {
        val draft = bookDrafts[bookId] ?: return onSaved()
        if (organizing || cloudBusy || bookId in editingBookIds || bookId in cloudTransfers) {
            message = "请等待当前整理或本书操作完成后再保存"; return
        }
        editingBookIds = editingBookIds + bookId
        bookSaveProgress = bookSaveProgress + (bookId to BookSaveProgress("准备保存", 0f))
        viewModelScope.launch {
            var transaction: EbookSourceWriteback? = null
            var transactionDirectory: File? = null
            var saved = false
            var preparedPreview = draft.previewBook
            var preparedAnnotations = draft.annotations
            var txtMapping: TxtEdit? = null
            val progress: (String, Float) -> Unit = { stage, fraction ->
                viewModelScope.launch {
                    if (bookId in bookSaveProgress) {
                        val previous = bookSaveProgress.getValue(bookId).fraction ?: 0f
                        bookSaveProgress = bookSaveProgress + (bookId to BookSaveProgress(stage, maxOf(previous, fraction.coerceIn(0f, 1f))))
                    }
                }
            }
            try {
                stopAiSpeechConversion(bookId)
                cloudOperationMutex.withBook(bookId) {
                    try {
                        val original = state.books.find { it.id == bookId } ?: error("书籍已移除，无法保存")
                        require(original.contentVersion == draft.baseBook.contentVersion) { "书籍正文已变化，请放弃预览后重新编辑" }
                        val sourceBook = if (sourceOverride == null) draft.baseBook else draft.baseBook.copy(
                            sourceUri = sourceOverride, sourcePath = documentFile(sourceOverride)?.absolutePath, sourceLinked = true)
                        withContext(Dispatchers.IO) {
                            val editWork = kotlinx.coroutines.currentCoroutineContext()
                            val directory = File(getApplication<Application>().filesDir, "books/$bookId/save-${java.util.UUID.randomUUID()}")
                            check(directory.mkdirs()) { "无法准备原文件保存" }
                            transactionDirectory = directory
                            if (sourceBook.format == BookFormat.TXT) {
                                progress("整理修改后的章节", 0.01f)
                                val texts = draft.previewBook.chapters.mapIndexed { index, chapter ->
                                    editWork.ensureActive()
                                    progress("读取第 ${index + 1} 章", .01f + .08f * index / draft.previewBook.chapters.size.coerceAtLeast(1))
                                    readChapterText(chapter)
                                }
                                val edit = TxtEdit(texts, emptyMap(), state.settings.chapterRule)
                                txtMapping = edit
                                val source = File(directory, "source.txt").apply { writeText(edit.source) }
                                val chapters = edit.chapters.mapIndexed { index, chapter ->
                                    Chapter(title = chapter.title, characterCount = chapter.text.length,
                                        textPath = File(directory, "chapter-$index.txt").apply { writeText(chapter.text) }.absolutePath)
                                }
                                val position = edit.position(draft.previewBook.chapterIndex, draft.previewBook.characterOffset)
                                preparedPreview = draft.previewBook.copy(chapters = chapters, sourcePath = source.absolutePath,
                                    chapterIndex = position.first, characterOffset = position.second)
                                preparedAnnotations = draft.annotations.map(edit::annotation)
                            }
                            // Seeded examples have no external source; their generated TXT becomes the private source.
                            if (sourceBook.sourceUri != null || sourceBook.sourcePath != null) {
                                transaction = EbookSourceWriteback.prepare(getApplication(), sourceBook, preparedPreview, directory,
                                    onProgress = { stage, fraction -> progress(stage, .1f + fraction * 0.75f) }) { editWork.ensureActive() }
                                if (sourceBook.format in setOf(BookFormat.EPUB, BookFormat.MOBI))
                                    preparedPreview = saveEditedChapterSources(preparedPreview, directory) { editWork.ensureActive() }
                                withContext(NonCancellable) {
                                    transaction!!.commit { stage, fraction -> progress(stage, 0.85f + fraction * 0.1f) }
                                }
                            } else require(sourceBook.format == BookFormat.TXT) { "原文件不存在，请重新选择" }
                        }
                        val latest = bookDrafts.getValue(bookId)
                        val preview = preparedPreview
                        val committed = original.copy(chapters = preview.chapters, chapterIndex = preview.chapterIndex,
                            pageIndex = preview.pageIndex, characterOffset = preview.characterOffset, progress = preview.progress,
                            lastReadAt = preview.lastReadAt, positionImagePath = preview.positionImagePath,
                            contentVersion = preview.contentVersion, hasTextEdits = true,
                            sourcePath = if (sourceBook.format == BookFormat.TXT && sourceBook.sourceUri == null && sourceBook.sourcePath == null)
                                preview.sourcePath else sourceBook.sourcePath,
                            sourceUri = sourceBook.sourceUri, sourceLinked = sourceBook.sourceLinked)
                        val updated = withContext(Dispatchers.IO) { hydrateBookSourceIdentity(getApplication(), committed) }
                        progress("保存阅读记录", 0.97f)
                        saves.cancelPending()
                        val previous = state
                        state = state.copy(books = state.books.map { if (it.id == bookId) updated else it },
                            annotations = state.annotations.filterNot { it.bookId == bookId } + preparedAnnotations)
                        try { withContext(NonCancellable) { persistNow() } } catch (error: Exception) {
                            state = state.copy(books = state.books.map { if (it.id == bookId) original else it },
                                annotations = state.annotations.filterNot { it.bookId == bookId } + previous.annotations.filter { it.bookId == bookId })
                            throw error
                        }
                        saved = true
                        localSourceChangedIds = localSourceChangedIds - bookId
                        localSourceScanIssues = localSourceScanIssues - bookId
                        val completedDraft = bookDrafts.getValue(bookId)
                        bookDrafts = bookDrafts - bookId
                        if (completedDraft != latest) {
                            val position = completedDraft.previewBook
                            val mapped = txtMapping?.position(position.chapterIndex, position.characterOffset)
                            changed(state.copy(books = state.books.map { current -> if (current.id == bookId)
                                current.copy(chapterIndex = mapped?.first ?: position.chapterIndex, pageIndex = position.pageIndex,
                                    characterOffset = mapped?.second ?: position.characterOffset, progress = position.progress,
                                    lastReadAt = position.lastReadAt, positionImagePath = position.positionImagePath) else current },
                                annotations = state.annotations.filterNot { it.bookId == bookId } +
                                    completedDraft.annotations.map { annotation ->
                                        val mapped = txtMapping?.annotation(annotation) ?: annotation
                                        if (mapped.chapterIndex == annotation.chapterIndex && mapped.characterOffset == annotation.characterOffset)
                                            mapped.copy(pageIndex = annotation.pageIndex) else mapped
                                    }))
                        }
                        if (pendingSourceSave?.bookId == bookId) cancelSourceWrite()
                        progress("保存完成", 1f)
                        withContext(NonCancellable + Dispatchers.IO) {
                            transaction?.finish()
                            // A scanner failure must not turn a successful source save into a failed save.
                            runCatching { LocalSourceChanges(getApplication()).accepted(updated) }
                            removeReaderPageCaches(getApplication(), bookId)
                            val retained = referencedBookPaths(updated).map { File(it).absoluteFile.toPath() }
                            (latest.directories + listOfNotNull(transactionDirectory)).filter { directory -> retained.none { it.startsWith(directory.absoluteFile.toPath()) } }
                                .forEach { it.deleteRecursively() }
                        }
                    } finally {
                        withContext(NonCancellable + Dispatchers.IO) {
                            if (!saved) try { transaction?.rollback() }
                                catch (error: Exception) { message = error.message ?: "原文件恢复失败" }
                            if (!saved && transaction?.recoveryRequired != true) transactionDirectory?.deleteRecursively()
                        }
                    }
                }
            } catch (error: CancellationException) { throw error }
              catch (error: SourceWritePermissionRequiredException) {
                  pendingSourceSave = PendingSourceSave(bookId, onSaved)
                  pendingSourceWriteUri = error.source
                  message = error.message
              }
              catch (error: Exception) { message = error.message ?: "正文保存失败，预览修改仍保留" }
            finally {
                bookSaveProgress = bookSaveProgress - bookId
                editingBookIds = editingBookIds - bookId
            }
            if (saved) onSaved()
        }
    }
    private data class PreparedBookReplacement(val book: Book, val count: Int, val annotation: (Annotation) -> Annotation)

    private suspend fun prepareEbookReplacement(book: Book, folder: File, query: String, replacement: String): PreparedBookReplacement {
        val edits = mutableMapOf<Int, EbookTextEdit>()
        var count = 0
        val lengths = mutableListOf<Int>()
        val chapters = book.chapters.mapIndexed { index, chapter ->
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            val text = readChapterText(chapter)
            val replacements = literalTextReplacements(text, query, replacement)
            if (replacements.isEmpty()) { lengths += text.length; chapter }
            else {
                val prepared = DeferredEbookContent.cached(chapter) ?: chapter
                val edit = EbookTextEdit(index, text, replacements)
                edits[index] = edit
                count += replacements.size
                lengths += edit.text.length
                val file = File(folder, "chapter-$index.txt").apply { writeText(edit.text) }
                retainEditedChapterSource(prepared, edit.chapter(prepared, file.absolutePath))
            }
        }
        require(count > 0) { "没有找到可替换的文字，请重新搜索" }
        val position = edits[book.chapterIndex]?.position(book.chapterIndex, book.characterOffset)
            ?: (book.chapterIndex to book.characterOffset)
        val progress = (lengths.take(position.first).sum().toFloat() + position.second) / lengths.sum().coerceAtLeast(1)
        return PreparedBookReplacement(book.copy(chapters = chapters, chapterIndex = position.first,
            characterOffset = position.second, pageIndex = 0, progress = progress.coerceIn(0f, 1f),
            contentVersion = book.contentVersion + 1, hasTextEdits = true), count) { annotation ->
            edits[annotation.chapterIndex]?.annotation(annotation) ?: annotation
        }
    }
}
