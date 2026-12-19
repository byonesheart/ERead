package com.eyue.reader.data

import java.util.UUID

enum class LibraryMode { NOVEL, COMIC }
enum class BookFormat { EPUB, TXT, MOBI, PDF, IMAGES }
enum class ReadingMode { SCROLL, PAGED, VERTICAL_PAGED }
enum class PageTurnStyle { COVER, SLIDE, CURL }
enum class TapPagingMode { OFF, HORIZONTAL, VERTICAL }
enum class ChineseConversion { ORIGINAL, SIMPLIFIED, TRADITIONAL }
enum class ReaderBackground { PAPER, WHITE, GREEN, DARK, IMAGE, PARCHMENT, MIST_GREEN, GRAY, CHARCOAL, PLAIN }
enum class AnnotationKind { BOOKMARK, NOTE, HIGHLIGHT, UNDERLINE }
enum class UnderlineStyle { STRAIGHT, WAVY }
enum class SpeechEngine { SYSTEM, AI }
enum class SourceScanMode(val displayName: String) { AUTO("自动"), MANUAL("手动"), OFF("关闭") }

data class ShelfGroup(val name: String, val mode: LibraryMode, val id: String = UUID.randomUUID().toString(),
    val parentId: String? = null)

data class PageSource(val path: String, val pdfPage: Int = -1, val textPath: String? = null)
data class InlineImage(val offset: Int, val path: String)
data class PublicationContentsEntry(val id: String, val title: String, val chapter: Int, val parentId: String? = null)
/** All ranges are [startPage, endPage) in the owning chapter's flat page list. */
data class ComicSection(val title: String, val startPage: Int, val endPage: Int,
                        val children: List<ComicSection> = emptyList())

data class Chapter(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    val textPath: String? = null,
    val pages: List<PageSource> = emptyList(),
    val inlineImages: List<InlineImage> = emptyList(),
    val sourceStyles: List<SourceTextStyle> = emptyList(),
    val subsections: List<ComicSection> = emptyList(),
    val characterCount: Int = -1,
    val lazySourcePath: String? = null,
    val tocParentTitle: String? = null,
    val sourceFootnotes: List<SourceFootnote> = emptyList(),
    val sourceCssStyles: List<SourceTextStyle> = emptyList()
)

data class Book(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    val author: String = "",
    val format: BookFormat,
    val mode: LibraryMode,
    val coverPath: String? = null,
    val chapters: List<Chapter>,
    val chapterIndex: Int = 0,
    val pageIndex: Int = 0,
    val characterOffset: Int = 0,
    val progress: Float = 0f,
    val lastReadAt: Long = 0,
    val addedAt: Long = System.currentTimeMillis(),
    val isDemo: Boolean = false,
    val sourcePath: String? = null,
    val positionImagePath: String? = null,
    val contentVersion: Int = 1,
    val sourceUri: String? = null,
    val sourceLinked: Boolean = false,
    val groupId: String? = null,
    val cloudEnabled: Boolean = false,
    val cloudOnly: Boolean = false,
    val cloudBackupAt: Long = 0,
    val hasTextEdits: Boolean = false,
    val voiceRoles: List<BookVoiceRole> = emptyList(),
    val sourceFileName: String? = null,
    val sourceFileBytes: Long? = null,
    val publicationContents: List<PublicationContentsEntry>? = null,
    val tags: List<String> = emptyList(),
    val customCover: Boolean = false
)

data class Annotation(
    val id: String = UUID.randomUUID().toString(),
    val bookId: String,
    val chapterIndex: Int,
    val pageIndex: Int,
    val characterOffset: Int = 0,
    val quote: String = "",
    val note: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    val kind: AnnotationKind = if (note.isBlank()) AnnotationKind.BOOKMARK else AnnotationKind.NOTE,
    val endOffset: Int = 0,
    val color: Long? = null,
    val imagePath: String? = null,
    val underlineStyle: UnderlineStyle = UnderlineStyle.STRAIGHT
)

data class ImportedFont(val name: String, val path: String)
data class ChapterRulePreset(val id: String = UUID.randomUUID().toString(), val name: String, val pattern: String)

// Shared by reader images and PDF pages; retain the legacy name/key for existing backups.
data class PdfCrop(val enabled: Boolean = true, val left: Float = 0f, val right: Float = 0f,
                   val top: Float = 0f, val bottom: Float = 0f, val fitWidth: Boolean = true) {
    fun normalized(): PdfCrop {
        fun margin(value: Float) = if (value.isFinite()) value.coerceIn(0f, .4f) else 0f
        return copy(enabled = true, left = margin(left), right = margin(right), top = margin(top), bottom = margin(bottom))
    }
}

