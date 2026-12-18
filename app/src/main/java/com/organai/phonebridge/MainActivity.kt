package com.organai.phonebridge

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.ComponentName
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var permBanner: LinearLayout
    private var fileUploadCallback: ValueCallback<Array<Uri>>? = null
    private var bannerDismissed = false

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val cb = fileUploadCallback
        fileUploadCallback = null
        if (cb == null) return@registerForActivityResult
        if (result.resultCode == RESULT_OK && result.data != null) {
            val data = result.data!!
            val uris = mutableListOf<Uri>()
            val clipData = data.clipData
            if (clipData != null && clipData.itemCount > 0) {
                for (i in 0 until clipData.itemCount) {
                    clipData.getItemAt(i).uri?.let { uris.add(it) }
                }
            } else {
                data.data?.let { uris.add(it) }
            }
            cb.onReceiveValue(if (uris.isNotEmpty()) uris.toTypedArray() else null)
        } else {
            cb.onReceiveValue(null)
        }
    }

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* handled lazily when WebView requests mic */ }

    @SuppressLint("SetJavaScriptEnabled", "AddJavascriptInterface")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.statusBarColor = Color.parseColor("#141414")
        window.navigationBarColor = Color.parseColor("#141414")

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#141414"))
        }

        val contentColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        // Slim banner only shown when Accessibility Service isn't turned on yet
        permBanner = buildPermissionBanner()
        contentColumn.addView(
            permBanner,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )

        webView = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#141414"))
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                allowFileAccess = true
                allowContentAccess = true
                @Suppress("DEPRECATION")
                allowFileAccessFromFileURLs = true
                @Suppress("DEPRECATION")
                allowUniversalAccessFromFileURLs = true
                mediaPlaybackRequiresUserGesture = false
                mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                useWideViewPort = true
                loadWithOverviewMode = true
                setSupportZoom(false)
                builtInZoomControls = false
                displayZoomControls = false
                cacheMode = WebSettings.LOAD_DEFAULT
            }

            addJavascriptInterface(OrganBridgeJs(), "OrganAndroid")

            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?
                ): Boolean {
                    val uri = request?.url ?: return false
                    val scheme = uri.scheme?.lowercase() ?: return false
                    if (scheme == "file" || scheme == "about" || scheme == "data" || scheme == "blob") {
                        return false
                    }
                    val host = uri.host?.lowercase() ?: ""
                    if (host == "127.0.0.1" || host == "localhost") {
                        return false
                    }
                    return try {
                        startActivity(Intent(Intent.ACTION_VIEW, uri))
                        true
                    } catch (e: Exception) {
                        false
                    }
                }
            }

            webChromeClient = object : WebChromeClient() {
                override fun onPermissionRequest(request: PermissionRequest?) {
                    request ?: return
                    runOnUiThread {
                        val wantsAudio = request.resources.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE)
                        if (wantsAudio && ContextCompat.checkSelfPermission(
                                this@MainActivity,
                                Manifest.permission.RECORD_AUDIO
                            ) != PackageManager.PERMISSION_GRANTED
                        ) {
                            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                        }
                        request.grant(request.resources)
                    }
                }

                override fun onShowFileChooser(
                    webView: WebView?,
                    filePathCallback: ValueCallback<Array<Uri>>?,
                    fileChooserParams: FileChooserParams?
                ): Boolean {
                    fileUploadCallback?.onReceiveValue(null)
                    fileUploadCallback = filePathCallback
                    return try {
                        val intent = fileChooserParams?.createIntent()
                            ?: Intent(Intent.ACTION_GET_CONTENT).apply {
                                addCategory(Intent.CATEGORY_OPENABLE)
                                type = "*/*"
                            }
                        fileChooserLauncher.launch(intent)
                        true
                    } catch (e: Exception) {
                        fileUploadCallback = null
                        false
                    }
                }
            }
        }

        contentColumn.addView(
            webView,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        )

        root.addView(
            contentColumn,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        setContentView(root)

        if (savedInstanceState == null) {
            webView.loadUrl("file:///android_asset/index.html")
        } else {
            webView.restoreState(savedInstanceState)
        }
    }

    private fun isAccessibilityServiceEnabled(): Boolean {
        if (OrganAccessibilityService.instance != null) return true
        return try {
            val enabled = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
            val expected = ComponentName(this, OrganAccessibilityService::class.java)
            enabled.split(':').any { entry ->
                entry.equals(expected.flattenToString(), ignoreCase = true) ||
                    entry.equals(expected.flattenToShortString(), ignoreCase = true)
            }
        } catch (_: Exception) { false }
    }

    private fun buildPermissionBanner(): LinearLayout {
        val density = resources.displayMetrics.density
        fun dp(v: Float) = (v * density).toInt()
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16f), dp(13f), dp(16f), dp(13f))
            background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(Color.parseColor("#182A4A"), Color.parseColor("#211B3F"))).apply {
                cornerRadius = dp(18f).toFloat()
                setStroke(dp(1f), Color.parseColor("#4B6BCE"))
            }
            val header = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            val icon = TextView(this@MainActivity).apply {
                text = "✦"; textSize = 20f; gravity = Gravity.CENTER; setTextColor(Color.WHITE)
                background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.parseColor("#5141A8")) }
            }
            header.addView(icon, LinearLayout.LayoutParams(dp(38f), dp(38f)).apply { marginEnd = dp(11f) })
            val titleColumn = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val title = TextView(this@MainActivity).apply {
                text = "Bật quyền điều khiển thiết bị"; textSize = 14f; setTextColor(Color.WHITE)
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            }
            val subtitle = TextView(this@MainActivity).apply {
                text = "Cần quyền Trợ năng để Agent chạm, nhập và đọc màn hình."
                textSize = 11.5f; setTextColor(Color.parseColor("#C4CBE4")); setPadding(0, dp(3f), 0, 0)
            }
            titleColumn.addView(title); titleColumn.addView(subtitle); header.addView(titleColumn); addView(header)
            val enableBtn = TextView(this@MainActivity).apply {
                text = "MỞ CÀI ĐẶT TRỢ NĂNG  →"; textSize = 12f
                setTypeface(typeface, android.graphics.Typeface.BOLD); gravity = Gravity.CENTER
                setTextColor(Color.WHITE); setPadding(dp(14f), dp(11f), dp(14f), dp(11f))
                background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                    intArrayOf(Color.parseColor("#536DFE"), Color.parseColor("#8B5CF6"))).apply { cornerRadius = dp(12f).toFloat() }
                setOnClickListener { bannerDismissed = false; startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
            }
            addView(enableBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12f) })
            val note = TextView(this@MainActivity).apply {
                text = "Trong danh sách dịch vụ, chọn “Organ AI Phone Control” rồi bật công tắc. Sau đó quay lại Organ."
                textSize = 10.5f; setTextColor(Color.parseColor("#AEB9D8")); setPadding(dp(2f), dp(8f), dp(2f), 0)
            }
            addView(note)
        }
    }

    private fun hideSystemNavBar() {
        try {
            WindowCompat.setDecorFitsSystemWindows(window, true)
            val controller = WindowInsetsControllerCompat(window, window.decorView)
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.navigationBars())
        } catch (_: Exception) {}
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemNavBar()
    }

    override fun onResume() {
        super.onResume()
        hideSystemNavBar()
        val activeNow = isAccessibilityServiceEnabled()
        permBanner.visibility = if (!activeNow && !bannerDismissed) View.VISIBLE else View.GONE
        permBanner.postDelayed({
            if (!isFinishing) {
                val activeLater = isAccessibilityServiceEnabled()
                permBanner.visibility = if (!activeLater && !bannerDismissed) View.VISIBLE else View.GONE
            }
        }, 650L)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        webView.saveState(outState)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (this::webView.isInitialized && webView.canGoBack()) {
            webView.goBack()
        } else {
            moveTaskToBack(true)
        }
    }

    inner class OrganBridgeJs {
        @JavascriptInterface
        fun isNativeApp(): Boolean = true

        @JavascriptInterface
        fun isAccessibilityEnabled(): Boolean = isAccessibilityServiceEnabled()

        @JavascriptInterface
        fun openAccessibilitySettings() {
            runOnUiThread {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        }

        @JavascriptInterface
        fun showOverlay(): Boolean {
            val svc = OrganAccessibilityService.instance ?: return false
            svc.showOverlayFromApp()
            return true
        }

        @JavascriptInterface
        fun hideOverlay(): Boolean {
            val svc = OrganAccessibilityService.instance ?: return false
            svc.hideOverlayToOrbFromApp()
            return true
        }

        @JavascriptInterface
        fun offOverlay(): Boolean {
            val svc = OrganAccessibilityService.instance ?: return false
            svc.offOverlayFromApp()
            return true
        }

        @JavascriptInterface
        fun runGoal(goal: String): Boolean {
            val svc = OrganAccessibilityService.instance ?: return false
            svc.runGoalFromApp(goal)
            return true
        }

        @JavascriptInterface
        fun stopAgent(): Boolean {
            val svc = OrganAccessibilityService.instance ?: return false
            svc.stopFromApp()
            return true
        }
    }
}
