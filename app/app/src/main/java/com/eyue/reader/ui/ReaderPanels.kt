package com.eyue.reader.ui

import com.eyue.reader.ui.AppIcon as Icon

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Headphones
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.view.WindowCompat
import com.eyue.reader.data.Annotation
import com.eyue.reader.data.AiSpeechBatchProgress
import com.eyue.reader.data.LibraryMode
import com.eyue.reader.data.AnnotationKind
import com.eyue.reader.data.Book
import com.eyue.reader.data.BookFormat
import com.eyue.reader.data.ReaderSettings
import com.eyue.reader.data.UnderlineStyle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

internal val ReaderMarkColors = listOf(
    "黄色" to 0xFFFFD76CL, "绿色" to 0xFFA6DCA4L,
    "蓝色" to 0xFFA9C8F0L, "粉色" to 0xFFFFB5BAL
)

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
internal fun ReaderMoreSettings(settings: ReaderSettings, onSettings: (ReaderSettings) -> Unit,
    onFonts: () -> Unit, onSpacing: () -> Unit, onClose: () -> Unit,
    onResetDefaults: () -> Unit = {}) {
    ReaderDialogFrame("阅读设置", settings, onClose) { ReaderPreferenceSettings(settings, onSettings, onResetDefaults) }
}

@Composable
internal fun ReaderPreferenceSettings(settings: ReaderSettings, onSettings: (ReaderSettings) -> Unit,
    onResetDefaults: () -> Unit = {}) {
    var confirmReset by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        ReaderToggle("时间", settings.showTime) { onSettings(settings.copy(showTime = it)) }
        ReaderToggle("电量", settings.showBattery) { onSettings(settings.copy(showBattery = it)) }
        ReaderToggle("章节名称", settings.showChapter) { onSettings(settings.copy(showChapter = it)) }
        ReaderToggle("隐藏系统状态栏", settings.hideStatusBar, Modifier.testTag("reader_hide_status_bar")) {
            onSettings(settings.copy(hideStatusBar = it))
        }
        ReaderToggle("音量键与实体键翻页", settings.volumePaging) { onSettings(settings.copy(volumePaging = it)) }
        ReaderToggle("阅读时保持亮屏", settings.keepScreenOn) { onSettings(settings.copy(keepScreenOn = it)) }
        HorizontalDivider()
        TextButton(onClick = { confirmReset = true }, modifier = Modifier.testTag("reader_reset_defaults")) { Text("恢复本模式默认设置") }
    }
    if (confirmReset) AlertDialog(onDismissRequest = { confirmReset = false },
        title = { Text("恢复本模式默认设置？") },
        text = { Text("恢复当前小说或漫画模式的阅读设置，另一模式的设置保持不变。") },
        confirmButton = { TextButton(onClick = { confirmReset = false; onResetDefaults() },
            modifier = Modifier.testTag("reader_reset_defaults_confirm")) { Text("恢复默认") } },
        dismissButton = { TextButton(onClick = { confirmReset = false }) { Text("取消") } })
}

@Composable
internal fun ReaderFontSettings(settings: ReaderSettings, onSettings: (ReaderSettings) -> Unit, onImport: () -> Unit, onClose: () -> Unit) {
    ReaderDialogFrame("字体格式", settings, onClose) {
        listOf("等宽字体").forEach { name ->
            Row(Modifier.fillMaxWidth().clickable { onSettings(settings.copy(fontName = name, fontPath = null)) }
                .padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(name, Modifier.weight(1f))
                if (settings.fontPath == null && settings.fontName == name) Text("已选", color = MaterialTheme.colorScheme.primary, fontSize = 12.sp)
            }
        }
        settings.fonts.forEach { font ->
            Row(Modifier.fillMaxWidth().clickable { onSettings(settings.copy(fontName = font.name, fontPath = font.path)) }
                .padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(font.name, Modifier.weight(1f))
                if (settings.fontPath == font.path) Text("已选", color = MaterialTheme.colorScheme.primary, fontSize = 12.sp)
            }
        }
        TextButton(onClick = onImport) { Text("导入 TTF / OTF 字体") }
    }
}

@Composable
internal fun ReaderSpacingSettings(settings: ReaderSettings, onSettings: (ReaderSettings) -> Unit, onClose: () -> Unit) {
    var lineHeightDraft by remember(settings.lineHeight) { mutableFloatStateOf(settings.lineHeight) }
    var paragraphSpacingDraft by remember(settings.paragraphSpacing) { mutableFloatStateOf(settings.paragraphSpacing) }
    var letterSpacingDraft by remember(settings.letterSpacing) { mutableFloatStateOf(settings.letterSpacing) }
    ReaderDialogFrame("间距", settings, onClose) {
        ReaderSettingLabel("行间距", String.format(LocalLocale.current.platformLocale, "%.2f", lineHeightDraft))
        Slider(lineHeightDraft, { lineHeightDraft = it }, Modifier.semantics { contentDescription = "阅读行间距" }, valueRange = 1.2f..2.4f,
            onValueChangeFinished = { if (lineHeightDraft != settings.lineHeight) onSettings(settings.copy(lineHeight = lineHeightDraft)) })
        ReaderSettingLabel("段间距", String.format(LocalLocale.current.platformLocale, "%.1f", paragraphSpacingDraft))
        Slider(paragraphSpacingDraft, { paragraphSpacingDraft = it }, Modifier.semantics { contentDescription = "阅读段间距" }, valueRange = 0f..2f,
            onValueChangeFinished = { if (paragraphSpacingDraft != settings.paragraphSpacing) onSettings(settings.copy(paragraphSpacing = paragraphSpacingDraft)) })
        ReaderSettingLabel("字间距", String.format(LocalLocale.current.platformLocale, "%.1f", letterSpacingDraft))
        Slider(letterSpacingDraft, { letterSpacingDraft = it }, Modifier.semantics { contentDescription = "阅读字间距" }, valueRange = -0.2f..3f,
            onValueChangeFinished = { if (letterSpacingDraft != settings.letterSpacing) onSettings(settings.copy(letterSpacing = letterSpacingDraft)) })
    }
}

