package com.eyue.reader.ui

import com.eyue.reader.ui.AppIcon as Icon

import android.app.Activity
import android.content.*
import android.os.BatteryManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.automirrored.outlined.MenuBook
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.*
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.*
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.eyue.reader.data.Annotation
import com.eyue.reader.data.AnnotationKind
import com.eyue.reader.data.Book
import com.eyue.reader.data.BookFormat
import com.eyue.reader.data.BitmapLoader
import com.eyue.reader.data.Chapter
import com.eyue.reader.data.LibraryMode
import com.eyue.reader.data.PageSource
import com.eyue.reader.data.ReaderBackground
import com.eyue.reader.data.ReaderSettings
import com.eyue.reader.data.SourceFootnote
import com.eyue.reader.data.ReadingMode
import com.eyue.reader.data.AiSpeechConfig
import com.eyue.reader.data.UnderlineStyle
import com.eyue.reader.data.ChineseConversion
import com.eyue.reader.data.ChineseTextConverter
import com.eyue.reader.data.EbookSourceStore
import com.eyue.reader.data.DeferredEbookContent
import com.eyue.reader.data.indexEbookChapters
import com.eyue.reader.data.txtSourceFootnotes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

internal data class ReaderTextPage(val start: Int, val end: Int, val imageIndex: Int = -1)
internal data class ReaderDocument(val text: List<String>, val pageText: List<List<String>>, val errors: List<String>,
    val sourceStyles: List<ReaderSourceStyles?> = emptyList(), val scrollBlocks: List<List<ReaderTextPage>> = emptyList(),
    val scrollIndex: ReaderScrollIndex? = null, val chapters: List<Chapter> = emptyList(),
    val readyChapters: Set<Int> = emptySet(), val readText: (suspend (Int) -> String)? = null,
    val scrollItemCounts: List<Int> = emptyList())

/** Only lightweight item counts survive outside the visible chapter window. */
internal fun readerRetainChapterWindow(document: ReaderDocument, center: Int, originals: List<Chapter>): ReaderDocument {
    val keep = (center - 1)..(center + 1)
    return document.copy(
        text = document.text.mapIndexed { index, text -> if (index in keep) text else "" },
        sourceStyles = document.sourceStyles.mapIndexed { index, styles -> styles.takeIf { index in keep } },
        scrollBlocks = document.scrollBlocks.mapIndexed { index, blocks -> if (index in keep) blocks else emptyList() },
        chapters = document.chapters.mapIndexed { index, chapter -> if (index in keep) chapter else originals[index] },
        readyChapters = document.readyChapters.filterTo(mutableSetOf()) { it in keep })
}
/** Older ebook imports can have numeric references without any original link metadata. */
internal fun readerEbookChapterWithFootnotes(chapter: Chapter, text: String, checkActive: () -> Unit = {}): Chapter {
    if (chapter.sourceFootnotes.isNotEmpty()) return chapter
    val notes = txtSourceFootnotes(text, allowAttachedDefinition = true, checkActive = checkActive)
    return if (notes.isEmpty()) chapter else chapter.copy(sourceFootnotes = notes)
}
internal data class ReaderSearchResult(val chapter: Int, val page: Int, val offset: Int, val snippet: String)
internal data class ReaderSearchDraft(val query: String, val replacement: String)
private enum class ReaderPanel { INTERFACE, SETTINGS, FONTS, SPACING, CONTENTS, SEARCH, ANNOTATIONS }
private data class ReaderReturnPosition(val chapter: Int, val page: Int, val offset: Int, val imagePath: String?,
    val imageIndex: Int?, val title: String, val progress: Float, val forward: Boolean)
private data class ReaderTextLayout(val result: TextLayoutResult, val offsets: OffsetMapping)

