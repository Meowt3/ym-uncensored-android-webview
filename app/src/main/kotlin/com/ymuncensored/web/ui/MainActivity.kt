package com.ymuncensored.web.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.ymuncensored.core.CatalogAllowlist
import com.ymuncensored.web.WebUiState
import com.ymuncensored.web.YmWebApp
import com.ymuncensored.web.media.WebPlaybackService
import com.ymuncensored.web.web.ExtensionInjector
import com.ymuncensored.web.web.YmNativeBridge
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.util.Locale

class MainActivity : ComponentActivity() {

    private var webView: WebView? = null
    private lateinit var nativeBridge: YmNativeBridge
    private val showSettingsSheet = mutableStateOf(false)
    private val pageLoading = mutableStateOf(true)
    private val loadProgress = mutableIntStateOf(0)
    private val pageError = mutableStateOf<String?>(null)
    private var pendingOpenRestored = false

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {}

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        WebPlaybackService.start(this)
        nativeBridge = YmNativeBridge(
            webViewProvider = { webView },
            onOpenSettings = { showSettingsSheet.value = true },
        )
        WebPlaybackService.commandListener = { cmd, arg ->
            nativeBridge.sendMediaCommand(cmd, arg)
        }

        handleShortcutIntent(intent)

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (showSettingsSheet.value) {
                        showSettingsSheet.value = false
                    } else if (webView?.canGoBack() == true) {
                        webView?.goBack()
                    } else {
                        moveTaskToBack(true)
                    }
                }
            },
        )

        val docStartScript = ExtensionInjector.buildDocumentStartScript(this)

        setContent {
            val uiState by YmWebApp.instance.uiState.collectAsState()
            val sheetOpen by showSettingsSheet
            val loading by pageLoading
            val progress by loadProgress
            val errorMsg by pageError

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0xFF0C0D0F)),
            ) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        createOptimizedWebView(ctx, docStartScript).also { wv ->
                            webView = wv
                            wv.loadUrl(YANDEX_MUSIC_URL)
                        }
                    },
                )

                if (loading && errorMsg == null) {
                    LinearProgressIndicator(
                        progress = { (progress.coerceIn(5, 100)) / 100f },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(2.dp)
                            .align(Alignment.TopCenter),
                        color = Color(0xFFD9FF65),
                        trackColor = Color.Transparent,
                    )
                }

                if (errorMsg != null) {
                    WebErrorOverlay(
                        message = errorMsg.orEmpty(),
                        onRetry = {
                            pageError.value = null
                            pageLoading.value = true
                            webView?.loadUrl(YANDEX_MUSIC_URL)
                        },
                        onClearAndRetry = {
                            pageError.value = null
                            pageLoading.value = true
                            webView?.clearCache(true)
                            webView?.loadUrl(YANDEX_MUSIC_URL)
                        },
                        onOpenSettings = { showSettingsSheet.value = true },
                    )
                }

                if (sheetOpen) {
                    SettingsBottomSheet(
                        state = uiState,
                        onDismiss = { showSettingsSheet.value = false },
                        onOpenRestored = {
                            showSettingsSheet.value = false
                            nativeBridge.dispatchExtensionMessage(JSONObject().put("kind", "open-restored"))
                        },
                        onToggleEnabled = { next ->
                            val app = YmWebApp.instance
                            val old = app.prefs.enabled
                            app.prefs.enabled = next
                            app.updateUiState { it.copy(enabled = next) }
                            nativeBridge.notifyStorageChange(mapOf("enabled" to (old to next)))
                        },
                        onToggleTheme = { next ->
                            val app = YmWebApp.instance
                            val old = app.prefs.themeEnabled
                            app.prefs.themeEnabled = next
                            app.updateUiState { it.copy(themeEnabled = next) }
                            nativeBridge.notifyStorageChange(mapOf("themeEnabled" to (old to next)))
                        },
                        onSelectStageMode = { mode ->
                            val app = YmWebApp.instance
                            val old = app.prefs.stageMode
                            app.prefs.stageMode = mode
                            app.updateUiState { it.copy(stageMode = mode) }
                            nativeBridge.notifyStorageChange(mapOf("stageMode" to (old to mode)))
                        },
                        onChangeIntensity = { value ->
                            val app = YmWebApp.instance
                            val old = app.prefs.stageIntensity
                            app.prefs.stageIntensity = value
                            app.updateUiState { it.copy(stageIntensity = value) }
                            nativeBridge.notifyStorageChange(mapOf("stageIntensity" to (old to value)))
                        },
                        onToggleParticles = { next ->
                            val app = YmWebApp.instance
                            val old = app.prefs.stageParticles
                            app.prefs.stageParticles = next
                            app.updateUiState { it.copy(stageParticles = next) }
                            nativeBridge.notifyStorageChange(mapOf("stageParticles" to (old to next)))
                        },
                        onSaveCustomRepo = { slug ->
                            val app = YmWebApp.instance
                            app.prefs.customRepo = slug
                            app.updateUiState { it.copy(customRepo = slug) }
                            app.refreshCatalog(force = true) {
                                nativeBridge.notifyStorageChange(mapOf("catalog" to (0 to System.currentTimeMillis())))
                            }
                        },
                        onRefreshCatalog = {
                            YmWebApp.instance.refreshCatalog(force = true) {
                                nativeBridge.notifyStorageChange(mapOf("catalog" to (0 to System.currentTimeMillis())))
                            }
                        },
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShortcutIntent(intent)
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isFinishing) {
            WebPlaybackService.commandListener = null
            webView?.destroy()
            webView = null
        }
    }

    private fun handleShortcutIntent(intent: Intent?) {
        when (intent?.action) {
            ACTION_OPEN_SETTINGS -> showSettingsSheet.value = true
            ACTION_OPEN_RESTORED -> {
                showSettingsSheet.value = false
                if (webView != null) {
                    nativeBridge.dispatchExtensionMessage(JSONObject().put("kind", "open-restored"))
                } else {
                    pendingOpenRestored = true
                }
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createOptimizedWebView(ctx: android.content.Context, docStartScript: String): WebView {
        return WebView(ctx).apply {
            setBackgroundColor(android.graphics.Color.parseColor("#0C0D0F"))

            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                allowContentAccess = true
                loadsImagesAutomatically = true
                blockNetworkImage = false
                blockNetworkLoads = false
                mediaPlaybackRequiresUserGesture = false
                cacheMode = WebSettings.LOAD_DEFAULT
                useWideViewPort = true
                loadWithOverviewMode = true
                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                javaScriptCanOpenWindowsAutomatically = true
                setSupportMultipleWindows(false)
                // Clean desktop-class Chromium UA so Yandex Music serves the full web player that Yandex-Music-UnCensored targets
                userAgentString = DESKTOP_UA
            }

            val currentWebView = this
            CookieManager.getInstance().apply {
                setAcceptCookie(true)
                setAcceptThirdPartyCookies(currentWebView, true)
            }

            addJavascriptInterface(nativeBridge, "YmNativeBridge")

            // Exact document_start injection before Yandex Music webpack executes
            if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                WebViewCompat.addDocumentStartJavaScript(
                    this,
                    docStartScript,
                    ALLOWED_ORIGINS,
                )
            }

            webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                    loadProgress.intValue = newProgress
                    if (newProgress >= 95) {
                        pageLoading.value = false
                    }
                }

                override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                    if (consoleMessage != null) {
                        val level = consoleMessage.messageLevel()
                        val text = "[${consoleMessage.sourceId()}:${consoleMessage.lineNumber()}] ${consoleMessage.message()}"
                        if (level == ConsoleMessage.MessageLevel.ERROR) {
                            Log.e(TAG, text)
                        } else {
                            Log.d(TAG, text)
                        }
                    }
                    return true
                }
            }

            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?,
                ): Boolean {
                    val scheme = request?.url?.scheme?.lowercase() ?: return false
                    return scheme != "http" && scheme != "https"
                }

                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?,
                ): WebResourceResponse? {
                    val host = request?.url?.host?.lowercase() ?: return null
                    val path = request.url.path.orEmpty()
                    if (isBlockedTracker(host, path)) {
                        val mime = if (path.endsWith(".js", ignoreCase = true)) "application/javascript" else "text/plain"
                        return WebResourceResponse(
                            mime,
                            "utf-8",
                            200,
                            "OK",
                            mapOf("Access-Control-Allow-Origin" to "*"),
                            ByteArrayInputStream(ByteArray(0)),
                        )
                    }
                    return super.shouldInterceptRequest(view, request)
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    pageLoading.value = true
                    pageError.value = null
                    if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT) &&
                        url != null && ALLOWED_HOST_REGEX.containsMatchIn(url)
                    ) {
                        view?.evaluateJavascript(docStartScript, null)
                    }
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    pageLoading.value = false
                    if (pendingOpenRestored) {
                        pendingOpenRestored = false
                        nativeBridge.dispatchExtensionMessage(JSONObject().put("kind", "open-restored"))
                    }
                }

                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: WebResourceError?,
                ) {
                    super.onReceivedError(view, request, error)
                    val errText = "${error?.errorCode}: ${error?.description}"
                    Log.e(TAG, "onReceivedError url=${request?.url} main=${request?.isForMainFrame} $errText")
                    if (request?.isForMainFrame == true) {
                        pageLoading.value = false
                        pageError.value = "Не удалось загрузить Яндекс Музыку ($errText)"
                    }
                }

                override fun onReceivedHttpError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    errorResponse: WebResourceResponse?,
                ) {
                    super.onReceivedHttpError(view, request, errorResponse)
                    val code = errorResponse?.statusCode ?: return
                    if (request?.isForMainFrame == true && code >= 400) {
                        Log.e(TAG, "onReceivedHttpError url=${request.url} code=$code")
                        pageLoading.value = false
                        pageError.value = "Сервер вернул HTTP $code"
                    }
                }

                override fun onRenderProcessGone(
                    view: WebView?,
                    detail: RenderProcessGoneDetail?,
                ): Boolean {
                    Log.e(TAG, "WebView render process gone didCrash=${detail?.didCrash()}")
                    pageLoading.value = false
                    pageError.value = "Процесс WebView завершился, нажмите «Повторить»"
                    return true
                }
            }
        }
    }

    private fun isBlockedTracker(host: String, path: String): Boolean {
        return host == "mc.yandex.ru" ||
            host == "mc.yandex.com" ||
            host == "an.yandex.ru" ||
            host.endsWith(".mc.yandex.ru") ||
            (host.endsWith("yandex.ru") && path.startsWith("/clck/"))
    }

    companion object {
        private const val TAG = "YmWebView"
        private const val YANDEX_MUSIC_URL = "https://music.yandex.ru/"
        private const val ACTION_OPEN_SETTINGS = "com.ymuncensored.web.ACTION_OPEN_SETTINGS"
        private const val ACTION_OPEN_RESTORED = "com.ymuncensored.web.ACTION_OPEN_RESTORED"
        private const val DESKTOP_UA =
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        private val ALLOWED_ORIGINS = setOf(
            "https://music.yandex.ru",
            "https://music.yandex.com",
            "https://music.yandex.kz",
            "https://music.yandex.by",
            "https://music.yandex.uz",
        )
        private val ALLOWED_HOST_REGEX = Regex("""^https://music\.yandex\.(ru|com|kz|by|uz)/""")
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsBottomSheet(
    state: WebUiState,
    onDismiss: () -> Unit,
    onOpenRestored: () -> Unit,
    onToggleEnabled: (Boolean) -> Unit,
    onToggleTheme: (Boolean) -> Unit,
    onSelectStageMode: (String) -> Unit,
    onChangeIntensity: (Int) -> Unit,
    onToggleParticles: (Boolean) -> Unit,
    onSaveCustomRepo: (String) -> Unit,
    onRefreshCatalog: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var repoInput by remember(state.customRepo) { mutableStateOf(state.customRepo) }
    var repoError by remember { mutableStateOf(false) }
    var cacheMb by remember { mutableStateOf(formatMb(YmWebApp.instance.cacheSizeBytes())) }

    val bg = Color(0xFF0C0D0F)
    val surface = Color(0xFF16181C)
    val border = Color(0xFF2C2F36)
    val text = Color(0xFFF4F3EF)
    val muted = Color(0xFF9A9DA6)
    val accent = Color(0xFFD9FF65)
    val accentInk = Color(0xFF121A08)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = bg,
        contentColor = text,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 18.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                "Yandex-Music-UnCensored v0.4.7",
                color = text,
                fontSize = 17.sp,
                fontWeight = FontWeight.ExtraBold,
            )

            // Anti-censor toggle
            SheetCard(surface, border) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("Антицензура и база треков", color = text, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                        Text(
                            "База: ${state.totalCount} треков · ${state.restoredCount} восст.",
                            color = muted,
                            fontSize = 11.sp,
                        )
                    }
                    Switch(
                        checked = state.enabled,
                        onCheckedChange = onToggleEnabled,
                        colors = SwitchDefaults.colors(checkedThumbColor = accentInk, checkedTrackColor = accent),
                    )
                }
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = onOpenRestored,
                        enabled = state.enabled,
                        colors = ButtonDefaults.buttonColors(containerColor = accent, contentColor = accentInk),
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Восстановленные", fontWeight = FontWeight.Bold, fontSize = 12.sp)
                    }
                    OutlinedButton(
                        onClick = onRefreshCatalog,
                        border = BorderStroke(1.dp, border),
                    ) {
                        if (state.refreshing) {
                            CircularProgressIndicator(modifier = Modifier.size(14.dp), color = accent, strokeWidth = 2.dp)
                        } else {
                            Text("Обновить", color = accent, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }

            // Visual Theme (original extension settings)
            SheetCard(surface, border) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("Адаптивное оформление", color = text, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                        Text("Фон из обложки, скругления и плеер", color = muted, fontSize = 11.sp)
                    }
                    Switch(
                        checked = state.themeEnabled,
                        onCheckedChange = onToggleTheme,
                        colors = SwitchDefaults.colors(checkedThumbColor = accentInk, checkedTrackColor = accent),
                    )
                }

                if (state.themeEnabled) {
                    Spacer(Modifier.height(10.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        listOf("cover" to "Обложка", "pulse" to "Пульс", "orbit" to "Орбита").forEach { (id, label) ->
                            val active = state.stageMode == id
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(if (active) accent else Color(0xFF202328))
                                    .clickable { onSelectStageMode(id) }
                                    .padding(vertical = 8.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    label,
                                    color = if (active) accentInk else text,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold,
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Text("Интенсивность: ${state.stageIntensity}%", color = muted, fontSize = 11.sp)
                    Slider(
                        value = state.stageIntensity.toFloat(),
                        onValueChange = { onChangeIntensity(it.toInt()) },
                        valueRange = 0f..100f,
                        colors = SliderDefaults.colors(thumbColor = accent, activeTrackColor = accent),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text("Частицы сцены", color = text, fontSize = 13.sp)
                        Switch(
                            checked = state.stageParticles,
                            onCheckedChange = onToggleParticles,
                            colors = SwitchDefaults.colors(checkedThumbColor = accentInk, checkedTrackColor = accent),
                        )
                    }
                }
            }

            // Custom repo link
            SheetCard(surface, border) {
                Text("Личный репо (высший приоритет)", color = text, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                Spacer(Modifier.height(6.dp))
                OutlinedTextField(
                    value = repoInput,
                    onValueChange = {
                        repoInput = it
                        repoError = false
                    },
                    singleLine = true,
                    isError = repoError,
                    modifier = Modifier.fillMaxWidth(),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = text,
                        unfocusedTextColor = text,
                        focusedBorderColor = accent,
                        unfocusedBorderColor = border,
                    ),
                )
                if (repoError) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Формат: owner/repo (например, Meowt3/ym-uncensored-custom-db)",
                        color = Color(0xFFFF6B6B),
                        fontSize = 11.sp,
                    )
                }
                Spacer(Modifier.height(8.dp))
                Button(
                    onClick = {
                        val t = repoInput.trim()
                        if (CatalogAllowlist.isValidRepoSlug(t)) {
                            repoError = false
                            onSaveCustomRepo(t)
                        } else {
                            repoError = true
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = accent, contentColor = accentInk),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Сохранить и обновить", fontWeight = FontWeight.Bold, fontSize = 12.sp)
                }
            }

            // Cache
            SheetCard(surface, border) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column {
                        Text("MP3-кэш на устройстве", color = text, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                        Text("Занято: $cacheMb", color = muted, fontSize = 11.sp)
                    }
                    OutlinedButton(
                        onClick = {
                            YmWebApp.instance.clearCache()
                            cacheMb = formatMb(YmWebApp.instance.cacheSizeBytes())
                        },
                        border = BorderStroke(1.dp, border),
                    ) {
                        Text("Очистить", color = Color(0xFFFF6B6B), fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }

            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun WebErrorOverlay(
    message: String,
    onRetry: () -> Unit,
    onClearAndRetry: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val bg = Color(0xFF0C0D0F)
    val surface = Color(0xFF16181C)
    val border = Color(0xFF2C2F36)
    val text = Color(0xFFF4F3EF)
    val muted = Color(0xFF9A9DA6)
    val accent = Color(0xFFD9FF65)
    val accentInk = Color(0xFF121A08)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(bg)
            .padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        SheetCard(surface, border) {
            Text(
                "Яндекс Музыка не открылась",
                color = text,
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(6.dp))
            Text(message, color = muted, fontSize = 12.sp)
            Spacer(Modifier.height(14.dp))
            Button(
                onClick = onRetry,
                colors = ButtonDefaults.buttonColors(containerColor = accent, contentColor = accentInk),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Повторить", fontWeight = FontWeight.Bold, fontSize = 13.sp)
            }
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = onClearAndRetry,
                    border = BorderStroke(1.dp, border),
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Сбросить кэш", color = text, fontSize = 12.sp)
                }
                OutlinedButton(
                    onClick = onOpenSettings,
                    border = BorderStroke(1.dp, border),
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Настройки", color = accent, fontSize = 12.sp)
                }
            }
        }
    }
}

@Composable
private fun SheetCard(bg: Color, border: Color, content: @Composable () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = bg,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, border),
    ) {
        Column(Modifier.padding(14.dp)) {
            content()
        }
    }
}

private fun formatMb(bytes: Long): String =
    String.format(Locale.US, "%.1f МБ", bytes / (1024.0 * 1024.0))
