package com.suixing.agent.voice

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * Text to speech for the agent. The engine initialises asynchronously, so lines
 * handed over before it is ready are held back and spoken in order afterwards
 * instead of being dropped.
 */
class Speaker(context: Context) {

    private val appContext = context.applicationContext
    private val lock = Any()
    private val handler = Handler(Looper.getMainLooper())
    private val sequence = AtomicInteger(0)
    private val pending = ArrayDeque<String>()
    private val inFlight = HashSet<String>()
    private var generation = 0
    private var ready = false
    private var engine: TextToSpeech? = null

    private val _speaking = MutableStateFlow(false)
    val speaking: StateFlow<Boolean> = _speaking
    private val _engineLabel = MutableStateFlow("引擎未就绪")
    val engineLabel: StateFlow<String> = _engineLabel

    private val idleRelease = Runnable {
        synchronized(lock) {
            if (ready && pending.isEmpty() && inFlight.isEmpty()) releaseLocked()
        }
    }

    /** Opening voice settings is an explicit probe; ordinary app startup never binds TTS. */
    fun prepare() = synchronized(lock) {
        ensureEngineLocked()
        scheduleIdleLocked()
    }

    private fun ensureEngineLocked() {
        if (engine != null) return
        val ownGeneration = ++generation
        engine = TextToSpeech(appContext) { result ->
            // The constructor can report on another thread. Queue completion after assignment,
            // and reject a callback from an engine that has already been stopped/replaced.
            handler.post {
                synchronized(lock) {
                    if (ownGeneration != generation) return@synchronized
                    val tts = engine ?: return@synchronized
                    if (result != TextToSpeech.SUCCESS) {
                        releaseLocked()
                        return@synchronized
                    }
                    tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) {
                            handler.post {
                                synchronized(lock) {
                                    if (ownGeneration == generation && utteranceId in inFlight) _speaking.value = true
                                }
                            }
                        }
                        override fun onDone(utteranceId: String?) = completed(utteranceId, ownGeneration)
                        @Suppress("OVERRIDE_DEPRECATION")
                        override fun onError(utteranceId: String?) = completed(utteranceId, ownGeneration)
                        override fun onError(utteranceId: String?, errorCode: Int) = completed(utteranceId, ownGeneration)
                    })
                    ready = true
                    _engineLabel.value = when (tts.isLanguageAvailable(Locale.SIMPLIFIED_CHINESE)) {
                        TextToSpeech.LANG_MISSING_DATA -> "缺少中文语音数据"
                        TextToSpeech.LANG_NOT_SUPPORTED -> "引擎不支持中文"
                        else -> "就绪"
                    }
                    while (pending.isNotEmpty()) enqueueLocked(pending.removeFirst())
                    scheduleIdleLocked()
                }
            }
        }
    }

    fun languageLabel(): String = _engineLabel.value

    fun speak(text: String) = speakPrepared(prepareText(text))

    internal fun prepareText(text: String): String = cleanForSpeech(text)

    /** Call after background preparation; enqueuing stays ordered with stop on the caller. */
    internal fun speakPrepared(clean: String) {
        if (clean.isEmpty()) return
        synchronized(lock) {
            handler.removeCallbacks(idleRelease)
            if (engine == null || !ready) {
                while (pending.size >= MAX_PENDING) pending.removeFirst()
                pending.addLast(clean)
                ensureEngineLocked()
            } else {
                enqueueLocked(clean)
                scheduleIdleLocked()
            }
        }
    }

    private fun enqueueLocked(clean: String) {
        val tts = engine ?: return
        val language = tts.setLanguage(Locale.SIMPLIFIED_CHINESE)
        if (language == TextToSpeech.LANG_MISSING_DATA || language == TextToSpeech.LANG_NOT_SUPPORTED) {
            tts.setLanguage(Locale.getDefault())
        }
        val id = "Suixing-${sequence.incrementAndGet()}"
        if (tts.speak(clean, TextToSpeech.QUEUE_ADD, null, id) == TextToSpeech.SUCCESS) inFlight.add(id)
    }

    private fun completed(id: String?, ownGeneration: Int) {
        handler.post {
            synchronized(lock) {
                if (ownGeneration != generation || !inFlight.remove(id)) return@synchronized
                _speaking.value = inFlight.isNotEmpty()
                scheduleIdleLocked()
            }
        }
    }

    private fun scheduleIdleLocked() {
        handler.removeCallbacks(idleRelease)
        if (ready && pending.isEmpty() && inFlight.isEmpty()) handler.postDelayed(idleRelease, IDLE_RELEASE_MS)
    }

    fun stop() = synchronized(lock) {
        pending.clear()
        inFlight.clear()
        try { engine?.stop() } catch (_: Throwable) {}
        _speaking.value = false
        scheduleIdleLocked()
    }

    fun shutdown() = synchronized(lock) {
        pending.clear()
        releaseLocked()
    }

    private fun releaseLocked() {
        handler.removeCallbacks(idleRelease)
        generation++
        inFlight.clear()
        try { engine?.stop() } catch (_: Throwable) {}
        try { engine?.shutdown() } catch (_: Throwable) {}
        engine = null
        ready = false
        _speaking.value = false
        _engineLabel.value = "引擎未就绪"
    }

    /**
     * Markdown reads terribly out loud: strip the syntax but keep the words.
     */
    private fun cleanForSpeech(text: String): String = cleanMarkdownForSpeech(text)

    private companion object {
        const val IDLE_RELEASE_MS = 60_000L
        const val MAX_PENDING = 8
    }
}

