package pl.czytacz.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.BookmarkAdd
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.RecordVoiceOver
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.TextFields
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import pl.czytacz.book.Book
import pl.czytacz.book.BookPos
import pl.czytacz.data.Bookmark
import pl.czytacz.data.FontFamily
import pl.czytacz.data.ReaderSettings
import pl.czytacz.data.ReaderTheme
import pl.czytacz.data.TapAction
import pl.czytacz.reader.PageView
import java.text.DateFormat
import java.util.Date

private enum class Panel { NONE, TOC, BOOKMARKS, LOOK, ZONES }

@Composable
fun ReaderMenu(
    book: Book,
    pageView: PageView,
    settings: ReaderSettings,
    speaking: Boolean,
    speechLoading: Boolean,
    engineLabel: String,
    bookmarks: List<Bookmark>,
    onSettings: (ReaderSettings) -> Unit,
    onToggleSpeech: () -> Unit,
    onAddBookmark: () -> Unit,
    onDeleteBookmark: (Bookmark) -> Unit,
    onGoTo: (BookPos) -> Unit,
    onVoices: () -> Unit,
    onClose: () -> Unit,
    onBack: () -> Unit,
) {
    var panel by remember { mutableStateOf(Panel.NONE) }
    Box(Modifier.fillMaxSize()) {
        // Tapping the dimmed area closes the menu.
        Box(Modifier.fillMaxSize().background(Color(0x33000000)).clickable(onClick = onClose))
        Surface(Modifier.fillMaxWidth().align(Alignment.TopCenter), tonalElevation = 4.dp, shadowElevation = 4.dp) {
            Row(Modifier.statusBarsPadding().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Biblioteka") }
                Column(Modifier.weight(1f)) {
                    Text(book.title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
                    if (book.author.isNotEmpty()) Text(book.author, maxLines = 1, style = MaterialTheme.typography.bodySmall)
                }
                IconButton(onClick = onAddBookmark) { Icon(Icons.Default.BookmarkAdd, "Dodaj zakładkę") }
            }
        }
        Surface(Modifier.fillMaxWidth().align(Alignment.BottomCenter), tonalElevation = 4.dp, shadowElevation = 8.dp) {
            Column(Modifier.navigationBarsPadding().padding(horizontal = 12.dp, vertical = 8.dp)) {
                when (panel) {
                    Panel.TOC -> TocPanel(book, pageView.chapter, onGoTo)
                    Panel.BOOKMARKS -> BookmarksPanel(book, bookmarks, onGoTo, onDeleteBookmark)
                    Panel.LOOK -> LookPanel(settings, onSettings)
                    Panel.ZONES -> ZonesPanel(settings, onSettings)
                    Panel.NONE -> PositionPanel(book, pageView)
                }
                if (speaking || speechLoading) {
                    Text(if (speechLoading) "Ładowanie głosu…" else "Czyta: $engineLabel", style = MaterialTheme.typography.labelMedium,
                        modifier = Modifier.padding(top = 4.dp))
                }
                HorizontalDivider(Modifier.padding(vertical = 6.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    MenuButton(Icons.AutoMirrored.Filled.List, "Spis", panel == Panel.TOC) { panel = if (panel == Panel.TOC) Panel.NONE else Panel.TOC }
                    MenuButton(Icons.Default.Bookmark, "Zakładki", panel == Panel.BOOKMARKS) { panel = if (panel == Panel.BOOKMARKS) Panel.NONE else Panel.BOOKMARKS }
                    MenuButton(if (speaking) Icons.Default.Stop else Icons.Default.PlayArrow, if (speaking) "Stop" else "Czytaj", false) { onToggleSpeech() }
                    MenuButton(Icons.Default.RecordVoiceOver, "Głos", false, onVoices)
                    MenuButton(Icons.Default.TextFields, "Wygląd", panel == Panel.LOOK) { panel = if (panel == Panel.LOOK) Panel.NONE else Panel.LOOK }
                    MenuButton(Icons.Default.TouchApp, "Strefy", panel == Panel.ZONES) { panel = if (panel == Panel.ZONES) Panel.NONE else Panel.ZONES }
                }
            }
        }
    }
}

@Composable
private fun MenuButton(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, active: Boolean, onClick: () -> Unit) {
    Column(Modifier.clickable(onClick = onClick).padding(6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(icon, label, tint = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
        Text(label, style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
private fun PositionPanel(book: Book, pageView: PageView) {
    val total = book.chapters.size
    var chapterValue by remember { mutableFloatStateOf(pageView.chapter.toFloat()) }
    Text("Rozdział ${chapterValue.toInt() + 1} z $total · strona ${pageView.page + 1} z ${pageView.pagesInChapter()} · ${(pageView.progress() * 100).toInt()}%",
        style = MaterialTheme.typography.bodySmall)
    Text(book.chapters.getOrNull(chapterValue.toInt())?.title ?: "", maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
    if (total > 1) {
        Slider(
            value = chapterValue,
            onValueChange = { chapterValue = it },
            onValueChangeFinished = { pageView.goTo(BookPos(chapterValue.toInt(), 0)) },
            valueRange = 0f..(total - 1).toFloat(),
            steps = (total - 2).coerceIn(0, 200),
        )
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = { if (pageView.chapter > 0) { pageView.goTo(BookPos(pageView.chapter - 1, 0)); chapterValue = pageView.chapter.toFloat() } }) { Text("« Poprzedni rozdział") }
        TextButton(onClick = { if (pageView.chapter + 1 < total) { pageView.goTo(BookPos(pageView.chapter + 1, 0)); chapterValue = pageView.chapter.toFloat() } }) { Text("Następny rozdział »") }
    }
}

@Composable
private fun TocPanel(book: Book, current: Int, onGoTo: (BookPos) -> Unit) {
    val state = rememberLazyListState(initialFirstVisibleItemIndex = (current - 3).coerceAtLeast(0))
    Text("Spis treści", style = MaterialTheme.typography.titleSmall)
    LazyColumn(Modifier.heightIn(max = 380.dp), state = state) {
        itemsIndexed(book.chapters) { i, ch ->
            Text(
                ch.title,
                Modifier.fillMaxWidth().clickable { onGoTo(BookPos(i, 0)) }
                    .background(if (i == current) MaterialTheme.colorScheme.primary.copy(alpha = 0.12f) else Color.Transparent)
                    .padding(start = (8 + 16 * ch.level).dp, top = 8.dp, bottom = 8.dp, end = 8.dp),
                maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun BookmarksPanel(book: Book, bookmarks: List<Bookmark>, onGoTo: (BookPos) -> Unit, onDelete: (Bookmark) -> Unit) {
    Text("Zakładki", style = MaterialTheme.typography.titleSmall)
    if (bookmarks.isEmpty()) Text("Brak zakładek. Dodaj ikoną u góry.", style = MaterialTheme.typography.bodySmall)
    LazyColumn(Modifier.heightIn(max = 380.dp)) {
        itemsIndexed(bookmarks.sortedBy { it.pos }) { _, b ->
            Row(Modifier.fillMaxWidth().clickable { onGoTo(b.pos) }.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(book.chapters.getOrNull(b.pos.chapter)?.title ?: "", style = MaterialTheme.typography.labelMedium, maxLines = 1)
                    Text(b.excerpt, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                    Text(DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(b.created)), style = MaterialTheme.typography.labelSmall)
                }
                IconButton(onClick = { onDelete(b) }) { Icon(Icons.Default.Delete, "Usuń zakładkę") }
            }
        }
    }
}

@Composable
private fun LookPanel(s: ReaderSettings, onSettings: (ReaderSettings) -> Unit) {
    Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
        Text("Motyw", style = MaterialTheme.typography.titleSmall)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ReaderTheme.entries.forEach { t ->
                Box(
                    Modifier.size(40.dp).background(Color(t.background), CircleShape)
                        .border(if (t == s.theme) 3.dp else 1.dp, if (t == s.theme) MaterialTheme.colorScheme.primary else Color.Gray, CircleShape)
                        .clickable { onSettings(s.copy(theme = t)) },
                    contentAlignment = Alignment.Center,
                ) { Text("A", color = Color(t.text)) }
            }
        }
        Text(s.theme.label, style = MaterialTheme.typography.labelSmall)
        Spacer(Modifier.height(8.dp))
        Text("Czcionka", style = MaterialTheme.typography.titleSmall)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            FontFamily.entries.take(3).forEach { f -> FilterChip(selected = s.font == f, onClick = { onSettings(s.copy(font = f)) }, label = { Text(f.label) }) }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            FontFamily.entries.drop(3).forEach { f -> FilterChip(selected = s.font == f, onClick = { onSettings(s.copy(font = f)) }, label = { Text(f.label) }) }
        }
        LabeledSlider("Rozmiar: ${s.fontSizeSp.toInt()} sp", s.fontSizeSp, 12f..40f) { onSettings(s.copy(fontSizeSp = it)) }
        LabeledSlider("Interlinia: ${"%.2f".format(s.lineSpacing)}", s.lineSpacing, 0.9f..2.2f) { onSettings(s.copy(lineSpacing = it)) }
        LabeledSlider("Marginesy: ${s.marginDp} dp", s.marginDp.toFloat(), 0f..48f) { onSettings(s.copy(marginDp = it.toInt())) }
        LabeledSlider("Wcięcie akapitu: ${"%.1f".format(s.paragraphIndentEm)} em", s.paragraphIndentEm, 0f..4f) { onSettings(s.copy(paragraphIndentEm = it)) }
        LabeledSlider("Odstęp między akapitami: ${"%.1f".format(s.paragraphSpacing)}", s.paragraphSpacing, 0f..1.5f) { onSettings(s.copy(paragraphSpacing = it)) }
        Toggle("Wyrównanie do obu stron", s.justify) { onSettings(s.copy(justify = it)) }
        Toggle("Dzielenie wyrazów", s.hyphenate) { onSettings(s.copy(hyphenate = it)) }
        Toggle("Pogrubiona czcionka", s.bold) { onSettings(s.copy(bold = it)) }
        Toggle("Animacja przewracania stron", s.pageAnimation) { onSettings(s.copy(pageAnimation = it)) }
        Toggle("Pasek stanu (rozdział, strona, %, zegar)", s.showStatusBar) { onSettings(s.copy(showStatusBar = it)) }
        Toggle("Strony klawiszami głośności", s.volumeKeysPaging) { onSettings(s.copy(volumeKeysPaging = it)) }
        Toggle("Jasność: przesuwanie przy lewej krawędzi", s.brightnessGesture) { onSettings(s.copy(brightnessGesture = it)) }
        Toggle("Nie wygaszaj ekranu", s.keepScreenOn) { onSettings(s.copy(keepScreenOn = it)) }
    }
}

@Composable
private fun ZonesPanel(s: ReaderSettings, onSettings: (ReaderSettings) -> Unit) {
    Text("Strefy dotyku — stuknij pole, aby zmienić akcję", style = MaterialTheme.typography.titleSmall)
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        for (row in 0 until 3) {
            Row(Modifier.fillMaxWidth()) {
                for (col in 0 until 3) {
                    val i = row * 3 + col
                    val action = s.tapZones[i]
                    Box(
                        Modifier.weight(1f).aspectRatio(1.6f).padding(2.dp)
                            .background(MaterialTheme.colorScheme.secondary.copy(alpha = 0.15f))
                            .clickable {
                                val all = TapAction.entries
                                val next = all[(all.indexOf(action) + 1) % all.size]
                                onSettings(s.copy(tapZones = s.tapZones.toMutableList().also { it[i] = next }))
                            },
                        contentAlignment = Alignment.Center,
                    ) { Text(action.label, style = MaterialTheme.typography.labelSmall) }
                }
            }
        }
    }
    Text("Długie przytrzymanie słowa: czytaj na głos od tego miejsca. Przesunięcie w bok: zmiana strony.", style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun LabeledSlider(label: String, value: Float, range: ClosedFloatingPointRange<Float>, onChange: (Float) -> Unit) {
    var v by remember(value) { mutableFloatStateOf(value) }
    Text(label, style = MaterialTheme.typography.bodySmall)
    Slider(value = v, onValueChange = { v = it }, onValueChangeFinished = { onChange(v) }, valueRange = range)
}

@Composable
private fun Toggle(label: String, value: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clickable { onChange(!value) }.padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Switch(checked = value, onCheckedChange = onChange)
    }
}