@Composable
private fun ReaderDialogFrame(title: String, settings: ReaderSettings, onClose: () -> Unit, content: @Composable () -> Unit) {
    AlertDialog(onDismissRequest = onClose, title = { Text(title) }, confirmButton = { TextButton(onClick = onClose) { Text("完成") } },
        text = {
            ReaderDialogAppearance(settings)
            Column(Modifier.fillMaxWidth().heightIn(max = 440.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)) { content() }
        })
}

@Composable
internal fun ReaderSelectionEditor(
    settings: ReaderSettings, selection: ReaderSelectedPassage, kind: AnnotationKind, onKind: (AnnotationKind) -> Unit,
    note: String, onNote: (String) -> Unit, color: Long, onColor: (Long) -> Unit,
    onSave: () -> Unit, onDismiss: () -> Unit,
    underlineStyle: UnderlineStyle = UnderlineStyle.STRAIGHT, onUnderlineStyle: (UnderlineStyle) -> Unit = {}
) {
    val size = LocalWindowInfo.current.containerSize
    val anchor = selection.anchor ?: Rect(size.width / 2f, size.height / 2f, size.width / 2f + 1, size.height / 2f + 1)
    ReaderAnnotationPopup(anchor, onDismiss, focusable = kind == AnnotationKind.NOTE) {
        if (selection.quote.isNotBlank()) Text(selection.quote, maxLines = 2, overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        ReaderCompactActionMenu(listOf(
            ReaderCompactAction("note", "笔记", kind == AnnotationKind.NOTE) { onKind(AnnotationKind.NOTE) },
            ReaderCompactAction("highlight", "标记", kind == AnnotationKind.HIGHLIGHT) { onKind(AnnotationKind.HIGHLIGHT) }
        ) + listOfNotNull(if (!selection.raster) ReaderCompactAction("underline", "划线", kind == AnnotationKind.UNDERLINE) {
            onKind(AnnotationKind.UNDERLINE)
        } else null), moreTag = "reader_annotation_kind_more")
        if (kind == AnnotationKind.UNDERLINE) ReaderUnderlineStylePicker(underlineStyle, onUnderlineStyle)
        if (kind != AnnotationKind.UNDERLINE) ReaderColorPicker(color, onColor)
        if (kind == AnnotationKind.NOTE) OutlinedTextField(note, onNote, Modifier.fillMaxWidth().testTag("reader_note_input"),
            label = { Text("写下想法") }, minLines = 2, maxLines = 4)
        ReaderCompactActionMenu(listOf(
            ReaderCompactAction("save", "保存", enabled = kind in listOf(AnnotationKind.HIGHLIGHT, AnnotationKind.UNDERLINE) || note.isNotBlank(), onClick = onSave),
            ReaderCompactAction("cancel", "取消", onClick = onDismiss)
        ), moreTag = "reader_annotation_actions_more")
    }
}

// Dialogs have their own Android window; brightness should remain the same while using reader controls.
@Composable
internal fun ReaderDialogAppearance(settings: ReaderSettings) {
    val view = LocalView.current
    val window = remember(view) {
        (view as? DialogWindowProvider)?.window ?: generateSequence(view.parent) { it.parent }
            .filterIsInstance<DialogWindowProvider>().firstOrNull()?.window
    }
    SideEffect {
        window?.let { owner ->
            WindowCompat.getInsetsController(owner, owner.decorView).apply {
                isAppearanceLightStatusBars = !settings.nightMode
                isAppearanceLightNavigationBars = !settings.nightMode
            }
        }
    }
    DisposableEffect(window, settings.brightness) {
        val previous = window?.attributes?.screenBrightness
        window?.let { owner -> owner.attributes = owner.attributes.apply {
            screenBrightness = if (settings.brightness < 0f) -1f else settings.brightness.coerceIn(0.01f, 1f)
        } }
        onDispose { if (window != null && previous != null) window.attributes = window.attributes.apply { screenBrightness = previous } }
    }
}

@Composable
internal fun ReaderColorPicker(selected: Long, onColor: (Long) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        ReaderMarkColors.forEach { (name, value) ->
            Box(Modifier.size(34.dp).background(Color(value), CircleShape)
                .border(if (selected == value) 2.dp else 0.dp, MaterialTheme.colorScheme.primary, CircleShape)
                .clickable { onColor(value) }.semantics { contentDescription = "$name 标记颜色" })
        }
    }
}