@OptIn(ExperimentalFoundationApi::class)
private val ReaderScrollBringIntoViewSpec = object : BringIntoViewSpec {
    override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float = 0f
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
internal fun ReaderScreen(
    book: Book,
    settings: ReaderSettings,
    annotations: List<Annotation>,
    onClose: () -> Unit,
    onProgress: (chapterIndex: Int, pageIndex: Int, characterOffset: Int, progress: Float, imagePath: String?) -> Unit,
    onSettings: (ReaderSettings) -> Unit,
    onAddAnnotation: (Annotation) -> Unit,
    onDeleteAnnotation: (String) -> Unit,
    onImportFont: () -> Unit,
    volumeEvents: Flow<Int>,
    onEditTxt: (chapterIndex: Int, start: Int, end: Int, replacement: String) -> Unit = { _, _, _, _ -> },
    onChapterRules: () -> Unit = {},
    onImportBackground: () -> Unit = {},
    onSpeechSettings: () -> Unit = {},
    onGenerateSpeech: ((Set<Int>) -> Unit)? = null,
    speechGenerationBusy: Boolean = false,
    speechCacheConfig: AiSpeechConfig? = null,
    speechCacheProfiles: List<AiSpeechConfig> = emptyList(),
    speechCacheRevision: Int = 0,
    onResetDefaults: () -> Unit = {},
    onReplaceMatch: ((ReaderSearchResult, String, String) -> Unit)? = null,
    onReplaceAll: ((String, String) -> Unit)? = null,
    textEditBusy: Boolean = false,
    resumeSearch: ReaderSearchDraft? = null,
    onSearchClosed: () -> Unit = {},
    speechGeneration: com.eyue.reader.data.AiSpeechBatchProgress? = null,
    onRoleSelection: ((String) -> Unit)? = null,
    onCancelSpeech: (() -> Unit)? = null,
    commonVoiceRoles: List<com.eyue.reader.data.BookVoiceRole>? = null,
    einkMode: Boolean = false,
    tabletDualPage: Boolean = false,
    hasUnsavedText: Boolean = false,
    saveProgress: com.eyue.reader.data.BookSaveProgress? = null,
    onSaveText: () -> Unit = {},
    ebookSession: EbookReaderSession? = null
) {
    val context = LocalContext.current
    DisposableEffect(book.id) {
        val session = com.eyue.reader.data.ImportWorkPriority.readerSession()
        onDispose { session.close() }
    }
    val requestedSettings = settings
    var activeReadingMode by remember(book.id) { mutableStateOf(settings.readingMode) }
    val settings = requestedSettings.copy(readingMode = activeReadingMode)
    val showTextSave = hasUnsavedText || saveProgress != null
    val chineseDisplay by produceState<Pair<ChineseConversion, ChineseTextConverter?>?>(null, settings.chineseConversion) {
        value = settings.chineseConversion to ChineseTextConverter.load(context, settings.chineseConversion)
    }
    // Keep the previous display while a newly selected conversion dictionary loads.
    val chineseConverter = chineseDisplay?.second
    val conversionReady = settings.chineseConversion == ChineseConversion.ORIGINAL || chineseDisplay != null
    val importedBook = book
    val sourceEbook = importedBook.mode == LibraryMode.NOVEL && !importedBook.cloudOnly && (
        importedBook.format == BookFormat.TXT && settings.verticalText ||
        !importedBook.isDemo && importedBook.format in setOf(BookFormat.EPUB, BookFormat.MOBI) &&
            (!importedBook.sourcePath.isNullOrBlank() || !importedBook.sourceUri.isNullOrBlank()))
    val ebookStore = remember(sourceEbook, importedBook.id, importedBook.contentVersion, importedBook.sourcePath,
        importedBook.sourceUri, importedBook.sourceLinked, importedBook.chapters, hasUnsavedText) {
        if (sourceEbook) EbookSourceStore(context, importedBook, preview = hasUnsavedText) else null
    }
    DisposableEffect(ebookStore) { onDispose { ebookStore?.close() } }
    val ebookController = remember(importedBook.id, ebookStore) { EbookReaderController() }
    var ebookViewport by remember(importedBook.id) { mutableStateOf(EbookViewportState()) }
    var ebookImageViewerOpen by remember(importedBook.id) { mutableStateOf(false) }
    var imagePreview by remember(importedBook.id) { mutableStateOf<ReaderImagePreview?>(null) }
    var ebookNavigationChapter by remember(importedBook.id) { mutableStateOf<Int?>(null) }
    var ebookPageCounts by remember(importedBook.id, importedBook.chapters.size) { mutableStateOf(List(importedBook.chapters.size) { 1 }) }
    val layoutState = remember(book.id) { ReaderLayoutSession() }
    var document by remember(book.id) { mutableStateOf<ReaderDocument?>(null) }
    var documentReadError by remember(book.id) { mutableStateOf<String?>(null) }
    var documentAttempt by remember(book.id) { mutableIntStateOf(0) }
    var indexedLengths by remember(book.id, importedBook.contentVersion) { mutableStateOf<List<Int>>(emptyList()) }
    val book = importedBook.copy(chapters = document?.chapters?.takeIf { it.size == importedBook.chapters.size } ?: importedBook.chapters)
    val nativeSourceCss = !sourceEbook && settings.useSourceCss
    val chapterStore = remember(importedBook.id, importedBook.contentVersion, importedBook.chapters, nativeSourceCss) {
        ReaderChapterStore(context, importedBook, useSourceCss = nativeSourceCss)
    }
    val latestChapterStore by rememberUpdatedState(chapterStore)
    val activity = remember(context) {
        generateSequence(context) { (it as? ContextWrapper)?.baseContext }.filterIsInstance<Activity>().firstOrNull()
    }
    val density = LocalDensity.current
    val dualPage = readerUseDualPage(tabletDualPage, settings.readingMode, LocalWindowInfo.current.containerSize, density)
    val layoutDirection = LocalLayoutDirection.current
    val view = LocalView.current
    val pointerConfiguration = LocalViewConfiguration.current
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current
    var readerForeground by remember(lifecycleOwner) { mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(snackbar) {
        snapshotFlow { snackbar.currentSnackbarData }.filterNotNull().collectLatest { message ->
            delay(1000)
            message.dismiss()
        }
    }
    val speechFactory = LocalReaderSpeechFactory.current
    val speech = remember(book.id, speechFactory) { speechFactory(context) }
    val mediaAudio = remember(book.id) { ReaderAudioSession(context, book.title) }
    val speaking by speech.playing.collectAsState()
    val engineError by speech.error.collectAsState()
    val speechSession = remember(book.id) { ReaderSpeechSession(scope, mediaAudio) }
    val speechError = speechSession.readError ?: engineError
    var speechSyncPending by remember(book.id) { mutableStateOf(false) }
    var manualDrag by remember(book.id) { mutableStateOf(false) }
    var manualNavigationVersion by remember(book.id) { mutableIntStateOf(0) }
    var speechNavigationVersion by remember(book.id) { mutableIntStateOf(0) }
    var speechMoveCount by remember(book.id) { mutableIntStateOf(0) }
    var pendingSpeechLocation by remember(book.id) { mutableStateOf<Pair<ReaderSpeechSegment, Int>?>(null) }
    var speechOwnsPosition by remember(book.id) { mutableStateOf(false) }
    var spokenLocation by remember(book.id) { mutableStateOf<Pair<ReaderSpeechSegment, Int>?>(null) }
    var speechDetached by remember(book.id) { mutableStateOf(false) }
    var followPagePrompt by remember(book.id) { mutableStateOf(false) }
    var promptOnReturn by remember(book.id) { mutableStateOf(false) }
    val latestTtsSpeed by rememberUpdatedState(settings.ttsSpeed)
    val latestTtsFollowPage by rememberUpdatedState(settings.ttsFollowPage)
    val raster = (book.format == BookFormat.IMAGES || book.format == BookFormat.PDF ||
        book.mode == LibraryMode.COMIC && book.format in setOf(BookFormat.EPUB, BookFormat.MOBI))
    val directScroll = !raster && settings.readingMode == ReadingMode.SCROLL
    val editable = !raster && !book.cloudOnly && book.mode == LibraryMode.NOVEL &&
        book.format in setOf(BookFormat.TXT, BookFormat.EPUB, BookFormat.MOBI)
    var chapterIndex by remember(book.id) { mutableIntStateOf(book.chapterIndex.coerceIn(0, (book.chapters.size - 1).coerceAtLeast(0))) }
    var pageIndex by remember(book.id) { mutableIntStateOf(book.pageIndex.coerceAtLeast(0)) }
    var characterOffset by remember(book.id) { mutableIntStateOf(book.characterOffset.coerceAtLeast(0)) }
    var modeSwitchAnchor by remember(book.id) { mutableStateOf<Triple<Int, Int, String?>?>(null) }
    var positionImagePath by remember(book.id) { mutableStateOf(book.positionImagePath) }
    var initialPositionPending by remember(book.id) { mutableStateOf(true) }
    var pendingScrollAnchor by remember(book.id) { mutableStateOf<Triple<Int, Int, Int>?>(null) }
    var chromeVisible by remember(book.id) { mutableStateOf(false) }
    var autoReading by remember(book.id) { mutableStateOf(false) }
    var autoPaused by remember(book.id) { mutableStateOf(false) }
    var autoControlsVisible by remember(book.id) { mutableStateOf(false) }
    var floatingActionsHeight by remember(book.id) { mutableIntStateOf(0) }
    var autoControlsHeight by remember(book.id) { mutableIntStateOf(0) }
    fun pauseAutoReading() { if (autoReading) autoPaused = true }
    var progressDraft by remember(book.id) { mutableStateOf<Float?>(null) }
    var seekPreviewPage by remember(book.id) { mutableStateOf<ReaderSeekPage?>(null) }
    var settledSeekLocation by remember(book.id) { mutableStateOf<ReaderScrollLocation?>(null) }
    LaunchedEffect(chromeVisible) { if (!chromeVisible) { progressDraft = null; seekPreviewPage = null; settledSeekLocation = null } }
    var returnPosition by remember(book.id) { mutableStateOf<ReaderReturnPosition?>(null) }
    var searchReturnPosition by remember(book.id) { mutableStateOf<ReaderReturnPosition?>(null) }
    var toolbarHeight by remember { mutableIntStateOf(0) }
    var speechBarHeight by remember { mutableIntStateOf(0) }
    var panel by remember(book.id) { mutableStateOf<ReaderPanel?>(if (resumeSearch != null) ReaderPanel.SEARCH else null) }
    var interfaceLayoutAnchor by remember(book.id) { mutableStateOf<Pair<Int, Int>?>(null) }
    var selectedPassage by remember(book.id) { mutableStateOf<ReaderSelectedPassage?>(null) }
    var dictionaryPassage by remember(book.id) { mutableStateOf<ReaderSelectedPassage?>(null) }
    var txtSelection by remember(book.id) { mutableStateOf<ReaderSelectedPassage?>(null) }
    var tappedNoteIds by remember(book.id) { mutableStateOf<List<String>>(emptyList()) }
    var tappedSourceFootnote by remember(book.id) { mutableStateOf<SourceFootnote?>(null) }
    var activeTextSelections by remember(book.id) { mutableStateOf<Set<Pair<Int, Int>>>(emptySet()) }
    var annotationAnchor by remember(book.id) { mutableStateOf(Rect.Zero) }
    var pointerAnchor by remember(book.id) { mutableStateOf<Rect?>(null) }
    var bodyCoordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    var noteTapHandled by remember(book.id) { mutableStateOf(false) }
    var selectionReset by remember(book.id) { mutableIntStateOf(0) }
    var holdPagingActive by remember(book.id) { mutableStateOf(false) }
    var paperDrag by remember(book.id) { mutableStateOf<ReaderPaperDrag?>(null) }
    var paperDragSettle by remember(book.id) { mutableStateOf<Job?>(null) }
    var paperDragDirection by remember(book.id) { mutableIntStateOf(0) }
    var editorKind by remember { mutableStateOf(AnnotationKind.NOTE) }
    var noteDraft by remember { mutableStateOf("") }
    var markColor by remember { mutableStateOf(ReaderMarkColors.first().second) }
    var underlineStyle by remember { mutableStateOf(UnderlineStyle.STRAIGHT) }
    var searchQuery by remember(book.id) { mutableStateOf(resumeSearch?.query.orEmpty()) }
    var highlightQuery by remember(book.id) { mutableStateOf("") }
    var annotationQuery by remember(book.id) { mutableStateOf("") }
    var annotationKind by remember(book.id) { mutableStateOf<AnnotationKind?>(null) }
    var viewport by remember { mutableStateOf(IntSize.Zero) }
    val pageViewport = readerPageViewport(viewport, dualPage, density)
    var textPages by remember(book.id) { mutableStateOf(List(book.chapters.size) { emptyList<ReaderTextPage>() }) }
    var paginatedChapters by remember(book.id) { mutableStateOf<Set<Int>>(emptySet()) }
    var lastPagePending by remember(book.id) { mutableStateOf(false) }
    var layoutImageHint by remember(book.id) { mutableStateOf<Int?>(null) }
    var speechSpeedDraft by remember(settings.ttsSpeed) { mutableFloatStateOf(settings.ttsSpeed) }
    val listState = rememberLazyListState()
    val scrolling by remember(sourceEbook) { derivedStateOf { if (sourceEbook) ebookViewport.scrolling else listState.isScrollInProgress } }
    val textLayouts = remember(chapterStore, book.id, importedBook.contentVersion, settings.fontSize, settings.fontPath, settings.fontName,
        settings.bold, settings.lineHeight, settings.letterSpacing, settings.paragraphSpacing, settings.paragraphIndent, chineseConverter, pageViewport, settings.readingMode,
        density, layoutDirection, settings.useSourceCss, settings.marginLeft, settings.marginRight, settings.marginTop,
        settings.marginBottom) { linkedMapOf<Pair<Int, Int>, ReaderTextLayout>() }
    val measurer = rememberTextMeasurer(cacheSize = 0)
    val layoutSpec = remember(settings.fontPath, settings.fontName, settings.fontSize, settings.bold,
        settings.lineHeight, settings.letterSpacing, settings.paragraphIndent, density, layoutDirection, pageViewport,
        settings.marginLeft, settings.marginRight, settings.marginTop, settings.marginBottom) {
        readerLayoutSpec(settings, density, layoutDirection, pageViewport, context)
    }
    val colors = MaterialTheme.colorScheme
    val palette = readerPalette(settings.background, settings.nightMode, colors, einkMode)
    val background = palette.background
    val inkPaper = useInkPaper(settings.background, LocalAppThemeStyle.current, einkMode)
    val backgroundPath = settings.backgroundImagePath.takeIf { settings.background == ReaderBackground.IMAGE && !einkMode }
    val backgroundImage by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, backgroundPath, inkPaper) {
        value = withContext(Dispatchers.IO) {
            if (inkPaper) android.graphics.BitmapFactory.decodeResource(context.resources, com.eyue.reader.R.raw.ink_morning)?.asImageBitmap()
            else backgroundPath?.let { path ->
                runCatching { BitmapLoader.decodeBounded(File(path), 1440, 2880, 2_000_000)?.asImageBitmap() }.getOrNull()
            }
        }
    }
    val foreground = palette.foreground
    val textColor = settings.fontColor?.let(::Color) ?: foreground
    val dialogueColor = settings.dialogueColor.takeIf { settings.dialogueColorEnabled }
    val muted = palette.secondary
    val textStyle = layoutSpec.textStyle.copy(color = textColor)
    val textWidth = layoutSpec.textWidth
    val textHeight = layoutSpec.textHeight
    fun layoutKey(mode: ReadingMode, spec: ReaderLayoutSpec): List<Any?> = listOf(importedBook.id,
        importedBook.contentVersion, importedBook.chapters, spec.textWidth, spec.textHeight, settings.fontSize,
        settings.lineHeight, settings.letterSpacing, settings.paragraphSpacing, settings.paragraphIndent, settings.fontPath, settings.fontName,
        settings.bold, density, layoutDirection, mode, settings.chineseConversion, chineseConverter, settings.useSourceCss,
        settings.marginLeft, settings.marginRight, settings.marginTop, settings.marginBottom, settings.verticalText)
    val currentLayoutKey = layoutKey(settings.readingMode, layoutSpec)
    val requestedDualPage = readerUseDualPage(tabletDualPage, requestedSettings.readingMode,
        LocalWindowInfo.current.containerSize, density)
    val requestedSpec = remember(layoutSpec, requestedDualPage, viewport) {
        if (requestedDualPage == dualPage) layoutSpec else readerLayoutSpec(requestedSettings, density, layoutDirection,
            readerPageViewport(viewport, requestedDualPage, density), context)
    }
    val requestedLayoutKey = layoutKey(requestedSettings.readingMode, requestedSpec)
    val chapter = book.chapters.getOrNull(chapterIndex)
    val publicationLocations = remember(importedBook.chapters, importedBook.publicationContents) {
        importedBook.publicationContents?.takeIf { it.isNotEmpty() }?.let { readerSearchLocationIndex(importedBook.chapters, it) }
    }
    val chapterTitle = publicationLocations?.label(chapterIndex, pageIndex)?.substringAfterLast(" / ")
        ?: chapter?.let { readerChapterTitle(it, pageIndex) }.orEmpty()
    val currentText = document?.text?.getOrNull(chapterIndex).orEmpty()
    val currentPages = textPages.getOrNull(chapterIndex).orEmpty()
    val scrollItemCounts = document?.scrollItemCounts
    val pageCounts = remember(sourceEbook, ebookPageCounts, raster, book.chapters, directScroll, scrollItemCounts, textPages) {
        if (sourceEbook) ebookPageCounts else if (raster) book.chapters.map { it.pages.size } else if (directScroll)
            scrollItemCounts?.takeIf { it.size == book.chapters.size } ?: List(book.chapters.size) { 1 }
            else textPages.map { it.size }
    }
    val chapterStarts = remember(pageCounts) { pageCounts.runningFold(0, Int::plus).dropLast(1) }
    val chapterPageCount = pageCounts.getOrNull(chapterIndex) ?: 0
    val totalPages = remember(pageCounts) { pageCounts.sum() }
    val seekLocation = if (!raster) progressDraft?.let { document?.scrollIndex?.location(it) } else null
    val seekRaster = if (raster) progressDraft?.let { readerRasterSeekLocation(pageCounts, it) } else null
    val seekChapter = seekLocation?.chapter ?: seekRaster?.chapter
    LaunchedEffect(sourceEbook, seekLocation) {
        seekPreviewPage = null
        settledSeekLocation = null
        if (!sourceEbook || seekLocation == null) return@LaunchedEffect
        // Loading a hidden WebView at pointer-frame rate contends with the live reader on large EPUBs.
        delay(650)
        settledSeekLocation = seekLocation
    }
    val seekPageLabel = when {
        seekRaster != null -> "本章 ${readerVisiblePageEnd(seekRaster.page, pageCounts[seekRaster.chapter], dualPage)} / ${pageCounts[seekRaster.chapter]} 页"
        seekLocation != null && sourceEbook -> if (settledSeekLocation == seekLocation)
            seekPreviewPage?.takeIf { it.location == seekLocation }
                ?.let { if (it.failed) "本章页码暂不可用" else "本章 ${it.page} / ${it.count} 页" } ?: "正在读取页码"
        else "松手跳转"
        seekLocation != null -> rememberReaderPageProgress(importedBook, settings, layoutSpec, seekLocation.chapter,
            seekLocation.offset, seekLocation.imageIndex, delayMillis = 120).label
        else -> ""
    }
    val visiblePageEnd = readerVisiblePageEnd(pageIndex, chapterPageCount, dualPage)
    val globalPage = chapterStarts.getOrElse(chapterIndex) { 0 } + visiblePageEnd
    val scrollPageProgress = if (directScroll && !sourceEbook) rememberReaderPageProgress(importedBook, settings, layoutSpec,
        chapterIndex, characterOffset, currentPages.getOrNull(pageIndex)?.imageIndex?.takeIf { it >= 0 }) else null
    val atScrollEnd by remember(directScroll, totalPages, listState) { derivedStateOf {
        directScroll && document?.readyChapters?.contains(book.chapters.lastIndex) == true && totalPages > 0 && listState.layoutInfo.totalItemsCount == totalPages &&
            listState.layoutInfo.visibleItemsInfo.isNotEmpty() && !listState.canScrollForward
    } }
    val atPagedEnd = !raster && !directScroll && chapterIndex == book.chapters.lastIndex &&
        chapterIndex in paginatedChapters && chapterPageCount > 0 && visiblePageEnd == chapterPageCount
    val ebookAtEnd = sourceEbook && ebookViewport.ready && chapterIndex == book.chapters.lastIndex &&
        ebookViewport.atEnd
    val progress = if (ebookAtEnd || atScrollEnd || atPagedEnd) 1f else if (!raster) document?.scrollIndex?.progress(chapterIndex, characterOffset,
        currentPages.getOrNull(pageIndex)?.imageIndex?.takeIf { it >= 0 }) ?: book.progress
        else if (totalPages > 0) (globalPage.toFloat() / totalPages).coerceIn(0f, 1f) else book.progress
    val currentPageRange = if (sourceEbook && ebookViewport.ready) ReaderTextPage(ebookViewport.offset, ebookViewport.endOffset)
        else currentPages.getOrNull(pageIndex)
    val currentBookmarks = annotations.filter { item ->
        item.bookId == book.id && item.chapterIndex == chapterIndex && item.kind == AnnotationKind.BOOKMARK &&
            if (sourceEbook) ebookViewport.ready && if (item.imagePath != null) item.imagePath in ebookViewport.visibleImagePaths
                else item.characterOffset >= ebookViewport.offset && (item.characterOffset < ebookViewport.endOffset ||
                    item.characterOffset == ebookViewport.endOffset && ebookViewport.endOffset == currentText.length)
            else if (raster) item.pageIndex == pageIndex else currentPageRange?.let {
                if (it.imageIndex >= 0) book.chapters[chapterIndex].inlineImages.getOrNull(it.imageIndex)?.path?.let { path ->
                    item.imagePath == path && item.characterOffset == it.start &&
                        (book.chapters[chapterIndex].inlineImages.count { image -> image.offset == it.start && image.path == path } <= 1 || item.pageIndex == pageIndex)
                } == true
                else item.imagePath == null && item.characterOffset >= it.start && (item.characterOffset < it.end ||
                    (pageIndex == currentPages.lastIndex && item.characterOffset == it.end))
            } == true
    }
    val requestedSpread = ReaderPageLocation(chapterIndex, readerSpreadStart(pageIndex, dualPage))
    val pagedImages = rememberReaderPagedImages(book, textPages, requestedSpread, pageCounts,
        dualPage, raster, !sourceEbook && settings.readingMode != ReadingMode.SCROLL, textWidth, settings.pdfCrop)
    val partCount = pagedImages.sources.maxOfOrNull { source ->
        pagedImages.bitmaps[source]?.getOrNull()?.let { bitmap ->
            imageParts(bitmap.width, bitmap.height, textWidth, textHeight, settings.pdfCrop.fitWidth)
        } ?: 1
    } ?: 1
    var enterLastPart by remember(book.id) { mutableStateOf<ReaderPageLocation?>(null) }
    var partIndex by remember(requestedSpread, settings.pdfCrop, viewport, settings.readingMode) {
        mutableIntStateOf(if (enterLastPart == requestedSpread) Int.MAX_VALUE else 0)
    }
    val part = partIndex.coerceIn(0, partCount - 1)
    LaunchedEffect(requestedSpread) { enterLastPart = null }
    val landscapePanel = LocalWindowInfo.current.containerSize.run { width > height }
    val windowHeight = LocalWindowInfo.current.containerSize.height
    val halfScreen = with(density) { windowHeight.toDp() / 2f }

    fun publishChapter(index: Int, loaded: ReaderLoadedChapter, owner: ReaderChapterStore = chapterStore) {
        if (latestChapterStore !== owner || index !in (chapterIndex - 1)..(chapterIndex + 1)) return
        val current = document ?: return
        if (index !in current.text.indices || index !in current.chapters.indices) return
        document = readerRetainChapterWindow(current.copy(text = current.text.toMutableList().apply { this[index] = loaded.text },
            sourceStyles = current.sourceStyles.toMutableList().apply { this[index] = loaded.styles },
            scrollBlocks = current.scrollBlocks.toMutableList().apply { this[index] = loaded.blocks },
            chapters = current.chapters.toMutableList().apply { this[index] = loaded.chapter },
            readyChapters = current.readyChapters + index,
            scrollItemCounts = (current.scrollItemCounts.takeIf { it.size == current.text.size }
                ?: List(current.text.size) { 1 }).toMutableList().apply { this[index] = loaded.blocks.size.coerceAtLeast(1) }),
            chapterIndex, importedBook.chapters)
    }

    fun publishEbookText(index: Int, text: String, chapter: Chapter, owner: ReaderChapterStore) {
        if (latestChapterStore !== owner || index !in (chapterIndex - 1)..(chapterIndex + 1)) return
        val current = document ?: return
        if (index in indexedLengths.indices) indexedLengths = indexedLengths.toMutableList().apply { this[index] = text.length }
        document = readerRetainChapterWindow(current.copy(
            text = current.text.toMutableList().apply { this[index] = text },
            chapters = current.chapters.toMutableList().apply { this[index] = chapter },
            scrollIndex = ReaderScrollIndex(indexedLengths, current.chapters.map { it.inlineImages }, emptyList()),
            readyChapters = current.readyChapters + index),
            chapterIndex, importedBook.chapters)
    }

    fun pauseSpeech() { speechSession.pause(speech); speechSyncPending = false; pendingSpeechLocation = null; speechOwnsPosition = false }
    fun stopSpeech() {
        speechSession.stop(speech)
        speechSyncPending = false; pendingSpeechLocation = null; speechOwnsPosition = false
        spokenLocation = null; speechDetached = false; followPagePrompt = false; promptOnReturn = false
    }
    fun dismissAnnotationBubble() {
        dictionaryPassage = null
        if (selectedPassage != null || tappedNoteIds.isNotEmpty() || tappedSourceFootnote != null || activeTextSelections.isNotEmpty()) {
            selectedPassage = null; tappedNoteIds = emptyList(); tappedSourceFootnote = null; activeTextSelections = emptySet(); selectionReset++
        }
    }
    fun translatePassage(passage: ReaderSelectedPassage) {
        if (!launchSelectedReaderTranslator(context, passage.quote)) {
            dictionaryPassage = passage.copy(anchor = passage.anchor ?: pointerAnchor)
        }
    }
    fun textSelectionChanged(sourceChapter: Int, sourcePage: Int, active: Boolean) {
        val key = sourceChapter to sourcePage
        activeTextSelections = if (active) activeTextSelections + key else activeTextSelections - key
    }
    fun speechPageMoved() {
        modeSwitchAnchor = null
        dismissAnnotationBubble()
        searchReturnPosition = null
        manualNavigationVersion++
        pendingSpeechLocation = null
        speechOwnsPosition = false
        if (!speechSession.active) return
        if (!latestTtsFollowPage) {
            speechDetached = true
            promptOnReturn = false
            followPagePrompt = true
        } else if (speech.playing.value || speechSession.preparation?.isActive == true || mediaAudio.pending != null) {
            speechSyncPending = true
            // Replace a start that has not produced audio yet. Keep the playing queue alive while moving.
            if (!speech.playing.value) speechSession.pause(speech)
        }
    }

    fun locatePage(chapterNumber: Int, offset: Int, imagePath: String? = null, imageIndexHint: Int? = null, pageHint: Int = 0): Int {
        if (sourceEbook) return if (chapterNumber == chapterIndex && ebookViewport.ready &&
            offset in ebookViewport.offset..ebookViewport.endOffset) ebookViewport.pageIndex else pageHint.coerceAtLeast(0)
        val pages = textPages.getOrNull(chapterNumber).orEmpty()
        if (imagePath != null) {
            val matches = pages.indices.filter { index -> pages[index].imageIndex >= 0 &&
                book.chapters.getOrNull(chapterNumber)?.inlineImages?.getOrNull(pages[index].imageIndex)?.path == imagePath }
            val atOffset = matches.filter { pages[it].start == offset }
            atOffset.firstOrNull { pages[it].imageIndex == imageIndexHint }?.let { return it }
            atOffset.firstOrNull { it == pageHint }?.let { return it }
            (atOffset.firstOrNull() ?: matches.firstOrNull())?.let { return it }
        }
        return pages.indexOfLast { it.imageIndex < 0 && it.start <= offset }.coerceAtLeast(0)
    }

    fun jump(chapterNumber: Int, pageNumber: Int = 0, offset: Int = 0, imagePath: String? = null, imageIndexHint: Int? = null,
             fromSpeech: Boolean = false, lastPage: Boolean = false) {
        if (!fromSpeech) { highlightQuery = ""; speechPageMoved() }
        lastPagePending = false
        pendingScrollAnchor = null
        initialPositionPending = false
        chapterIndex = chapterNumber.coerceIn(0, (book.chapters.size - 1).coerceAtLeast(0))
        if (sourceEbook) {
            ebookNavigationChapter = chapterIndex
            manualDrag = false
            characterOffset = offset.coerceAtLeast(0)
            positionImagePath = imagePath
            pageIndex = pageNumber.coerceAtLeast(0)
            ebookViewport = EbookViewportState()
            layoutState.requestRestore()
            ebookController.navigate(characterOffset, imagePath, lastPage = lastPage, expectedChapterIndex = chapterIndex)
            return
        }
        val needsPreparation = !raster && (document?.readyChapters?.contains(chapterIndex) != true || !directScroll && chapterIndex !in paginatedChapters)
        characterOffset = offset.coerceAtLeast(0)
        positionImagePath = imagePath
        pageIndex = if (raster) pageNumber.coerceIn(0, (pageCounts.getOrNull(chapterIndex)?.minus(1) ?: 0).coerceAtLeast(0))
            else locatePage(chapterIndex, characterOffset, imagePath, imageIndexHint, pageNumber)
        layoutState.requestRestore(needsPreparation)
    }
    fun jumpPage(chapterNumber: Int, pageNumber: Int) {
        val page = textPages.getOrNull(chapterNumber)?.getOrNull(pageNumber)
        val imagePath = page?.imageIndex?.takeIf { it >= 0 }?.let { book.chapters[chapterNumber].inlineImages[it].path }
        jump(chapterNumber, pageNumber, page?.start ?: 0, imagePath, page?.imageIndex)
    }
    LaunchedEffect(sourceEbook, ebookNavigationChapter, layoutState.restoreRequest, layoutState.phase) {
        val target = ebookNavigationChapter
        if (!sourceEbook || target == null || layoutState.phase != ReaderLayoutPhase.RESTORING) return@LaunchedEffect
        val generation = layoutState.generation
        val request = layoutState.restoreRequest
        delay(1_000)
        if (ebookNavigationChapter == target && layoutState.phase == ReaderLayoutPhase.RESTORING &&
            layoutState.generation == generation && layoutState.restoreRequest == request) {
            ebookNavigationChapter = null
            layoutState.restored(generation, request)
            scope.launch { snackbar.showSnackbar("跳转超时，已恢复阅读操作") }
        }
    }
    fun jumpChapter(direction: Int) {
        val target = chapterIndex + direction
        if (target in book.chapters.indices && !layoutState.preparing && !layoutState.restoring) jumpPage(target, 0)
    }
    fun rememberLayout(sourceChapter: Int, sourcePage: Int, layout: TextLayoutResult, sourceDocument: ReaderDocument?,
                       sourcePages: List<List<ReaderTextPage>>, generation: Int, owner: ReaderChapterStore) {
        if (generation != layoutState.generation || latestChapterStore !== owner) return
        val source = sourceDocument?.text?.getOrNull(sourceChapter).orEmpty()
        val page = sourcePages.getOrNull(sourceChapter)?.getOrNull(sourcePage) ?: return
        val offsets = readerParagraphText(AnnotatedString(readerPageText(source, page)), textStyle, settings.paragraphSpacing, chineseConverter, source, page.start).offsetMapping
        textLayouts[sourceChapter to sourcePage] = ReaderTextLayout(layout, offsets)
        if (textLayouts.size > 16) textLayouts.remove(textLayouts.keys.first())
    }
    fun syncScrollPosition(index: Int, scrollOffset: Int) {
        if (sourceEbook) return
        if (totalPages == 0) return
        // Loading preceding chapters changes item counts before the list has remeasured.
        // Its visible key still identifies the chapter/block actually on screen.
        val visibleKey = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == index }?.key as? String ?: return
        val parts = visibleKey.split(':', limit = 2)
        val visibleChapter = parts.getOrNull(0)?.toIntOrNull()?.takeIf { it in book.chapters.indices } ?: return
        val visiblePage = parts.getOrNull(1)?.toIntOrNull() ?: return
        val previousPage = pageIndex
        val previousChapter = chapterIndex
        chapterIndex = visibleChapter
        pageIndex = visiblePage.coerceIn(0, (pageCounts[chapterIndex] - 1).coerceAtLeast(0))
        characterOffset = if (raster) { if (previousPage == pageIndex) characterOffset else 0 } else {
            val page = textPages.getOrNull(chapterIndex)?.getOrNull(pageIndex)
            if (page == null) pendingScrollAnchor = Triple(chapterIndex, pageIndex, scrollOffset)
            positionImagePath = page?.imageIndex?.takeIf { it >= 0 }?.let { book.chapters[chapterIndex].inlineImages[it].path }
            val text = document?.text?.getOrNull(chapterIndex).orEmpty()
            val measured = textLayouts[chapterIndex to pageIndex] ?: page?.takeIf { it.imageIndex < 0 }?.let {
                val rendered = readerParagraphText(document?.sourceStyles?.getOrNull(chapterIndex)?.apply(text, it.start, it.end, textStyle)
                    ?: AnnotatedString(readerPageText(text, it)), textStyle, settings.paragraphSpacing, chineseConverter, text, it.start)
                ReaderTextLayout(measurer.measure(rendered.text, style = textStyle, constraints = Constraints(maxWidth = textWidth)), rendered.offsetMapping).also { measured ->
                    textLayouts[chapterIndex to pageIndex] = measured
                    if (textLayouts.size > 16) textLayouts.remove(textLayouts.keys.first())
                }
            }
            ((page?.start ?: 0) + (measured?.let { it.offsets.transformedToOriginal(it.result.getOffsetForPosition(Offset(0f, scrollOffset.toFloat()))) } ?: 0)).coerceAtMost(page?.end ?: 0)
        }
        if (raster) { positionImagePath = null; if (previousChapter != chapterIndex) characterOffset = 0 }
    }
    val latestSyncScrollPosition by rememberUpdatedState { syncScrollPosition(listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset) }
    fun seekGlobal(page: Int) {
        if (totalPages == 0) return
        var remainder = page.coerceIn(0, totalPages - 1)
        for (index in pageCounts.indices) {
            if (remainder < pageCounts[index]) {
                jumpPage(index, remainder)
                return
            }
            remainder -= pageCounts[index]
        }
    }
    fun seekProgress(fraction: Float) {
        val previousImage = textPages.getOrNull(chapterIndex)?.getOrNull(pageIndex)?.imageIndex?.takeIf { it >= 0 }
        val previousGlobal = chapterStarts.getOrElse(chapterIndex) { 0 } + pageIndex
        fun rememberReturn(forward: Boolean) {
            // Slider callbacks can run again before Compose has rebuilt derived labels/progress.
            val title = publicationLocations?.label(chapterIndex, pageIndex)?.substringAfterLast(" / ")
                ?: book.chapters.getOrNull(chapterIndex)?.let { readerChapterTitle(it, pageIndex) }.orEmpty()
            val previousProgress = if (raster) if (totalPages > 0) (chapterStarts.getOrElse(chapterIndex) { 0 } +
                readerVisiblePageEnd(pageIndex, pageCounts.getOrElse(chapterIndex) { 0 }, dualPage)).toFloat() / totalPages else 0f
                else document?.scrollIndex?.progress(chapterIndex, characterOffset, previousImage) ?: progress
            returnPosition = ReaderReturnPosition(chapterIndex, pageIndex, characterOffset, positionImagePath,
                previousImage, title, previousProgress, forward)
        }
        if (raster) {
            if (totalPages == 0) return
            val target = (fraction * (totalPages - 1)).roundToInt()
            if (target == previousGlobal) return
            rememberReturn(target < previousGlobal)
            seekGlobal(target)
        } else {
            val target = document?.scrollIndex?.location(fraction) ?: return
            if (target.chapter == chapterIndex && target.offset == characterOffset && target.imageIndex == previousImage) return
            val forward = when {
                target.chapter != chapterIndex -> target.chapter < chapterIndex
                target.offset != characterOffset -> target.offset < characterOffset
                else -> (target.imageIndex ?: Int.MAX_VALUE) < (previousImage ?: Int.MAX_VALUE)
            }
            rememberReturn(forward)
            val imagePath = target.imagePath
            jump(target.chapter, offset = target.offset, imagePath = imagePath, imageIndexHint = target.imageIndex)
        }
    }
    fun move(direction: Int, preserveToolbar: Boolean = false) {
        if (ebookImageViewerOpen || imagePreview != null) return
        com.eyue.reader.data.ImportWorkPriority.interaction()
        if (book.chapters.isEmpty() || document == null || layoutState.preparing || layoutState.restoring) return
        highlightQuery = ""
        speechPageMoved()
        if (!preserveToolbar) chromeVisible = false
        if (sourceEbook) {
            ebookController.move(direction, expectedChapterIndex = chapterIndex)
            return
        }
        if (settings.readingMode == ReadingMode.SCROLL &&
            (direction > 0 && listState.canScrollForward || direction < 0 && listState.canScrollBackward)) {
            speechMoveCount++
            scope.launch {
                try {
                    if (einkMode) listState.scrollBy(viewport.height * 0.82f * direction)
                    else listState.animateScrollBy(viewport.height * 0.82f * direction)
                }
                finally { speechMoveCount-- }
            }
            return
        }
        if (pagedImages.sources.isNotEmpty() && !pagedImages.isReady(requestedSpread)) return
        if (part + direction in 0 until partCount) {
            partIndex = part + direction
            return
        }
        val adjacent = readerAdjacentPage(chapterIndex, pageIndex, pageCounts, direction, dualPage)
        enterLastPart = adjacent?.takeIf { direction < 0 }
        when {
            adjacent != null && adjacent.chapter == chapterIndex -> jumpPage(adjacent.chapter, adjacent.page)
            adjacent != null && direction > 0 -> jumpPage(adjacent.chapter, adjacent.page)
            adjacent != null -> {
                val previous = chapterIndex - 1
                val needsLastPage = !raster && !directScroll && previous !in paginatedChapters
                jumpPage(previous, adjacent.page)
                lastPagePending = needsLastPage
            }
            else -> if (!holdPagingActive) scope.launch { snackbar.showSnackbar(if (direction > 0) "已到全书末尾" else "已到全书开头") }
        }
    }
    fun openPanel(value: ReaderPanel) {
        pauseAutoReading()
        dismissAnnotationBubble()
        if (value == ReaderPanel.CONTENTS) scope.launch { listState.stopScroll() }
        if (value == ReaderPanel.INTERFACE) interfaceLayoutAnchor = chapterIndex to characterOffset
        panel = value; chromeVisible = false
    }
    fun tapPage() {
        if (panel == ReaderPanel.INTERFACE || panel == ReaderPanel.SETTINGS) { panel = null; chromeVisible = false }
        else chromeVisible = !chromeVisible
    }
    fun tapPageAt(x: Float, y: Float) {
        if (autoReading) { tapPage(); return }
        pauseAutoReading()
        val direction = readerTapPageDirection(settings.tapPaging, x, y)
        if (panel != null || chromeVisible || direction == 0) tapPage() else move(direction)
    }
    fun toggleBookmark() {
        if (currentBookmarks.isNotEmpty()) {
            currentBookmarks.forEach { onDeleteAnnotation(it.id) }
            scope.launch { snackbar.showSnackbar("已移除本页书签") }
        } else {
            val text = if (raster) document?.pageText?.getOrNull(chapterIndex)?.getOrNull(pageIndex).orEmpty() else currentText
            val offset = characterOffset.coerceIn(0, text.length)
            onAddAnnotation(Annotation(bookId = book.id, chapterIndex = chapterIndex, pageIndex = pageIndex,
                characterOffset = characterOffset, quote = if (positionImagePath != null) "正文插图" else text.substring(offset, minOf(text.length, offset + 180)),
                kind = AnnotationKind.BOOKMARK, imagePath = positionImagePath))
            scope.launch { snackbar.showSnackbar("已添加书签") }
        }
    }
    fun openSelection(selection: ReaderSelectedPassage, kind: AnnotationKind) {
        tappedNoteIds = emptyList()
        tappedSourceFootnote = null
        selectedPassage = selection.copy(anchor = selection.anchor ?: pointerAnchor)
        editorKind = kind
        noteDraft = ""
        markColor = ReaderMarkColors.first().second
        underlineStyle = UnderlineStyle.STRAIGHT
        chromeVisible = false
    }
    fun openTxtEditor(selection: ReaderSelectedPassage) {
        pauseSpeech()
        selectedPassage = null
        tappedNoteIds = emptyList()
        tappedSourceFootnote = null
        selectionReset++
        txtSelection = selection
        panel = null
        chromeVisible = false
    }
    fun showNotes(notes: List<Annotation>, anchor: Rect?): Boolean {
        if (notes.isEmpty()) return false
        selectionReset++
        selectedPassage = null
        tappedSourceFootnote = null
        annotationAnchor = anchor ?: pointerAnchor ?: Rect(view.width / 2f, view.height / 2f, view.width / 2f + 1, view.height / 2f + 1)
        tappedNoteIds = notes.map { it.id }
        chromeVisible = false
        return true
    }
    fun tapText(sourceChapter: Int, offset: Int, anchor: Rect) {
        val footnote = readerSourceFootnoteAt(document?.chapters?.getOrNull(sourceChapter)?.sourceFootnotes.orEmpty(), offset)
        if (footnote != null) {
            selectedPassage = null; tappedNoteIds = emptyList(); selectionReset++
            annotationAnchor = anchor; tappedSourceFootnote = footnote; noteTapHandled = true
            return
        }
        val sourceText = document?.text?.getOrNull(sourceChapter).orEmpty()
        if (showNotes(readerTextAnnotations(sourceText, annotations, book.id, sourceChapter, offset), anchor)) noteTapHandled = true
    }
    fun tapImage(sourceChapter: Int, sourcePage: Int, sourceOffset: Int = 0, imagePath: String? = null,
                 x: Float = .5f, y: Float = .5f) {
        val footnote = imagePath?.let { readerSourceFootnoteAt(document?.chapters?.getOrNull(sourceChapter)?.sourceFootnotes.orEmpty(), sourceOffset, it) }
        if (footnote != null) {
            selectedPassage = null; tappedNoteIds = emptyList(); selectionReset++
            annotationAnchor = pointerAnchor ?: Rect(view.width / 2f, view.height / 2f, view.width / 2f + 1, view.height / 2f + 1)
            tappedSourceFootnote = footnote; noteTapHandled = true
            return
        }
        val notes = annotations.filter { item -> item.bookId == book.id && item.chapterIndex == sourceChapter &&
            item.kind != AnnotationKind.BOOKMARK && (item.kind != AnnotationKind.NOTE || item.note.isNotBlank()) &&
            if (imagePath == null) item.imagePath == null && item.pageIndex == sourcePage
            else item.imagePath == imagePath && item.characterOffset == sourceOffset }
        if (showNotes(notes, pointerAnchor)) noteTapHandled = true else tapPageAt(x, y)
    }
    fun previewImage(preview: ReaderImagePreview) {
        if (imagePreview == null) {
            pauseAutoReading()
            dismissAnnotationBubble()
        }
        imagePreview = preview
    }
    fun imageSelection(sourceChapter: Int, sourcePage: Int) {
        val text = document?.pageText?.getOrNull(sourceChapter)?.getOrNull(sourcePage).orEmpty()
        openSelection(ReaderSelectedPassage(sourceChapter, sourcePage, 0, text.length, text.take(180), raster = true), AnnotationKind.NOTE)
    }
    fun inlineImageSelection(sourceChapter: Int, sourcePage: Int, page: ReaderTextPage) {
        val image = book.chapters[sourceChapter].inlineImages[page.imageIndex]
        openSelection(ReaderSelectedPassage(sourceChapter, sourcePage, page.start, page.end,
            "正文插图", raster = true, imagePath = image.path), AnnotationKind.NOTE)
    }
    fun followSpeech(segment: ReaderSpeechSegment, offset: Int) {
        spokenLocation = segment to offset
        if (speechDetached || speechSyncPending || manualDrag || ebookImageViewerOpen || imagePreview != null) return
        val loadedDocument = document ?: return
        speechOwnsPosition = speech.playing.value
        if (selectedPassage != null || tappedNoteIds.isNotEmpty() || tappedSourceFootnote != null || activeTextSelections.isNotEmpty()) {
            pendingSpeechLocation = segment to offset
            return
        }
        if (!readerForeground || layoutState.preparing || settings.readingMode == ReadingMode.SCROLL && layoutState.restoring) {
            pendingSpeechLocation = segment to offset
            return
        }
        pendingSpeechLocation = null
        val targetChapter = segment.chapter.coerceIn(0, book.chapters.lastIndex)
        if (sourceEbook) {
            if (targetChapter != chapterIndex) {
                jump(targetChapter, offset = offset, fromSpeech = true)
            } else if (!ebookViewport.ready) {
                pendingSpeechLocation = segment to offset
            } else {
                characterOffset = offset.coerceAtLeast(0)
                positionImagePath = null
                if (offset !in ebookViewport.offset until ebookViewport.endOffset)
                    ebookController.navigate(offset, ensureVisible = true, expectedChapterIndex = targetChapter)
            }
            return
        }
        if (!raster && (targetChapter !in loadedDocument.readyChapters || !directScroll && targetChapter !in paginatedChapters)) {
            pendingSpeechLocation = segment to offset
            chapterIndex = targetChapter
            characterOffset = offset
            layoutState.requestRestore(needsPreparation = true)
            return
        }
        val targetText = if (raster) document?.pageText?.getOrNull(targetChapter)?.getOrNull(segment.page).orEmpty()
            else document?.text?.getOrNull(targetChapter).orEmpty()
        val targetOffset = offset.coerceIn(0, targetText.length)
        val targetPage = if (raster) segment.page else locatePage(targetChapter, targetOffset)
        characterOffset = targetOffset
        positionImagePath = null
        if (settings.readingMode != ReadingMode.SCROLL) {
            chapterIndex = targetChapter
            pageIndex = targetPage
            return
        }
        val globalIndex = (chapterStarts.getOrNull(targetChapter) ?: 0) + targetPage
        val visible = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == globalIndex }
        val layout = textLayouts[targetChapter to targetPage]
        val lineVisible = if (raster) visible != null else if (visible != null && layout != null) {
            val start = textPages.getOrNull(targetChapter)?.getOrNull(targetPage)?.start ?: 0
            val local = layout.offsets.originalToTransformed((targetOffset - start).coerceIn(0,
                layout.offsets.transformedToOriginal(layout.result.layoutInput.text.length)))
            val line = layout.result.getLineForOffset(local)
            visible.offset + layout.result.getLineTop(line) >= listState.layoutInfo.viewportStartOffset &&
                visible.offset + layout.result.getLineBottom(line) <= listState.layoutInfo.viewportEndOffset -
                    (speechBarHeight + floatingActionsHeight) - if (chromeVisible) toolbarHeight else with(density) { 36.dp.roundToPx() }
        } else false
        chapterIndex = targetChapter
        pageIndex = targetPage
        if (!lineVisible) jump(targetChapter, targetPage, targetOffset, fromSpeech = true)
    }
    val latestFollowSpeech by rememberUpdatedState<(ReaderSpeechSegment, Int) -> Unit>({ segment, offset -> followSpeech(segment, offset) })
    fun spokenRange(sourceChapter: Int): IntRange? = if (speaking && spokenLocation?.first?.chapter == sourceChapter)
        readerSpeechParagraph(document?.text?.getOrNull(sourceChapter)?.takeIf { it.isNotEmpty() }
            ?: spokenLocation?.first?.roleContext.orEmpty(), spokenLocation?.second ?: 0) else null
    fun pdfSpeechOffset(sourceChapter: Int, sourcePage: Int): Int? = spokenLocation?.takeIf {
        speaking && it.first.chapter == sourceChapter && it.first.page == sourcePage
    }?.second
    fun claimSpeechPosition() {
        speechOwnsPosition = speech.playing.value && !speechDetached && !speechSyncPending && !manualDrag
    }
    fun startSpeechAt(startChapter: Int, startPage: Int, startOffset: Int, keepPage: Boolean = false) {
        autoReading = false
        speechSyncPending = false
        speechNavigationVersion = manualNavigationVersion
        pendingSpeechLocation = null
        speechDetached = keepPage
        followPagePrompt = false
        promptOnReturn = false
        speechOwnsPosition = false
        val pages = textPages
        val mode = if (sourceEbook) ReadingMode.SCROLL else settings.readingMode
        val owner = chapterStore
        val rasterTexts = document?.pageText.orEmpty()
        speechSession.start(speech, { latestTtsSpeed },
            onStarted = ::claimSpeechPosition,
            onLocation = { segment, offset -> if (speech.playing.value) latestFollowSpeech(segment, offset) }) {
            documentReadError?.let { error(it) }
            readerSpeechSource(importedBook, owner, raster, rasterTexts, pages, mode, speech.usesChapterSegments,
                startChapter, startPage, startOffset)
        }
    }
    fun startSpeech() {
        if (!sourceEbook && settings.readingMode == ReadingMode.SCROLL && !layoutState.restoring && !layoutState.preparing) latestSyncScrollPosition()
        startSpeechAt(chapterIndex, pageIndex, characterOffset)
    }
    fun canResumeSpokenNode(): Boolean {
        val (segment, offset) = spokenLocation ?: return false
        if (sourceEbook) return segment.chapter == chapterIndex && ebookViewport.ready &&
            offset in ebookViewport.offset until ebookViewport.endOffset
        if (raster) return readerPageIsVisible(segment.chapter, segment.page, chapterIndex, pageIndex, dualPage)
        val spokenPage = locatePage(segment.chapter, offset)
        if (settings.readingMode != ReadingMode.SCROLL)
            return readerPageIsVisible(segment.chapter, spokenPage, chapterIndex, pageIndex, dualPage)
        val globalIndex = (chapterStarts.getOrNull(segment.chapter) ?: return false) + spokenPage
        val visible = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == globalIndex } ?: return false
        val layout = textLayouts[segment.chapter to spokenPage] ?: return false
        val start = textPages.getOrNull(segment.chapter)?.getOrNull(spokenPage)?.start ?: return false
        val local = layout.offsets.originalToTransformed((offset - start).coerceIn(0,
            layout.offsets.transformedToOriginal(layout.result.layoutInput.text.length)))
        val line = layout.result.getLineForOffset(local)
        return visible.offset + layout.result.getLineTop(line) >= listState.layoutInfo.viewportStartOffset &&
            visible.offset + layout.result.getLineBottom(line) <= listState.layoutInfo.viewportEndOffset -
                (speechBarHeight + floatingActionsHeight) - if (chromeVisible) toolbarHeight else with(density) { 36.dp.roundToPx() }
    }
    fun resumeSpeech() {
        // A user-paused queue stays paused during navigation, but sync resumes from the new page.
        if (latestTtsFollowPage && speechNavigationVersion != manualNavigationVersion) {
            if (!sourceEbook && settings.readingMode == ReadingMode.SCROLL && !layoutState.restoring && !layoutState.preparing) latestSyncScrollPosition()
            if (!canResumeSpokenNode()) { startSpeech(); return }
            val (segment, offset) = requireNotNull(spokenLocation)
            val text = if (raster) document?.pageText?.getOrNull(segment.chapter)?.getOrNull(segment.page).orEmpty()
                else document?.text?.getOrNull(segment.chapter)?.takeIf { it.isNotEmpty() }
                    ?: segment.roleContext.orEmpty()
            val sentenceStart = readerSpeechSentenceStart(text, offset)
            startSpeechAt(segment.chapter, if (raster) segment.page else locatePage(segment.chapter, sentenceStart), sentenceStart)
            return
        }
        mediaAudio.play {
            if (speech.resume()) {
                claimSpeechPosition()
                mediaAudio.update(true, true, latestTtsSpeed)
                spokenLocation?.let { latestFollowSpeech(it.first, it.second) }
            }
            else {
                val location = spokenLocation
                if (location == null) startSpeech() else startSpeechAt(location.first.chapter,
                    if (raster) location.first.page else locatePage(location.first.chapter, location.second),
                    location.second, keepPage = speechDetached)
            }
        }
    }
    fun stepSpeech(direction: Int) {
        val location = spokenLocation
        var targetChapter = location?.first?.chapter ?: chapterIndex
        var targetPage = location?.first?.page ?: pageIndex
        val point = location?.second ?: characterOffset
        pauseSpeech()
        speechSyncPending = false
        speechNavigationVersion = manualNavigationVersion
        pendingSpeechLocation = null
        followPagePrompt = false
        val owner = chapterStore
        val pages = textPages
        val mode = if (sourceEbook) ReadingMode.SCROLL else settings.readingMode
        val rasterTexts = document?.pageText.orEmpty()
        speechSession.start(speech, { latestTtsSpeed },
            onStarted = ::claimSpeechPosition,
            onLocation = { segment, offset -> if (speech.playing.value) latestFollowSpeech(segment, offset) }) {
            suspend fun read(chapter: Int, page: Int): String = if (raster)
                owner.readPageText(chapter, page) else owner.readText(chapter)
            val text = read(targetChapter, targetPage)
            var targetOffset = readerSpeechStep(text, point, direction)
            if (direction > 0 && targetOffset >= text.length) {
                if (raster && targetPage + 1 < book.chapters[targetChapter].pages.size) targetPage++
                else if (targetChapter < book.chapters.lastIndex) { targetChapter++; targetPage = 0 }
                else return@start null
                targetOffset = 0
            } else if (direction < 0 && targetOffset == 0 && point <= 1 && (targetChapter > 0 || raster && targetPage > 0)) {
                if (raster && targetPage > 0) targetPage-- else { targetChapter--; targetPage = if (raster) book.chapters[targetChapter].pages.lastIndex else 0 }
                val previous = read(targetChapter, targetPage)
                targetOffset = readerSpeechParagraph(previous, previous.lastIndex)?.first ?: 0
            }
            currentCoroutineContext().ensureActive()
            readerSpeechSource(importedBook, owner, raster, rasterTexts, pages, mode, speech.usesChapterSegments,
                targetChapter, if (raster) targetPage else locatePage(targetChapter, targetOffset), targetOffset)
        }
    }
    val latestStartSpeech by rememberUpdatedState<() -> Unit>({ resumeSpeech() })
    fun toggleSpeech() {
        if (speechSession.active) { if (speech.playing.value) pauseSpeech() else resumeSpeech() } else startSpeech()
    }

    SideEffect {
        mediaAudio.onPause = ::pauseSpeech
        mediaAudio.onPlay = ::resumeSpeech
        mediaAudio.onStop = ::stopSpeech
        mediaAudio.onError = { message -> scope.launch { snackbar.showSnackbar(message) } }
        mediaAudio.update(speaking, speechSession.active, settings.ttsSpeed)
    }
    DisposableEffect(speech, mediaAudio) { onDispose {
        speechSession.detach(speech)
        speechOwnsPosition = false
    } }
    DisposableEffect(mediaAudio) { onDispose { mediaAudio.stop() } }
    LaunchedEffect(speech) {
        if (speechSession.restartForEngine) {
            speechSession.restartForEngine = false
            if (speechSession.active) {
                val location = spokenLocation
                if (location == null) startSpeech() else startSpeechAt(location.first.chapter,
                    if (raster) location.first.page else locatePage(location.first.chapter, location.second),
                    location.second, keepPage = speechDetached)
            }
        }
    }
    DisposableEffect(lifecycleOwner, ebookController) {
        val observer = LifecycleEventObserver { _, event ->
            readerForeground = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_RESUME)
                ebookController.foreground(readerForeground)
            if (event == Lifecycle.Event.ON_RESUME && speechSession.active && speechDetached && !latestTtsFollowPage) {
                promptOnReturn = true
                followPagePrompt = true
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(chromeVisible) { if (!chromeVisible) { returnPosition = null; speechBarHeight = 0; floatingActionsHeight = 0; autoControlsVisible = false } }
    LaunchedEffect(speech, settings.ttsSpeed) { speech.setSpeed(settings.ttsSpeed) }
    LaunchedEffect(settings.ttsFollowPage) {
        val preparingAfterMove = speechSyncPending && !speech.playing.value
        followPagePrompt = false
        promptOnReturn = false
        speechDetached = false
        pendingSpeechLocation = null
        speechSyncPending = false
        claimSpeechPosition()
        if (speech.playing.value) {
            speechNavigationVersion = manualNavigationVersion
            spokenLocation?.let { latestFollowSpeech(it.first, it.second) }
        } else if (preparingAfterMove && speechSession.active) resumeSpeech()
    }
    LaunchedEffect(readerForeground) {
        if (!readerForeground) pauseAutoReading()
        if (readerForeground && speaking) spokenLocation?.let { latestFollowSpeech(it.first, it.second) }
    }
    LaunchedEffect(book.id, pendingSpeechLocation, layoutState.restoring, layoutState.preparing, speechSyncPending, manualDrag, speaking, readerForeground,
        selectedPassage, tappedNoteIds, tappedSourceFootnote, activeTextSelections, ebookViewport.ready) {
        if (readerForeground && !layoutState.restoring && !layoutState.preparing && !speechSyncPending && !manualDrag &&
            (!sourceEbook || ebookViewport.ready) && selectedPassage == null && tappedNoteIds.isEmpty() &&
            tappedSourceFootnote == null && activeTextSelections.isEmpty()) {
            val pending = pendingSpeechLocation
            pendingSpeechLocation = null
            if (pending != null) latestFollowSpeech(pending.first, pending.second)
        }
    }
    LaunchedEffect(book.id, listState, speech) {
        listState.interactionSource.interactions.collect { interaction ->
            when (interaction) {
                is DragInteraction.Start -> { pauseAutoReading(); highlightQuery = ""; manualDrag = true; speechPageMoved() }
                is DragInteraction.Stop, is DragInteraction.Cancel -> manualDrag = false
            }
        }
    }
    LaunchedEffect(book.id, speechSyncPending, manualNavigationVersion, manualDrag, scrolling, speechMoveCount,
        layoutState.restoring, layoutState.preparing, progressDraft, readerForeground, settings.ttsFollowPage, followPagePrompt, promptOnReturn) {
        if (readerForeground && (speechSyncPending || followPagePrompt && !promptOnReturn) && !manualDrag && !scrolling &&
            speechMoveCount == 0 && !layoutState.restoring && !layoutState.preparing && progressDraft == null) {
            delay(1_000)
            if (!promptOnReturn) followPagePrompt = false
            if (speechSyncPending && !manualDrag && !scrolling && speechMoveCount == 0 && !layoutState.restoring && !layoutState.preparing && progressDraft == null) {
                if (!sourceEbook && settings.readingMode == ReadingMode.SCROLL) latestSyncScrollPosition()
                speechSyncPending = false
                latestStartSpeech()
            }
        }
    }
    // Focusing the note field resizes the reader and can change the reported page or scroll state.
    // Keep the captured selection until the editor is explicitly dismissed.
    LaunchedEffect(scrolling) { if (scrolling && selectedPassage == null) dismissAnnotationBubble() }
    LaunchedEffect(scrolling, progressDraft, chapterIndex, pageIndex) {
        com.eyue.reader.data.ImportWorkPriority.interaction()
        while (scrolling || progressDraft != null) {
            delay(80)
            com.eyue.reader.data.ImportWorkPriority.interaction()
        }
    }
    LaunchedEffect(chapterIndex, pageIndex) { if (selectedPassage == null) dismissAnnotationBubble() }
    BackHandler(enabled = selectedPassage != null || dictionaryPassage != null || tappedNoteIds.isNotEmpty() || tappedSourceFootnote != null) { dismissAnnotationBubble() }
    BackHandler(enabled = (panel == null || panel == ReaderPanel.INTERFACE || panel == ReaderPanel.SETTINGS) && selectedPassage == null && txtSelection == null &&
        dictionaryPassage == null && tappedNoteIds.isEmpty() && tappedSourceFootnote == null && speechError == null) {
        if (panel == ReaderPanel.INTERFACE || panel == ReaderPanel.SETTINGS) panel = null
        else if (chromeVisible) chromeVisible = false else { stopSpeech(); onClose() }
    }
    BackHandler(enabled = imagePreview != null || ebookImageViewerOpen) {
        if (imagePreview != null) imagePreview = null else ebookController.closeImageViewer()
    }
    ReaderWindowEffects(activity, view, settings)
    LaunchedEffect(importedBook.id, importedBook.chapters, nativeSourceCss, documentAttempt) {
        document = null
        documentReadError = null
        try {
            if (!raster) {
                val lengths = readerChapterLengths(context, importedBook, allowScan = !sourceEbook)
                indexedLengths = lengths
                document = ReaderDocument(List(book.chapters.size) { "" }, emptyList(), emptyList(),
                    List(book.chapters.size) { null }, List(book.chapters.size) { emptyList() },
                    ReaderScrollIndex(lengths, importedBook.chapters.map { it.inlineImages }, emptyList()), importedBook.chapters,
                    readText = chapterStore::readText, scrollItemCounts = List(book.chapters.size) { 1 })
            } else {
                val pageTexts = book.chapters.mapIndexed { index, chapter -> chapter.pages.mapIndexed { page, _ ->
                    chapterStore.readPageText(index, page)
                } }
                document = ReaderDocument(book.chapters.map { "" }, pageTexts, emptyList(),
                    chapters = importedBook.chapters, readyChapters = book.chapters.indices.toSet())
            }
        } catch (cancelled: CancellationException) { throw cancelled }
          catch (error: Exception) { documentReadError = error.message ?: "书籍正文读取失败" }
    }
    LaunchedEffect(ebookStore, document != null, chapterIndex, readerForeground, manualDrag, progressDraft != null, ebookViewport.ready, layoutState.preparing) {
        if (hasUnsavedText || !sourceEbook || importedBook.chapters.all { it.characterCount >= 0 } || document == null || !readerForeground || manualDrag || progressDraft != null || !ebookViewport.ready || layoutState.preparing) return@LaunchedEffect
        // Current/adjacent pages get first use of IO/CPU. Completed chapters survive cancellation on disk.
        delay(1500)
        try {
            indexEbookChapters(importedBook) { index, length ->
                if (indexedLengths.getOrNull(index) != length) {
                    indexedLengths = indexedLengths.toMutableList().apply { this[index] = length }
                    document?.let { current -> document = current.copy(scrollIndex = ReaderScrollIndex(indexedLengths,
                        current.chapters.map { it.inlineImages }, emptyList())) }
                }
            }
        } catch (cancelled: CancellationException) { throw cancelled }
          catch (failure: Exception) { snackbar.showSnackbar("后台索引未完成：${failure.message ?: "请重试"}") }
    }
    // Keep the currently readable mode on screen until the requested mode's current chapter is ready.
    LaunchedEffect(requestedLayoutKey, chapterStore, document != null, chapterIndex, layoutState.preparing, layoutState.restoring) {
        if (sourceEbook) {
            if (activeReadingMode != requestedSettings.readingMode && modeSwitchAnchor == null)
                modeSwitchAnchor = Triple(chapterIndex, characterOffset, positionImagePath)
            activeReadingMode = requestedSettings.readingMode
            return@LaunchedEffect
        }
        if (requestedSettings.readingMode == activeReadingMode || document == null || layoutState.preparing || layoutState.restoring || !conversionReady ||
            requestedSpec.textWidth <= 1 || requestedSpec.textHeight <= 1) return@LaunchedEffect
        if (settings.readingMode == ReadingMode.SCROLL) latestSyncScrollPosition()
        val target = chapterIndex
        if (modeSwitchAnchor == null) modeSwitchAnchor = Triple(target, characterOffset, positionImagePath)
        val owner = chapterStore
        try {
            val loaded = if (raster) null else owner.load(target)
            val targetPages = when {
                loaded == null -> emptyList()
                requestedSettings.readingMode == ReadingMode.SCROLL -> loaded.blocks
                else -> readerCachedChapterPages(context, importedBook, target, requestedSettings, requestedSpec.density,
                    layoutDirection, requestedSpec.textWidth, requestedSpec.textHeight, loaded.text, loaded.chapter) {
                    readerPaginate(context, listOf(loaded.text), requestedSpec.textStyle, requestedSpec.density, layoutDirection,
                        requestedSpec.textWidth, requestedSpec.textHeight, inlineImages = listOf(loaded.chapter.inlineImages),
                        sourceStyles = listOf(loaded.styles), paragraphSpacing = requestedSettings.paragraphSpacing,
                        chineseConverter = chineseConverter).single()
                }
            }
            currentCoroutineContext().ensureActive()
            if (latestChapterStore !== owner || chapterIndex != target || document == null) return@LaunchedEffect
            val imageHint = textPages.getOrNull(target)?.getOrNull(pageIndex)?.imageIndex?.takeIf { it >= 0 }
            val anchor = modeSwitchAnchor?.takeIf { it.first == target }
            val offset = anchor?.second ?: characterOffset
            val imagePath = if (anchor != null) anchor.third else positionImagePath
            if (loaded != null) publishChapter(target, loaded, owner)
            val loadedDocument = document ?: return@LaunchedEffect
            val nextPages = if (raster) textPages else if (requestedSettings.readingMode == ReadingMode.SCROLL)
                loadedDocument.scrollBlocks.toMutableList().apply { this[target] = targetPages }
                else List(book.chapters.size) { if (it == target) targetPages else emptyList() }
            textPages = nextPages
            paginatedChapters = if (!raster && requestedSettings.readingMode != ReadingMode.SCROLL) setOf(target) else emptySet()
            pageIndex = if (raster) readerSpreadStart(pageIndex, requestedDualPage)
                else readerSpreadStart(locatePage(target, offset, imagePath, imageHint, pageIndex), requestedDualPage)
            characterOffset = offset
            positionImagePath = imagePath
            layoutImageHint = null
            lastPagePending = false
            initialPositionPending = false
            layoutState.begin(requestedLayoutKey, prepared = true)
            activeReadingMode = requestedSettings.readingMode
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            snackbar.showSnackbar("阅读模式切换失败：${error.localizedMessage.orEmpty().take(80)}")
        }
    }
    LaunchedEffect(currentLayoutKey) {
        if (layoutState.key == currentLayoutKey) return@LaunchedEffect
        layoutState.begin(currentLayoutKey, prepared = raster || sourceEbook)
        if (sourceEbook) {
            // The live DOM preserves one stable reflow anchor. A native checkpoint here
            // would replace it with each newly paginated page's earlier first glyph.
            return@LaunchedEffect
        }
        if (raster) return@LaunchedEffect
        if (panel == ReaderPanel.INTERFACE || panel == ReaderPanel.FONTS) interfaceLayoutAnchor
            ?.takeIf { it.first == chapterIndex }?.let { characterOffset = it.second }
        layoutImageHint = textPages.getOrNull(chapterIndex)?.getOrNull(pageIndex)?.imageIndex?.takeIf { it >= 0 }
        textPages = if (directScroll) document?.scrollBlocks ?: List(book.chapters.size) { emptyList() }
            else List(book.chapters.size) { emptyList() }
        paginatedChapters = emptySet()
    }
    LaunchedEffect(chapterStore, chapterIndex, document != null) {
        if (raster) return@LaunchedEffect
        chapterStore.retainWindow(chapterIndex)
        document?.let { document = readerRetainChapterWindow(it, chapterIndex, importedBook.chapters) }
        val keep = (chapterIndex - 1)..(chapterIndex + 1)
        textPages = textPages.mapIndexed { index, pages -> if (index in keep) pages else emptyList() }
        paginatedChapters = paginatedChapters.filterTo(mutableSetOf()) { it in keep }
        textLayouts.keys.removeAll { it.first !in keep }
    }
    LaunchedEffect(ebookStore, chapterStore, chapterIndex, document != null, documentAttempt) {
        if (!sourceEbook || document == null) return@LaunchedEffect
        val owner = chapterStore
        val target = chapterIndex
        ebookStore?.retainWindow(target)
        suspend fun read(index: Int) {
            val text = owner.readText(index)
            val chapter = withContext(Dispatchers.IO) {
                val work = currentCoroutineContext()
                readerEbookChapterWithFootnotes(DeferredEbookContent.ensure(importedBook.chapters[index]) { work.ensureActive() }, text) { work.ensureActive() }
            }
            publishEbookText(index, text, chapter, owner)
        }
        try {
            read(target)
            if (hasUnsavedText) return@LaunchedEffect
            for (nearby in listOf(target + 1, target - 1).filter { it in importedBook.chapters.indices }) {
                try { read(nearby) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { }
            }
        } catch (cancelled: CancellationException) { throw cancelled }
          catch (error: Exception) { documentReadError = error.message ?: "原书正文读取失败" }
    }
    LaunchedEffect(ebookStore, chapterIndex, ebookViewport.ready, document?.readyChapters) {
        val source = ebookStore ?: return@LaunchedEffect
        val loaded = document ?: return@LaunchedEffect
        if (hasUnsavedText || !ebookViewport.ready) return@LaunchedEffect
        source.retainWindow(chapterIndex)
        for (nearby in listOf(chapterIndex + 1, chapterIndex - 1).filter { it in loaded.readyChapters }) {
            try { source.load(nearby, loaded.text[nearby]) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { /* Current-page errors remain explicit; failed prefetch is retried on access. */ }
        }
    }
    LaunchedEffect(book.id, document?.scrollIndex, chapterIndex, layoutState.generation, viewport, conversionReady) {
        if (sourceEbook) return@LaunchedEffect
        val initialDocument = document ?: return@LaunchedEffect
        if (!conversionReady || layoutState.key != currentLayoutKey) return@LaunchedEffect
        if (raster || viewport.width == 0 || viewport.height == 0 || textWidth <= 1 || textHeight <= 1) return@LaunchedEffect
        val generation = layoutState.generation
        val owner = chapterStore
        val target = chapterIndex
        val ready = if (directScroll) target in initialDocument.readyChapters && textPages[target].isNotEmpty()
            else target in paginatedChapters && target in initialDocument.readyChapters
        layoutState.prepare(ready)
        try {
            val workerDensity = Density(density.density, density.fontScale)
            suspend fun prepare(index: Int, visible: Boolean): List<ReaderTextPage> {
                val loaded = owner.load(index)
                currentCoroutineContext().ensureActive()
                if (generation != layoutState.generation || latestChapterStore !== owner || chapterIndex != target) throw CancellationException()
                if (visible) publishChapter(index, loaded, owner)
                val pages = if (directScroll) loaded.blocks else textPages[index].takeIf { index in paginatedChapters }
                    ?: readerCachedChapterPages(context, importedBook, index,
                    settings, workerDensity, layoutDirection, textWidth, textHeight, loaded.text, loaded.chapter) {
                    readerPaginate(context, listOf(loaded.text), textStyle, workerDensity, layoutDirection, textWidth, textHeight,
                        inlineImages = listOf(loaded.chapter.inlineImages), sourceStyles = listOf(loaded.styles), paragraphSpacing = settings.paragraphSpacing,
                        chineseConverter = chineseConverter) { fraction ->
                        if (index == target) withContext(Dispatchers.Main) {
                            layoutState.reportProgress(generation, fraction)
                        }
                    }.single()
                }
                currentCoroutineContext().ensureActive()
                if (generation != layoutState.generation || latestChapterStore !== owner || chapterIndex != target) throw CancellationException()
                textPages = textPages.toMutableList().apply { this[index] = pages }
                if (!directScroll) paginatedChapters = paginatedChapters + index
                return pages
            }
            val previousImageIndex = layoutImageHint ?: textPages.getOrNull(target)?.getOrNull(pageIndex)?.imageIndex
            val pages = prepare(target, true)
            pendingScrollAnchor?.takeIf { it.first == target && directScroll }?.let { (_, block, scrollOffset) ->
                val loaded = document ?: return@let
                val page = pages.getOrNull(block) ?: return@let
                val source = loaded.text[target]
                val rendered = readerParagraphText(loaded.sourceStyles.getOrNull(target)?.apply(source, page.start, page.end, textStyle)
                    ?: AnnotatedString(readerPageText(source, page)), textStyle, settings.paragraphSpacing, chineseConverter, source, page.start)
                val measured = measurer.measure(rendered.text, style = textStyle, constraints = Constraints(maxWidth = textWidth))
                characterOffset = page.start + rendered.offsetMapping.transformedToOriginal(
                    measured.getOffsetForPosition(Offset(0f, scrollOffset.toFloat())))
                pendingScrollAnchor = null
            }
            if (!ready || layoutState.restoring || initialPositionPending) {
                val loaded = document ?: return@LaunchedEffect
                characterOffset = characterOffset.coerceIn(0, loaded.text[target].length)
                if (characterOffset in 1 until loaded.text[target].length && Character.isLowSurrogate(loaded.text[target][characterOffset]) &&
                    Character.isHighSurrogate(loaded.text[target][characterOffset - 1])) characterOffset--
                val first = pages.firstOrNull()
                if (initialPositionPending && positionImagePath == null && book.progress == 0f && pageIndex == 0 && characterOffset == 0 && first != null && first.imageIndex >= 0)
                    positionImagePath = loaded.chapters[target].inlineImages[first.imageIndex].path
                if (lastPagePending) {
                    pageIndex = readerSpreadStart(pages.lastIndex, dualPage)
                    characterOffset = pages[pageIndex].start
                    positionImagePath = pages[pageIndex].imageIndex.takeIf { it >= 0 }?.let { loaded.chapters[target].inlineImages[it].path }
                    lastPagePending = false
                } else pageIndex = locatePage(target, characterOffset, positionImagePath, previousImageIndex, pageIndex)
                initialPositionPending = false
                layoutImageHint = null
                layoutState.requestRestore()
            }
            layoutState.prepared(generation)
            withFrameNanos { }
            val nearby = listOf(target + 1, target - 1).filter { it in book.chapters.indices }
            for (index in nearby) {
                try { prepare(index, true) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { }
                yield()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            if (generation == layoutState.generation && latestChapterStore === owner && chapterIndex == target) {
                layoutState.failed(generation, "正文准备失败：${error.localizedMessage.orEmpty().take(160)}")
            }
        }
    }
    LaunchedEffect(book.id, document != null, layoutState.restoreRequest, settings.readingMode, raster, layoutState.preparing,
        layoutState.generation, layoutState.preparedGeneration, textPages, document?.readyChapters, layoutState.restoring) {
        if (sourceEbook) return@LaunchedEffect
        val loadedDocument = document ?: return@LaunchedEffect
        if (layoutState.error != null || !layoutState.restoring || chapterPageCount == 0 || (!raster && layoutState.preparing) || layoutState.key != currentLayoutKey ||
            layoutState.preparedGeneration != layoutState.generation) return@LaunchedEffect
        val restoreToken = layoutState.restoreRequest
        val generation = layoutState.generation
        if (settings.readingMode == ReadingMode.SCROLL) {
            val destination = pageIndex.coerceIn(0, chapterPageCount - 1)
            val targetChapter = chapterIndex
            val targetKey = "$targetChapter:$destination"
            val globalIndex = (chapterStarts.getOrNull(targetChapter) ?: 0) + destination
            val expectedItems = totalPages
            val scrollOffset = if (raster) 0 else currentPages.getOrNull(destination)?.takeIf { it.imageIndex < 0 }?.let { page ->
                val visible = readerPageText(currentText, page)
                val local = (characterOffset - page.start).coerceIn(0, visible.length)
                val rendered = readerParagraphText(loadedDocument.sourceStyles.getOrNull(targetChapter)?.apply(currentText, page.start, page.end, textStyle)
                    ?: AnnotatedString(visible), textStyle, settings.paragraphSpacing, chineseConverter, currentText, page.start)
                val measured = measurer.measure(rendered.text, style = textStyle, constraints = Constraints(maxWidth = textWidth))
                measured.getLineTop(measured.getLineForOffset(rendered.offsetMapping.originalToTransformed(local))).toInt().coerceAtLeast(0)
            } ?: 0
            // The previous mode's list metadata may survive until the next measure pass.
            snapshotFlow { listState.layoutInfo.totalItemsCount }.first { it == expectedItems }
            currentCoroutineContext().ensureActive()
            if (restoreToken != layoutState.restoreRequest || generation != layoutState.generation) return@LaunchedEffect
            listState.scrollToItem(globalIndex, scrollOffset)
            snapshotFlow { listState.layoutInfo.visibleItemsInfo.any { it.key == targetKey } }.first { it }
        }
        currentCoroutineContext().ensureActive()
        if (restoreToken == layoutState.restoreRequest && generation == layoutState.generation && !layoutState.preparing && layoutState.key == currentLayoutKey) {
            layoutState.restored(generation, restoreToken)
        }
    }
    LaunchedEffect(book.id, document != null, listState, settings.readingMode, currentLayoutKey, layoutState.generation) {
        if (sourceEbook || document == null || settings.readingMode != ReadingMode.SCROLL) return@LaunchedEffect
        snapshotFlow {
            val index = listState.firstVisibleItemIndex
            Triple(index, listState.firstVisibleItemScrollOffset,
                listState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == index }?.key)
        }.distinctUntilChanged().collect {
            if (!layoutState.preparing && !layoutState.restoring && layoutState.preparedGeneration == layoutState.generation && layoutState.restoredGeneration == layoutState.generation &&
                layoutState.key == currentLayoutKey && totalPages > 0 && !speechOwnsPosition) {
                latestSyncScrollPosition()
            }
        }
    }
    LaunchedEffect(book.id, chapterIndex, pageIndex, characterOffset, positionImagePath, totalPages, progress, layoutState.preparing, layoutState.restoring,
        layoutState.generation, layoutState.preparedGeneration, layoutState.restoredGeneration, ebookViewport.ready, documentReadError) {
        if ((!sourceEbook || ebookViewport.ready) && documentReadError == null && totalPages > 0 &&
            (raster || document?.readyChapters?.contains(chapterIndex) == true) &&
            !layoutState.preparing && !layoutState.restoring && layoutState.preparedGeneration == layoutState.generation &&
            layoutState.restoredGeneration == layoutState.generation && layoutState.key == currentLayoutKey)
            onProgress(chapterIndex, pageIndex, characterOffset, progress, positionImagePath)
    }
    LaunchedEffect(book.id, document, volumeEvents, part, partCount, settings.volumePaging, settings.readingMode, chapterIndex, pageIndex, textPages, speech) {
        volumeEvents.collect { if (settings.volumePaging) { pauseAutoReading(); move(it) } }
    }

    LaunchedEffect(autoReading) { if (autoReading) modeSwitchAnchor = null }
    LaunchedEffect(speechSession.active) { if (speechSession.active) autoReading = false }
    val autoAtEnd = if (part < partCount - 1 || pagedImages.sources.isNotEmpty() && !pagedImages.isReady(requestedSpread)) false else if (sourceEbook) ebookAtEnd else if (raster) totalPages > 0 && globalPage >= totalPages &&
        (settings.readingMode != ReadingMode.SCROLL || !listState.canScrollForward) else atScrollEnd || atPagedEnd
    LaunchedEffect(autoReading, autoAtEnd) { if (autoReading && autoAtEnd) autoReading = false }
    ReaderAutoAdvance(autoReading && !autoPaused && readerForeground && panel == null &&
        requestedSettings.readingMode == activeReadingMode &&
        selectedPassage == null && dictionaryPassage == null && txtSelection == null && activeTextSelections.isEmpty() && tappedNoteIds.isEmpty() &&
        tappedSourceFootnote == null && progressDraft == null && !manualDrag && !speaking && !speechSession.active &&
        document != null && !layoutState.preparing && !layoutState.restoring && layoutState.error == null &&
        documentReadError == null && (!sourceEbook || ebookViewport.ready) && !autoAtEnd,
        settings.readingMode, settings.autoPageSeconds, settings.autoScrollSpeed, density.density,
        sourceEbook, ebookController, listState) { move(1, preserveToolbar = true) }

    // Lazy/animated content can be measured after document has been reset for new settings.
    val renderDocument = document
    val renderPages = textPages
    val renderChapters = book.chapters
    val renderStore = chapterStore
    val renderGeneration = layoutState.generation
    // Keep each slot separate: one capture-heavy lambda fails ART verification on Android 16.
    val readerBody: @Composable BoxScope.() -> Unit = {
        backgroundImage?.let { bitmap ->
            Image(bitmap, null, Modifier.fillMaxSize(), contentScale = if (inkPaper) ContentScale.FillBounds else ContentScale.Crop)
            Box(Modifier.fillMaxSize().background(if (settings.nightMode) Color.Black.copy(alpha = .72f) else if (inkPaper) Color.Transparent else Color.White.copy(alpha = .72f)))
        }
        // Permanent gutters keep typography and page counts unchanged when controls appear.
        val latestBodyTap by rememberUpdatedState { x: Float, y: Float -> tapPageAt(x, y) }
        val latestPauseAuto by rememberUpdatedState { pauseAutoReading() }
        val tapObserver = Modifier.pointerInput(book.id, raster) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                bodyCoordinates?.takeIf { it.isAttached }?.localToWindow(down.position)?.let { point ->
                    pointerAnchor = Rect(point.x - 2, point.y - 2, point.x + 2, point.y + 2)
                }
                noteTapHandled = false
                var moved = false
                var released = false
                var upTime = down.uptimeMillis
                do {
                    val event = awaitPointerEvent(PointerEventPass.Final)
                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                    if (!moved && (change.position - down.position).getDistance() > pointerConfiguration.touchSlop) { moved = true; latestPauseAuto() }
                    upTime = change.uptimeMillis
                    released = !change.pressed
                } while (!released)
                if (!raster && released && !moved && !noteTapHandled && upTime - down.uptimeMillis < pointerConfiguration.longPressTimeoutMillis)
                    latestBodyTap(down.position.x / size.width.coerceAtLeast(1), down.position.y / size.height.coerceAtLeast(1))
            }
        }
        val imageTapObserver = Modifier.pointerInput(book.id) {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                // Images wait for a possible double tap. Their own tap callback opens the
                // note or controls after that delay, so the body must not toggle early.
                noteTapHandled = true
            }
        }
        Box(Modifier.fillMaxSize().padding(top = ReaderBodyTopPadding, bottom = ReaderBodyBottomPadding).onSizeChanged { viewport = it }
            .onGloballyPositioned { bodyCoordinates = it }.testTag("reader_body")
            .readerHoldPaging(book.id, settings.tapPaging, raster && settings.readingMode != ReadingMode.SCROLL &&
                !chromeVisible && panel == null && selectedPassage == null && txtSelection == null,
                onHolding = { holding -> holdPagingActive = holding; if (holding && sourceEbook) ebookController.cancelTouch() }) { direction ->
                pauseAutoReading(); noteTapHandled = true; selectionReset++; move(direction)
            }.readerPaperDrag(!sourceEbook && !einkMode && settings.readingMode == ReadingMode.PAGED &&
                !chromeVisible && panel == null && activeTextSelections.isEmpty() && !layoutState.preparing && !layoutState.restoring,
                onDrag = { direction, fraction ->
                    if (paperDragSettle?.isActive != true) {
                        if (paperDragDirection == 0) { pauseAutoReading(); speechPageMoved(); selectionReset++; manualDrag = true }
                        paperDragDirection = direction
                        val origin = ReaderPageLocation(chapterIndex, readerSpreadStart(pageIndex, dualPage))
                        val target = readerAdjacentPage(origin.chapter, origin.page, pageCounts, direction, dualPage)
                        if (part + direction !in 0 until partCount && pagedImages.displayed == origin && target != null && (raster || target.chapter in paginatedChapters) &&
                            pagedImages.isReady(target)) {
                            val current = paperDrag?.takeIf { it.origin == origin && it.target == target && it.direction == direction }
                                ?: ReaderPaperDrag(origin, target, direction, fraction).also { paperDrag = it }
                            current.fraction = fraction
                        }
                    }
                }, onRelease = release@{ commit ->
                    if (paperDragSettle?.isActive == true) return@release
                    val direction = paperDragDirection
                    paperDragDirection = 0
                    paperDrag?.let { released ->
                        paperDragSettle = scope.launch {
                            try {
                                androidx.compose.animation.core.animate(released.fraction, if (commit) 1f else 0f,
                                    animationSpec = androidx.compose.animation.core.tween(140)) { value, _ ->
                                    released.fraction = value
                                }
                                if (commit) move(released.direction)
                            } finally { paperDrag = null; manualDrag = false }
                        }
                    } ?: run { if (commit && direction != 0) move(direction); manualDrag = false }
                }).then(if (sourceEbook) Modifier else tapObserver)) {
            when {
                book.chapters.isEmpty() -> Text("这本书没有可阅读的章节", Modifier.align(Alignment.Center), color = muted)
                layoutState.error != null || documentReadError != null || renderDocument == null || (!raster && (!conversionReady || !sourceEbook && chapterIndex !in renderDocument.readyChapters ||
                    !sourceEbook && (!directScroll && chapterIndex !in paginatedChapters || textPages.isEmpty()) || layoutState.preparing)) -> {
                    Column(Modifier.align(Alignment.Center).padding(24.dp).testTag("reader_loading"),
                        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        if (layoutState.error == null && documentReadError == null) BookLoadingAnimation(animate = !einkMode)
                        Text(layoutState.error ?: documentReadError ?: if (renderDocument == null) "正在读取正文" else "正在排版 ${(layoutState.progress * 100).toInt()}%",
                            color = muted, style = MaterialTheme.typography.bodyMedium)
                        if (layoutState.error != null || documentReadError != null) TextButton(onClick = {
                            if (documentReadError != null) documentAttempt++ else {
                                layoutState.begin(currentLayoutKey, prepared = sourceEbook)
                                if (sourceEbook) ebookController.navigate(characterOffset, positionImagePath, expectedChapterIndex = chapterIndex)
                            }
                        }, modifier = Modifier.testTag("reader_retry")) { Text("重试") }
                        TextButton(onClick = { stopSpeech(); onClose() }) { Text("退出阅读") }
                    }
                }
                sourceEbook -> {
                    val sourceChapter = chapterIndex
                    EbookReaderSurface(requireNotNull(ebookStore), sourceChapter, renderChapters[sourceChapter], currentText,
                        settings, annotations, ebookController, Modifier.fillMaxSize().testTag("reader_ebook"),
                        session = ebookSession, contentReady = sourceChapter in renderDocument.readyChapters,
                        initialOffset = modeSwitchAnchor?.takeIf { it.first == sourceChapter }?.second ?: characterOffset,
                        initialImagePath = if (modeSwitchAnchor?.first == sourceChapter) modeSwitchAnchor?.third else positionImagePath,
                        continuousChapters = importedBook.chapters, readContinuousText = chapterStore::readText,
                        dualPage = dualPage, einkMode = einkMode, foreground = textColor, selectionReset = selectionReset,
                        selectionMenuEnabled = !holdPagingActive && selectedPassage == null && txtSelection == null && tappedNoteIds.isEmpty() &&
                            tappedSourceFootnote == null && panel == null,
                        searchQuery = highlightQuery, spokenRange = spokenRange(sourceChapter), chineseConverter = chineseConverter,
                        annotationSelection = selectedPassage,
                        onTranslate = ::translatePassage,
                        onViewport = { state ->
                            val visibleChapter = state.chapterIndex.takeIf { it in book.chapters.indices } ?: sourceChapter
                            if ((state.chapterIndex >= 0 || sourceChapter == chapterIndex) && latestChapterStore === renderStore &&
                                (ebookNavigationChapter == null || visibleChapter == ebookNavigationChapter)) {
                                ebookViewport = state
                                if (state.error != null) layoutState.failed(layoutState.generation, state.error)
                                else if (state.ready) {
                                    ebookNavigationChapter = null
                                    ebookPageCounts = ebookPageCounts.toMutableList().apply { this[visibleChapter] = state.pageCount.coerceAtLeast(1) }
                                    chapterIndex = visibleChapter
                                    pageIndex = state.pageIndex.coerceIn(0, state.pageCount.coerceAtLeast(1) - 1)
                                    if (!speechOwnsPosition || initialPositionPending) characterOffset = state.offset.coerceIn(0,
                                        if (visibleChapter == sourceChapter && sourceChapter in renderDocument.readyChapters) currentText.length
                                        else importedBook.chapters[visibleChapter].characterCount.takeIf { it >= 0 } ?: Int.MAX_VALUE)
                                    positionImagePath = if (state.endOffset <= state.offset) state.visibleImagePaths.firstOrNull()
                                        else positionImagePath?.takeIf { it in state.visibleImagePaths }
                                    initialPositionPending = false
                                    layoutState.prepared(layoutState.generation)
                                    layoutState.restored(layoutState.generation, layoutState.restoreRequest)
                                }
                            }
                        }, onTap = ::tapPage, onPageTap = { x, y -> tapPageAt(x, y) },
                        onImageViewer = { open ->
                            ebookImageViewerOpen = open
                            if (open) { chromeVisible = false; pauseAutoReading(); dismissAnnotationBubble() }
                        },
                        onManualStart = { pauseAutoReading(); highlightQuery = ""; manualDrag = true; speechPageMoved() },
                        onManualEnd = { manualDrag = false },
                        onChapterStep = chapterStep@ { direction ->
                            if (chapterIndex != sourceChapter || ebookNavigationChapter != null) return@chapterStep
                            val target = sourceChapter + direction
                            if (target in book.chapters.indices) jump(target, lastPage = direction < 0)
                            else if (!holdPagingActive) scope.launch { snackbar.showSnackbar(if (direction > 0) "已到全书末尾" else "已到全书开头") }
                        }, onSelectionActive = { textSelectionChanged(sourceChapter, -1, it) },
                        onAction = { selection, kind -> openSelection(if (selection.imagePath == null) selection else
                            selection.copy(raster = true, quote = selection.quote.ifBlank { "正文插图" }), kind) },
                        onEdit = if (editable) { selection -> openTxtEditor(selection) } else null,
                        onRole = onRoleSelection?.let { callback -> { passage -> selectionReset++; callback(passage.quote) } },
                        onAnnotationTap = { ids, anchor -> showNotes(annotations.filter { it.id in ids }, anchor) },
                        onFootnote = { note, anchor ->
                            selectedPassage = null; tappedNoteIds = emptyList(); selectionReset++
                            annotationAnchor = anchor; tappedSourceFootnote = note; chromeVisible = false
                        })
                }
                chapterPageCount == 0 -> Text("这一章没有可阅读的内容", Modifier.align(Alignment.Center), color = muted)
                settings.readingMode == ReadingMode.SCROLL -> {
                    // Read-only text fields request their whole block/cursor on focus. Reading taps
                    // must keep the viewport; navigation still uses explicit scrollToItem/scrollBy.
                    CompositionLocalProvider(LocalBringIntoViewSpec provides
                        if (raster) LocalBringIntoViewSpec.current else ReaderScrollBringIntoViewSpec) {
                    LazyColumn(state = listState, modifier = Modifier.fillMaxSize().testTag("reader_scroll"),
                        flingBehavior = if (einkMode) ReaderEinkFlingBehavior else ScrollableDefaults.flingBehavior(),
                        contentPadding = readerContentPadding(settings)) {
                        renderChapters.forEachIndexed { sourceChapter, sourceChapterData ->
                        if (raster) itemsIndexed(sourceChapterData.pages, key = { index, _ -> "$sourceChapter:$index" }) { index, source ->
                            val color = annotations.lastOrNull { it.bookId == book.id && it.chapterIndex == sourceChapter && it.pageIndex == index && it.kind != AnnotationKind.BOOKMARK && it.color != null }?.color?.let(::Color)
                            ReaderImagePage(source, textWidth, false, foreground, viewportHeight = textHeight,
                                onTap = { tapImage(sourceChapter, index) }, onLongPress = { imageSelection(sourceChapter, index) }, markColor = color,
                                onPageTap = { x, y -> tapImage(sourceChapter, index, x = x, y = y) }, pdfCrop = settings.pdfCrop,
                                modifier = Modifier.testTag("reader_image_${sourceChapter}_$index"),
                                speechOffset = pdfSpeechOffset(sourceChapter, index), speechText = renderDocument.pageText.getOrNull(sourceChapter)?.getOrNull(index).orEmpty(),
                                einkMode = einkMode, onImagePreview = ::previewImage)
                        } else if (sourceChapter !in renderDocument.readyChapters) items(
                            count = renderDocument.scrollItemCounts.getOrElse(sourceChapter) { 1 }, key = { "$sourceChapter:$it" }) {
                            LaunchedEffect(renderStore, sourceChapter, renderGeneration) {
                                runCatching { renderStore.load(sourceChapter) }.onSuccess { loaded ->
                                    currentCoroutineContext().ensureActive()
                                    if (latestChapterStore !== renderStore || renderGeneration != layoutState.generation ||
                                        activeReadingMode != ReadingMode.SCROLL || document == null ||
                                        sourceChapter !in (chapterIndex - 1)..(chapterIndex + 1)) return@onSuccess
                                    publishChapter(sourceChapter, loaded, renderStore)
                                    textPages = textPages.toMutableList().apply { this[sourceChapter] = loaded.blocks }
                                }.onFailure { error -> if (error is CancellationException) throw error }
                            }
                            Box(Modifier.fillMaxWidth().height(with(density) { viewport.height.toDp() }), contentAlignment = Alignment.Center) {
                                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    BookLoadingAnimation(animate = !einkMode)
                                    Text("正在读取 ${sourceChapterData.title}", color = muted, fontSize = 13.sp)
                                }
                            }
                        } else itemsIndexed(renderPages.getOrNull(sourceChapter).orEmpty(), key = { index, _ -> "$sourceChapter:$index" }) { index, page ->
                            if (page.imageIndex >= 0) {
                                val image = sourceChapterData.inlineImages[page.imageIndex]
                                val color = annotations.lastOrNull { it.bookId == book.id && it.chapterIndex == sourceChapter && it.imagePath == image.path && it.characterOffset == page.start && it.kind != AnnotationKind.BOOKMARK }?.color?.let(::Color)
                                ReaderImagePage(PageSource(image.path), textWidth, false, foreground, viewportHeight = textHeight,
                                    onTap = { tapImage(sourceChapter, index, page.start, image.path) }, onLongPress = { inlineImageSelection(sourceChapter, index, page) }, markColor = color,
                                    onPageTap = { x, y -> tapImage(sourceChapter, index, page.start, image.path, x, y) },
                                    modifier = Modifier.then(imageTapObserver).testTag("reader_inline_image_${sourceChapter}_${page.imageIndex}"), description = "正文插图", einkMode = einkMode, pdfCrop = settings.pdfCrop,
                                    onImagePreview = ::previewImage)
                            } else ReaderSelectableText(rememberReaderAnnotatedPage(renderDocument.text.getOrNull(sourceChapter).orEmpty(), page, book.id, sourceChapter, annotations, highlightQuery,
                                colors.primaryContainer, settings.nightMode, renderDocument.sourceStyles.getOrNull(sourceChapter), textStyle, spokenRange(sourceChapter),
                                renderChapters.getOrNull(sourceChapter)?.sourceFootnotes.orEmpty(), dialogueColor, selectedPassage), textStyle, sourceChapter, index, page.start, selectionReset,
                                onAction = { selection, kind -> openSelection(selection, kind) }, modifier = Modifier.fillMaxWidth().padding(bottom =
                                    if (readerParagraphGapAfter(renderDocument.text.getOrNull(sourceChapter).orEmpty(), page.end))
                                        with(density) { (textStyle.fontSize.value * (renderDocument.sourceStyles.getOrNull(sourceChapter)
                                            ?.paragraphGapAfter(page.end, settings.paragraphSpacing) ?: settings.paragraphSpacing)).sp.toDp() } else 0.dp),
                                onTextLayout = { rememberLayout(sourceChapter, index, it, renderDocument, renderPages, renderGeneration, renderStore) },
                                onTextTap = { offset, anchor -> tapText(sourceChapter, offset, anchor) }, onEdit = if (editable) { selection -> openTxtEditor(selection) } else null,
                                onRole = onRoleSelection?.let { callback -> { passage -> selectionReset++; callback(passage.quote) } },
                                selectionMenuEnabled = !holdPagingActive && selectedPassage == null && txtSelection == null && tappedNoteIds.isEmpty() && tappedSourceFootnote == null && panel == null,
                                paragraphSpacing = settings.paragraphSpacing, chineseConverter = chineseConverter,
                                sourceContext = renderDocument.text.getOrNull(sourceChapter),
                                onSelectionActive = { textSelectionChanged(sourceChapter, index, it) }, onTranslate = ::translatePassage)
                        }
                        }
                    }
                    }
                }
                else -> {
                    val latestDragStart by rememberUpdatedState { highlightQuery = ""; manualDrag = true; speechPageMoved() }
                    val latestPageTurn by rememberUpdatedState { direction: Int -> move(direction) }
                    Box(Modifier.fillMaxSize().pointerInput(book.id, settings.readingMode, speech) {
                        readerPageDragGestures(settings.readingMode == ReadingMode.VERTICAL_PAGED,
                            onStart = { latestDragStart() }, onTurn = { latestPageTurn(it) }, onFinish = { if (paperDrag == null) manualDrag = false })
                    }) {
                        val visualSpread = pagedImages.displayed
                        ReaderPageTurnFrame(visualSpread,
                            dualPage, pageCounts, settings.pageTurnStyle, settings.readingMode == ReadingMode.VERTICAL_PAGED,
                            einkMode, background, backgroundContent = {
                                backgroundImage?.let { bitmap ->
                                    Image(bitmap, null, Modifier.fillMaxSize(), contentScale = if (inkPaper) ContentScale.FillBounds else ContentScale.Crop)
                                    Box(Modifier.fillMaxSize().background(if (settings.nightMode) Color.Black.copy(alpha = .72f) else if (inkPaper) Color.Transparent else Color.White.copy(alpha = .72f)))
                                }
                            }, drag = paperDrag) { sourceChapter, sourcePage, settled ->
                        val interactive = settled && visualSpread == requestedSpread
                        val sourceText = renderDocument.text.getOrNull(sourceChapter).orEmpty()
                        if (raster) renderChapters.getOrNull(sourceChapter)?.pages?.getOrNull(sourcePage)?.let { source ->
                            val color = annotations.lastOrNull { it.bookId == book.id && it.chapterIndex == sourceChapter && it.pageIndex == sourcePage && it.kind != AnnotationKind.BOOKMARK && it.color != null }?.color?.let(::Color)
                            ReaderImagePage(source, textWidth, true, foreground,
                                onTap = { if (interactive) tapImage(sourceChapter, sourcePage) },
                                onPageTap = { x, y -> if (interactive) tapImage(sourceChapter, sourcePage, x = x, y = y) }, pdfCrop = settings.pdfCrop,
                                onLongPress = { if (interactive && !holdPagingActive) imageSelection(sourceChapter, sourcePage) }, markColor = color,
                                modifier = Modifier.padding(readerContentPadding(settings)).testTag("reader_image_${sourceChapter}_$sourcePage"),
                                speechOffset = pdfSpeechOffset(sourceChapter, sourcePage), speechText = renderDocument.pageText.getOrNull(sourceChapter)?.getOrNull(sourcePage).orEmpty(),
                                einkMode = einkMode, onImagePreview = if (interactive) ::previewImage else null,
                                part = if (visualSpread == requestedSpread) part else 0, preparedBitmap = pagedImages.bitmaps[source], managedBitmap = true)
                        } else renderPages.getOrNull(sourceChapter)?.getOrNull(sourcePage)?.let { page ->
                            if (page.imageIndex >= 0) {
                                val image = renderChapters[sourceChapter].inlineImages[page.imageIndex]
                                val color = annotations.lastOrNull { it.bookId == book.id && it.chapterIndex == sourceChapter && it.imagePath == image.path && it.characterOffset == page.start && it.kind != AnnotationKind.BOOKMARK }?.color?.let(::Color)
                                ReaderImagePage(PageSource(image.path), textWidth, true, foreground,
                                    onTap = { if (interactive) tapImage(sourceChapter, sourcePage, page.start, image.path) },
                                    onPageTap = { x, y -> if (interactive) tapImage(sourceChapter, sourcePage, page.start, image.path, x, y) },
                                    onLongPress = { if (interactive && !holdPagingActive) inlineImageSelection(sourceChapter, sourcePage, page) }, markColor = color,
                                    modifier = Modifier.padding(readerContentPadding(settings)).then(imageTapObserver)
                                        .testTag("reader_inline_image_${sourceChapter}_${page.imageIndex}"), description = "正文插图", einkMode = einkMode, pdfCrop = settings.pdfCrop,
                                    onImagePreview = if (interactive) ::previewImage else null,
                                    part = if (visualSpread == requestedSpread) part else 0, preparedBitmap = pagedImages.bitmaps[PageSource(image.path)], managedBitmap = true)
                            } else ReaderSelectableText(rememberReaderAnnotatedPage(sourceText, page, book.id, sourceChapter, annotations, highlightQuery,
                                colors.primaryContainer, settings.nightMode, renderDocument.sourceStyles.getOrNull(sourceChapter), textStyle, spokenRange(sourceChapter),
                                renderChapters.getOrNull(sourceChapter)?.sourceFootnotes.orEmpty(), dialogueColor, selectedPassage), textStyle, sourceChapter, sourcePage, page.start, selectionReset,
                                onAction = { selection, kind -> if (interactive) openSelection(selection, kind) }, modifier = Modifier.fillMaxSize().padding(readerContentPadding(settings)),
                                onTextLayout = { rememberLayout(sourceChapter, sourcePage, it, renderDocument, renderPages, renderGeneration, renderStore) },
                                onTextTap = { offset, anchor -> if (interactive) tapText(sourceChapter, offset, anchor) },
                                onEdit = if (editable && interactive) { selection -> openTxtEditor(selection) } else null,
                                onRole = onRoleSelection?.let { callback -> { passage -> selectionReset++; callback(passage.quote) } },
                                selectionMenuEnabled = !holdPagingActive && interactive && selectedPassage == null && txtSelection == null && tappedNoteIds.isEmpty() && tappedSourceFootnote == null && panel == null,
                                paragraphSpacing = settings.paragraphSpacing, chineseConverter = chineseConverter, sourceContext = sourceText,
                                onSelectionActive = { textSelectionChanged(sourceChapter, sourcePage, it) }, onTranslate = ::translatePassage)
                        }
                        }
                    }
                }
            }
            val previewLocation = settledSeekLocation
            if (chromeVisible && sourceEbook && ebookStore != null && seekLocation != null &&
                previewLocation != null && previewLocation == seekLocation) {
                EbookSeekPreview(ebookStore, importedBook.chapters, previewLocation, chapterStore::readText,
                    settings, textColor, dualPage, einkMode, chineseConverter, Modifier.fillMaxSize()) { seekPreviewPage = it }
            }
        }
    }
    val readerBars: @Composable BoxScope.() -> Unit = {
        if (!chromeVisible && !showTextSave) ReaderStatus(settings, chapterTitle, muted, currentBookmarks.isNotEmpty())
        if (!chromeVisible) Text("${(progress * 100).toInt()}%  ·  " + if (directScroll && !sourceEbook) scrollPageProgress!!.label else
            "本章 $visiblePageEnd / $chapterPageCount 页" + if (partCount > 1) " · 图内 ${part + 1}/$partCount" else "",
            modifier = Modifier.align(Alignment.BottomEnd).padding(end = 24.dp, bottom = 8.dp).testTag("reader_page_progress"), fontSize = 11.sp, color = muted)
        if (chromeVisible || showTextSave) {
            Surface(color = colors.surface.copy(alpha = 0.97f), contentColor = colors.onSurface,
                modifier = Modifier.fillMaxWidth().align(Alignment.TopCenter)) {
                Row(Modifier.height(56.dp).padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    val actionSize = Modifier.size(if (showTextSave) 40.dp else 48.dp)
                    IconButton(onClick = { stopSpeech(); onClose() }, modifier = actionSize) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "返回书架") }
                    Text(book.title, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
                    IconButton(onClick = ::toggleBookmark, modifier = actionSize) { Icon(Icons.Outlined.BookmarkBorder, "快速添加书签", tint = if (currentBookmarks.isNotEmpty()) colors.primary else colors.onSurface) }
                    if (editable) IconButton(onClick = {
                        openTxtEditor(ReaderSelectedPassage(chapterIndex, pageIndex, 0, currentText.length, currentText))
                    }, enabled = document != null && !layoutState.preparing && !layoutState.restoring && !textEditBusy, modifier = actionSize) { Icon(Icons.Outlined.Edit, "编辑当前章节") }
                    IconButton(onClick = { onSettings(requestedSettings.copy(nightMode = !settings.nightMode)) }, modifier = actionSize) {
                        Icon(if (settings.nightMode) Icons.Outlined.LightMode else Icons.Outlined.DarkMode, "切换夜间模式")
                    }
                    IconButton(onClick = { openPanel(ReaderPanel.SEARCH) }, modifier = actionSize) { Icon(Icons.Outlined.Search, "全文搜索与替换") }
                    if (showTextSave) ReaderDraftSaveAction(saveProgress, textEditBusy, onSaveText)
                }
            }
        }
        if (chromeVisible) {
            Surface(color = colors.surface.copy(alpha = 0.97f), contentColor = colors.onSurface,
                modifier = Modifier.fillMaxWidth().align(Alignment.BottomCenter).testTag("reader_toolbar")
                .onSizeChanged { toolbarHeight = it.height }) {
                Column(Modifier.padding(horizontal = 20.dp, vertical = 8.dp)) {
                    if (progressDraft != null && seekChapter != null) BoxWithConstraints(Modifier.fillMaxWidth()) {
                        val bubbleWidth = minOf(maxWidth, 240.dp)
                        val center = 48.dp + (maxWidth - 96.dp).coerceAtLeast(0.dp) * progressDraft!!
                        Surface(color = colors.secondaryContainer, contentColor = colors.onSecondaryContainer,
                            shape = androidx.compose.foundation.shape.RoundedCornerShape(10.dp),
                            modifier = Modifier.offset(x = (center - bubbleWidth / 2).coerceIn(0.dp, maxWidth - bubbleWidth))
                                .width(bubbleWidth).testTag("reader_seek_preview")) {
                            Column(Modifier.padding(horizontal = 10.dp, vertical = 6.dp)) {
                                Text("目标位置 · ${(progressDraft!! * 100).toInt()}%", fontSize = 10.sp)
                                Text(book.chapters[seekChapter].title, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text("第 ${seekChapter + 1} 章 · $seekPageLabel", fontSize = 11.sp)
                            }
                        }
                    } else Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(chapterTitle, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f), color = colors.onSurfaceVariant)
                        val previewPercent = ((progressDraft ?: progress) * 100).toInt()
                        Text("$previewPercent% · " + if (directScroll) "第 ${chapterIndex + 1} / ${book.chapters.size} 章" else
                            "本章 $visiblePageEnd / $chapterPageCount 页", fontSize = 11.sp, color = colors.onSurfaceVariant)
                    }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { jumpChapter(-1) }, enabled = chapterIndex > 0 && !layoutState.preparing && !layoutState.restoring) {
                        Icon(Icons.Outlined.SkipPrevious, "上一章", Modifier.size(22.dp))
                    }
                    Slider(progressDraft ?: if (!raster) progress else if (totalPages <= 1) 0f else (globalPage - 1).toFloat() / (totalPages - 1),
                        onValueChange = { highlightQuery = ""; speechPageMoved(); progressDraft = it }, onValueChangeFinished = {
                            val draft = progressDraft
                            progressDraft = null
                            seekPreviewPage = null
                            settledSeekLocation = null
                            if (draft != null) try { seekProgress(draft) } catch (_: Exception) {
                                scope.launch { snackbar.showSnackbar("无法跳转到目标位置，请重试") }
                            }
                        }, enabled = (!raster || totalPages > 1) && !layoutState.preparing &&
                            (!layoutState.restoring || sourceEbook && ebookNavigationChapter != null),
                        modifier = Modifier.weight(1f).height(36.dp).testTag("reader_progress").semantics { contentDescription = "全书阅读进度" })
                    IconButton(onClick = { jumpChapter(1) }, enabled = chapterIndex < book.chapters.lastIndex && !layoutState.preparing && !layoutState.restoring) {
                        Icon(Icons.Outlined.SkipNext, "下一章", Modifier.size(22.dp))
                    }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        ReaderToolbarAction("目录", Icons.AutoMirrored.Outlined.MenuBook) { openPanel(ReaderPanel.CONTENTS) }
                        ReaderToolbarAction("书签", Icons.Outlined.BookmarkBorder) { annotationKind = null; openPanel(ReaderPanel.ANNOTATIONS) }
                        ReaderToolbarAction("界面设置", Icons.Outlined.Palette, "界面", tint = colors.onSurface) { openPanel(ReaderPanel.INTERFACE) }
                        ReaderToolbarAction("阅读设置", Icons.Outlined.Settings, "设置", tint = colors.onSurface) { openPanel(ReaderPanel.SETTINGS) }
                    }
                }
            }
        }
    }
    val floatingControls: @Composable BoxScope.() -> Unit = {
        if (chromeVisible && panel == null && selectedPassage == null && txtSelection == null) {
            ReaderBrightnessControl(requestedSettings.brightness, { onSettings(requestedSettings.copy(brightness = it)) },
                Modifier.align(Alignment.BottomStart).padding(start = 8.dp,
                    bottom = with(density) { (toolbarHeight + when {
                        autoControlsVisible || autoReading -> autoControlsHeight + floatingActionsHeight
                        speechSession.active -> speechBarHeight + floatingActionsHeight
                        else -> 0
                    }).toDp() } + if (autoControlsVisible || autoReading || speechSession.active) 24.dp else 12.dp),
                onPreview = { brightness -> activity?.window?.let { window -> window.attributes = window.attributes.apply {
                    screenBrightness = if (brightness < 0) -1f else brightness.coerceIn(.01f, 1f)
                } } })
            ReaderFloatingActions(autoReading, speechSession.active, onAuto = {
                if (autoReading) { autoReading = false; autoPaused = false; autoControlsVisible = false }
                else { stopSpeech(); autoReading = true; autoPaused = false; autoControlsVisible = false; chromeVisible = false }
            },
                onSpeech = { autoControlsVisible = false; if (speechSession.active) stopSpeech() else startSpeech() },
                modifier = Modifier.align(Alignment.BottomEnd).padding(bottom = with(density) { toolbarHeight.toDp() } + 8.dp)
                    .onSizeChanged { floatingActionsHeight = it.height })
        }
        if (chromeVisible && (autoControlsVisible || autoReading) && panel == null) {
            Surface(shape = appShape(16.dp), color = colors.surfaceContainerHigh, contentColor = colors.onSurface,
                shadowElevation = 4.dp, modifier = Modifier.align(Alignment.BottomCenter).padding(horizontal = 16.dp)
                    .padding(bottom = with(density) { (toolbarHeight + floatingActionsHeight).toDp() } + 16.dp)
                    .testTag("reader_auto_bar").onSizeChanged { autoControlsHeight = it.height }) {
                ReaderAutoControls(requestedSettings, onSettings, autoReading, onStart = {
                    stopSpeech(); autoReading = true; autoPaused = false; autoControlsVisible = false; chromeVisible = false
                }, onStop = { autoReading = false; autoControlsVisible = false })
            }
        }
        if (chromeVisible && !autoControlsVisible && speechSession.active && selectedPassage == null && txtSelection == null) {
            Surface(shape = androidx.compose.foundation.shape.RoundedCornerShape(20.dp), color = colors.surfaceContainerHigh,
                contentColor = colors.onSurface,
                shadowElevation = 6.dp, modifier = Modifier.align(Alignment.BottomCenter).padding(horizontal = 12.dp)
                    .padding(bottom = if (panel == ReaderPanel.INTERFACE || panel == ReaderPanel.SETTINGS || panel == ReaderPanel.FONTS) halfScreen + 12.dp
                        else if (chromeVisible) with(density) { (toolbarHeight + floatingActionsHeight).toDp() } + 16.dp else 36.dp)
                    .onSizeChanged { speechBarHeight = it.height }
                    .testTag("reader_speech_bar")) {
                Column(Modifier.padding(horizontal = 8.dp, vertical = 2.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Outlined.Headphones, "朗读开启", tint = Color(0xFFE35858), modifier = Modifier.size(18.dp))
                        IconButton(onClick = { stepSpeech(-1) }) { Icon(Icons.Outlined.FastRewind, "回退一段") }
                        IconButton(onClick = { toggleSpeech() }) { Icon(if (speaking) Icons.Outlined.Pause else Icons.Outlined.PlayArrow, if (speaking) "暂停朗读" else "继续朗读") }
                        IconButton(onClick = { stepSpeech(1) }) { Icon(Icons.Outlined.FastForward, "快进一段") }
                        FilterChip(settings.ttsFollowPage, { onSettings(requestedSettings.copy(ttsFollowPage = !settings.ttsFollowPage)) }, { Text("同步", fontSize = 11.sp) },
                            colors = FilterChipDefaults.filterChipColors(selectedLabelColor = Color(0xFFE35858), selectedContainerColor = Color(0xFFE35858).copy(alpha = .15f)))
                        IconButton(onClick = ::stopSpeech) { Icon(Icons.Outlined.Close, "关闭朗读") }
                        IconButton(onClick = onSpeechSettings, modifier = Modifier.size(40.dp).testTag("reader_speech_settings")) {
                            Icon(Icons.Outlined.Settings, "朗读设置", tint = colors.onSurface)
                        }
                    }
                    Row(Modifier.fillMaxWidth().height(36.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("语速", fontSize = 11.sp, modifier = Modifier.padding(horizontal = 6.dp))
                        Slider(speechSpeedDraft, { speechSpeedDraft = it }, Modifier.weight(1f).semantics { contentDescription = "悬浮栏朗读语速" },
                            valueRange = .5f..2f, steps = 14, onValueChangeFinished = {
                                if (speechSpeedDraft != settings.ttsSpeed) onSettings(requestedSettings.copy(ttsSpeed = speechSpeedDraft)) })
                        Text(String.format(LocalLocale.current.platformLocale, "%.1f×", speechSpeedDraft), fontSize = 11.sp, modifier = Modifier.padding(end = 6.dp))
                    }
                }
            }
        }
    }
    val readerOverlays: @Composable BoxScope.() -> Unit = {
        if (speechSession.active && followPagePrompt && !settings.ttsFollowPage && selectedPassage == null && txtSelection == null) {
            Surface(shape = androidx.compose.foundation.shape.RoundedCornerShape(16.dp), color = colors.surfaceContainerHigh,
                contentColor = colors.onSurface, shadowElevation = 6.dp,
                modifier = Modifier.align(Alignment.BottomCenter).padding(horizontal = 12.dp)
                    .padding(bottom = if (chromeVisible) with(density) { (toolbarHeight + speechBarHeight + floatingActionsHeight).toDp() } + 24.dp else 36.dp)
                    .testTag("reader_speech_prompt")) {
                Row(Modifier.padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(if (promptOnReturn) "返回朗读位置？" else "从当前页面朗读？", Modifier.weight(1f), fontSize = 11.sp)
                    TextButton(onClick = {
                        if (promptOnReturn) { promptOnReturn = false; followPagePrompt = false } else startSpeech()
                    }) { Text(if (promptOnReturn) "留在此页" else "确认") }
                    TextButton(onClick = {
                        speechDetached = false
                        promptOnReturn = false
                        speechNavigationVersion = manualNavigationVersion
                        claimSpeechPosition()
                        spokenLocation?.let { (segment, offset) ->
                            jump(segment.chapter, if (raster) segment.page else locatePage(segment.chapter, offset), offset, fromSpeech = true)
                        }
                        followPagePrompt = false
                    }) { Text(if (settings.ttsFollowPage) "返回原位置" else "回到朗读点") }
                }
            }
        }
        returnPosition?.takeIf { chromeVisible && !speechSession.active && panel == null && selectedPassage == null }?.let { previous ->
            FilledTonalButton(onClick = {
                jump(previous.chapter, previous.page, previous.offset, previous.imagePath, previous.imageIndex)
                returnPosition = null
            }, enabled = !layoutState.preparing && !layoutState.restoring,
                modifier = Modifier.align(Alignment.BottomCenter)
                    .padding(start = 16.dp, end = 16.dp, bottom = with(density) { toolbarHeight.toDp() } + 12.dp)
                    .widthIn(max = 360.dp).testTag("reader_jump_return"),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)) {
                Icon(if (previous.forward) Icons.AutoMirrored.Outlined.ArrowForward else Icons.AutoMirrored.Outlined.ArrowBack,
                    if (previous.forward) "返回较后位置" else "返回较前位置", Modifier.size(18.dp))
                Text("返回 ${previous.title} · ${(previous.progress * 100).toInt()}%", modifier = Modifier.padding(start = 6.dp),
                    fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        searchReturnPosition?.takeIf { panel == null && selectedPassage == null && tappedNoteIds.isEmpty() && tappedSourceFootnote == null }?.let { previous ->
            FilledTonalButton(onClick = {
                jump(previous.chapter, previous.page, previous.offset, previous.imagePath, previous.imageIndex)
            }, enabled = !layoutState.preparing && !layoutState.restoring,
                modifier = Modifier.align(Alignment.BottomCenter)
                    .padding(start = 16.dp, end = 16.dp, bottom =
                        (if (chromeVisible) with(density) { (toolbarHeight + speechBarHeight + floatingActionsHeight).toDp() } + 12.dp else 36.dp) +
                            if (speechSession.active && followPagePrompt) 56.dp else 0.dp)
                    .testTag("reader_search_return"),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)) {
                Icon(Icons.AutoMirrored.Outlined.ArrowBack, null, Modifier.size(18.dp))
                Text("返回原位置", modifier = Modifier.padding(start = 6.dp), fontSize = 12.sp)
            }
        }
        if (currentBookmarks.isNotEmpty()) {
            val ribbonColor = colors.primary
            Canvas(Modifier.align(Alignment.TopEnd).padding(end = if (chromeVisible) 6.dp else 24.dp, top = if (chromeVisible) 56.dp else 0.dp)
                .width(18.dp).height(28.dp).testTag("reader_bookmark_marker").semantics { contentDescription = "当前页书签" }) {
                val path = Path().apply { moveTo(0f, 0f); lineTo(size.width, 0f); lineTo(size.width, size.height);
                    lineTo(size.width / 2, size.height - 8.dp.toPx()); lineTo(0f, size.height); close() }
                drawPath(path, ribbonColor)
            }
        }
        if (panel == ReaderPanel.INTERFACE || panel == ReaderPanel.SETTINGS || panel == ReaderPanel.FONTS) {
            Surface(color = colors.surface, shadowElevation = 4.dp,
                modifier = (if (landscapePanel) Modifier.align(Alignment.CenterEnd).fillMaxWidth(.5f).fillMaxHeight()
                    else Modifier.align(Alignment.BottomCenter).fillMaxWidth().heightIn(max = halfScreen)).testTag("reader_settings_sheet")) {
                if (panel != ReaderPanel.SETTINGS) ReaderCompactSettings(requestedSettings, raster, onSettings,
                    onImportFont, onImportBackground, onFonts = { panel = ReaderPanel.FONTS },
                    sourceCssAvailable = !raster && book.format in setOf(BookFormat.EPUB, BookFormat.MOBI), pdf = book.format == BookFormat.PDF)
                else ReaderPreferencesPanel(requestedSettings, onSettings, onResetDefaults)
            }
        }
        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter))
        imagePreview?.let { ReaderImageViewer(it, { imagePreview = null }, Modifier.matchParentSize()) }
    }
    ReaderViewport(Modifier.fillMaxSize().background(background).safeDrawingPadding().pointerInput(book.id) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                if (event.changes.any { it.pressed }) com.eyue.reader.data.ImportWorkPriority.interaction()
            }
        }
    }) {
        readerBody()
        readerBars()
        floatingControls()
        readerOverlays()
    }

    if (speechError != null) AlertDialog(onDismissRequest = { speechSession.clearError(speech) }, title = { Text("朗读失败") },
        text = { ReaderDialogAppearance(settings); Text(speechError.orEmpty()) }, confirmButton = { TextButton(onClick = { speechSession.clearError(speech) }) { Text("知道了") } })
    dictionaryPassage?.let { ReaderDictionaryBubble(it) { dictionaryPassage = null } }
    selectedPassage?.let { selected ->
        fun clearSelection() { selectedPassage = null; selectionReset++ }
        ReaderSelectionEditor(settings, selected, editorKind, { editorKind = it }, noteDraft, { noteDraft = it }, markColor, { markColor = it },
            onSave = {
                onAddAnnotation(Annotation(bookId = book.id, chapterIndex = selected.chapter, pageIndex = selected.page,
                    characterOffset = selected.start, endOffset = selected.end, quote = selected.quote,
                    note = if (editorKind == AnnotationKind.NOTE) noteDraft.trim() else "", kind = editorKind, color = markColor,
                    imagePath = selected.imagePath, underlineStyle = underlineStyle))
                clearSelection()
                scope.launch { snackbar.showSnackbar("已保存${when (editorKind) { AnnotationKind.NOTE -> "笔记"; AnnotationKind.UNDERLINE -> "划线"; else -> "彩色标记" }}") }
            }, onDismiss = ::clearSelection, underlineStyle = underlineStyle, onUnderlineStyle = { underlineStyle = it })
    }
    val tappedNotes = tappedNoteIds.mapNotNull { id -> annotations.firstOrNull { it.id == id } }
    LaunchedEffect(tappedNoteIds, tappedNotes) {
        if (tappedNoteIds.isNotEmpty() && tappedNotes.isEmpty()) tappedNoteIds = emptyList()
    }
    if (tappedNotes.isNotEmpty()) ReaderAnnotationPreview(settings, tappedNotes, annotationAnchor, onDeleteAnnotation) { tappedNoteIds = emptyList() }
    tappedSourceFootnote?.let { footnote -> ReaderSourceFootnotePreview(footnote, annotationAnchor) { tappedSourceFootnote = null } }
    txtSelection?.let { selected ->
        ReaderTxtEditor(settings, selected, onSave = { replacement ->
            txtSelection = null
            selectionReset++
            onEditTxt(selected.chapter, selected.start, selected.end, replacement)
        }, onDismiss = { txtSelection = null; selectionReset++ })
    }
    when (panel) {
        ReaderPanel.FONTS -> ReaderFontSettings(settings, onSettings, { panel = ReaderPanel.INTERFACE; onImportFont() }, { panel = ReaderPanel.INTERFACE })
        ReaderPanel.SPACING -> ReaderSpacingSettings(settings, onSettings, { panel = null })
        ReaderPanel.CONTENTS -> {
            val speechStatus = rememberSpeechCacheStatus(importedBook, speechCacheConfig, speechCacheRevision, commonVoiceRoles,
                speechCacheProfiles)
            ReaderContentsPanel(book, chapterIndex, pageIndex, settings, { panel = null },
            onChapterRules = if (book.mode == LibraryMode.NOVEL) onChapterRules else null,
            onGenerateSpeech = onGenerateSpeech,
            speechGenerationBusy = speechGenerationBusy,
            cachedSpeechChapters = speechStatus.chapters, speechBookComplete = speechStatus.complete,
            otherCachedSpeechChapters = speechStatus.otherChapters,
            speechGeneration = speechGeneration, onCancelSpeech = onCancelSpeech,
            onHierarchyChange = { onSettings(requestedSettings.copy(hierarchicalContents = it)) }) { targetChapter, targetPage ->
            jumpPage(targetChapter, targetPage); panel = null
            }
        }
        ReaderPanel.SEARCH -> androidx.compose.ui.window.Dialog(onDismissRequest = { panel = null; onSearchClosed() },
            properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
            ReaderDialogAppearance(settings)
            Surface(Modifier.fillMaxSize().testTag("reader_search_fullscreen"), color = colors.surface) {
                Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
                    Row(Modifier.fillMaxWidth().height(48.dp), verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = { panel = null; onSearchClosed() }, modifier = Modifier.testTag("reader_search_close")) {
                            Icon(Icons.AutoMirrored.Outlined.ArrowBack, "关闭搜索")
                        }
                        Text("全文搜索与替换", style = MaterialTheme.typography.titleSmall)
                    }
                    ReaderSearchPanel(book, document, raster, searchQuery, { searchQuery = it },
                        onReplaceMatch = onReplaceMatch, onReplaceAll = onReplaceAll, replacing = textEditBusy,
                        initialReplacement = resumeSearch?.replacement.orEmpty(),
                        currentChapter = chapterIndex, currentOffset = characterOffset, currentPage = pageIndex) { result ->
                        val previous = ReaderReturnPosition(chapterIndex, pageIndex, characterOffset, positionImagePath,
                            currentPageRange?.imageIndex?.takeIf { it >= 0 }, chapterTitle, progress, false)
                        jump(result.chapter, result.page, result.offset)
                        searchReturnPosition = previous
                        highlightQuery = searchQuery.trim(); panel = null; onSearchClosed()
                    }
                }
            }
        }
        ReaderPanel.ANNOTATIONS -> {
            val notes: @Composable () -> Unit = {
                ReaderDialogAppearance(settings)
                ReaderAnnotationsPanel(book, raster, annotations, annotationKind, { annotationKind = it },
                    annotationQuery, { annotationQuery = it }, onJump = { item ->
                        jump(item.chapterIndex, item.pageIndex, item.characterOffset, item.imagePath); panel = null
                    }, onDelete = onDeleteAnnotation)
            }
            if (landscapePanel) androidx.compose.ui.window.Dialog(onDismissRequest = { panel = null },
                properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)) {
                Row(Modifier.fillMaxSize()) {
                    Spacer(Modifier.weight(1f).fillMaxHeight().clickable { panel = null })
                    Surface(Modifier.weight(1f).fillMaxHeight(), color = colors.surface) {
                        Column { notes() }
                    }
                }
            } else ModalBottomSheet(onDismissRequest = { panel = null },
                sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = colors.surface) { notes() }
        }
        ReaderPanel.INTERFACE, ReaderPanel.SETTINGS, null -> Unit
    }
}

