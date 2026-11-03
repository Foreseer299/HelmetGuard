package com.helmet.guard.core.audio

import android.content.Context
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Local TTS only. Text and generated audio stay in app-private storage and are deleted after use. */
class LocalTtsSynthesizer(context: Context) {
    private val appContext = context.applicationContext
    private val ready = CompletableDeferred<Boolean>()
    private val pending = ConcurrentHashMap<String, CompletableDeferred<Result<File>>>()
    private lateinit var tts: TextToSpeech

    init {
        tts = TextToSpeech(appContext) { status ->
            val ok = status == TextToSpeech.SUCCESS
            if (ok) {
                tts.language = Locale.SIMPLIFIED_CHINESE
                tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) = Unit
                    override fun onDone(utteranceId: String?) {
                        utteranceId?.let { id -> pending.remove(id)?.complete(Result.success(fileFor(id))) }
                    }
                    @Deprecated("Deprecated by Android")
                    override fun onError(utteranceId: String?) = fail(utteranceId, "TTS synthesis failed")
                    override fun onError(utteranceId: String?, errorCode: Int) = fail(utteranceId, "TTS error $errorCode")
                })
            }
            if (!ready.isCompleted) ready.complete(ok)
        }
    }

    suspend fun availableChineseVoices(): List<Voice> {
        if (!ready.await()) return emptyList()
        return tts.voices.orEmpty().filter { it.locale.language == Locale.CHINESE.language }
            .sortedWith(compareBy<Voice> { it.isNetworkConnectionRequired }.thenByDescending { it.quality }.thenBy { it.name })
    }

    suspend fun speakPreview(text: String, voiceName: String? = null, speechRate: Float = 1f, pitch: Float = 1f): Boolean {
        if (!ready.await()) return false
        voiceName?.let { name -> tts.voices?.firstOrNull { it.name == name }?.let { tts.voice = it } }
        tts.setSpeechRate(speechRate.coerceIn(.6f, 1.5f))
        tts.setPitch(pitch.coerceIn(.6f, 1.5f))
        return tts.speak(text.take(120), TextToSpeech.QUEUE_FLUSH, Bundle(), "preview") == TextToSpeech.SUCCESS
    }

    suspend fun synthesize(
        text: String,
        voiceName: String? = null,
        speechRate: Float = 1f,
        pitch: Float = 1f,
        targetRateHz: Int = 16_000
    ): ShortArray {
        require(text.isNotBlank() && text.length <= 120)
        check(ready.await()) { "TTS engine initialization failed" }
        voiceName?.let { name -> tts.voices?.firstOrNull { it.name == name }?.let { tts.voice = it } }
        tts.setSpeechRate(speechRate.coerceIn(.6f, 1.5f))
        tts.setPitch(pitch.coerceIn(.6f, 1.5f))
        val id = UUID.randomUUID().toString()
        val file = fileFor(id)
        val result = CompletableDeferred<Result<File>>()
        pending[id] = result
        val started = tts.synthesizeToFile(text, Bundle(), file, id)
        if (started != TextToSpeech.SUCCESS) {
            pending.remove(id)
            throw IllegalStateException("TTS engine rejected synthesis")
        }
        return try {
            val completed = result.await().getOrThrow()
            withContext(Dispatchers.IO) { PcmResampler.toMonoAt(WavPcmReader.read(completed.readBytes()), targetRateHz) }
        } finally {
            pending.remove(id)
            file.delete()
        }
    }

    fun cleanupStaleFiles(nowMs: Long = System.currentTimeMillis()) {
        appContext.cacheDir.listFiles { file -> file.name.startsWith("tts_") }?.forEach { file ->
            if (nowMs - file.lastModified() > 60 * 60 * 1_000L) file.delete()
        }
    }

    fun shutdown() {
        pending.values.forEach { it.cancel() }
        pending.clear()
        if (::tts.isInitialized) tts.shutdown()
    }

    private fun fileFor(id: String) = File(appContext.cacheDir, "tts_$id.wav")
    private fun fail(id: String?, message: String) {
        id?.let { pending.remove(it)?.complete(Result.failure(IllegalStateException(message))) }
    }
}
