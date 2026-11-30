package pl.czytacz.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.RecordVoiceOver
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import pl.czytacz.CzytaczApp
import pl.czytacz.data.BookEntry

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val app = application as CzytaczApp
        setContent {
            CzytaczTheme {
                val direct = intent?.getStringExtra("screen") == "voices"
                var screen by remember { mutableStateOf(if (direct) "voices" else "library") }
                BackHandler(enabled = screen != "library") { if (direct) finish() else screen = "library" }
                when (screen) {
                    "voices" -> VoiceSettingsScreen(app, onBack = { if (direct) finish() else screen = "library" })
                    else -> LibraryScreen(app, onVoices = { screen = "voices" }, onOpen = ::openBook)
                }
            }
        }
    }

    private fun openBook(uri: Uri) {
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: SecurityException) {
        }
        startActivity(Intent(this, ReaderActivity::class.java).setData(uri))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LibraryScreen(app: CzytaczApp, onVoices: () -> Unit, onOpen: (Uri) -> Unit) {
    var refresh by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) { refresh++; onPauseOrDispose { } }
    val books = remember(refresh) { app.library.all() }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let(onOpen) }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Czytacz") },
                actions = {
                    IconButton(onClick = onVoices) { Icon(Icons.Default.RecordVoiceOver, "Głosy i czytanie") }
                },
            )
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = { picker.launch(arrayOf("application/epub+zip", "application/x-fictionbook+xml", "application/x-mobipocket-ebook", "application/vnd.amazon.ebook", "text/plain", "application/zip", "application/octet-stream", "*/*")) },
                icon = { Icon(Icons.Default.Add, null) },
                text = { Text("Otwórz książkę") },
            )
        },
    ) { pad ->
        if (books.isEmpty()) {
            Box(Modifier.fillMaxSize().padding(pad).padding(32.dp), contentAlignment = Alignment.Center) {
                Text("Otwórz plik EPUB, MOBI, AZW3, FB2 lub TXT.\nOstatnio czytane książki pojawią się tutaj.", style = MaterialTheme.typography.bodyLarge)
            }
        } else {
            LazyColumn(Modifier.fillMaxSize().padding(pad)) {
                items(books, key = { it.uri }) { b -> BookRow(b, onOpen = { onOpen(Uri.parse(b.uri)) }, onDelete = { app.library.remove(b.uri); refresh++ }) }
            }
        }
    }
}

@Composable
private fun BookRow(b: BookEntry, onOpen: () -> Unit, onDelete: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onOpen).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Icon(Icons.AutoMirrored.Filled.MenuBook, null, tint = MaterialTheme.colorScheme.primary)
        Column(Modifier.weight(1f)) {
            Text(b.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (b.author.isNotEmpty()) Text(b.author, style = MaterialTheme.typography.bodyMedium, maxLines = 1)
            LinearProgressIndicator(progress = { b.progress }, modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
            Text("${(b.progress * 100).toInt()}%", style = MaterialTheme.typography.labelSmall)
        }
        IconButton(onClick = onDelete) { Icon(Icons.Default.Delete, "Usuń z listy") }
    }
}