internal fun cleanMarkdownForSpeech(text: String): String {
    // VoiceTools asks for short messages. Plain replies do not need JNI or regex.
    if (text.length <= SHORT_SPEECH_LIMIT && isPlainSpeechText(text)) return text.trim()
    NativeSpeechClean.clean(text)?.let { return it }
    var clean = text
    for ((pattern, replacement) in SPEECH_RULES) clean = clean.replace(pattern, replacement)
    val trimmed = clean.trim()
    if (trimmed.length <= MAX_SPEECH_CHARS) return trimmed
    val end = if (trimmed[MAX_SPEECH_CHARS - 1].isHighSurrogate()) MAX_SPEECH_CHARS - 1 else MAX_SPEECH_CHARS
    return trimmed.substring(0, end)
}

private const val SHORT_SPEECH_LIMIT = 512
private const val MAX_SPEECH_CHARS = 4000

/** Conservative gate: any possible speech markup or whitespace rewrite uses the full cleaner. */
private fun isPlainSpeechText(text: String): Boolean {
    var previous = '\u0000'
    for (i in text.indices) {
        val ch = text[i]
        if (ch < ' ') return false
        when (ch) {
            '`', '[', '#', '*', '~', '|', '>' -> return false
            '/' -> if (previous == ':') return false
            '-', '+' -> if (text.getOrNull(i + 1)?.isDigit() != true) return false
            ' ' -> if (previous == ' ') return false
            '.' -> if (previous in '0'..'9' && text.getOrNull(i + 1)?.isDigit() != true) return false
        }
        previous = ch
    }
    return true
}

private val SPEECH_RULES by lazy {
    listOf(
        Regex("```[\\s\\S]*?```") to " 代码块省略 ",
        Regex("`([^`]*)`") to "$1",
        Regex("!\\[[^\\]]*\\]\\([^)]*\\)") to " ",
        Regex("\\[([^\\]]*)\\]\\([^)]*\\)") to "$1",
        Regex("(?m)^\\s{0,3}#{1,6}\\s*") to "",
        Regex("(?m)^\\s*[-*+]\\s+") to "",
        Regex("(?m)^\\s*\\d+\\.\\s+") to "",
        Regex("\\*\\*([^*]*)\\*\\*") to "$1",
        Regex("(?<!\\*)\\*([^*\\n]+)\\*(?!\\*)") to "$1",
        Regex("~~([^~]*)~~") to "$1",
        Regex("(?m)^\\s*\\|.*\\|\\s*$") to " 表格省略 ",
        Regex("(?m)^\\s*>\\s?") to "",
        Regex("https?://\\S+") to " 链接 ",
        Regex("[ \\t]+") to " ",
        Regex("\\n{2,}") to "\n",
    )
}
