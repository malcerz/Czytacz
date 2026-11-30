package pl.czytacz

import android.app.Application
import pl.czytacz.book.Book
import pl.czytacz.data.Library
import pl.czytacz.tts.ModelManager
import pl.czytacz.tts.SpeechController
import pl.czytacz.tts.VoiceProfiles

class CzytaczApp : Application() {
    lateinit var library: Library
    lateinit var models: ModelManager
    lateinit var speech: SpeechController
    lateinit var voices: VoiceProfiles

    /** The open book, kept across activity re-creation. */
    var openBook: Pair<String, Book>? = null

    override fun onCreate() {
        super.onCreate()
        library = Library(this)
        models = ModelManager(this)
        speech = SpeechController(this, models)
        voices = VoiceProfiles(this)
    }
}