private data class ReaderSearchRow(val key: String, val title: String? = null, val depth: Int = 0, val hit: ReaderSearchHit? = null)

private data class ReaderSearchHit(val result: ReaderSearchResult, val matchedText: String, val absolute: Long)

@Composable
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
internal fun androidx.compose.foundation.layout.ColumnScope.ReaderSearchPanel(book: Book, document: ReaderDocument?, raster: Boolean, query: String,
    onQuery: (String) -> Unit,
    onReplaceMatch: ((ReaderSearchResult, String, String) -> Unit)? = null,
    onReplaceAll: ((String, String) -> Unit)? = null,
    replacing: Boolean = false,
    initialReplacement: String = "",
    currentChapter: Int = book.chapterIndex, currentOffset: Int = book.characterOffset, currentPage: Int = book.pageIndex,
    onResult: (ReaderSearchResult) -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val preferences = remember(context) { context.getSharedPreferences("reader_search", 0) }
    var nearby by remember { mutableStateOf(preferences.getBoolean("nearby", true)) }
    var expanded by remember(book.id) { mutableStateOf<Set<String>>(emptySet()) }
    var pendingScroll by remember(book.id) { mutableStateOf<String?>(null) }
    val listState = rememberLazyListState()
    var results by remember(book.id) { mutableStateOf<List<ReaderSearchHit>>(emptyList()) }
    var searchStarts by remember(book.id) { mutableStateOf<Map<Pair<Int, Int>, Long>>(emptyMap()) }
    var searching by remember(book.id) { mutableStateOf(false) }
    var searchFailure by remember(book.id) { mutableStateOf<String?>(null) }
    var replacement by remember(book.id) { mutableStateOf(initialReplacement) }
    var editing by remember(book.id, book.contentVersion) { mutableStateOf<ReaderSearchHit?>(null) }
    var editText by remember(editing) { mutableStateOf(editing?.matchedText.orEmpty()) }
    var confirmingAll by remember(book.id, book.contentVersion) { mutableStateOf(false) }
    val locationLabels = remember(book.chapters, book.publicationContents) { readerSearchLocationIndex(book.chapters, book.publicationContents) }
    val searchSources = remember(book.chapters) { book.chapters.map { it.id to it.textPath } }
    val searchIndex = remember(book.id, book.contentVersion, searchSources, document?.readText, document?.text) {
        ChapterSearchIndex()
    }
    val editable = book.mode == LibraryMode.NOVEL && !raster && !book.cloudOnly &&
        book.format in setOf(BookFormat.TXT, BookFormat.EPUB, BookFormat.MOBI)
    val canReplace = editable && (onReplaceMatch != null || onReplaceAll != null)
    // Preparing an unchanged chapter's styles must not remove a result between its two taps.
    LaunchedEffect(book.id, book.contentVersion, searchSources, query, document?.readText,
        if (document?.readText == null) document?.text else null, document?.pageText) {
        results = emptyList()
        searchFailure = null
        if (query.isBlank() || document == null) { searching = false; return@LaunchedEffect }
        searching = true
        try {
            delay(220)
            val needle = query.trim()
            val foundResults = withContext(Dispatchers.IO) {
                val matches = mutableListOf<ReaderSearchHit>()
                val starts = mutableMapOf<Pair<Int, Int>, Long>()
                var absolute = 0L
                val work = currentCoroutineContext()
                fun search(text: String, chapter: Int, page: Int) {
                    starts[chapter to page] = absolute
                    var cursor = 0
                    while (cursor < text.length) {
                        work.ensureActive()
                        val found = text.indexOf(needle, cursor, ignoreCase = true)
                        if (found < 0) break
                        val result = ReaderSearchResult(chapter, page, found, "")
                        matches += ReaderSearchHit(result, if (text.startsWith(needle, found)) needle
                            else text.substring(found, found + needle.length), absolute + found)
                        cursor = found + needle.length
                    }
                    absolute += text.length.toLong() + 1
                }
                if (raster) {
                    document.pageText.forEachIndexed { chapter, pages ->
                        pages.forEachIndexed { page, text -> search(text, chapter, page) }
                    }
                } else {
                    for (index in book.chapters.indices) {
                        work.ensureActive()
                        val length = searchIndex.absentLength(index, needle)
                        if (length != null) {
                            starts[index to 0] = absolute
                            absolute += length + 1L
                        } else {
                            val text = searchIndex.text(index) {
                                document.readText?.invoke(index) ?: document.text.getOrNull(index).orEmpty()
                            }
                            search(text, index, 0)
                        }
                    }
                }
                matches to starts
            }
            searchStarts = foundResults.second
            results = foundResults.first
        } catch (cancelled: CancellationException) { throw cancelled }
          catch (error: Exception) { searchFailure = error.message ?: "无法读取书籍正文" }
          finally { searching = false }
    }
    ReaderSearchField(query, onQuery, "输入关键词", !replacing,
        Modifier.padding(horizontal = 12.dp).testTag("reader_search_query"), search = true)
    if (canReplace) {
        ReaderSearchField(replacement, { replacement = it }, "替换为（留空可删除匹配文字）", !replacing,
            Modifier.padding(horizontal = 12.dp, vertical = 6.dp).testTag("reader_search_replacement"))
        if (onReplaceAll != null) Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.End) {
            TextButton(onClick = { confirmingAll = true },
                enabled = !replacing && !searching && query.isNotBlank() && results.isNotEmpty(),
                modifier = Modifier.testTag("reader_search_replace_all")) { Text("全部替换") }
        }
    }
    val hasText = document?.let { if (raster) it.pageText.any { pages -> pages.any(String::isNotBlank) }
        else it.readText != null || it.text.any(String::isNotBlank) } ?: false
    Text(when {
        replacing -> "正在应用修改…"
        document == null -> "正在读取文字…"
        searchFailure != null -> "搜索失败：$searchFailure"
        !hasText -> "没有可搜索的文字。漫画按原页阅读，导入时不提取文字；图片和扫描 PDF 需先识别文字。"
        query.isBlank() -> "输入关键词开始搜索"
        searching -> "搜索中…"
        else -> "找到 ${results.size} 处结果"
    }, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 11.sp, modifier = Modifier.padding(12.dp, 6.dp))
    Text("双击进入结果位置", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 10.sp, modifier = Modifier.padding(horizontal = 12.dp))
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("就近搜索", Modifier.weight(1f), fontSize = 12.sp)
        Switch(nearby, { nearby = it; preferences.edit().putBoolean("nearby", it).apply() },
            modifier = Modifier.testTag("reader_search_nearby"))
    }
    val outline = remember(book.chapters, book.publicationContents) { readerContentsEntries(book.chapters, true, book.publicationContents) }
    val outlinePositions = remember(outline) { readerContentsPositionIndex(outline) }
    val outlineKeys = remember(outline) { outline.associateBy { it.key } }
    val paths = remember(results, outline) { results.distinctBy { it.result.chapter to it.result.page }.associateBy({ it.result.chapter to it.result.page }) { hit ->
        val entry = outline.getOrNull(outlinePositions.current(hit.result.chapter, hit.result.page))
        val chain = generateSequence(entry) { it.parentKey?.let(outlineKeys::get) }.toList().asReversed()
        (listOfNotNull(chain.firstOrNull(), chain.lastOrNull()).distinctBy { it.key }).ifEmpty {
            listOf(ReaderContentsEntry("chapter-${hit.result.chapter}", book.chapters[hit.result.chapter].title, hit.result.chapter, 0, 1, 0))
        }
    } }
    val nearest = remember(results, searchStarts, currentChapter, currentOffset, currentPage) {
        val position = (searchStarts[currentChapter to if (raster) currentPage else 0] ?: 0L) + currentOffset
        results.minByOrNull { kotlin.math.abs(it.absolute - position) }
    }
    val nearestKeys = nearest?.let { paths[it.result.chapter to it.result.page] }.orEmpty().map { it.key }.toSet()
    LaunchedEffect(results, nearby) {
        expanded = if (nearby) nearestKeys else emptySet()
        pendingScroll = if (nearby) nearest?.let { "hit-${it.result.chapter}:${it.result.page}:${it.result.offset}" } else null
        if (!nearby) listState.scrollToItem(0)
    }
    val rows = remember(results, paths, expanded) { buildList {
        results.groupBy { paths.getValue(it.result.chapter to it.result.page).first() }.forEach { (root, rootHits) ->
            add(ReaderSearchRow(root.key, "${root.title}（${rootHits.size}）"))
            if (root.key in expanded) rootHits.groupBy { paths.getValue(it.result.chapter to it.result.page).last() }.forEach { (section, hits) ->
                if (section.key != root.key) add(ReaderSearchRow(section.key, "${section.title}（${hits.size}）", 1))
                if (section.key == root.key || section.key in expanded) hits.forEach { hit ->
                    add(ReaderSearchRow("hit-${hit.result.chapter}:${hit.result.page}:${hit.result.offset}", hit = hit))
                }
            }
        }
    } }
    LaunchedEffect(rows, pendingScroll) {
        val index = rows.indexOfFirst { it.key == pendingScroll }
        if (index >= 0) { listState.scrollToItem(index); pendingScroll = null }
    }
    val matchColor = Color(0xFFFFD76C)
    LazyColumn(Modifier.fillMaxWidth().weight(1f).testTag("reader_search_results"), state = listState, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        items(rows, key = { it.key }) { row ->
            if (row.hit == null) {
                Surface(color = if (row.key in nearestKeys) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
                    shape = RoundedCornerShape(8.dp), modifier = Modifier.fillMaxWidth().padding(start = (row.depth * 12).dp)
                        .testTag("reader_search_group_${row.key}").clickable {
                            expanded = if (row.key in expanded) expanded - row.key else expanded + row.key
                        }) {
                    Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(if (row.key in expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, if (row.key in expanded) "收起" else "展开")
                        Text(row.title.orEmpty(), fontSize = 13.sp)
                    }
                }
            } else {
            val hit = row.hit
            val raw = hit.result
            val result by androidx.compose.runtime.produceState(raw, hit, searchIndex) {
                try {
                    value = withContext(Dispatchers.IO) {
                        val text = if (raster) document?.pageText?.getOrNull(raw.chapter)?.getOrNull(raw.page).orEmpty()
                        else searchIndex.text(raw.chapter) {
                            document?.readText?.invoke(raw.chapter) ?: document?.text?.getOrNull(raw.chapter).orEmpty()
                        }
                        raw.copy(snippet = text.substring((raw.offset - 35).coerceAtLeast(0),
                            (raw.offset + hit.matchedText.length + 65).coerceAtMost(text.length)).replace('\n', ' '))
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                  catch (error: Exception) { value = raw.copy(snippet = error.message ?: "无法读取摘要") }
            }
            val tag = "${result.chapter}_${result.page}_${result.offset}"
            Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth().testTag("reader_search_result_$tag").combinedClickable(enabled = !replacing,
                    onClick = {}, onDoubleClick = { onResult(result) })) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(locationLabels.label(result.chapter, result.page) + if (raster) " · 第 ${result.page + 1} 页" else "",
                        modifier = Modifier.testTag("reader_search_location_$tag"), color = MaterialTheme.colorScheme.primary, fontSize = 12.sp)
                    Text(readerSearchHighlight(result.snippet, query.trim(), matchColor, Color(0xFF262626)),
                        Modifier.testTag("reader_search_snippet_$tag"), fontSize = 14.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    if (editable && onReplaceMatch != null) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        TextButton(onClick = { editing = hit }, enabled = !replacing && !searching,
                            modifier = Modifier.testTag("reader_search_edit_$tag")) { Text("编辑") }
                        TextButton(onClick = { onReplaceMatch(result, hit.matchedText, replacement) }, enabled = !replacing && !searching,
                            modifier = Modifier.testTag("reader_search_replace_$tag")) { Text("替换") }
                    }
                }
            }
        }
        }
    }
    editing?.let { hit ->
        AlertDialog(onDismissRequest = { if (!replacing) editing = null }, title = { Text("编辑此处文字") },
            text = { OutlinedTextField(editText, { editText = it }, Modifier.fillMaxWidth().testTag("reader_search_edit_text"),
                enabled = !replacing, minLines = 2, maxLines = 6, label = { Text("修改后文字（留空删除）") }) },
            confirmButton = { TextButton(onClick = {
                onReplaceMatch?.invoke(hit.result, hit.matchedText, editText)
                editing = null
            }, enabled = !replacing, modifier = Modifier.testTag("reader_search_edit_confirm")) { Text("应用修改") } },
            dismissButton = { TextButton(onClick = { editing = null }, enabled = !replacing) { Text("取消") } })
    }
    if (confirmingAll && canReplace && onReplaceAll != null) AlertDialog(onDismissRequest = { confirmingAll = false },
        title = { Text("替换整本书中的所有匹配？") },
        text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("查找：${query.trim()}")
            Text(if (replacement.isEmpty()) "替换为：删除匹配文字" else "替换为：$replacement")
            Text("忽略大小写，按普通文字匹配。处理整本书所有匹配，包括未显示的结果。")
            Text("先在页面预览，点击阅读页右上角“保存”后才写入文件。")
        } },
        confirmButton = { TextButton(onClick = { confirmingAll = false; onReplaceAll(query.trim(), replacement) },
            enabled = !replacing, modifier = Modifier.testTag("reader_search_replace_all_confirm")) { Text("全部替换") } },
        dismissButton = { TextButton(onClick = { confirmingAll = false }, enabled = !replacing) { Text("取消") } })
}

