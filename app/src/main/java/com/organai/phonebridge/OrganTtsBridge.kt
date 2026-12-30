package com.organai.phonebridge
import android.widget.RemoteViews
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.os.Build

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




    @JavascriptInterface
    fun showDoneNotification(title: String, message: String) {
        try {
            val ctx: Context = context
            if (Build.VERSION.SDK_INT >= 33 &&
                ctx.checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED
            ) {
                return
            }
            val channelId = "organ_done_channel"
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val ch = NotificationChannel(
                    channelId,
                    "Hoàn thành tác vụ organ",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "Thông báo khi organ hoàn thành trả lời hoặc tác vụ"
                    enableVibration(true)
                }
                nm.createNotificationChannel(ch)
            }
            val launchIntent = ctx.packageManager.getLaunchIntentForPackage(ctx.packageName)?.apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            val piFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val pendingIntent = if (launchIntent != null) {
                PendingIntent.getActivity(ctx, 2001, launchIntent, piFlags)
            } else null

            val safeTitle = if (title.isBlank()) "Hoàn thành" else title
            val safeMsg = if (message.isBlank()) "organ đã hoàn thành yêu cầu của bạn." else message.take(140)
            val iconRes = ctx.applicationInfo.icon

            val res = ctx.resources
            val pkg = ctx.packageName
            val layoutId = res.getIdentifier("notif_organ_done", "layout", pkg)

            val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(ctx, channelId)
            } else {
                Notification.Builder(ctx)
            }
            builder.setSmallIcon(iconRes)
                .setContentTitle(safeTitle)
                .setContentText(safeMsg)
                .setAutoCancel(true)

            if (layoutId != 0) {
                val rv = RemoteViews(pkg, layoutId)
                val idSmall = res.getIdentifier("organ_notif_small_icon", "id", pkg)
                val idBig = res.getIdentifier("organ_notif_big_icon", "id", pkg)
                val idHeader = res.getIdentifier("organ_notif_header", "id", pkg)
                val idTitle = res.getIdentifier("organ_notif_title", "id", pkg)
                val idText = res.getIdentifier("organ_notif_text", "id", pkg)
                val idBtn = res.getIdentifier("organ_notif_btn_view", "id", pkg)
                val idRoot = res.getIdentifier("organ_notif_root", "id", pkg)

                if (idSmall != 0) rv.setImageViewResource(idSmall, iconRes)
                if (idBig != 0) rv.setImageViewResource(idBig, iconRes)
                if (idHeader != 0) rv.setTextViewText(idHeader, "organ • vừa xong")
                if (idTitle != 0) rv.setTextViewText(idTitle, safeTitle)
                if (idText != 0) rv.setTextViewText(idText, safeMsg)
                if (pendingIntent != null) {
                    if (idBtn != 0) rv.setOnClickPendingIntent(idBtn, pendingIntent)
                    if (idRoot != 0) rv.setOnClickPendingIntent(idRoot, pendingIntent)
                }

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    builder.setCustomContentView(rv)
                    builder.setCustomBigContentView(rv)
                    builder.setCustomHeadsUpContentView(rv)
                } else {
                    @Suppress("DEPRECATION")
                    builder.setContent(rv)
                }
            }

            if (pendingIntent != null) {
                builder.setContentIntent(pendingIntent)
            }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                builder.setPriority(Notification.PRIORITY_HIGH)
            }
            nm.notify(2001, builder.build())
        } catch (_: Exception) {}
    }

}