data class ReaderSettings(
    val fontSize: Float = 19f,
    val lineHeight: Float = 1.85f,
    val paragraphSpacing: Float = 0.8f,
    val fontName: String = "跟随系统",
    val fontPath: String? = null,
    val bold: Boolean = false,
    val background: ReaderBackground = ReaderBackground.PAPER,
    val backgroundImagePath: String? = null,
    val nightMode: Boolean = false,
    val brightness: Float = -1f,
    val letterSpacing: Float = .5f,
    val readingMode: ReadingMode = ReadingMode.SCROLL,
    val pageTurnStyle: PageTurnStyle = PageTurnStyle.SLIDE,
    val chineseConversion: ChineseConversion = ChineseConversion.ORIGINAL,
    val showTime: Boolean = true,
    val showBattery: Boolean = true,
    val showChapter: Boolean = true,
    val volumePaging: Boolean = false,
    val keepScreenOn: Boolean = true,
    val ttsSpeed: Float = 1f,
    val ttsFollowPage: Boolean = false,
    val chapterRule: String = DEFAULT_CHAPTER_RULE,
    val fonts: List<ImportedFont> = emptyList(),
    val chapterRules: List<ChapterRulePreset> = listOf(ChapterRulePreset("default", "默认规则", DEFAULT_CHAPTER_RULE)),
    val activeChapterRuleId: String = "default",
    val appearanceProfiles: List<ReaderThemeProfile> = emptyList(),
    val activeAppearanceProfileId: String? = null,
    val hierarchicalContents: Boolean = true,
    val useSourceCss: Boolean = true,
    val marginLeft: Float = 24f,
    val marginRight: Float = 24f,
    val marginTop: Float = 18f,
    val marginBottom: Float = 18f,
    val continuousEbookScroll: Boolean = true,
    val verticalText: Boolean = false,
    val tapPaging: TapPagingMode = TapPagingMode.OFF,
    val autoScrollSpeed: Float = 32f,
    val autoPageSeconds: Float = 10f,
    val pdfCrop: PdfCrop = PdfCrop(),
    val paragraphIndent: Float = 2f,
    val hideStatusBar: Boolean = false,
    val fontColor: Long? = null,
    val dialogueColorEnabled: Boolean = false,
    val dialogueColor: Long = DEFAULT_DIALOGUE_COLOR
)

internal const val LEGACY_DEFAULT_CHAPTER_RULE = "^\\s*(第[零〇一二三四五六七八九十百千万两0-9]+[章节卷回部篇].*|[Cc][Hh][Aa][Pp][Tt][Ee][Rr]\\s+\\d+.*|序章.*|序言.*|前言.*|楔子.*|尾声.*|后记.*)\\s*$"
private const val CHAPTER_TITLE_SUFFIX = "(?:[ \\t\\u3000:：、.．—-]+[^\\r\\n]{0,30}|[^\\r\\n。；;！？!?]{0,30})"
const val DEFAULT_CHAPTER_RULE = "^[ \\t\\u3000]*(?:" +
    "第[零〇一二三四五六七八九十百千万两0-9]{1,12}[章节卷回集部篇编辑册]" + CHAPTER_TITLE_SUFFIX + "|" +
    "(?i:chapter|part|section)[ \\t\\u3000]+(?:[0-9]{1,6}|[IVXLCDMivxlcdm]{1,12})(?=$|[ \\t\\u3000:：、.．—-])" + CHAPTER_TITLE_SUFFIX + "|" +
    "(?:序章|序言|前言|楔子|尾声|后记)" + CHAPTER_TITLE_SUFFIX + ")[ \\t\\u3000]*$"

data class LibraryState(
    val books: List<Book> = emptyList(),
    val annotations: List<Annotation> = emptyList(),
    val settings: ReaderSettings = ReaderSettings(),
    val readingSeconds: Long = 0,
    val comicSettings: ReaderSettings = settings.withDefaultComicMargins(),
    val groups: List<ShelfGroup> = emptyList(),
    val cloudAutoBackup: Boolean = false,
    val cloudAutoBackupMetered: Boolean = false,
    val cloudIdentity: String? = null,
    val speechEngine: SpeechEngine = SpeechEngine.SYSTEM,
    val themeMode: ThemeMode = if (settings.nightMode) ThemeMode.DARK else ThemeMode.LIGHT,
    val aiSpeechFallback: Boolean = false,
    val commonVoiceRoles: List<BookVoiceRole> = defaultCommonVoiceRoles(),
    val einkMode: Boolean = false,
    val tabletDualPage: Boolean = false,
    val appTheme: AppThemeStyle = AppThemeStyle.CLASSIC,
    val showRecentReading: Boolean = true,
    val scanLocalChanges: Boolean = true,
    val scannedBookIds: Set<String> = emptySet(),
    val autoReloadSources: Boolean = false,
    val hideCoverIcons: Boolean = false
) {
    val sourceScanMode: SourceScanMode get() = if (!scanLocalChanges) SourceScanMode.OFF
        else if (autoReloadSources) SourceScanMode.AUTO else SourceScanMode.MANUAL
}