@Composable
internal fun ReaderAnnotationsPanel(
    book: Book, raster: Boolean, annotations: List<Annotation>, kind: AnnotationKind?, onKind: (AnnotationKind?) -> Unit,
    query: String, onQuery: (String) -> Unit, onJump: (Annotation) -> Unit, onDelete: (String) -> Unit
) {
    ReaderPanelTitle("书签与笔记", "彩色摘录随阅读位置保存")
    OutlinedTextField(query, onQuery, Modifier.fillMaxWidth().padding(horizontal = 24.dp), singleLine = true,
        placeholder = { Text("搜索摘录、笔记或章节") }, leadingIcon = { Icon(Icons.Outlined.Search, null) })
    AnnotationFilterRow(kind, onKind, Modifier.padding(horizontal = 24.dp, vertical = 8.dp), tagPrefix = "reader_annotation_filter")
    val matches = annotations.filter { item -> item.bookId == book.id && (kind == null || kind == item.kind) &&
        (query.isBlank() || "${item.quote} ${item.note} ${book.chapters.getOrNull(item.chapterIndex)?.title}".contains(query.trim(), ignoreCase = true))
    }.sortedByDescending { it.createdAt }
    LazyColumn(Modifier.fillMaxWidth().height(360.dp), contentPadding = PaddingValues(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (matches.isEmpty()) item { Text("暂无匹配记录。长按正文可添加笔记或彩色标记。", color = MaterialTheme.colorScheme.onSurfaceVariant) }
        items(matches, key = { it.id }) { item ->
            Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceVariant,
                modifier = Modifier.fillMaxWidth().clickable { onJump(item) }) {
                Row(Modifier.padding(16.dp)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            item.color?.let { Box(Modifier.size(12.dp).background(Color(it), CircleShape)) }
                            Text((book.chapters.getOrNull(item.chapterIndex)?.title ?: "第 ${item.chapterIndex + 1} 章") +
                                if (item.imagePath != null) " · 正文插图" else if (raster) " · 第 ${item.pageIndex + 1} 页" else "", color = MaterialTheme.colorScheme.primary, fontSize = 12.sp)
                        }
                        if (item.quote.isNotBlank()) Text(item.quote, maxLines = 3, overflow = TextOverflow.Ellipsis,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
                        if (item.note.isNotBlank()) Text(item.note, fontSize = 14.sp)
                        if (item.quote.isBlank() && item.note.isBlank()) Text(if (item.kind == AnnotationKind.BOOKMARK) "页面书签" else "页面彩色标记", fontSize = 14.sp)
                    }
                    IconButton(onClick = { onDelete(item.id) }) { Icon(Icons.Outlined.DeleteOutline, "删除记录", tint = MaterialTheme.colorScheme.onSurfaceVariant) }
                }
            }
        }
    }
}

