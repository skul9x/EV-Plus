package com.evcs.favorites.focus

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.UUID

/**
 * Text-to-Speech (TTS) and Audio Focus Manager for hands-free audio announcements in Focus Mode.
 *
 * Requirements:
 * 1. Initialize Android TextToSpeech with Vietnamese locale (`vi-VN`), falling back to default TTS locale
 *    if the Vietnamese language pack is not installed.
 * 2. Transient audio ducking (`AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK`) so navigation apps or music smoothly duck volume during speech and restore afterward.
 * 3. Scaled fallback watchdog timeout (>= 12s) to automatically abandon duck focus if TTS engine fails to fire onDone/onError/onStop.
 * 4. Announcement queueing before TTS initialization completes.
 * 5. Audio mute/unmute preference control.
 * 6. Thread-safe state synchronization under [ttsLock] and complete release of TTS and audio focus resources on shutdown.
 */
class FocusModeTtsManager private constructor(
    context: Context,
    private val audioManager: AudioManager?,
    initTtsImmediately: Boolean,
    private val coroutineScope: CoroutineScope,
    private val ownsCoroutineScope: Boolean,
    val watchdogTimeoutMs: Long,
    private val onDuckFocusAbandoned: (() -> Unit)?
) : TextToSpeech.OnInitListener {

    constructor(
        context: Context,
        audioManager: AudioManager? = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager,
        initTtsImmediately: Boolean = true,
        coroutineScope: CoroutineScope? = null,
        watchdogTimeoutMs: Long = WATCHDOG_TIMEOUT_MS,
        onDuckFocusAbandoned: (() -> Unit)? = null
    ) : this(
        context = context,
        audioManager = audioManager,
        initTtsImmediately = initTtsImmediately,
        coroutineScope = coroutineScope ?: CoroutineScope(Dispatchers.Default + SupervisorJob()),
        ownsCoroutineScope = coroutineScope == null,
        watchdogTimeoutMs = watchdogTimeoutMs,
        onDuckFocusAbandoned = onDuckFocusAbandoned
    )

    companion object {
        val VIETNAMESE_LOCALE: Locale = Locale("vi", "VN")
        const val UTTERANCE_ID_PREFIX = "evplus_focus_tts_"
        const val WATCHDOG_TIMEOUT_MS = 12_000L
        const val MIN_WATCHDOG_TIMEOUT_MS = 12_000L
        const val WATCHDOG_MS_PER_CHAR = 100L

        fun calculateWatchdogTimeoutMs(text: String, baseTimeoutMs: Long = MIN_WATCHDOG_TIMEOUT_MS): Long {
            return maxOf(MIN_WATCHDOG_TIMEOUT_MS, baseTimeoutMs, text.length * WATCHDOG_MS_PER_CHAR)
        }
    }

    private val appContext = context.applicationContext
    private val ttsLock = Any()

    @Volatile
    private var textToSpeech: TextToSpeech? = null

    @Volatile
    private var isTtsInitialized = false

    @Volatile
    private var isShutdown = false

    private val pendingSpeechQueue = mutableListOf<String>()
    private val activeUtteranceCount = java.util.concurrent.atomic.AtomicInteger(0)

    private var navAudioAttributes: AudioAttributes? = null
    private var audioFocusRequest: AudioFocusRequest? = null
    private var watchdogJob: Job? = null

    @Volatile
    private var isDuckFocusHeld = false

    internal var testAudioFocusRequester: (() -> Boolean)? = null

    private val audioFocusChangeListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                stop()
            }
        }
    }

    @Volatile
    var isMuted: Boolean = false
        set(value) {
            field = value
            if (value) {
                stop()
            }
        }

    val isInitialized: Boolean
        get() = synchronized(ttsLock) { isTtsInitialized && !isShutdown }

    val isAudioDuckingActive: Boolean
        get() = isDuckFocusHeld

    val isWatchdogActive: Boolean
        get() = synchronized(ttsLock) { watchdogJob?.isActive == true }

    val activeUtterances: Int
        get() = activeUtteranceCount.get()

    init {
        initAudioFocusRequest()
        if (initTtsImmediately) {
            initTts()
        }
    }

    fun initTts() {
        synchronized(ttsLock) {
            if (!isShutdown && textToSpeech == null) {
                textToSpeech = TextToSpeech(appContext, this)
            }
        }
    }

    private fun initAudioFocusRequest() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            try {
                val attributes = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
                navAudioAttributes = attributes

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    audioFocusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                        .setAudioAttributes(attributes)
                        .setAcceptsDelayedFocusGain(false)
                        .setOnAudioFocusChangeListener(audioFocusChangeListener)
                        .build()
                }
            } catch (_: Throwable) {
                // Android framework stubs on JVM may return null from Builder methods
            }
        }
    }

    override fun onInit(status: Int) {
        val toSpeak = mutableListOf<String>()
        synchronized(ttsLock) {
            if (isShutdown) {
                pendingSpeechQueue.clear()
                return
            }

            if (status == TextToSpeech.SUCCESS) {
                val tts = textToSpeech ?: return
                navAudioAttributes?.let { attrs ->
                    try {
                        tts.setAudioAttributes(attrs)
                    } catch (_: Exception) {
                    }
                }
                val langResult = tts.setLanguage(VIETNAMESE_LOCALE)
                if (langResult == TextToSpeech.LANG_MISSING_DATA || langResult == TextToSpeech.LANG_NOT_SUPPORTED) {
                    // Fallback to default TTS engine locale
                    tts.language = Locale.getDefault()
                }

                tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        synchronized(ttsLock) {
                            if (!isShutdown) {
                                startWatchdogLocked(maxOf(MIN_WATCHDOG_TIMEOUT_MS, watchdogTimeoutMs))
                            }
                        }
                    }

                    override fun onDone(utteranceId: String?) {
                        handleUtteranceCompleted()
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        handleUtteranceCompleted()
                    }

                    override fun onError(utteranceId: String?, errorCode: Int) {
                        handleUtteranceCompleted()
                    }

                    override fun onStop(utteranceId: String?, interrupted: Boolean) {
                        handleUtteranceCompleted()
                    }
                })

                isTtsInitialized = true

                if (!isMuted) {
                    toSpeak.addAll(pendingSpeechQueue)
                }
                pendingSpeechQueue.clear()
            } else {
                isTtsInitialized = false
                pendingSpeechQueue.clear()
            }
        }

        for (text in toSpeak) {
            speakInternal(text)
        }
    }

    private fun handleUtteranceCompleted() {
        synchronized(ttsLock) {
            if (activeUtteranceCount.decrementAndGet() <= 0) {
                activeUtteranceCount.set(0)
                abandonDuckAudioFocusLocked()
            }
        }
    }

    /**
     * Speaks the given announcement text. If TTS is not yet initialized, queues it.
     * Respects the [isMuted] preference.
     */
    fun speak(text: String, queueMode: Int = TextToSpeech.QUEUE_ADD) {
        if (isMuted || isShutdown || text.isBlank()) {
            return
        }

        synchronized(ttsLock) {
            if (isShutdown || isMuted) return
            if (!isTtsInitialized) {
                pendingSpeechQueue.add(text)
                return
            }
        }

        speakInternal(text, queueMode)
    }

    private fun speakInternal(text: String, queueMode: Int = TextToSpeech.QUEUE_ADD) {
        synchronized(ttsLock) {
            if (isMuted || isShutdown) return
            val tts = textToSpeech ?: return

            if (!requestDuckAudioFocusLocked()) {
                return
            }

            activeUtteranceCount.incrementAndGet()
            val timeoutMs = calculateWatchdogTimeoutMs(text, watchdogTimeoutMs)
            startWatchdogLocked(timeoutMs)

            val utteranceId = "$UTTERANCE_ID_PREFIX${UUID.randomUUID()}"
            val params = Bundle()
            val result = tts.speak(text, queueMode, params, utteranceId)
            if (result != TextToSpeech.SUCCESS) {
                if (activeUtteranceCount.decrementAndGet() <= 0) {
                    activeUtteranceCount.set(0)
                    abandonDuckAudioFocusLocked()
                }
            }
        }
    }

    /**
     * Starts watchdog timer to automatically abandon duck focus after [timeoutMs]
     * if the TTS engine hangs or fails to call onDone/onError/onStop.
     */
    fun startWatchdog(timeoutMs: Long = watchdogTimeoutMs): Job {
        synchronized(ttsLock) {
            return startWatchdogLocked(timeoutMs)
        }
    }

    private fun startWatchdogLocked(timeoutMs: Long): Job {
        watchdogJob?.cancel()
        return coroutineScope.launch {
            delay(timeoutMs)
            synchronized(ttsLock) {
                if (!isShutdown && activeUtteranceCount.get() > 0) {
                    activeUtteranceCount.set(0)
                    abandonDuckAudioFocusLocked()
                }
            }
        }.also { watchdogJob = it }
    }

    /**
     * Cancels active watchdog timer.
     */
    fun cancelWatchdog() {
        synchronized(ttsLock) {
            cancelWatchdogLocked()
        }
    }

    private fun cancelWatchdogLocked() {
        watchdogJob?.cancel()
        watchdogJob = null
    }

    /**
     * Requests transient audio ducking focus.
     */
    fun requestDuckAudioFocus(): Boolean {
        synchronized(ttsLock) {
            return requestDuckAudioFocusLocked()
        }
    }

    private fun requestDuckAudioFocusLocked(): Boolean {
        val granted = try {
            val testHook = testAudioFocusRequester
            if (testHook != null) {
                testHook.invoke()
            } else if (audioManager == null) {
                true
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                audioFocusRequest?.let {
                    audioManager.requestAudioFocus(it) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
                } ?: false
            } else {
                @Suppress("DEPRECATION")
                audioManager.requestAudioFocus(
                    audioFocusChangeListener,
                    AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
                ) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            }
        } catch (e: Exception) {
            false
        }
        isDuckFocusHeld = granted
        return granted
    }

    /**
     * Releases transient audio ducking focus and restores background audio volume.
     */
    fun abandonDuckAudioFocus() {
        synchronized(ttsLock) {
            abandonDuckAudioFocusLocked()
        }
    }

    private fun abandonDuckAudioFocusLocked() {
        cancelWatchdogLocked()
        val wasHeld = isDuckFocusHeld
        isDuckFocusHeld = false
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                audioFocusRequest?.let {
                    audioManager?.abandonAudioFocusRequest(it)
                }
            } else {
                @Suppress("DEPRECATION")
                audioManager?.abandonAudioFocus(audioFocusChangeListener)
            }
        } catch (_: Exception) {
        }
        if (wasHeld || onDuckFocusAbandoned != null) {
            onDuckFocusAbandoned?.invoke()
        }
    }

    /**
     * Stops ongoing speech and abandons audio focus ducking.
     */
    fun stop() {
        synchronized(ttsLock) {
            stopLocked()
        }
    }

    private fun stopLocked() {
        cancelWatchdogLocked()
        activeUtteranceCount.set(0)
        try {
            textToSpeech?.stop()
        } catch (_: Exception) {
        }
        abandonDuckAudioFocusLocked()
    }

    /**
     * Shuts down TTS engine and releases all audio and system resources.
     */
    fun shutdown() {
        synchronized(ttsLock) {
            isShutdown = true
            isTtsInitialized = false
            pendingSpeechQueue.clear()
            stopLocked()
            try {
                textToSpeech?.shutdown()
            } catch (_: Exception) {
            }
            textToSpeech = null
        }
        if (ownsCoroutineScope) {
            coroutineScope.cancel()
        }
    }
}
