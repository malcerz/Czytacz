package pl.czytacz.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import pl.czytacz.CzytaczApp
import pl.czytacz.book.Book
import pl.czytacz.book.BookParser
import pl.czytacz.book.BookPos
import pl.czytacz.data.BookEntry
import pl.czytacz.data.Bookmark
import pl.czytacz.data.ReaderSettings
import pl.czytacz.data.TapAction
import pl.czytacz.reader.PageView

class ReaderActivity : ComponentActivity() {
    private lateinit var app: CzytaczApp
    private lateinit var pageView: PageView
    private var uri: String = ""
    private var book: Book? = null
    private var settings = ReaderSettings()
    private val menuVisible = mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        app = application as CzytaczApp
        settings = ReaderSettings.load(this)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        hideSystemBars()
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        pageView = PageView(this)
        pageView.applySettings(settings)
        applyWindowSettings()

        val dataUri = intent?.data
        uri = dataUri?.toString() ?: app.openBook?.first ?: run { finish(); return }

        pageView.listener = object : PageView.Listener {
            override fun onTapZone(zone: Int) {
                if (menuVisible.value) { menuVisible.value = false; return }
                when (settings.tapZones[zone]) {
                    TapAction.PREV -> pageView.prevPage()
                    TapAction.NEXT -> pageView.nextPage()
                    TapAction.MENU -> menuVisible.value = true
                    TapAction.TTS -> toggleSpeech()
                    TapAction.NONE -> {}
                }
            }

            override fun onPageChanged(pos: BookPos, page: Int, pages: Int) = savePosition()

            override fun onLongPressAt(pos: BookPos) {
                val b = book ?: return
                app.speech.start(b, pos, uri)
                Toast.makeText(this@ReaderActivity, "Czytam od tego miejsca", Toast.LENGTH_SHORT).show()
            }

            override fun onBrightnessDelta(delta: Float) {
                val lp = window.attributes
                val current = if (lp.screenBrightness < 0) 0.5f else lp.screenBrightness
                lp.screenBrightness = (current + delta).coerceIn(0.01f, 1f)
                window.attributes = lp
            }
        }