@Composable
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
internal fun ReaderContentsPanel(book: Book, chapter: Int, page: Int, settings: ReaderSettings,
    onClose: () -> Unit, onChapterRules: (() -> Unit)? = null,
    onGenerateSpeech: ((Set<Int>) -> Unit)? = null, speechGenerationBusy: Boolean = false,
    cachedSpeechChapters: Set<Int> = emptySet(), speechGeneration: AiSpeechBatchProgress? = null,
    speechBookComplete: Boolean = false, onCancelSpeech: (() -> Unit)? = null,
    otherCachedSpeechChapters: Set<Int> = emptySet(), onHierarchyChange: (Boolean) -> Unit = {}, onJump: (Int, Int) -> Unit) {
    val hierarchical = settings.hierarchicalContents
    val nativeContents = book.publicationContents?.takeIf { it.isNotEmpty() && book.mode == LibraryMode.NOVEL }
    val entries = remember(book.chapters, book.mode, hierarchical, nativeContents) {
        readerContentsEntries(book.chapters, hierarchical && book.mode == LibraryMode.NOVEL, nativeContents)
    }
    val positionIndex = remember(entries) { readerContentsPositionIndex(entries) }
    val current = remember(positionIndex, chapter, page) { positionIndex.current(chapter, page) }
    val parents = remember(entries) { entries.associateBy { it.key } }
    val rootOrdinals = remember(entries) { entries.filter { it.parentKey == null }.mapIndexed { index, item -> item.key to index + 1 }.toMap() }
    val groupKeys = remember(entries) { entries.mapNotNull { it.parentKey }.toSet() }
    fun currentGroups(): Set<String> = buildSet {
        val item = entries.getOrNull(current)
        if (item?.key in groupKeys) add(requireNotNull(item).key)
        var parent = item?.parentKey
        while (parent != null) { add(parent); parent = parents[parent]?.parentKey }
    }
    var expandedGroups by remember(book.id) { mutableStateOf(currentGroups()) }
    fun visibleContents(expanded: Set<String>): List<ReaderContentsEntry> = if (!hierarchical) entries else entries.filter { item ->
        var parent = item.parentKey
        var visible = true
        while (parent != null && visible) { visible = parent in expanded; parent = parents[parent]?.parentKey }
        visible
    }
    val visibleEntries = remember(entries, expandedGroups, hierarchical) { visibleContents(expandedGroups) }
    val visiblePositions = remember(visibleEntries) { visibleEntries.mapIndexed { index, item -> item.key to index }.toMap() }
    val visiblePositionIndex = remember(visibleEntries) { readerContentsPositionIndex(visibleEntries) }
    val selectedKey = remember(visiblePositionIndex, chapter, page) { visibleEntries.getOrNull(visiblePositionIndex.current(chapter, page))?.key }
    val currentKey = entries.getOrNull(current)?.key
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = visiblePositions[currentKey] ?: 0)
    val pinnedParent by remember(visibleEntries, parents, groupKeys, listState, hierarchical) { derivedStateOf {
        var item = visibleEntries.getOrNull(listState.firstVisibleItemIndex)
        while (true) { val parent = item?.parentKey ?: break; item = parents[parent] }
        item?.takeIf { hierarchical && it.key in groupKeys }
    } }
    LaunchedEffect(book.id, currentKey, hierarchical) {
        val expanded = expandedGroups + currentGroups()
        val position = if (expanded == expandedGroups) visiblePositions[currentKey] ?: -1 else {
            expandedGroups = expanded
            visibleContents(expanded).indexOfFirst { it.key == currentKey }
        }
        // Expansion changes the lazy item count in the next measure. Applying
        // the target there avoids clamping it against the collapsed old group.
        if (position >= 0) listState.requestScrollToItem(position)
    }
    val sections = if (hierarchical) entries.count { it.parentKey != null } else entries.size - book.chapters.size
    val colors = MaterialTheme.colorScheme
    var selectingSpeech by remember(book.id) { mutableStateOf(false) }
    var speechSelection by remember(book.id) { mutableStateOf<Set<Int>>(emptySet()) }
    val canGenerateSpeech = book.mode == LibraryMode.NOVEL && !book.cloudOnly && onGenerateSpeech != null
    val generation = speechGeneration?.takeIf { it.bookId == book.id && it.running }
    fun toggleSpeechChapters(indices: Set<Int>) {
        speechSelection = if (speechSelection.containsAll(indices)) speechSelection - indices else speechSelection + indices
    }
    Dialog(onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        ReaderDialogAppearance(settings)
        Surface(Modifier.fillMaxSize().testTag("reader_contents_fullscreen"), color = colors.surface) {
            Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onClose, modifier = Modifier.testTag("reader_contents_close")) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, "关闭目录")
                    }
                    Column(Modifier.weight(1f).padding(horizontal = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("目录", style = MaterialTheme.typography.titleLarge)
                        Text(book.title, style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Text(if (nativeContents != null) "${entries.size} 项" else "${book.chapters.size} 章" + if (sections > 0) " · $sections 小节" else "",
                        style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant,
                        modifier = Modifier.padding(end = 16.dp))
                    onChapterRules?.let { callback ->
                        TextButton(onClick = callback, modifier = Modifier.testTag("reader_contents_rules")) { Text("规则") }
                    }
                    if (canGenerateSpeech) IconButton(onClick = {
                        selectingSpeech = true; speechSelection = emptySet()
                    }, enabled = !speechGenerationBusy, modifier = Modifier.testTag("reader_contents_generate_speech")) {
                        ReaderSpeechStatusIcon(speechBookComplete,
                            if (speechBookComplete) "全书当前音色语音已缓存" else "批量生成 AI 语音",
                            Modifier.testTag("reader_contents_book_speech_status"))
                    }
                }
                Row(Modifier.fillMaxWidth().padding(horizontal = 24.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("二级目录", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    Switch(settings.hierarchicalContents, onHierarchyChange, modifier = Modifier.height(36.dp).testTag("reader_contents_hierarchy"))
                }
                HorizontalDivider()
                if (generation != null && onCancelSpeech != null) Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.End) {
                    OutlinedButton(onClick = onCancelSpeech, modifier = Modifier.testTag("reader_contents_stop_speech"),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)) {
                        Text("中止本书转化", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                }
                if (selectingSpeech && canGenerateSpeech) FlowRow(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)
                    .testTag("reader_contents_speech_actions"), horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilledTonalButton(onClick = {
                        speechSelection = if (speechSelection.size == book.chapters.size) emptySet() else book.chapters.indices.toSet()
                    }, enabled = !speechGenerationBusy, modifier = Modifier.testTag("reader_contents_speech_select_all"),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)) {
                        Text(if (speechSelection.size == book.chapters.size) "全不选" else "全选", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                    Button(onClick = { onGenerateSpeech?.invoke(speechSelection.toSet()) },
                        enabled = speechSelection.isNotEmpty() && !speechGenerationBusy,
                        modifier = Modifier.testTag("reader_contents_speech_generate"),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)) {
                        Text("已选 ${speechSelection.size} 章 · 生成", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                    OutlinedButton(onClick = { selectingSpeech = false; speechSelection = emptySet() },
                        modifier = Modifier.testTag("reader_contents_speech_cancel"),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)) {
                        Text("取消", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                }
                pinnedParent?.let { parent ->
                    Surface(color = colors.surfaceContainerHigh, modifier = Modifier.fillMaxWidth().testTag("reader_contents_pinned_parent")) {
                        Text(parent.title, Modifier.padding(horizontal = 24.dp, vertical = 10.dp), style = MaterialTheme.typography.titleSmall,
                            color = colors.primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                LazyColumn(Modifier.fillMaxWidth().weight(1f).testTag("reader_contents_list"), state = listState,
                    contentPadding = PaddingValues(bottom = 24.dp)) {
                    items(visibleEntries, key = { it.key }, contentType = { "chapter" }) { item ->
                        val selected = item.key == selectedKey
                        val group = hierarchical && item.key in groupKeys
                        val physical = book.chapters.getOrNull(item.chapter)?.id == item.key || nativeContents != null
                        val speechChapters = if (nativeContents != null || group) item.groupChapters else setOf(item.chapter)
                        Row(Modifier.fillMaxWidth().testTag("reader_contents_entry_${item.key}")
                            .clickable(enabled = !selectingSpeech || !speechGenerationBusy) {
                                if (selectingSpeech && canGenerateSpeech) toggleSpeechChapters(speechChapters)
                                else onJump(item.chapter, item.startPage)
                            }
                            .padding(start = 24.dp + 16.dp * item.depth, end = 24.dp, top = 16.dp, bottom = 16.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            if (selectingSpeech && canGenerateSpeech && (book.mode == LibraryMode.NOVEL || item.depth == 0)) {
                                val indices = speechChapters
                                Checkbox(speechSelection.containsAll(indices), { toggleSpeechChapters(indices) }, enabled = !speechGenerationBusy,
                                    modifier = Modifier.testTag(if (group) "reader_contents_select_group_${item.key}" else "reader_contents_select_${item.chapter}"))
                            }
                            Text(if (item.depth == 0) "${rootOrdinals[item.key] ?: item.chapter + 1}".padStart(2, '0') else "·",
                                Modifier.width(32.dp), fontSize = 12.sp, color = colors.onSurfaceVariant)
                            Text(item.title, Modifier.weight(1f), color = if (selected) colors.primary else colors.onSurface,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                                maxLines = 2, overflow = TextOverflow.Ellipsis)
                            if (physical) {
                                val chapterProgress = generation?.chapterProgress?.get(item.chapter) ?: generation?.takeIf {
                                    item.chapter == it.chapterIndex
                                }?.let { com.eyue.reader.data.AiSpeechChapterProgress(it.chapterCompleted, it.chapterTotal) }
                                if (speechChapters.all { it in cachedSpeechChapters }) ReaderSpeechStatusIcon(true, "本章当前音色语音已缓存",
                                    Modifier.padding(horizontal = 6.dp).size(22.dp).testTag("reader_contents_cached_speech_${item.chapter}"))
                                else if (generation != null && chapterProgress != null &&
                                    item.chapter !in generation.completedChapters) Column(Modifier.width(58.dp).padding(horizontal = 4.dp)
                                    .testTag("reader_contents_speech_progress_${item.chapter}"), horizontalAlignment = Alignment.CenterHorizontally) {
                                    val fraction = chapterProgress.total.takeIf { it > 0 }?.let {
                                        (chapterProgress.completed.toFloat() / it).coerceIn(0f, 1f)
                                    }
                                    Text(fraction?.let { "${(it * 100).toInt()}%" } ?: "准备中", fontSize = 11.sp, color = colors.primary)
                                    Box(Modifier.fillMaxWidth().height(2.dp).testTag("reader_contents_speech_progress_bar_${item.chapter}")) {
                                        if (fraction == null) LinearProgressIndicator(Modifier.fillMaxSize())
                                        else LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxSize())
                                    }
                                    Icon(Icons.Outlined.Headphones, "本章 AI 语音转化中", Modifier.padding(top = 3.dp).size(12.dp)
                                        .testTag("reader_contents_generating_speech_icon_${item.chapter}"), tint = colors.primary)
                                } else if (generation != null && item.chapter in generation.selectedChapters &&
                                    item.chapter !in generation.completedChapters) Text("等待", Modifier.padding(horizontal = 6.dp)
                                    .testTag("reader_contents_speech_waiting_${item.chapter}"), fontSize = 11.sp, color = colors.onSurfaceVariant)
                                else if (item.chapter in otherCachedSpeechChapters) Column(Modifier.padding(horizontal = 6.dp)
                                    .testTag("reader_contents_other_cached_speech_${item.chapter}"), horizontalAlignment = Alignment.CenterHorizontally) {
                                    Icon(Icons.Outlined.Headphones, "本章其他配置语音已缓存", Modifier.size(16.dp), tint = colors.onSurfaceVariant)
                                    Text("其他配置", fontSize = 10.sp, color = colors.onSurfaceVariant)
                                }
                            }
                            if (group) IconButton(onClick = {
                                expandedGroups = if (item.key in expandedGroups) expandedGroups - item.key else expandedGroups + item.key
                            }, modifier = Modifier.size(32.dp).testTag("reader_contents_toggle_${item.key}")) {
                                Icon(if (item.key in expandedGroups) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                                    if (item.key in expandedGroups) "收起${item.title}" else "展开${item.title}", Modifier.size(20.dp), tint = colors.onSurfaceVariant)
                            }
                            if (selected) Text("在读", fontSize = 11.sp, color = colors.primary)
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun ReaderPanelTitle(title: String, subtitle: String) {
    Column(Modifier.padding(start = 24.dp, end = 24.dp, bottom = 20.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(title, style = MaterialTheme.typography.headlineSmall)
        Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun ReaderSettingLabel(label: String, value: String = "") {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, fontWeight = FontWeight.Medium, fontSize = 14.sp)
        if (value.isNotEmpty()) Text(value, color = MaterialTheme.colorScheme.primary, fontSize = 12.sp)
    }
}

@Composable
internal fun ReaderToggle(label: String, checked: Boolean, modifier: Modifier = Modifier, onChange: (Boolean) -> Unit) {
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), fontSize = 14.sp)
        Switch(checked, onChange)
    }
}

internal fun readerSearchHighlight(text: String, query: String, color: Color, ink: Color = Color.Unspecified): AnnotatedString {
    val result = AnnotatedString.Builder(text)
    if (query.isNotBlank()) {
        var from = 0
        while (from < text.length) {
            val found = text.indexOf(query, from, ignoreCase = true)
            if (found < 0) break
            result.addStyle(SpanStyle(background = color, color = ink, fontWeight = FontWeight.Bold), found, found + query.length)
            from = found + query.length
        }
    }
    return result.toAnnotatedString()
}
