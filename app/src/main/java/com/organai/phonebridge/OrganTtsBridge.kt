package com.organai.phonebridge

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Bundle
import android.widget.Toast
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.webkit.JavascriptInterface
import android.webkit.WebView
import java.util.Locale
import java.util.UUID

class OrganTtsBridge(
    private val context: Context,
    private val webView: WebView
) : TextToSpeech.OnInitListener {

    private var tts: TextToSpeech? = TextToSpeech(context.applicationContext, this)
    private var mediaPlayer: MediaPlayer? = null
    @Volatile private var ready: Boolean = false
    @Volatile private var speakingNow: Boolean = false
    private var pendingSpeak: (() -> Unit)? = null

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            ready = true
            tts?.let { engine ->
                engine.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                val vi = Locale("vi", "VN")
                val res = engine.setLanguage(vi)
                if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                    engine.language = Locale.getDefault()
                }
                engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        speakingNow = true
                        webView.post {
                            webView.evaluateJavascript("window.__organTtsOnStart && window.__organTtsOnStart();", null)
                        }
                    }

                    override fun onDone(utteranceId: String?) {
                        speakingNow = false
                        webView.post {
                            webView.evaluateJavascript("window.__organTtsOnEnd && window.__organTtsOnEnd();", null)
                        }
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        speakingNow = false
                        webView.post {
                            webView.evaluateJavascript("window.__organTtsOnEnd && window.__organTtsOnEnd();", null)
                        }
                    }
                })
            }
            pendingSpeak?.invoke()
            pendingSpeak = null
        } else {
            webView.post {
                Toast.makeText(context, "TTS chưa sẵn sàng (status=$status). Hãy bật Dịch vụ giọng nói của Google.", Toast.LENGTH_LONG).show()
                webView.evaluateJavascript("window.__organTtsOnEnd && window.__organTtsOnEnd();", null)
            }
        }
    }

    @JavascriptInterface
    fun speak(text: String?, lang: String?, rate: Float, pitch: Float) {
        val cleaned = (text ?: "")
            .replace(Regex("[*_`#~]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (cleaned.isEmpty()) {
            webView.post {
                webView.evaluateJavascript("window.__organTtsOnEnd && window.__organTtsOnEnd();", null)
            }
            return
        }

        val runSpeak = {
            tts?.let { engine ->
                try {
                    val targetLang = if (!lang.isNullOrBlank()) lang else "vi-VN"
                    val parts = targetLang.replace("_", "-").split("-")
                    val locale = if (parts.size >= 2) Locale(parts[0], parts[1]) else Locale(parts[0])
                    val r = engine.setLanguage(locale)
                    if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
                        engine.setLanguage(Locale("vi", "VN"))
                    }
                } catch (_: Throwable) {}
                engine.setSpeechRate(rate.coerceIn(0.6f, 2.0f))
                engine.setPitch(pitch.coerceIn(0.6f, 1.8f))
                val params = Bundle()
                val sr = engine.speak(cleaned, TextToSpeech.QUEUE_ADD, params, UUID.randomUUID().toString())
                if (sr == TextToSpeech.ERROR) {
                    Toast.makeText(context, "Lỗi phát giọng nói (ERROR). Hãy kiểm tra Dịch vụ giọng nói của Google.", Toast.LENGTH_LONG).show()
                    webView.post { webView.evaluateJavascript("window.__organTtsOnEnd && window.__organTtsOnEnd();", null) }
                }
            }
            Unit
        }

        if (ready) {
            webView.post { runSpeak() }
        } else {
            pendingSpeak = { webView.post { runSpeak() } }
        }
    }

    @JavascriptInterface
    fun stop() {
        speakingNow = false
        webView.post {
            stopMedia()
            try { tts?.stop() } catch (_: Throwable) {}
            webView.evaluateJavascript("window.__organTtsOnEnd && window.__organTtsOnEnd();", null)
        }
    }

    @JavascriptInterface
    fun isSpeaking(): Boolean = speakingNow || (tts?.isSpeaking == true)

    
    @JavascriptInterface
    fun playUrl(url: String?) {
        val target = (url ?: "").trim()
        if (target.isEmpty()) {
            webView.post { webView.evaluateJavascript("window.__organTtsOnEnd && window.__organTtsOnEnd();", null) }
            return
        }
        webView.post {
            try {
                stopMedia()
                speakingNow = true
                val mp = MediaPlayer().apply {
                    setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    setDataSource(target)
                    setOnPreparedListener {
                        it.start()
                        webView.post { webView.evaluateJavascript("window.__organTtsOnStart && window.__organTtsOnStart();", null) }
                    }
                    setOnCompletionListener {
                        speakingNow = false
                        stopMedia()
                        webView.post { webView.evaluateJavascript("window.__organTtsOnEnd && window.__organTtsOnEnd();", null) }
                    }
                    setOnErrorListener { _, what, extra ->
                        speakingNow = false
                        stopMedia()
                        Toast.makeText(context, "Lỗi phát MP3 ($what/$extra)", Toast.LENGTH_SHORT).show()
                        webView.post { webView.evaluateJavascript("window.__organTtsOnEnd && window.__organTtsOnEnd();", null) }
                        true
                    }
                    prepareAsync()
                }
                mediaPlayer = mp
            } catch (e: Throwable) {
                speakingNow = false
                Toast.makeText(context, "Không phát được giọng: ${e.message}", Toast.LENGTH_SHORT).show()
                webView.evaluateJavascript("window.__organTtsOnEnd && window.__organTtsOnEnd();", null)
            }
        }
    }

    private fun stopMedia() {
        try { mediaPlayer?.stop() } catch (_: Throwable) {}
        try { mediaPlayer?.release() } catch (_: Throwable) {}
        mediaPlayer = null
    }

    fun shutdown() {
        stopMedia()
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (_: Throwable) {}
        tts = null
        ready = false
    }

    @JavascriptInterface
    fun openGmail() {
        try {
            val pm = context.packageManager
            val intent = pm.getLaunchIntentForPackage("com.google.android.gm")
                ?: android.content.Intent.makeMainSelectorActivity(
                    android.content.Intent.ACTION_MAIN,
                    android.content.Intent.CATEGORY_APP_EMAIL
                )
            intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        } catch (_: Exception) {
            try {
                val web = android.content.Intent(
                    android.content.Intent.ACTION_VIEW,
                    android.net.Uri.parse("https://mail.google.com/")
                )
                web.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(web)
            } catch (_: Exception) {}
        }
    }

}
