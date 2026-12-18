package com.organai.phonebridge

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.animation.ValueAnimator
import android.graphics.LinearGradient
import android.graphics.Shader
import android.view.animation.PathInterpolator
import android.content.ClipData
import android.content.ClipboardManager
import android.app.KeyguardManager
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.Base64
import android.util.TypedValue
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

class OrganAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: OrganAccessibilityService? = null
        const val PORT = 8765
    }

    private var serverSocket: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val pendingCommands = ConcurrentLinkedQueue<String>()
    private val currentRunId = AtomicInteger(0)
    private val agentRunning = AtomicBoolean(false)
    private val activeConnections = CopyOnWriteArrayList<HttpURLConnection>()
    private var cursorAnim: ValueAnimator? = null
    private val cursorInterpolator = PathInterpolator(0.22f, 1f, 0.36f, 1f)

    @Volatile
    private var running = false

    @Volatile
    private var stopRequested = false

    @Volatile
    private var openRouterKeys: List<String> = emptyList()

    @Volatile
    private var friendliKey: String = ""

    @Volatile
    private var geminiApiKey: String = ""

    private var windowManager: WindowManager? = null
    private var cursorView: CursorOverlayView? = null
    private var cursorParams: WindowManager.LayoutParams? = null
    private var floatingBarView: LinearLayout? = null
    private var floatingBarParams: WindowManager.LayoutParams? = null
    private var statusTextView: TextView? = null
    private var commandInputView: EditText? = null
    private var collapsedBubbleView: TextView? = null
    private var collapsedParams: WindowManager.LayoutParams? = null
    private var isCollapsed = false
    @Volatile
    private var overlayActivated = false

    private val appMap = mapOf(
        "youtube" to "com.google.android.youtube",
        "tiktok" to "com.ss.android.ugc.trill",
        "facebook" to "com.facebook.katana",
        "fb" to "com.facebook.katana",
        "messenger" to "com.facebook.orca",
        "zalo" to "com.zing.zalo",
        "capcut" to "com.lemon.lvoverseas",
        "chrome" to "com.android.chrome",
        "cài đặt" to "com.android.settings",
        "settings" to "com.android.settings",
        "gmail" to "com.google.android.gm",
        "maps" to "com.google.android.apps.maps",
        "shopee" to "com.shopee.vn"
    )


    private var screenReceiverRegistered = false
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    mainHandler.post { setOverlaysTemporarilyVisible(false) }
                }
                Intent.ACTION_SCREEN_ON -> {
                    if (isDeviceLocked()) {
                        mainHandler.post { setOverlaysTemporarilyVisible(false) }
                    } else if (overlayActivated) {
                        mainHandler.post { setOverlaysTemporarilyVisible(true) }
                    }
                }
                Intent.ACTION_USER_PRESENT -> {
                    if (overlayActivated) {
                        mainHandler.post { setOverlaysTemporarilyVisible(true) }
                    }
                }
            }
        }
    }

    private fun isDeviceLocked(): Boolean {
        return try {
            val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
            km?.isKeyguardLocked == true
        } catch (_: Exception) {
            false
        }
    }

    private fun setOverlaysTemporarilyVisible(visible: Boolean) {
        if (!visible || !overlayActivated || isDeviceLocked()) {
            cursorView?.visibility = View.GONE
            floatingBarView?.visibility = View.GONE
            collapsedBubbleView?.visibility = View.GONE
            return
        }
        if (isCollapsed) {
            cursorView?.visibility = View.GONE
            floatingBarView?.visibility = View.GONE
            collapsedBubbleView?.visibility = View.VISIBLE
        } else {
            cursorView?.visibility = View.VISIBLE
            floatingBarView?.visibility = View.VISIBLE
            collapsedBubbleView?.visibility = View.GONE
        }
    }

    fun showOverlayFromApp() {
        overlayActivated = true
        mainHandler.post {
            if (isDeviceLocked()) return@post
            if (floatingBarView == null || cursorView == null) initOverlays()
            collapseBar(false)
            setOverlaysTemporarilyVisible(true)
        }
    }

    fun hideOverlayToOrbFromApp() {
        if (!overlayActivated) return
        mainHandler.post {
            if (isDeviceLocked()) {
                setOverlaysTemporarilyVisible(false)
            } else {
                collapseBar(true)
            }
        }
    }

    fun offOverlayFromApp() {
        cancelActiveRun()
        overlayActivated = false
        mainHandler.post { removeOverlays() }
    }

    fun runGoalFromApp(goal: String) {
        val g = goal.trim()
        if (g.isEmpty()) return
        runNativeAiAgentAsync(g)
    }

    fun stopFromApp() {
        cancelActiveRun()
        updateOverlayStatus("Đã dừng — Con trỏ AI sẵn sàng")
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        loadSavedKeys()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        if (!screenReceiverRegistered) {
            try {
                val filter = IntentFilter().apply {
                    addAction(Intent.ACTION_SCREEN_OFF)
                    addAction(Intent.ACTION_SCREEN_ON)
                    addAction(Intent.ACTION_USER_PRESENT)
                }
                registerReceiver(screenReceiver, filter)
                screenReceiverRegistered = true
            } catch (_: Exception) {}
        }
        startHttpServer()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    override fun onDestroy() {
        super.onDestroy()
        running = false
        stopRequested = true
        if (screenReceiverRegistered) {
            try { unregisterReceiver(screenReceiver) } catch (_: Exception) {}
            screenReceiverRegistered = false
        }
        try { serverSocket?.close() } catch (_: Exception) {}
        mainHandler.post { removeOverlays() }
        instance = null
    }

    private fun dp(v: Float): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics).roundToInt()

    private fun initOverlays() {
        val wm = windowManager ?: return
        val dm = resources.displayMetrics
        if (cursorView == null) {
            removeOverlays()
            val cv = CursorOverlayView(this)
            val cp = WindowManager.LayoutParams(
                dp(190f),
                dp(58f),
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = (dm.widthPixels * 0.50f).roundToInt()
                y = (dm.heightPixels * 0.36f).roundToInt()
            }
            try {
                wm.addView(cv, cp)
                cursorView = cv
                cursorParams = cp
                cv.visibility = View.VISIBLE
            } catch (_: Exception) {}
        }

        if (floatingBarView == null) {
            val wrapper = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
            }

            // 1. Top Status Pill: [● Con trỏ AI sẵn sàng] [Dừng] [—]
            val statusPill = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12f), dp(7f), dp(10f), dp(7f))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#F0141B33"))
                    cornerRadius = dp(22f).toFloat()
                    setStroke(dp(1f), Color.parseColor("#665B8CFF"))
                }
            }

            val dot = View(this).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.parseColor("#34D399"))
                }
            }
            statusPill.addView(dot, LinearLayout.LayoutParams(dp(9f), dp(9f)).apply {
                marginEnd = dp(8f)
            })

            val statusTv = TextView(this).apply {
                text = "Con trỏ AI sẵn sàng"
                setTextColor(Color.WHITE)
                textSize = 11.5f
                maxLines = 2
                minLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            statusTextView = statusTv
            statusPill.addView(statusTv)

            val stopBtn = TextView(this).apply {
                text = "Dừng"
                setTextColor(Color.parseColor("#C4B5FD"))
                textSize = 11.5f
                setPadding(dp(10f), dp(4f), dp(10f), dp(4f))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#302044"))
                    cornerRadius = dp(14f).toFloat()
                    setStroke(dp(1f), Color.parseColor("#998B7CFF"))
                }
                setOnClickListener {
                    cancelActiveRun()
                    setInputFocusable(false)
                    setBarTouchPassThrough(false)
                    updateOverlayStatus("Đã dừng — Con trỏ AI sẵn sàng")
                }
            }
            statusPill.addView(stopBtn, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(8f) })

            val minBtn = TextView(this).apply {
                text = "—"
                setTextColor(Color.parseColor("#D7DEFF"))
                textSize = 11.5f
                setPadding(dp(9f), dp(4f), dp(9f), dp(4f))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#252B4A"))
                    cornerRadius = dp(14f).toFloat()
                }
                setOnClickListener { collapseBar(true) }
            }
            statusPill.addView(minBtn, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(6f) })

            wrapper.addView(statusPill, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8f) })

            // 2. Bottom Chat / Command Pill: [➤] [Nhắn lệnh cho con trỏ...] [▶] [✕]
            val chatPill = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10f), dp(7f), dp(10f), dp(7f))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#F0141B33"))
                    cornerRadius = dp(28f).toFloat()
                    setStroke(dp(1.2f), Color.parseColor("#805B8CFF"))
                }
            }

            val cursorBadge = TextView(this).apply {
                text = "➤"
                setTextColor(Color.parseColor("#7C8CFF"))
                textSize = 14f
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.parseColor("#29245A"))
                }
            }
            chatPill.addView(cursorBadge, LinearLayout.LayoutParams(dp(34f), dp(34f)).apply {
                marginEnd = dp(8f)
            })

            val edit = EditText(this).apply {
                hint = "Nhắn lệnh cho con trỏ..."
                setHintTextColor(Color.parseColor("#A1A1AA"))
                setTextColor(Color.WHITE)
                textSize = 13.5f
                setSingleLine(true)
                inputType = InputType.TYPE_CLASS_TEXT
                imeOptions = EditorInfo.IME_ACTION_SEND
                setPadding(dp(4f), dp(6f), dp(6f), dp(6f))
                background = null
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                setOnTouchListener { v, ev ->
                    if (ev.action == MotionEvent.ACTION_UP) {
                        setInputFocusable(true)
                        v.post {
                            v.requestFocus()
                            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                            imm?.showSoftInput(v, InputMethodManager.SHOW_IMPLICIT)
                        }
                    }
                    false
                }
                setOnEditorActionListener { _, actionId, _ ->
                    if (actionId == EditorInfo.IME_ACTION_SEND) {
                        submitOverlayCommand()
                        true
                    } else false
                }
            }
            commandInputView = edit
            chatPill.addView(edit)

            val sendBtn = TextView(this).apply {
                text = "▶"
                setTextColor(Color.WHITE)
                textSize = 13f
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.parseColor("#536DFE"))
                }
                setOnClickListener { submitOverlayCommand() }
            }
            chatPill.addView(sendBtn, LinearLayout.LayoutParams(dp(34f), dp(34f)).apply {
                marginStart = dp(6f)
            })

            val closeBtn = TextView(this).apply {
                text = "✕"
                setTextColor(Color.parseColor("#C4B5FD"))
                textSize = 13f
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.parseColor("#302044"))
                }
                setOnClickListener {
                    val txt = commandInputView?.text?.toString().orEmpty()
                    if (txt.isNotEmpty()) {
                        commandInputView?.setText("")
                        setInputFocusable(false)
                    } else {
                        setInputFocusable(false)
                        collapseBar(true)
                    }
                }
            }
            chatPill.addView(closeBtn, LinearLayout.LayoutParams(dp(34f), dp(34f)).apply {
                marginStart = dp(6f)
            })

            wrapper.addView(chatPill, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ))

            val barParams = WindowManager.LayoutParams(
                (dm.widthPixels * 0.94f).roundToInt(),
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                y = dp(92f)
            }

            try {
                wm.addView(wrapper, barParams)
                floatingBarView = wrapper
                floatingBarParams = barParams
            } catch (_: Exception) {}

            val bubble = TextView(this).apply {
                text = "✦"
                setTextColor(Color.WHITE)
                textSize = 16f
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.parseColor("#F0141B33"))
                    setStroke(dp(1.5f), Color.parseColor("#7C8CFF"))
                }
                visibility = View.GONE
            }
            val bParams = WindowManager.LayoutParams(
                dp(44f),
                dp(44f),
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = dm.widthPixels - dp(48f)
                y = (dm.heightPixels * 0.65f).roundToInt()
            }
            var downRawX = 0f
            var downRawY = 0f
            var startX = 0
            var startY = 0
            var moved = false
            bubble.setOnTouchListener { v, ev ->
                when (ev.action) {
                    MotionEvent.ACTION_DOWN -> {
                        downRawX = ev.rawX
                        downRawY = ev.rawY
                        startX = bParams.x
                        startY = bParams.y
                        moved = false
                        v.animate().cancel()
                        v.animate().alpha(1f).translationX(0f).setDuration(120L).start()
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = ev.rawX - downRawX
                        val dy = ev.rawY - downRawY
                        if (kotlin.math.abs(dx) > dp(6f) || kotlin.math.abs(dy) > dp(6f)) {
                            moved = true
                        }
                        bParams.x = (startX + dx.roundToInt()).coerceIn(0, dm.widthPixels - dp(44f))
                        bParams.y = (startY + dy.roundToInt()).coerceIn(dp(40f), dm.heightPixels - dp(80f))
                        try { wm.updateViewLayout(v, bParams) } catch (_: Exception) {}
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!moved) {
                            collapseBar(false)
                        } else {
                            val snapRight = bParams.x + dp(22f) >= dm.widthPixels / 2
                            val targetX = if (snapRight) dm.widthPixels - dp(44f) else 0
                            val curX = bParams.x
                            ValueAnimator.ofInt(curX, targetX).apply {
                                duration = 180L
                                addUpdateListener { va ->
                                    bParams.x = va.animatedValue as Int
                                    try { wm.updateViewLayout(v, bParams) } catch (_: Exception) {}
                                }
                                start()
                            }
                            scheduleBubbleTuck(v, snapRight)
                        }
                        true
                    }
                    else -> false
                }
            }
            try {
                wm.addView(bubble, bParams)
                collapsedBubbleView = bubble
                collapsedParams = bParams
            } catch (_: Exception) {}
        }
    }

    private fun setInputFocusable(focusable: Boolean) {
        val wm = windowManager ?: return
        val bar = floatingBarView ?: return
        val bp = floatingBarParams ?: return
        if (focusable) {
            bp.flags = bp.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
        } else {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(commandInputView?.windowToken, 0)
            commandInputView?.clearFocus()
            bp.flags = bp.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        }
        try { wm.updateViewLayout(bar, bp) } catch (_: Exception) {}
    }

    private val tuckRunnable = Runnable {
        val v = collapsedBubbleView ?: return@Runnable
        val bp = collapsedParams ?: return@Runnable
        val dm = resources.displayMetrics
        val onRight = bp.x + dp(22f) >= dm.widthPixels / 2
        val tuckOffset = if (onRight) dp(18f).toFloat() else -dp(18f).toFloat()
        v.animate().translationX(tuckOffset).alpha(0.55f).setDuration(260L).start()
    }

    private fun scheduleBubbleTuck(v: View, onRight: Boolean) {
        mainHandler.removeCallbacks(tuckRunnable)
        mainHandler.postDelayed(tuckRunnable, 2000L)
    }

    private fun collapseBar(collapse: Boolean) {
        if (isDeviceLocked()) {
            setOverlaysTemporarilyVisible(false)
            return
        }
        isCollapsed = collapse
        val bar = floatingBarView
        val bubble = collapsedBubbleView
        val cursor = cursorView
        if (collapse) {
            setInputFocusable(false)
            if (cursor != null && cursor.visibility == View.VISIBLE) {
                cursor.animate().alpha(0f).scaleX(0.6f).scaleY(0.6f).setDuration(180L).withEndAction {
                    cursor.visibility = View.GONE
                    cursor.alpha = 1f
                    cursor.scaleX = 1f
                    cursor.scaleY = 1f
                }.start()
            }
            if (bar != null) {
                bar.animate().alpha(0f).scaleX(0.85f).scaleY(0.85f).setDuration(180L).withEndAction {
                    bar.visibility = View.GONE
                    bar.alpha = 1f
                    bar.scaleX = 1f
                    bar.scaleY = 1f
                }.start()
            }
            if (bubble != null) {
                bubble.visibility = View.VISIBLE
                bubble.alpha = 0f
                bubble.scaleX = 0.5f
                bubble.scaleY = 0.5f
                bubble.translationX = 0f
                bubble.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(200L).start()
                val bp = collapsedParams
                val dm = resources.displayMetrics
                val onRight = bp == null || bp.x + dp(22f) >= dm.widthPixels / 2
                scheduleBubbleTuck(bubble, onRight)
            }
        } else {
            mainHandler.removeCallbacks(tuckRunnable)
            if (bubble != null) {
                bubble.animate().alpha(0f).scaleX(0.5f).scaleY(0.5f).setDuration(150L).withEndAction {
                    bubble.visibility = View.GONE
                    bubble.alpha = 1f
                    bubble.scaleX = 1f
                    bubble.scaleY = 1f
                    bubble.translationX = 0f
                }.start()
            }
            if (cursor != null) {
                cursor.visibility = View.VISIBLE
                cursor.alpha = 0f
                cursor.scaleX = 0.6f
                cursor.scaleY = 0.6f
                cursor.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(200L).start()
            }
            if (bar != null) {
                bar.visibility = View.VISIBLE
                bar.alpha = 0f
                bar.scaleX = 0.9f
                bar.scaleY = 0.9f
                bar.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(200L).start()
            }
        }
    }

    private fun setBarTouchPassThrough(passThrough: Boolean) {
        mainHandler.post {
            val wm = windowManager ?: return@post
            val bar = floatingBarView ?: return@post
            val bp = floatingBarParams ?: return@post
            if (passThrough) {
                bp.flags = bp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            } else {
                bp.flags = bp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            }
            try { wm.updateViewLayout(bar, bp) } catch (_: Exception) {}
        }
    }

    private fun cancelActiveRun() {
        stopRequested = true
        currentRunId.incrementAndGet()
        pendingCommands.clear()
        agentRunning.set(false)
        // Disconnect synchronously so Stop cancels blocked HTTP reads immediately.
        // HttpURLConnection.disconnect() is non-blocking on Android's implementation.
        val snapshot = activeConnections.toList()
        activeConnections.clear()
        for (c in snapshot) {
            try { c.disconnect() } catch (_: Exception) {}
        }
    }

    private fun sleepInterruptible(ms: Long, runId: Int): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            if (stopRequested || currentRunId.get() != runId) return false
            val remain = end - System.currentTimeMillis()
            try { Thread.sleep(minOf(40L, remain.coerceAtLeast(1L))) } catch (_: InterruptedException) { return false }
        }
        return !stopRequested && currentRunId.get() == runId
    }

    private fun submitOverlayCommand() {
        val txt = commandInputView?.text?.toString()?.trim().orEmpty()
        setInputFocusable(false)
        if (txt.isEmpty()) return
        commandInputView?.setText("")
        val low = txt.lowercase().trim()
        if (Regex("""^(?:hide|ẩn|ẩn\s*đi|thu\s*gọn|隐藏)$""").matches(low)) {
            mainHandler.post { collapseBar(true) }
            return
        }
        if (Regex("""^(?:show|hiện|hiện\s*lại|mở\s*lại|显示)$""").matches(low)) {
            mainHandler.post { collapseBar(false) }
            return
        }
        if (Regex("""^(?:dừng|stop|tắt|hủy|cancel)$""").matches(low)) {
            cancelActiveRun()
            updateOverlayStatus("Đã dừng — Con trỏ AI sẵn sàng")
            return
        }
        val hasMultiStep = Regex("""(?:\b(?:rồi|sau\s*đó|xong|tìm|nhắn|gửi|bấm|chạm|thả\s*tim|like|comment|bình\s*luận|đăng|gõ|nhập|viết|xem|chọn|search|find|send|click|tap|type)\b|mở\s+.+?\s+và|vào\s+.+?\s+tìm)""").containsMatchIn(low)
        val isFastPath = !hasMultiStep && (
            Regex("""^(?:quay\s*lại|trở\s*lại|back|返回|戻る|thoát|home|về\s*màn\s*hình\s*chính|trang\s*chủ|ホーム|主页|đa\s*nhiệm|recents?|gần\s*đây|任务|(?:hãy\s+)?(?:vuốt|lướt|cuộn|scroll)\s*(?:lên|xuống|up|down)(?:\s*(?:cho\s*tôi|giúp\s*tôi|đi|nhé|nào))?|向下|向上|下へ|上へ)$""").matches(low) ||
            Regex("""^(?:mở|vào|chạy|open|launch)\s+(?:(?:app|ứng\s*dụng)\s+)?.+$""").matches(low)
        )
        val isWriteCodeCmd = Regex("""viết\s*code|tạo\s*code|code\s*shop|code\s*web|lập\s*trình|write\s*code""").containsMatchIn(low)
        val curPkg = rootInActiveWindow?.packageName?.toString()?.lowercase().orEmpty()
        val inEditor = curPkg.contains("acode") || curPkg.contains("editor") || curPkg.contains("termux") || curPkg.contains("arduino")
        if (isFastPath) {
            cancelActiveRun()
            updateOverlayStatus("Thực hiện nhanh: ${txt.take(24)}")
            pool.execute {
                val (_, msg) = executeVoiceCommand(txt)
                updateOverlayStatus(msg)
            }
        } else if (isWriteCodeCmd && inEditor) {
            cancelActiveRun()
            runCodeGenToClipboardAsync(txt)
        } else {
            runNativeAiAgentAsync(txt)
        }
    }

    private fun pasteCodeIntoEditor(cleanCode: String, edX: Float, edY: Float, runId: Int): Boolean {
        // Put code in clipboard first
        mainHandler.post {
            try {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("organ_code", cleanCode))
            } catch (_: Exception) {}
        }
        if (!sleepInterruptible(220L, runId)) return false

        // Tap editor to focus cleanly
        moveCursorSmooth(edX, edY, true, "Chọn vùng code")
        setBarTouchPassThrough(true)
        if (!sleepInterruptible(240L, runId)) return false
        gestureSwipe(edX, edY, edX, edY, 70L)
        if (!sleepInterruptible(420L, runId)) return false

        // Layer 1: Native Accessibility ACTION_PASTE on focused input node
        var pasted = false
        try {
            val focused = rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                ?: findFirstEditableNode(rootInActiveWindow)
            if (focused != null) {
                if (focused.performAction(AccessibilityNodeInfo.ACTION_PASTE)) {
                    pasted = true
                } else if (focused.isEditable) {
                    // Layer 2: ACTION_SET_TEXT directly into standard editable node
                    val args = Bundle().apply {
                        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, cleanCode)
                    }
                    if (focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                        pasted = true
                    }
                }
            }
        } catch (_: Exception) {}

        if (pasted) {
            setBarTouchPassThrough(false)
            return true
        }

        // Layer 3: Real long-press + scan & tap "Dán" / "Paste" menu button
        gestureSwipe(edX, edY, edX, edY, 720L)
        setBarTouchPassThrough(false)
        if (!sleepInterruptible(450L, runId)) return false

        val obs = observeUi()
        val elems = obs.optJSONArray("elements") ?: JSONArray()
        for (i in 0 until elems.length()) {
            val el = elems.optJSONObject(i) ?: continue
            val t = el.optString("text", "").trim().lowercase()
            val d = el.optString("desc", "").trim().lowercase()
            if (t == "dán" || t == "paste" || d == "dán" || d == "paste" || t == "粘贴" || t == "貼り付け") {
                val px = el.optInt("x", 0).toFloat()
                val py = el.optInt("y", 0).toFloat()
                if (px > 0f && py > 0f) {
                    moveCursorSmooth(px, py, true, "Dán code")
                    setBarTouchPassThrough(true)
                    if (!sleepInterruptible(220L, runId)) return false
                    gestureSwipe(px, py, px, py, 70L)
                    setBarTouchPassThrough(false)
                    return true
                }
            }
        }
        return false
    }

    private fun runCodeGenToClipboardAsync(goal: String) {
        val runId = currentRunId.incrementAndGet()
        stopRequested = false
        pool.execute {
            if (geminiApiKey.isBlank() && openRouterKeys.isEmpty() && friendliKey.isBlank()) {
                updateOverlayStatus("Hãy mở trang organ AI 1 lần để nạp key!")
                return@execute
            }
            updateOverlayStatus("AI đang viết code...")
            val codePrompt = "Hãy viết 1 file HTML hoàn chỉnh (gồm HTML, CSS đẹp hiện đại, JS đầy đủ tính năng) cho yêu cầu sau. Chỉ trả về code HTML, không giải thích dài dòng:\n$goal"
            val reply = callNativeAgentLlm(codePrompt, 3500, "Bạn là lập trình viên web chuyên nghiệp. Chỉ trả về code HTML hoàn chỉnh.")
            if (stopRequested || currentRunId.get() != runId) return@execute
            if (reply.isNullOrBlank()) {
                updateOverlayStatus("Lỗi kết nối AI khi viết code")
                return@execute
            }
            val cleanCode = reply.replace(Regex("""^```[a-zA-Z]*\n?|```$""", RegexOption.MULTILINE), "").trim()
            val dm = resources.displayMetrics
            val edX = dm.widthPixels * 0.45f
            val edY = dm.heightPixels * 0.35f
            val pastedOk = pasteCodeIntoEditor(cleanCode, edX, edY, runId)
            if (pastedOk) {
                updateOverlayStatus("Đã tự viết & dán code xong!")
            } else {
                updateOverlayStatus("Chưa bấm được Dán tự động (code đã sẵn)")
            }
        }
    }

    private fun runNativeAiAgentAsync(goal: String) {
        overlayActivated = true
        mainHandler.post {
            if (floatingBarView == null || cursorView == null) initOverlays()
        }
        cancelActiveRun()
        val runId = currentRunId.incrementAndGet()
        stopRequested = false
        agentRunning.set(true)
        pool.execute {
            try {
                runNativeAiAgent(goal, runId)
            } finally {
                if (currentRunId.get() == runId) {
                    agentRunning.set(false)
                }
                setBarTouchPassThrough(false)
            }
        }
    }

    private fun runNativeAiAgent(goal: String, runId: Int) {
        if (geminiApiKey.isBlank() && openRouterKeys.isEmpty() && friendliKey.isBlank()) {
            updateOverlayStatus("Hãy mở trang organ AI 1 lần để nạp key!")
            return
        }
        val maxSteps = 25
        val history = mutableListOf<String>()
        var lastSig = ""
        var stuckCount = 0
        val appsSummary = getInstalledAppNamesSummary()

        for (step in 1..maxSteps) {
            if (stopRequested || currentRunId.get() != runId) {
                if (stopRequested) updateOverlayStatus("Con trỏ AI sẵn sàng")
                return
            }
            updateOverlayStatus("Lập kế hoạch • Bước $step/$maxSteps")
            val obs = observeUi()
            val elems = obs.optJSONArray("elements") ?: JSONArray()
            val curPkg = obs.optString("current_package", "")
            val uiLines = StringBuilder()
            val sigParts = mutableListOf<String>()
            val limit = minOf(elems.length(), 60)
            for (i in 0 until limit) {
                val el = elems.optJSONObject(i) ?: continue
                val t = el.optString("text", "")
                val d = el.optString("desc", "")
                val cls = el.optString("class", "node")
                val label = listOf(t, d).filter { it.isNotBlank() }.joinToString(" | ").ifBlank { cls }
                val flags = listOfNotNull(
                    if (el.optBoolean("clickable")) "click" else null,
                    if (el.optBoolean("editable")) "edit" else null,
                    if (el.optBoolean("scrollable")) "scroll" else null
                ).joinToString(",").ifBlank { cls }
                val x = el.optInt("x", 0)
                val y = el.optInt("y", 0)
                uiLines.append("[${i + 1}] \"$label\" ($flags) @ ($x, $y)\n")
                if (i < 30) sigParts.add(listOf(
                    t, d, el.optString("hint", ""), el.optString("id", ""),
                    el.optString("class", ""), el.optBoolean("editable").toString(),
                    el.optBoolean("focused").toString()
                ).joinToString("|"))
            }
            val hasEditable = (0 until elems.length()).any { i ->
                val e = elems.optJSONObject(i)
                e != null && (e.optBoolean("editable") || e.optBoolean("focused"))
            }
            val sig = "$curPkg|edit=$hasEditable|${sigParts.joinToString(",")}"
            if (sig.isNotBlank() && sig == lastSig) stuckCount++ else stuckCount = 0
            lastSig = sig

            // Editors such as Acode may not expose the text buffer to Accessibility.
            // A tap/type can succeed while the visible accessibility tree stays identical.
            // Never stop after only three identical snapshots; give editor actions more time.
            val editorContext = hasEditable || Regex("""acode|editor|code|termux|quickedit""").containsMatchIn(curPkg.lowercase())
            val stopThreshold = if (editorContext) 18 else 9
            if (stuckCount >= stopThreshold) {
                updateOverlayStatus(if (editorContext) "Acode chưa phản hồi • kiểm tra ô nhập" else "Chưa thấy thay đổi • đang tạm dừng")
                return
            }
            val recovery = if (stuckCount >= 3) {
                if (editorContext) "MÀN HÌNH SOẠN THẢO CÓ THỂ KHÔNG HIỂN THỊ NỘI DUNG TRONG ACCESSIBILITY. Đừng kết luận bị treo chỉ vì ảnh màn hình giống nhau. Nếu cần nhập code, hãy kiểm tra ô editor, thử tap vào vùng code rồi dùng write_code/type; sau đó lưu file và quan sát lại. Không lặp lại cùng một thao tác vô ích."
                else "CẢNH BÁO: Giao diện chưa thay đổi sau vài bước. Hãy kiểm tra kết quả thao tác trước, thử một cách khác có mục tiêu; không lặp lại cùng tọa độ nếu chưa có lý do."
            } else ""

            val dm = resources.displayMetrics
            val prompt = buildString {
                append("Bạn là AI Agent toàn năng điều khiển điện thoại Android, có thể làm MỌI tác vụ trên MỌI ứng dụng theo yêu cầu người dùng.\n")
                append("Mục tiêu người dùng: $goal\n")
                append("Màn hình: ${dm.widthPixels}x${dm.heightPixels} | App hiện tại: ${curPkg.ifBlank { "không rõ" }}\n")
                if (appsSummary.isNotBlank()) append("Các app đã cài trên máy: $appsSummary\n")
                if (recovery.isNotBlank()) append("$recovery\n")
                if (history.isNotEmpty()) append("Các bước đã làm:\n${history.takeLast(8).joinToString("\n")}\n")
                append("Nhận diện văn bản đa ngôn ngữ: giữ nguyên Unicode và dấu; đọc tiếng Việt, Anh, Trung, Nhật, Hàn, Thái, Nga, Ả Rập và ngôn ngữ khác. Khi dùng ảnh, xác định đúng chữ và tọa độ phần tử trên ảnh.\n")
                append("Danh sách phần tử UI trên màn hình:\n${uiLines.toString().ifBlank { "(Trống)" }}\n")
                append("Bạn vận hành theo vòng lặp Agent: QUAN SÁT → LẬP KẾ HOẠCH → THỰC HIỆN 1 BƯỚC → KIỂM TRA LẠI MÀN HÌNH. Không được giả vờ hoàn thành nếu chưa kiểm tra kết quả.\n")
                append("LƯU Ý CHỐNG DỪNG NHẦM: Ở Acode hoặc trình soạn thảo, nội dung code có thể không xuất hiện trong cây Accessibility nên ảnh màn hình có thể giống nhau dù ô nhập đã được focus. Không kết luận thất bại chỉ từ một ảnh giống nhau; hãy kiểm tra trạng thái focus/editable, kết quả hành động và thử bước xác minh như nhập một đoạn ngắn không phá hủy hoặc lưu file. Không lặp lại cùng một tap liên tục.\n")
                append("Nếu cần lập trình: chia dự án thành các file cần tạo/sửa; lần lượt mở trình soạn thảo, tạo/mở đúng file, dùng write_code để tạo nội dung, lưu file, rồi chuyển sang file kế tiếp. Sau đó mở/chạy bản xem trước hoặc lệnh kiểm tra có sẵn, đọc lỗi và tự sửa trong các vòng lặp tiếp theo. Không tuyên bố đã chạy test nếu chưa thực sự chạy.\n")
                append("Không tự xác nhận thay người dùng. Trước hành động gửi tin nhắn, đăng/xuất bản nội dung, xóa dữ liệu hoặc giao dịch, đặt confirm=true và dừng chờ hộp thoại xác nhận; không được thực hiện hành động đó trước khi người dùng cho phép.\n")
                append("Chọn ĐÚNG 1 hành động tiếp theo để tiến tới mục tiêu:\n")
                append("- tap: chạm vào nút/icon/ô nhập theo tọa độ (x, y)\n")
                append("- long_press: nhấn giữ tại (x, y)\n")
                append("- swipe: vuốt từ (x1, y1) đến (x2, y2)\n")
                append("- type: nhập text ngắn (tên file, từ khóa tìm kiếm, tin nhắn) vào ô nhập liệu (kèm x, y của ô edit để chuột tự bấm vào rồi gõ, và \"enter\": true nếu cần)\n")
                append("- write_code: khi đã mở sẵn bảng soạn thảo code (trong Acode, editor...), chuột sẽ bấm vào vùng bảng code (x, y), viết toàn bộ code hoàn chỉnh theo \"prompt\" và dán thẳng vào bảng code đó.\n")
                append("MẸO APP VIẾT CODE (Acode, Termux, ArduinoDroid...): Nếu người dùng yêu cầu tạo file mới và viết code, hãy tự dùng chuột (tap) bấm nút tạo file mới / menu, gõ tên file (type), bấm OK, sau đó mới gọi write_code vào vùng bảng code!\n")
                append("- key: HOME | BACK | ENTER | RECENTS | NOTIFICATIONS | QUICK_SETTINGS\n")
                append("- open_app: mở app theo tên hoặc package\n")
                append("- wait: chờ tải trang (ms)\n")
                append("- done / fail: khi đã xong hoàn toàn hoặc không thể làm tiếp\n")
                append("Trả về DUY NHẤT 1 JSON hợp lệ (không markdown):\n")
                append("""{"thought":"lý do ngắn","action":"tap|long_press|swipe|type|write_code|key|open_app|wait|done|fail","confirm":false,"x":540,"y":1200,"x1":540,"y1":1500,"x2":540,"y2":500,"text":"","prompt":"","enter":false,"app":"","key":"HOME|BACK|ENTER|RECENTS","ms":1000,"message":"tóm tắt"}""")
            }

            if (stopRequested || currentRunId.get() != runId) return
            // natural status without step counter
            val isCanvasApp = Regex("""tiktok|trill|youtube|bilibili|capcut|instagram|netflix|game|unity""").containsMatchIn(curPkg.lowercase())
            val labeledCount = (0 until minOf(elems.length(), 40)).count { i ->
                val e = elems.optJSONObject(i)
                e != null && (e.optString("text", "").isNotBlank() || e.optString("desc", "").isNotBlank() || e.optString("hint", "").isNotBlank())
            }
            val shotB64 = if (geminiApiKey.isNotBlank() && (labeledCount < 8 || isCanvasApp)) takeScreenshotBase64() else null
            val reply = callNativeAgentLlm(prompt, 360, "Chỉ trả về DUY NHẤT 1 JSON object hợp lệ.", true, shotB64)
            if (stopRequested || currentRunId.get() != runId) return

            if (reply == null) {
                updateOverlayStatus("Lỗi kết nối AI, thử lại...")
                if (!sleepInterruptible(700L, runId)) return
                continue
            }

            val cmdObj = extractJsonObject(reply)
            if (cmdObj == null) {
                history.add("Bước $step: [lỗi JSON]")
                continue
            }

            val act = cmdObj.optString("action", "").lowercase().trim()
            val thought = cmdObj.optString("thought", act)
            if (act == "done") {
                updateOverlayStatus(cmdObj.optString("message", "Con trỏ AI sẵn sàng").take(36))
                return
            }
            if (act == "fail") {
                updateOverlayStatus(cmdObj.optString("message", "Không làm được").take(36))
                return
            }

            history.add("Bước $step: [$act] $thought")
            updateOverlayStatus("Bước $step/$maxSteps • ${thought.take(24)}")
            if (requiresSensitiveConfirmation(cmdObj)) {
                val summary = describeSensitiveAction(cmdObj)
                updateOverlayStatus("Chờ bạn xác nhận: ${summary.take(24)}")
                if (!requestSensitiveConfirmation(summary, runId)) {
                    history.add("Bước $step: Người dùng từ chối hoặc hết thời gian xác nhận")
                    updateOverlayStatus("Đã hủy hành động nhạy cảm")
                    return
                }
                if (stopRequested || currentRunId.get() != runId) return
            }
            val (ok, actMsg) = executeAction(cmdObj)
            if (!ok) {
                history.add("  -> Lỗi: $actMsg")
                updateOverlayStatus("Bước $step/$maxSteps • lỗi, đang thử cách khác")
            } else {
                history.add("  -> Kết quả: $actMsg")
            }
            if (!sleepInterruptible(650L, runId)) return
        }
        updateOverlayStatus("Con trỏ AI sẵn sàng")
    }

    private fun findLabelAt(x: Int, y: Int): String {
        val root = rootInActiveWindow ?: return ""
        fun walk(node: AccessibilityNodeInfo?, depth: Int): String {
            if (node == null || depth > 18) return ""
            val rect = Rect()
            node.getBoundsInScreen(rect)
            if (rect.contains(x, y)) {
                val label = listOf(node.text?.toString(), node.contentDescription?.toString())
                    .filterNot { it.isNullOrBlank() }.joinToString(" ").trim()
                if (label.isNotBlank()) return label
            }
            for (i in 0 until node.childCount) {
                val found = walk(node.getChild(i), depth + 1)
                if (found.isNotBlank()) return found
            }
            return ""
        }
        return walk(root, 0)
    }

    private fun describeSensitiveAction(payload: JSONObject): String {
        val act = payload.optString("action", "").lowercase()
        return when (act) {
            "tap" -> {
                val label = findLabelAt(payload.optInt("x", -1), payload.optInt("y", -1))
                if (label.isNotBlank()) "Chạm nút: $label" else "Thực hiện thao tác có thể gửi/đăng/xóa dữ liệu"
            }
            "type" -> "Gửi nội dung bằng phím Enter: ${payload.optString("text", "").take(100)}"
            else -> "Thực hiện thao tác nhạy cảm"
        }
    }

    private fun requiresSensitiveConfirmation(payload: JSONObject): Boolean {
        val act = payload.optString("action", "").lowercase().trim()
        if (payload.optBoolean("confirm", false)) return true
        val riskyWords = listOf("send", "submit", "post", "publish", "share", "delete", "remove", "trash", "đăng", "gửi", "xóa", "xoá", "huỷ", "hủy", "thanh toán", "mua", "đặt hàng")
        if (act == "tap") {
            val label = findLabelAt(payload.optInt("x", -1), payload.optInt("y", -1)).lowercase()
            return label.isNotBlank() && riskyWords.any { label.contains(it) }
        }
        if (act == "type" && payload.optBoolean("enter", false)) {
            val text = payload.optString("text", "")
            return text.isNotBlank()
        }
        return false
    }

    private fun requestSensitiveConfirmation(summary: String, runId: Int): Boolean {
        val latch = CountDownLatch(1)
        val approved = AtomicBoolean(false)
        val dialogRef = AtomicReference<AlertDialog?>(null)
        mainHandler.post {
            try {
                val dialog = AlertDialog.Builder(this)
                    .setTitle("Organ AI cần bạn xác nhận")
                    .setMessage("$summary\n\nBạn có muốn cho phép hành động này không?")
                    .setPositiveButton("Cho phép") { _, _ -> approved.set(true); latch.countDown() }
                    .setNegativeButton("Không cho phép") { _, _ -> approved.set(false); latch.countDown() }
                    .setOnCancelListener { approved.set(false); latch.countDown() }
                    .create()
                dialog.window?.setType(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
                dialogRef.set(dialog)
                dialog.show()
            } catch (_: Exception) {
                latch.countDown()
            }
        }
        val deadline = System.currentTimeMillis() + 60_000L
        while (System.currentTimeMillis() < deadline && !stopRequested && currentRunId.get() == runId) {
            if (latch.await(250L, TimeUnit.MILLISECONDS)) break
        }
        mainHandler.post { try { dialogRef.get()?.dismiss() } catch (_: Exception) {} }
        return approved.get() && !stopRequested && currentRunId.get() == runId
    }

    private fun getInstalledAppNamesSummary(): String {
        return try {
            val pm = packageManager
            val mainIntent = Intent(Intent.ACTION_MAIN, null).apply { addCategory(Intent.CATEGORY_LAUNCHER) }
            val resolved = pm.queryIntentActivities(mainIntent, 0)
            val names = LinkedHashSet<String>()
            for (ri in resolved) {
                val label = ri.loadLabel(pm)?.toString()?.trim()
                if (!label.isNullOrEmpty()) names.add(label)
                if (names.size >= 60) break
            }
            names.joinToString(", ")
        } catch (_: Exception) {
            ""
        }
    }

    private fun takeScreenshotBase64(): String? {
        if (Build.VERSION.SDK_INT < 30) return null
        var result: String? = null
        val latch = CountDownLatch(1)
        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        try {
                            val hw = screenshot.hardwareBuffer
                            val bmp = Bitmap.wrapHardwareBuffer(hw, screenshot.colorSpace)
                            if (bmp != null) {
                                val soft = bmp.copy(Bitmap.Config.ARGB_8888, false)
                                val targetW = 540
                                val targetH = ((soft.height.toFloat() / soft.width.coerceAtLeast(1)) * targetW).roundToInt().coerceAtLeast(1)
                                val scaled = Bitmap.createScaledBitmap(soft, targetW, targetH, true)
                                val baos = ByteArrayOutputStream()
                                scaled.compress(Bitmap.CompressFormat.JPEG, 65, baos)
                                result = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
                                scaled.recycle()
                                soft.recycle()
                            }
                            hw.close()
                        } catch (_: Exception) {
                        } finally {
                            latch.countDown()
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        latch.countDown()
                    }
                }
            )
            latch.await(2500L, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {}
        return result
    }

    private fun callNativeAgentLlm(
        prompt: String,
        maxTokens: Int = 360,
        sysPrompt: String = "Chỉ trả về DUY NHẤT 1 JSON object hợp lệ.",
        jsonMode: Boolean = false,
        imageB64: String? = null
    ): String? {
        if (geminiApiKey.isNotBlank() && !stopRequested) {
            val geminiModels = listOf("gemini-2.5-flash")
            for (gm in geminiModels) {
                if (stopRequested) return null
                val g1 = postGeminiCompletion(
                    "https://generativelanguage.googleapis.com/v1beta/models/$gm:generateContent?key=$geminiApiKey",
                    prompt, maxTokens, sysPrompt, jsonMode, imageB64
                )
                if (!g1.isNullOrBlank()) return g1
                val g2 = postGeminiCompletion(
                    "https://aiplatform.googleapis.com/v1/publishers/google/models/$gm:generateContent?key=$geminiApiKey",
                    prompt, maxTokens, sysPrompt, jsonMode, imageB64
                )
                if (!g2.isNullOrBlank()) return g2
            }
        }
        val models = listOf(
            "meta-llama/llama-3.3-70b-instruct:free",
            "openrouter/free"
        )
        for (model in models) {
            for (key in openRouterKeys) {
                if (stopRequested) return null
                val txt = postChatCompletion("https://openrouter.ai/api/v1/chat/completions", key, model, prompt, maxTokens, sysPrompt)
                if (!txt.isNullOrBlank()) return txt
            }
        }
        if (friendliKey.isNotBlank() && !stopRequested) {
            return postChatCompletion("https://api.friendli.ai/v1/chat/completions", friendliKey, "meta-llama/Meta-Llama-3-70B-Instruct", prompt, maxTokens, sysPrompt)
        }
        return null
    }

    private fun postGeminiCompletion(
        endpoint: String,
        prompt: String,
        maxTokens: Int,
        sysPrompt: String,
        jsonMode: Boolean,
        imageB64: String?
    ): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 4000
                readTimeout = 8500
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
            activeConnections.add(conn)
            val parts = JSONArray().apply {
                if (!imageB64.isNullOrBlank()) {
                    put(JSONObject().put("inlineData", JSONObject()
                        .put("mimeType", "image/jpeg")
                        .put("data", imageB64)))
                }
                put(JSONObject().put("text", prompt))
            }
            val genCfg = JSONObject()
                .put("temperature", 0.15)
                .put("maxOutputTokens", maxTokens)
            if (jsonMode) {
                genCfg.put("responseMimeType", "application/json")
            }
            val body = JSONObject()
                .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", sysPrompt))))
                .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
                .put("generationConfig", genCfg)
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(body.toString()) }
            if (conn.responseCode !in 200..299) return null
            val resp = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
            val json = JSONObject(resp)
            json.optJSONArray("candidates")
                ?.optJSONObject(0)
                ?.optJSONObject("content")
                ?.optJSONArray("parts")
                ?.optJSONObject(0)
                ?.optString("text", null)
        } catch (_: Exception) {
            null
        } finally {
            conn?.let { activeConnections.remove(it) }
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    private fun postChatCompletion(
        endpoint: String,
        apiKey: String,
        model: String,
        prompt: String,
        maxTokens: Int,
        sysPrompt: String
    ): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 4000
                readTimeout = 8500
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Authorization", "Bearer $apiKey")
            }
            activeConnections.add(conn)
            val body = JSONObject()
                .put("model", model)
                .put("max_tokens", maxTokens)
                .put("temperature", 0.2)
                .put("messages", JSONArray().apply {
                    put(JSONObject().put("role", "system").put("content", sysPrompt))
                    put(JSONObject().put("role", "user").put("content", prompt))
                })
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(body.toString()) }
            if (conn.responseCode !in 200..299) return null
            val resp = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
            val json = JSONObject(resp)
            json.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")?.optString("content", null)
        } catch (_: Exception) {
            null
        } finally {
            conn?.let { activeConnections.remove(it) }
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    private fun decodeB64(v: String): String = try {
        String(Base64.decode(v, Base64.DEFAULT), Charsets.UTF_8)
    } catch (_: Exception) { "" }

    private fun loadSavedKeys() {
        try {
            val prefs = getSharedPreferences("organ_ai_prefs", Context.MODE_PRIVATE)
            val rawOr = prefs.getString("or_keys", "") ?: ""
            if (rawOr.isNotBlank()) {
                openRouterKeys = rawOr.split("|").map { it.trim() }.filter { it.isNotEmpty() }
            }
            friendliKey = prefs.getString("friendli_key", "") ?: ""
            geminiApiKey = prefs.getString("gemini_key", "") ?: ""
        } catch (_: Exception) {}

        // Auto-load built-in keys so floating chat connects straight to AI from any app
        if (geminiApiKey.isBlank()) {
            geminiApiKey = decodeB64("QVEuQWI4Uk42TDhqY2oydnJlRnVpUmtXRElhTENVeUFDUWhlbGN6QnYzUmp1LWtaM1pSd1E=")
        }
        if (openRouterKeys.isEmpty()) {
            openRouterKeys = listOf(
                decodeB64("c2stb3ItdjEtZmJkYjFhZTY0MzEwZDA0NWI2ZjdjMjViZmVmMWExODkyN2ZhMzRiNDhiNDY5NDU4OWNlODAyYTgwMjI0YzcyMA=="),
                decodeB64("c2stb3ItdjEtOTc5NjdhYWM1ZGY4ZWI0OGI0MzU2ZTVmYWQ1OGFmMTFiYjlmYjg5OTU4YTg0YjFjNTk4MzcwYTRhY2NmYTUxOQ==")
            ).filter { it.isNotBlank() }
        }
        if (friendliKey.isBlank()) {
            friendliKey = decodeB64("RmxwX29nZ3pON0JYMk9JcXBiSlpaRGh1Y1gxc1lna0dlS1hxeEx5SERubDlkbjAwYTk=")
        }
    }

    private fun saveKeys(orList: List<String>, fKey: String, gKey: String = "") {
        if (orList.isNotEmpty()) openRouterKeys = orList
        if (fKey.isNotEmpty()) friendliKey = fKey
        if (gKey.isNotEmpty()) geminiApiKey = gKey
        try {
            getSharedPreferences("organ_ai_prefs", Context.MODE_PRIVATE).edit()
                .putString("or_keys", openRouterKeys.joinToString("|"))
                .putString("friendli_key", friendliKey)
                .putString("gemini_key", geminiApiKey)
                .apply()
        } catch (_: Exception) {}
    }

    private fun extractJsonObject(raw: String): JSONObject? {
        val cleaned = raw.replace(Regex("""```json|```""", RegexOption.IGNORE_CASE), "").trim()
        val start = cleaned.indexOf('{')
        val end = cleaned.lastIndexOf('}')
        if (start == -1 || end <= start) return null
        return try {
            JSONObject(cleaned.substring(start, end + 1))
        } catch (_: Exception) {
            null
        }
    }

    private fun updateOverlayStatus(msg: String) {
        mainHandler.post {
            if (!overlayActivated || isDeviceLocked()) return@post
            if (floatingBarView == null) initOverlays()
            statusTextView?.text = msg
            if (!isCollapsed) {
                floatingBarView?.visibility = View.VISIBLE
            }
        }
    }

    private fun moveCursorSmooth(targetX: Float, targetY: Float, ripple: Boolean, badgeText: String? = null) {
        mainHandler.post {
            val wm = windowManager ?: return@post
            val cv = cursorView ?: return@post
            val cp = cursorParams ?: return@post
            cursorAnim?.cancel()
            cv.visibility = View.VISIBLE
            if (!badgeText.isNullOrBlank()) {
                cv.showBadge(badgeText)
            }
            val startX = cp.x
            val startY = cp.y
            val endX = (targetX - dp(4f)).roundToInt()
            val endY = (targetY - dp(4f)).roundToInt()
            val dist = kotlin.math.hypot((endX - startX).toDouble(), (endY - startY).toDouble())
            val dur = (260.0 + (dist / 8.0)).toLong().coerceIn(260L, 420L)
            val anim = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = dur
                interpolator = cursorInterpolator
                addUpdateListener { va ->
                    val f = va.animatedFraction
                    val arcOffset = (kotlin.math.sin(Math.PI * f) * 14.0).toFloat()
                    cp.x = (startX + (endX - startX) * f + arcOffset * 0.45f).roundToInt()
                    cp.y = (startY + (endY - startY) * f - arcOffset * 0.25f).roundToInt()
                    try { wm.updateViewLayout(cv, cp) } catch (_: Exception) {}
                }
            }
            cursorAnim = anim
            anim.start()
            if (ripple) {
                mainHandler.postDelayed({ cv.triggerRipple() }, (dur - 20L).coerceAtLeast(180L))
            }
        }
    }

    private fun removeOverlays() {
        val wm = windowManager ?: return
        try { cursorView?.let { wm.removeView(it) } } catch (_: Exception) {}
        try { floatingBarView?.let { wm.removeView(it) } } catch (_: Exception) {}
        try { collapsedBubbleView?.let { wm.removeView(it) } } catch (_: Exception) {}
        cursorView = null
        floatingBarView = null
        collapsedBubbleView = null
    }

    private fun startHttpServer() {
        if (running) return
        running = true
        pool.execute {
            try {
                serverSocket = ServerSocket(PORT, 50, InetAddress.getByName("127.0.0.1"))
                while (running) {
                    val client = serverSocket?.accept() ?: break
                    pool.execute { handleClient(client) }
                }
            } catch (_: Exception) {
                running = false
            }
        }
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.soTimeout = 8000
            val input = socket.getInputStream()
            val headerBytes = ByteArrayOutputStream()
            var prev3 = 0
            var prev2 = 0
            var prev1 = 0
            while (true) {
                val b = input.read()
                if (b == -1) break
                headerBytes.write(b)
                if (prev3 == 13 && prev2 == 10 && prev1 == 13 && b == 10) break
                prev3 = prev2
                prev2 = prev1
                prev1 = b
            }
            val headerText = String(headerBytes.toByteArray(), Charsets.UTF_8)
            val headerLines = headerText.split("\r\n")
            val requestLine = headerLines.firstOrNull()?.trim() ?: return
            if (requestLine.isEmpty()) return
            val parts = requestLine.split(" ")
            val method = parts.getOrNull(0)?.uppercase() ?: "GET"
            val path = parts.getOrNull(1)?.substringBefore("?") ?: "/"

            var contentLength = 0
            for (line in headerLines.drop(1)) {
                if (line.lowercase().startsWith("content-length:")) {
                    contentLength = line.substringAfter(":").trim().toIntOrNull() ?: 0
                }
            }

            val body = if (contentLength > 0) {
                val buf = ByteArray(contentLength)
                var readTotal = 0
                while (readTotal < contentLength) {
                    val r = input.read(buf, readTotal, contentLength - readTotal)
                    if (r <= 0) break
                    readTotal += r
                }
                String(buf, 0, readTotal, Charsets.UTF_8)
            } else ""

            if (method == "OPTIONS") {
                writeJson(socket, 200, JSONObject().put("ok", true))
                return
            }

            if (method == "GET" && path == "/ping") {
                val res = JSONObject()
                    .put("ok", true)
                    .put("mode", "adb")
                    .put("adb_ready", true)
                    .put("devices", JSONArray().put("Android Accessibility"))
                writeJson(socket, 200, res)
                return
            }

            if (method == "GET" && path == "/phone/apps") {
                val pm = packageManager
                val mainIntent = Intent(Intent.ACTION_MAIN, null).apply {
                    addCategory(Intent.CATEGORY_LAUNCHER)
                }
                val resolved = pm.queryIntentActivities(mainIntent, 0)
                val apps = JSONArray()
                val seen = HashSet<String>()
                for (ri in resolved) {
                    val pkg = ri.activityInfo?.packageName ?: continue
                    if (seen.add(pkg)) {
                        val label = ri.loadLabel(pm)?.toString()?.trim() ?: pkg
                        apps.put(JSONObject().put("name", label).put("package", pkg))
                    }
                }
                writeJson(socket, 200, JSONObject().put("ok", true).put("apps", apps))
                return
            }

            if (method == "GET" && path == "/phone/pending_command") {
                val nextCmd = pendingCommands.poll() ?: ""
                val wasStopped = stopRequested
                stopRequested = false
                writeJson(
                    socket,
                    200,
                    JSONObject().put("ok", true).put("command", nextCmd).put("stopped", wasStopped)
                )
                return
            }

            if (method == "POST" && path == "/phone/config") {
                val payload = try { JSONObject(body.ifBlank { "{}" }) } catch (_: Exception) { JSONObject() }
                val arr = payload.optJSONArray("openrouter_keys")
                val list = mutableListOf<String>()
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val k = arr.optString(i, "").trim()
                        if (k.isNotEmpty()) list.add(k)
                    }
                }
                val fKey = payload.optString("friendli_key", "").trim()
                val gKey = payload.optString("gemini_key", "").trim()
                saveKeys(list, fKey, gKey)
                writeJson(socket, 200, JSONObject().put("ok", true))
                return
            }

            if (method == "POST" && path == "/phone/run_goal") {
                val payload = try { JSONObject(body.ifBlank { "{}" }) } catch (_: Exception) { JSONObject() }
                val goal = payload.optString("goal", "").trim()
                if (goal.isNotEmpty()) {
                    runNativeAiAgentAsync(goal)
                    writeJson(socket, 200, JSONObject().put("ok", true).put("message", "Đã chạy tác vụ nền"))
                } else {
                    writeJson(socket, 400, JSONObject().put("ok", false).put("error", "Thiếu goal"))
                }
                return
            }

            if (method == "GET" && path == "/phone/observe") {
                val obs = observeUi()
                writeJson(socket, 200, obs)
                return
            }

            if (method == "POST" && (path == "/phone/action" || path == "/exec")) {
                val payload = try { JSONObject(body.ifBlank { "{}" }) } catch (_: Exception) { JSONObject() }
                val (ok, msg) = executeAction(payload)
                writeJson(socket, if (ok) 200 else 400, JSONObject().put("ok", ok).put("message", msg))
                return
            }

            writeJson(socket, 404, JSONObject().put("ok", false).put("error", "Not found"))
        } catch (_: Exception) {
        } finally {
            try { socket.close() } catch (_: Exception) {}
        }
    }

    private fun writeJson(socket: Socket, code: Int, json: JSONObject) {
        val bytes = json.toString().toByteArray(Charsets.UTF_8)
        val statusText = if (code == 200) "OK" else "Error"
        val headers = buildString {
            append("HTTP/1.1 $code $statusText\r\n")
            append("Content-Type: application/json; charset=utf-8\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n")
            append("Access-Control-Allow-Headers: Content-Type\r\n")
            append("Content-Length: ${bytes.size}\r\n")
            append("Connection: close\r\n\r\n")
        }
        val out = socket.getOutputStream()
        out.write(headers.toByteArray(Charsets.UTF_8))
        out.write(bytes)
        out.flush()
    }

    private fun observeUi(): JSONObject {
        val elements = JSONArray()
        var currentPkg = ""
        val activeRoot = rootInActiveWindow
        if (activeRoot != null) {
            currentPkg = activeRoot.packageName?.toString() ?: ""
            if (currentPkg != packageName) {
                collectNodes(activeRoot, elements, 90)
            }
        }
        if (elements.length() < 15) {
            try {
                for (w in windows) {
                    val r = w.root ?: continue
                    val wp = r.packageName?.toString() ?: ""
                    if (wp == packageName) continue
                    if (currentPkg.isEmpty()) currentPkg = wp
                    collectNodes(r, elements, 90)
                    if (elements.length() >= 90) break
                }
            } catch (_: Exception) {}
        }
        return JSONObject()
            .put("ok", true)
            .put("current_package", currentPkg)
            .put("elements", elements)
    }

    private fun collectNodes(node: AccessibilityNodeInfo?, out: JSONArray, limit: Int) {
        if (node == null || out.length() >= limit) return
        if (node.packageName?.toString() == packageName) return
        val text = node.text?.toString()?.trim() ?: ""
        val desc = node.contentDescription?.toString()?.trim() ?: ""
        val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) node.hintText?.toString()?.trim() ?: "" else ""
        val resId = node.viewIdResourceName?.substringAfterLast(":id/")?.trim() ?: ""
        val clickable = node.isClickable
        val editable = node.isEditable
        val scrollable = node.isScrollable
        if (text.isNotEmpty() || desc.isNotEmpty() || hint.isNotEmpty() || clickable || editable) {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            if (rect.width() > 2 && rect.height() > 2) {
                val obj = JSONObject()
                    .put("text", text)
                    .put("desc", desc)
                    .put("hint", hint)
                    .put("id", resId)
                    .put("class", node.className?.toString()?.substringAfterLast(".") ?: "")
                    .put("clickable", clickable)
                    .put("editable", editable)
                    .put("focused", node.isFocused || node.isAccessibilityFocused)
                    .put("scrollable", scrollable)
                    .put("x", rect.centerX())
                    .put("y", rect.centerY())
                out.put(obj)
            }
        }
        for (i in 0 until node.childCount) {
            if (out.length() >= limit) break
            collectNodes(node.getChild(i), out, limit)
        }
    }

    private fun findFirstEditableNode(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.packageName?.toString() == packageName) return null
        if (node.isEditable) return node
        for (i in 0 until node.childCount) {
            val found = findFirstEditableNode(node.getChild(i))
            if (found != null) return found
        }
        return null
    }

    private fun executeAction(payload: JSONObject): Pair<Boolean, String> {
        val act = payload.optString("action", "").lowercase().trim()
        val rawCmd = payload.optString("command", "").trim()

        if (act.isEmpty() && rawCmd.isNotEmpty()) {
            return executeVoiceCommand(rawCmd)
        }

        return when (act) {
            "overlay_status" -> {
                val msg = payload.optString("text", "Con trỏ AI sẵn sàng")
                updateOverlayStatus(msg)
                true to msg
            }
            "overlay_show" -> {
                overlayActivated = true
                mainHandler.post {
                    if (floatingBarView == null || cursorView == null) initOverlays()
                    collapseBar(false)
                }
                true to "Đã bật con trỏ AI"
            }
            "overlay_hide" -> {
                if (overlayActivated) {
                    mainHandler.post { collapseBar(true) }
                }
                true to "Đã thu gọn thanh nổi"
            }
            "overlay_off" -> {
                cancelActiveRun()
                overlayActivated = false
                mainHandler.post { removeOverlays() }
                true to "Đã tắt con trỏ AI"
            }
            "tap" -> {
                val x = payload.optInt("x", 0).toFloat()
                val y = payload.optInt("y", 0).toFloat()
                moveCursorSmooth(x, y, true)
                updateOverlayStatus("Chạm (${x.toInt()}, ${y.toInt()})")
                setBarTouchPassThrough(true)
                Thread.sleep(240L)
                gestureSwipe(x, y, x, y, 80L)
                Thread.sleep(100L)
                setBarTouchPassThrough(false)
                true to "Đã chạm ($x, $y)"
            }
            "long_press" -> {
                val x = payload.optInt("x", 0).toFloat()
                val y = payload.optInt("y", 0).toFloat()
                val dur = payload.optLong("duration", 700L).coerceIn(200L, 3000L)
                moveCursorSmooth(x, y, true)
                updateOverlayStatus("Nhấn giữ (${x.toInt()}, ${y.toInt()})")
                setBarTouchPassThrough(true)
                Thread.sleep(240L)
                gestureSwipe(x, y, x, y, dur)
                Thread.sleep(100L)
                setBarTouchPassThrough(false)
                true to "Đã nhấn giữ ($x, $y)"
            }
            "swipe" -> {
                val x1 = payload.optInt("x1", 500).toFloat()
                val y1 = payload.optInt("y1", 1500).toFloat()
                val x2 = payload.optInt("x2", 500).toFloat()
                val y2 = payload.optInt("y2", 500).toFloat()
                val dur = payload.optLong("duration", 300L).coerceIn(100L, 2000L)
                moveCursorSmooth(x1, y1, false)
                updateOverlayStatus("Đang vuốt màn hình...")
                setBarTouchPassThrough(true)
                Thread.sleep(160L)
                moveCursorSmooth(x2, y2, false)
                gestureSwipe(x1, y1, x2, y2, dur)
                Thread.sleep(120L)
                setBarTouchPassThrough(false)
                true to "Đã vuốt"
            }
            "type" -> {
                val txt = payload.optString("text", "")
                val tx = payload.optInt("x", -1)
                val ty = payload.optInt("y", -1)
                val pressEnter = payload.optBoolean("enter", false)
                updateOverlayStatus("Đang nhập: ${txt.take(20)}")
                if (tx > 0 && ty > 0) {
                    moveCursorSmooth(tx.toFloat(), ty.toFloat(), true)
                    setBarTouchPassThrough(true)
                    Thread.sleep(180L)
                    gestureSwipe(tx.toFloat(), ty.toFloat(), tx.toFloat(), ty.toFloat(), 70L)
                    setBarTouchPassThrough(false)
                    Thread.sleep(350L)
                }
                val root = rootInActiveWindow
                var target = root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                if (target == null || !target.isEditable) {
                    target = findFirstEditableNode(root)
                    if (target != null) {
                        target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                        target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                        Thread.sleep(250L)
                    }
                }
                if (target != null && target.isEditable) {
                    val args = Bundle().apply {
                        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, txt)
                    }
                    target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                    if (pressEnter && Build.VERSION.SDK_INT >= 30) {
                        Thread.sleep(200L)
                        target.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                    }
                    true to "Đã nhập chữ"
                } else {
                    false to "Không tìm thấy ô nhập liệu đang focus"
                }
            }
            "key" -> {
                val k = payload.optString("key", "").lowercase().trim()
                when (k) {
                    "back" -> {
                        updateOverlayStatus("Quay lại")
                        performGlobalAction(GLOBAL_ACTION_BACK)
                    }
                    "home" -> {
                        updateOverlayStatus("Về màn hình chính")
                        performGlobalAction(GLOBAL_ACTION_HOME)
                    }
                    "recents" -> {
                        updateOverlayStatus("Đa nhiệm")
                        performGlobalAction(GLOBAL_ACTION_RECENTS)
                    }
                    "notifications" -> {
                        updateOverlayStatus("Mở thông báo")
                        performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
                    }
                    "quick_settings" -> {
                        updateOverlayStatus("Mở cài đặt nhanh")
                        performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)
                    }
                    "enter" -> {
                        val focused = rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                        if (focused != null) {
                            if (Build.VERSION.SDK_INT >= 30) {
                                focused.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                            } else {
                                focused.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                            }
                        }
                    }
                }
                true to "Đã bấm phím $k"
            }
            "open_app" -> {
                val app = payload.optString("app", payload.optString("package", ""))
                openAppByName(app)
            }
            "write_code" -> {
                val codeDesc = payload.optString("prompt", payload.optString("text", "")).trim()
                val dm = resources.displayMetrics
                val edX = payload.optInt("x", (dm.widthPixels * 0.45f).roundToInt()).toFloat()
                val edY = payload.optInt("y", (dm.heightPixels * 0.35f).roundToInt()).toFloat()
                if (codeDesc.isEmpty()) return false to "Thiếu mô tả code"

                updateOverlayStatus("Đang viết code...")
                val codePrompt = "Hãy viết 1 đoạn code hoàn chỉnh, chạy được ngay (không giải thích dài dòng) cho yêu cầu sau:\n$codeDesc"
                val reply = callNativeAgentLlm(codePrompt, 3500, "Bạn là lập trình viên chuyên nghiệp. Chỉ trả về code hoàn chỉnh.", false, null)
                if (reply.isNullOrBlank()) return false to "Lỗi AI khi tạo code"
                val cleanCode = reply.replace(Regex("""^```[a-zA-Z]*\n?|```$""", RegexOption.MULTILINE), "").trim()

                mainHandler.post {
                    try {
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(ClipData.newPlainText("organ_code", cleanCode))
                    } catch (_: Exception) {}
                }
                Thread.sleep(200L)

                moveCursorSmooth(edX, edY, true)
                setBarTouchPassThrough(true)
                Thread.sleep(220L)
                gestureSwipe(edX, edY, edX, edY, 70L)
                Thread.sleep(320L)
                gestureSwipe(edX, edY, edX, edY, 700L)
                setBarTouchPassThrough(false)
                Thread.sleep(450L)

                var pasted = false
                val obs = observeUi()
                val elems = obs.optJSONArray("elements") ?: JSONArray()
                for (i in 0 until elems.length()) {
                    val el = elems.optJSONObject(i) ?: continue
                    val t = el.optString("text", "").trim().lowercase()
                    val d = el.optString("desc", "").trim().lowercase()
                    if (t == "dán" || t == "paste" || d == "dán" || d == "paste") {
                        val px = el.optInt("x", 0).toFloat()
                        val py = el.optInt("y", 0).toFloat()
                        if (px > 0f && py > 0f) {
                            moveCursorSmooth(px, py, true)
                            setBarTouchPassThrough(true)
                            Thread.sleep(200L)
                            gestureSwipe(px, py, px, py, 70L)
                            setBarTouchPassThrough(false)
                            pasted = true
                            break
                        }
                    }
                }
                if (pasted) {
                    true to "Đã viết & dán code vào bảng"
                } else {
                    true to "Đã chép code vào Clipboard (cần chạm Dán)"
                }
            }
            "wait" -> {
                val ms = payload.optLong("ms", 1000L).coerceIn(100L, 8000L)
                Thread.sleep(ms)
                true to "Đã chờ ${ms}ms"
            }
            else -> false to "Hành động không hỗ trợ: $act"
        }
    }

    private fun executeVoiceCommand(cmd: String): Pair<Boolean, String> {
        val low = cmd.lowercase().trim()
        val dm = resources.displayMetrics
        val cx = dm.widthPixels * 0.5f
        val yTop = dm.heightPixels * 0.28f
        val yBot = dm.heightPixels * 0.74f
        if (Regex("""(thoát|đóng)\s*(chrome|trình\s*duyệt)?|về\s*màn\s*hình\s*chính|trang\s*chủ|\bhome\b|ホーム|主页""").containsMatchIn(low)) {
            updateOverlayStatus("Về màn hình chính")
            performGlobalAction(GLOBAL_ACTION_HOME)
            return true to "Đã về màn hình chính"
        }
        if (Regex("""đa\s*nhiệm|\brecents?\b|gần\s*đây|任务""").containsMatchIn(low)) {
            updateOverlayStatus("Mở đa nhiệm")
            performGlobalAction(GLOBAL_ACTION_RECENTS)
            return true to "Đã mở đa nhiệm"
        }
        if (Regex("""quay\s*lại|trở\s*lại|\bback\b|返回|戻る""").containsMatchIn(low)) {
            updateOverlayStatus("Quay lại")
            performGlobalAction(GLOBAL_ACTION_BACK)
            return true to "Đã quay lại"
        }
        if (Regex("""vuốt\s*xuống|lướt\s*xuống|cuộn\s*xuống|scroll\s*down|向下|下へ""").containsMatchIn(low)) {
            moveCursorSmooth(cx, yBot, false, "Lướt xuống")
            mainHandler.post { cursorView?.triggerSwipeTrail(0f, -1f) }
            gestureSwipe(cx, yBot, cx, yTop, 280L)
            return true to "Đã lướt xuống"
        }
        if (Regex("""vuốt\s*lên|lướt\s*lên|cuộn\s*lên|scroll\s*up|向上|上へ""").containsMatchIn(low)) {
            moveCursorSmooth(cx, yTop, false, "Lướt lên")
            mainHandler.post { cursorView?.triggerSwipeTrail(0f, 1f) }
            gestureSwipe(cx, yTop, cx, yBot, 280L)
            return true to "Đã lướt lên"
        }
        val appName = low
            .replace(Regex("""^(?:mở|vào|chạy|open|launch)\s+(?:(?:app|ứng\s*dụng)\s+)?"""), "")
            .replace(Regex("""\s+(?:cho\s*tôi|giúp\s*tôi|giùm\s*tôi|đi|nhé|nào)$"""), "")
            .trim()
        return openAppByName(appName)
    }

    private fun gestureSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long) {
        val path = Path().apply {
            moveTo(x1.coerceAtLeast(1f), y1.coerceAtLeast(1f))
            lineTo(x2.coerceAtLeast(1f), y2.coerceAtLeast(1f))
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, durationMs))
            .build()
        dispatchGesture(gesture, null, null)
    }

    private fun openAppByName(name: String): Pair<Boolean, String> {
        val low = name.lowercase().trim()
        val pm = packageManager
        val pkg = if (low.contains(".") && !low.contains(" ")) {
            low
        } else {
            appMap.entries.firstOrNull { low.contains(it.key) }?.value
                ?: pm.getInstalledApplications(PackageManager.GET_META_DATA)
                    .firstOrNull {
                        val label = pm.getApplicationLabel(it).toString().lowercase()
                        label.contains(low) || it.packageName.lowercase().contains(low)
                    }?.packageName
        } ?: return false to "Không tìm thấy app: $name"

        val launch = pm.getLaunchIntentForPackage(pkg)
            ?: return false to "Không mở được app: $pkg"
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        updateOverlayStatus("Đang mở $name...")
        startActivity(launch)
        return true to "Đã mở $pkg"
    }

    private class CursorOverlayView(context: Context) : View(context) {
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#18181B")
            style = Paint.Style.STROKE
            strokeWidth = 4f
            strokeJoin = Paint.Join.ROUND
        }
        private val ripplePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#7C8CFF")
            style = Paint.Style.STROKE
            strokeWidth = 4f
        }
        private val trailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            strokeWidth = 8f
            strokeCap = Paint.Cap.ROUND
            style = Paint.Style.STROKE
        }
        private val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#CC18181B")
            style = Paint.Style.FILL
        }
        private val badgeBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#88FB923C")
            style = Paint.Style.STROKE
            strokeWidth = 2f
        }
        private val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 11f * resources.displayMetrics.density
        }
        private val arrowPath = Path()
        private var rippleProgress = -1f
        private var arrowScale = 1f
        private var trailProgress = -1f
        private var trailDirX = 0f
        private var trailDirY = 0f
        private var badgeLabel = ""
        private var badgeAlpha = 0f
        private val hideBadgeRunnable = Runnable {
            ValueAnimator.ofFloat(badgeAlpha, 0f).apply {
                duration = 240L
                addUpdateListener {
                    badgeAlpha = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        fun showBadge(text: String) {
            badgeLabel = text.take(18)
            removeCallbacks(hideBadgeRunnable)
            ValueAnimator.ofFloat(badgeAlpha, 1f).apply {
                duration = 160L
                addUpdateListener {
                    badgeAlpha = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
            postDelayed(hideBadgeRunnable, 1200L)
        }

        fun triggerSwipeTrail(dx: Float, dy: Float) {
            trailDirX = dx
            trailDirY = dy
            ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 320L
                addUpdateListener {
                    trailProgress = it.animatedFraction
                    invalidate()
                }
                start()
            }
        }

        fun triggerRipple() {
            ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 340L
                addUpdateListener {
                    rippleProgress = it.animatedFraction
                    arrowScale = when {
                        rippleProgress < 0.25f -> 1f - 0.15f * (rippleProgress / 0.25f)
                        rippleProgress < 0.55f -> 0.85f + 0.15f * ((rippleProgress - 0.25f) / 0.30f)
                        else -> 1f
                    }
                    invalidate()
                }
                start()
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val d = resources.displayMetrics.density
            if (trailProgress in 0f..0.99f) {
                val tx = 10f * d - trailDirX * 26f * d * (1f - trailProgress)
                val ty = 12f * d - trailDirY * 26f * d * (1f - trailProgress)
                val alpha = ((1f - trailProgress) * 180).toInt().coerceIn(0, 255)
                trailPaint.shader = LinearGradient(
                    10f * d, 12f * d, tx, ty,
                    Color.argb(alpha, 251, 146, 60),
                    Color.TRANSPARENT,
                    Shader.TileMode.CLAMP
                )
                canvas.drawLine(10f * d, 12f * d, tx, ty, trailPaint)
            }
            if (rippleProgress in 0f..0.99f) {
                ripplePaint.alpha = ((1f - rippleProgress) * 220).toInt().coerceIn(0, 255)
                canvas.drawCircle(8f * d, 8f * d, (6f + 16f * rippleProgress) * d, ripplePaint)
            }
            canvas.save()
            canvas.scale(arrowScale, arrowScale, 8f * d, 8f * d)
            arrowPath.reset()
            arrowPath.moveTo(4f * d, 3f * d)
            arrowPath.lineTo(4f * d, 21f * d)
            arrowPath.lineTo(9.5f * d, 16.5f * d)
            arrowPath.lineTo(13.5f * d, 24f * d)
            arrowPath.lineTo(16.5f * d, 22.5f * d)
            arrowPath.lineTo(12.5f * d, 15f * d)
            arrowPath.lineTo(19f * d, 14.5f * d)
            arrowPath.close()
            canvas.drawPath(arrowPath, fillPaint)
            canvas.drawPath(arrowPath, strokePaint)
            canvas.restore()

            if (badgeAlpha > 0.02f && badgeLabel.isNotBlank()) {
                val tw = badgeTextPaint.measureText(badgeLabel)
                val bx = 24f * d
                val by = 16f * d
                val padX = 8f * d
                val bh = 22f * d
                badgeBgPaint.alpha = (badgeAlpha * 215).toInt().coerceIn(0, 255)
                badgeBorderPaint.alpha = (badgeAlpha * 145).toInt().coerceIn(0, 255)
                badgeTextPaint.alpha = (badgeAlpha * 255).toInt().coerceIn(0, 255)
                val rect = android.graphics.RectF(bx, by, bx + tw + padX * 2f, by + bh)
                canvas.drawRoundRect(rect, 11f * d, 11f * d, badgeBgPaint)
                canvas.drawRoundRect(rect, 11f * d, 11f * d, badgeBorderPaint)
                canvas.drawText(badgeLabel, bx + padX, by + 15f * d, badgeTextPaint)
            }
        }
    }
}
