package pl.czytacz.tts

/** One utterance handed to an engine: an id and the original page text. */
data class Utterance(val id: Int, val text: String)

interface TtsListener {
    fun onUtteranceStart(id: Int)
    /** [start, end) is a range of the utterance's original text. */
    fun onWord(id: Int, start: Int, end: Int)
    fun onUtteranceDone(id: Int)
    fun onError(message: String)
}

interface TtsEngine {
    val label: String
    /** Loads the voice; throws with a user-readable message on failure. */
    suspend fun init()
    /** Queues the utterances after anything already queued. */
    fun speak(utterances: List<Utterance>, listener: TtsListener)
    fun stop()
    fun release()
    var speed: Float
    var pitch: Float
}
