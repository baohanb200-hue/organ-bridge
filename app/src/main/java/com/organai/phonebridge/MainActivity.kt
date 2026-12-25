package com.organai.phonebridge

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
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
import com.google.android.gms.auth.api.signin.GoogleSignIn
import com.google.android.gms.auth.api.signin.GoogleSignInOptions
import com.google.android.gms.common.api.ApiException
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var organTts: OrganTtsBridge? = null
    private lateinit var permBanner: LinearLayout
    private var fileUploadCallback: ValueCallback<Array<Uri>>? = null
    private var bannerDismissed = false

    
    private fun getAppSha1(): String {
        return try {
            val sigBytes = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                val info = packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
                info.signingInfo?.apkContentsSigners?.firstOrNull()?.toByteArray()
            } else {
                @Suppress("DEPRECATION")
                val info = packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNATURES)
                @Suppress("DEPRECATION")
                info.signatures?.firstOrNull()?.toByteArray()
            } ?: return "unknown"
            val md = java.security.MessageDigest.getInstance("SHA-1")
            md.digest(sigBytes).joinToString(":") { "%02X".format(it) }
        } catch (e: Exception) {
            "err:${e.message}"
        }
    }

    private val googleSignInLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        try {
            val task = GoogleSignIn.getSignedInAccountFromIntent(result.data)
            val acct = task.getResult(ApiException::class.java)
            val payload = JSONObject().apply {
                put("name", acct.displayName ?: acct.email?.substringBefore("@") ?: "Google User")
                put("email", acct.email ?: "")
                put("photo", acct.photoUrl?.toString() ?: "")
            }.toString()
            webView.post {
                webView.evaluateJavascript("window.onOrganGoogleSignIn && window.onOrganGoogleSignIn($payload);", null)
            }
        } catch (e: ApiException) {
            val extra = if (e.statusCode == 10) "\nPackage: $packageName\nSHA-1: ${getAppSha1()}" else ""
            val errMsg = JSONObject.quote("Mã lỗi Google Sign-In: ${e.statusCode}$extra")
            webView.post {
                webView.evaluateJavascript("window.onOrganGoogleSignInError && window.onOrganGoogleSignInError($errMsg);", null)
            }
        } catch (e: Exception) {
            val errMsg = JSONObject.quote(e.message ?: "Đã huỷ đăng nhập Google")
            webView.post {
                webView.evaluateJavascript("window.onOrganGoogleSignInError && window.onOrganGoogleSignInError($errMsg);", null)
            }
        }
    }
    private var pendingPermissionRequest: PermissionRequest? = null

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

    private val mediaPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        val req = pendingPermissionRequest
        pendingPermissionRequest = null
        req ?: return@registerForActivityResult
        val granted = req.resources.filter { res ->
            when (res) {
                PermissionRequest.RESOURCE_VIDEO_CAPTURE ->
                    ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
                PermissionRequest.RESOURCE_AUDIO_CAPTURE ->
                    ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                else -> true
            }
        }
        if (granted.isNotEmpty()) req.grant(granted.toTypedArray()) else req.deny()
    }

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
        permBanner = buildPermissionBanner().apply { visibility = View.GONE }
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
            organTts = OrganTtsBridge(this@MainActivity, this)
            addJavascriptInterface(organTts!!, "OrganNativeTTS")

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
                        val missing = mutableListOf<String>()
                        if (request.resources.contains(PermissionRequest.RESOURCE_VIDEO_CAPTURE) &&
                            ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                            missing.add(Manifest.permission.CAMERA)
                        }
                        if (request.resources.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE) &&
                            ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                            missing.add(Manifest.permission.RECORD_AUDIO)
                        }
                        if (missing.isNotEmpty()) {
                            pendingPermissionRequest?.deny()
                            pendingPermissionRequest = request
                            mediaPermissionLauncher.launch(missing.toTypedArray())
                        } else {
                            request.grant(request.resources)
                        }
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
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 2026)
            }
        }
        OrganKeepAliveService.start(this)

        if (savedInstanceState == null) {
            webView.loadUrl("file:///android_asset/index.html")
        } else {
            webView.restoreState(savedInstanceState)
        }
    }

    private fun buildPermissionBanner(): LinearLayout {
        val density = resources.displayMetrics.density
        fun dp(v: Float) = (v * density).toInt()

        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12f), dp(8f), dp(10f), dp(8f))
            setBackgroundColor(Color.parseColor("#2A1D12"))

            val label = TextView(this@MainActivity).apply {
                text = "Chưa bật quyền điều khiển điện thoại (Trợ năng)"
                textSize = 12f
                setTextColor(Color.parseColor("#FDE68A"))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }

            val enableBtn = TextView(this@MainActivity).apply {
                text = "Bật ngay"
                textSize = 11.5f
                setTextColor(Color.parseColor("#111318"))
                setPadding(dp(10f), dp(5f), dp(10f), dp(5f))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#F59E0B"))
                    cornerRadius = dp(12f).toFloat()
                }
                setOnClickListener {
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                }
            }

            val closeBtn = TextView(this@MainActivity).apply {
                text = "✕"
                textSize = 13f
                setTextColor(Color.parseColor("#A1A1AA"))
                setPadding(dp(10f), dp(4f), dp(4f), dp(4f))
                setOnClickListener {
                    bannerDismissed = true
                    visibility = View.GONE
                }
            }

            addView(label)
            addView(enableBtn)
            addView(closeBtn)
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
        val active = OrganAccessibilityService.instance != null
        permBanner.visibility = View.GONE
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
        fun signInWithGoogle() {
            runOnUiThread {
                val gso = GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN)
                    .requestEmail()
                    .build()
                val client = GoogleSignIn.getClient(this@MainActivity, gso)
                client.signOut().addOnCompleteListener {
                    googleSignInLauncher.launch(client.signInIntent)
                }
            }
        }

        @JavascriptInterface
        fun signOutGoogle() {
            runOnUiThread {
                val gso = GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN)
                    .requestEmail()
                    .build()
                GoogleSignIn.getClient(this@MainActivity, gso).signOut()
            }
        }

        @JavascriptInterface
        fun isAccessibilityEnabled(): Boolean = OrganAccessibilityService.instance != null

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

    override fun onDestroy() {
        organTts?.shutdown()
        super.onDestroy()
    }
}