@Composable
private fun ReaderToolbarAction(description: String, icon: ImageVector, label: String = description,
    tint: Color = MaterialTheme.colorScheme.onSurface, onClick: () -> Unit) {
    Column(Modifier.width(48.dp).clickable(onClick = onClick).padding(vertical = 8.dp).semantics { contentDescription = description },
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Icon(icon, null, Modifier.size(22.dp), tint = tint); Text(label, fontSize = 10.sp, color = tint)
    }
}

@Composable
private fun ReaderStatus(settings: ReaderSettings, chapterTitle: String, color: Color, hasBookmark: Boolean) {
    val context = LocalContext.current
    var time by remember { mutableStateOf(SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())) }
    var battery by remember { mutableIntStateOf(-1) }
    LaunchedEffect(settings.showTime) {
        while (settings.showTime) { time = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date()); delay(30_000) }
    }
    DisposableEffect(context, settings.showBattery) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
                val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
                battery = if (level >= 0 && scale > 0) level * 100 / scale else -1
            }
        }
        if (settings.showBattery) context.registerReceiver(receiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        onDispose { if (settings.showBattery) context.unregisterReceiver(receiver) }
    }
    Row(Modifier.fillMaxWidth().height(26.dp).padding(start = 24.dp, end = if (hasBookmark) 48.dp else 24.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(if (settings.showChapter) chapterTitle else "", Modifier.weight(1f), color = color, fontSize = 10.sp,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (settings.showTime) Text(time, color = color, fontSize = 10.sp, modifier = Modifier.padding(start = 10.dp))
        if (settings.showBattery && battery >= 0) Text("$battery%", color = color, fontSize = 10.sp, modifier = Modifier.padding(start = 10.dp))
    }
}

internal fun readerPageText(text: String, page: ReaderTextPage): String = text.substring(page.start, page.end).removeSuffix("\n")

@Composable
private fun rememberReaderAnnotatedPage(text: String, page: ReaderTextPage, bookId: String, chapter: Int,
    annotations: List<Annotation>, query: String, searchColor: Color, night: Boolean, sourceStyles: ReaderSourceStyles?,
    baseStyle: TextStyle, spoken: IntRange?, sourceFootnotes: List<SourceFootnote>, dialogueColor: Long?,
    annotationSelection: ReaderSelectedPassage?): AnnotatedString {
    val selection = annotationSelection?.takeIf { it.chapter == chapter && !it.raster && it.imagePath == null }
    val selectionColor = MaterialTheme.colorScheme.primary.copy(alpha = .34f)
    return remember(text, page, bookId, chapter, annotations, query, searchColor, night, sourceStyles, baseStyle, spoken,
        sourceFootnotes, dialogueColor, selection, selectionColor) {
        readerAnnotatedPage(text, page, bookId, chapter, annotations, query, searchColor, night, sourceStyles, baseStyle,
            spoken, sourceFootnotes, dialogueColor, selection, selectionColor)
    }
}

private fun readerAnnotatedPage(text: String, page: ReaderTextPage, bookId: String, chapter: Int, annotations: List<Annotation>,
    query: String, searchColor: Color, night: Boolean, sourceStyles: ReaderSourceStyles?, baseStyle: TextStyle,
    spoken: IntRange?, sourceFootnotes: List<SourceFootnote>, dialogueColor: Long?,
    selection: ReaderSelectedPassage?, selectionColor: Color): AnnotatedString {
    val visible = readerPageText(text, page)
    val result = AnnotatedString.Builder(sourceStyles?.apply(text, page.start, page.end, baseStyle) ?: AnnotatedString(visible))
    dialogueColor?.let { result.colorDialogue(text, page.start, page.start + visible.length, it) }
    readerSearchHighlight(visible, query, searchColor).spanStyles.forEach { result.addStyle(it.item, it.start, it.end) }
    sourceFootnotes.filter { it.imagePath == null }.forEach { item ->
        val start = (item.start - page.start).coerceIn(0, visible.length)
        val end = (item.end - page.start).coerceIn(0, visible.length)
        if (end > start) result.addStyle(SpanStyle(color = if (night) Color(0xFFA9C8F0) else Color(0xFF46638B),
            textDecoration = TextDecoration.Underline), start, end)
    }
    annotations.filter { it.bookId == bookId && it.chapterIndex == chapter && it.imagePath == null && it.kind != AnnotationKind.BOOKMARK }.forEach { item ->
        val range = readerAnnotationRange(text, item) ?: return@forEach
        val start = (range.first - page.start).coerceIn(0, visible.length)
        val end = (range.last + 1 - page.start).coerceIn(0, visible.length)
        if (end > start) {
            if (item.kind == AnnotationKind.UNDERLINE) result.addReaderUnderline(start, end, item.underlineStyle, Color.Unspecified)
            else result.addStyle(SpanStyle(background = Color(item.color ?: ReaderMarkColors.first().second).copy(alpha = if (night) 0.26f else 0.4f)), start, end)
        }
    }
    spoken?.let {
        val start = (it.first - page.start).coerceIn(0, visible.length)
        val end = (it.last + 1 - page.start).coerceIn(0, visible.length)
        if (end > start) result.addStyle(SpanStyle(background = Color(0xFFFFA66B).copy(alpha = if (night) .3f else .35f)), start, end)
    }
    selection?.let {
        val start = (it.start - page.start).coerceIn(0, visible.length)
        val end = (it.end - page.start).coerceIn(0, visible.length)
        if (end > start) result.addStyle(SpanStyle(background = selectionColor), start, end)
    }
    return result.toAnnotatedString()
}

@Composable
private fun ReaderWindowEffects(activity: Activity?, view: android.view.View, settings: ReaderSettings) {
    val latestNightMode by rememberUpdatedState(settings.nightMode)
    DisposableEffect(view, settings.keepScreenOn) {
        val previous = view.keepScreenOn
        view.keepScreenOn = settings.keepScreenOn
        onDispose { view.keepScreenOn = previous }
    }
    DisposableEffect(activity, settings.hideStatusBar) {
        val controller = activity?.let { WindowCompat.getInsetsController(it.window, it.window.decorView) }
        if (settings.hideStatusBar) controller?.hide(androidx.core.view.WindowInsetsCompat.Type.statusBars())
        else controller?.show(androidx.core.view.WindowInsetsCompat.Type.statusBars())
        controller?.systemBarsBehavior = androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        onDispose { controller?.show(androidx.core.view.WindowInsetsCompat.Type.statusBars()) }
    }
    DisposableEffect(activity, settings.nightMode) {
        val controller = activity?.let { WindowCompat.getInsetsController(it.window, it.window.decorView) }
        controller?.isAppearanceLightStatusBars = !settings.nightMode
        controller?.isAppearanceLightNavigationBars = !settings.nightMode
        onDispose {
            controller?.isAppearanceLightStatusBars = !latestNightMode
            controller?.isAppearanceLightNavigationBars = !latestNightMode
        }
    }
    DisposableEffect(activity) {
        val window = activity?.window
        val previous = window?.attributes?.screenBrightness
        window?.let { owner -> owner.attributes = owner.attributes.apply {
            screenBrightness = if (settings.brightness < 0f) -1f else settings.brightness.coerceIn(0.01f, 1f)
        } }
        onDispose { if (window != null && previous != null) window.attributes = window.attributes.apply { screenBrightness = previous } }
    }
    LaunchedEffect(activity, settings.brightness) {
        activity?.window?.let { window -> window.attributes = window.attributes.apply {
            screenBrightness = if (settings.brightness < 0f) -1f else settings.brightness.coerceIn(.01f, 1f)
        } }
    }
}

@Composable
private fun ReaderViewport(modifier: Modifier, content: @Composable BoxScope.() -> Unit) {
    Box(modifier, content = content)
}