        setContent {
            CzytaczTheme {
                var loaded by remember { mutableStateOf<Book?>(null) }
                var error by remember { mutableStateOf<String?>(null) }
                var readerSettings by remember { mutableStateOf(settings) }
                val speech by app.speech.state.collectAsState()
                var entry by remember { mutableStateOf<BookEntry?>(null) }

                LaunchedEffect(uri) {
                    try {
                        val cached = app.openBook?.takeIf { it.first == uri }?.second
                        val b = cached ?: withContext(Dispatchers.IO) { BookParser.parse(this@ReaderActivity, Uri.parse(uri)) }
                        val active = app.speech.state.value
                        if (active.speaking && active.bookId != uri) app.speech.stop()
                        app.openBook = uri to b
                        book = b
                        val e = app.library.get(uri) ?: BookEntry(uri, b.title, b.author)
                        entry = e
                        pageView.setBook(b, e.pos)
                        loaded = b
                    } catch (t: Throwable) {
                        error = "Nie udało się otworzyć książki: ${t.message}"
                    }
                }
                LaunchedEffect(speech.bookId, speech.chapter, speech.wordStart, speech.wordEnd, speech.speaking, loaded) {
                    if (speech.speaking && speech.chapter >= 0 && book != null && speech.bookId == uri) {
                        pageView.setHighlight(speech.chapter, speech.wordStart, speech.wordEnd)
                    } else pageView.clearHighlight()
                }
                // An error in the voice-preview screen has no book id. Never consume it here.
                if (speech.bookId == uri && speech.error != null) {
                    val message = speech.error.orEmpty()
                    AlertDialog(
                        onDismissRequest = { app.speech.clearError() },
                        title = { Text("Błąd czytania na głos") },
                        text = { Text(message) },
                        confirmButton = { TextButton(onClick = { app.speech.clearError() }) { Text("OK") } },
                        dismissButton = { TextButton(onClick = {
                            (getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager)
                                .setPrimaryClip(android.content.ClipData.newPlainText("Czytacz TTS", message))
                        }) { Text("Kopiuj błąd") } }
                    )
                }
                BackHandler(enabled = menuVisible.value) { menuVisible.value = false }

                Box(Modifier.fillMaxSize().background(Color(readerSettings.theme.background))) {
                    AndroidView(factory = { pageView }, modifier = Modifier.fillMaxSize())
                    if (loaded == null && error == null) CircularProgressIndicator(Modifier.align(Alignment.Center))
                    error?.let { Text(it, Modifier.align(Alignment.Center), color = Color(readerSettings.theme.text)) }
                    val b = loaded
                    if (b != null && menuVisible.value) {
                        ReaderMenu(
                            book = b,
                            pageView = pageView,
                            settings = readerSettings,
                            speaking = speech.speaking && speech.bookId == uri,
                            speechLoading = speech.loading && speech.bookId == uri,
                            engineLabel = speech.engineLabel,
                            bookmarks = entry?.bookmarks ?: emptyList(),
                            onSettings = { s ->
                                readerSettings = s; settings = s; s.save(this@ReaderActivity)
                                pageView.applySettings(s); applyWindowSettings()
                            },
                            onToggleSpeech = { toggleSpeech() },
                            onAddBookmark = {
                                val pos = pageView.currentPos() ?: return@ReaderMenu
                                val text = b.chapters[pos.chapter].text
                                val excerpt = text.substring(pos.offset, minOf(text.length, pos.offset + 120)).replace('\n', ' ')
                                val e = (entry ?: BookEntry(uri, b.title, b.author))
                                val updated = e.copy(bookmarks = e.bookmarks + Bookmark(pos, excerpt, System.currentTimeMillis()))
                                entry = updated; app.library.put(updated.copy(pos = pos, progress = pageView.progress()))
                                Toast.makeText(this@ReaderActivity, "Dodano zakładkę", Toast.LENGTH_SHORT).show()
                            },
                            onDeleteBookmark = { bm ->
                                val e = entry ?: return@ReaderMenu
                                val updated = (app.library.get(uri) ?: e).copy(bookmarks = e.bookmarks - bm)
                                entry = updated; app.library.put(updated)
                            },
                            onGoTo = { pos -> pageView.goTo(pos); menuVisible.value = false },
                            onVoices = { startActivity(Intent(this@ReaderActivity, MainActivity::class.java).putExtra("screen", "voices")) },
                            onClose = { menuVisible.value = false },
                            onBack = { finish() },
                        )
                    }
                }
            }
        }
    }

    private fun toggleSpeech() {
        val b = book ?: return
        val s = app.speech.state.value
        if (s.speaking && s.bookId == uri) app.speech.stop()
        else {
            val pageStart = pageView.currentPos() ?: BookPos(0, 0)
            val range = pageView.pageRange()
            val from = app.speech.resumePosition(uri)?.takeIf { it.chapter == pageStart.chapter && range?.contains(it.offset) == true } ?: pageStart
            app.speech.start(b, from, uri)
        }
    }

    private fun savePosition() {
        val b = book ?: return
        val pos = pageView.currentPos() ?: return
        val old = app.library.get(uri)
        app.library.put((old ?: BookEntry(uri, b.title, b.author)).copy(
            title = b.title, author = b.author, pos = pos, progress = pageView.progress(), lastOpened = System.currentTimeMillis(),
        ))
    }

    private fun hideSystemBars() {
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    private fun applyWindowSettings() {
        if (settings.keepScreenOn) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        val speaking = app.speech.state.value.speaking
        if (settings.volumeKeysPaging && !speaking && book != null) {
            when (keyCode) {
                KeyEvent.KEYCODE_VOLUME_DOWN -> { pageView.nextPage(); return true }
                KeyEvent.KEYCODE_VOLUME_UP -> { pageView.prevPage(); return true }
            }
        }
        when (keyCode) {
            KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_SPACE -> { pageView.nextPage(); return true }
            KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_DPAD_LEFT -> { pageView.prevPage(); return true }
            KeyEvent.KEYCODE_MENU -> { menuVisible.value = !menuVisible.value; return true }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if (settings.volumeKeysPaging && !app.speech.state.value.speaking &&
            (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP)) return true
        return super.onKeyUp(keyCode, event)
    }

    override fun onPause() {
        super.onPause()
        savePosition()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val newUri = intent.data?.toString()
        if (newUri != null && newUri != uri) { finish(); startActivity(intent) }
    }
}
