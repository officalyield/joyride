package inc.`fun`.joyride

import android.Manifest
import android.animation.ValueAnimator
import android.app.AlertDialog
import android.app.StatusBarManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.ContentResolver
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.Icon
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.Toast
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.activity.ComponentActivity
import inc.`fun`.joyride.art.GeminiSettingsView
import inc.`fun`.joyride.art.HomeView
import inc.`fun`.joyride.art.KeySetupView
import inc.`fun`.joyride.art.LiveUiSettings
import inc.`fun`.joyride.art.OpenRouterPanelView
import inc.`fun`.joyride.live.OpenRouterFreePicker
import inc.`fun`.joyride.art.SetupView
import inc.`fun`.joyride.art.WelcomeView
import inc.`fun`.joyride.live.GeminiLiveConnectionProbe
import inc.`fun`.joyride.live.GeminiLiveProtocol
import inc.`fun`.joyride.live.GeminiLiveSettings
import inc.`fun`.joyride.skydive.SkydiveForeground
import inc.`fun`.joyride.skydive.SkydiveWindows
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private enum class Page { WELCOME, KEY, ACCESS, HOME, SETTINGS }
    private enum class AccessStep { INTRO, GUIDE, RETRY }

    private val settings by lazy { GeminiLiveSettings(applicationContext) }
    private val setup by lazy { getSharedPreferences("setup", MODE_PRIVATE) }
    private val live get() = SkydiveForeground.active != null
    private val connected get() = SkydiveWindows.instance != null
    private val controls by lazy { ComponentName(this, SkydiveWindows::class.java) }
    private val accessGuide = AccessGuide.current()
    // A service can still be enabled while Android is rebinding it after an update.
    private val controlsEnabled get() = connected || isServiceEnabled(contentResolver, controls)
    /** A Gemini key is not required when the OpenRouter :free fallback is enabled with an OpenRouter key. */
    private fun canStart(): Boolean =
        settings.hasApiKey() || (settings.openRouterFallbackEnabled && settings.hasOpenRouterKey())
    private val controlsWait = ControlsWait()
    private val main = Handler(Looper.getMainLooper())
    private val reconnectTimeout = Runnable { refresh() }
    private val back = OnBackInvokedCallback { goBack() }
    private lateinit var container: ScrollView
    private lateinit var pages: FrameLayout
    private val current get() = pages.getChildAt(pages.childCount - 1)
    private lateinit var page: Page
    private var unwrapped = false
    private var accessStep = AccessStep.INTRO
    private var widgetStart = false
    private var offerWidget = false
    private var pendingStart = false
    private var popup: PopupMenu? = null
    private var dialog: AlertDialog? = null
    private var keyReturn: Page = Page.WELCOME
    private var keyEditing = false
    private var keyBusy = false
    private var settingsView: GeminiSettingsView? = null
    private var keyView: KeySetupView? = null
    /** The OpenRouter :free panel of the currently shown screen (API-key screen or Settings). */
    private var openRouterPanel: OpenRouterPanelView? = null
    private var openRouterBusy = false

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        container = ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            setOnApplyWindowInsetsListener { v, insets ->
                val safe = insets.getInsets(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime(),
                )
                val pad = ((windowManager.currentWindowMetrics.bounds.width() - safe.left - safe.right - dp(520)) / 2)
                    .coerceAtLeast(0)
                v.setPadding(safe.left + pad, safe.top, safe.right + pad, safe.bottom)
                insets
            }
        }
        pages = FrameLayout(this)
        container.addView(pages, MATCH_PARENT, MATCH_PARENT)
        setContentView(container)
        unwrapped = state?.getBoolean("unwrapped") == true
        accessStep = state?.getString("accessStep")?.let(AccessStep::valueOf) ?: AccessStep.INTRO
        pendingStart = state?.getBoolean("pendingStart") == true
        controlsWait.deadline = state?.getLong("controlsDeadline") ?: 0L
        widgetStart = state?.getBoolean("widgetStart") ?: isWidgetStart(intent)
        keyReturn = state?.getString("keyReturn")?.let(Page::valueOf) ?: Page.WELCOME
        keyEditing = state?.getBoolean("keyEditing") ?: false
        keyBusy = state?.getBoolean("keyBusy") ?: false
        val saved = state?.getString("page")?.let(Page::valueOf)
        show(
            when {
                live -> Page.HOME
                saved != null -> saved
                !setup.getBoolean("welcomed", false) -> Page.WELCOME
                !canStart() -> Page.KEY
                !setup.getBoolean("finished", false) -> Page.ACCESS
                else -> Page.HOME
            },
        )
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putString("page", page.name)
        out.putBoolean("unwrapped", (current as? WelcomeView)?.unwrapped ?: unwrapped)
        out.putString("accessStep", accessStep.name)
        out.putBoolean("widgetStart", widgetStart)
        out.putBoolean("pendingStart", pendingStart)
        out.putLong("controlsDeadline", controlsWait.deadline)
        out.putString("keyReturn", keyReturn.name)
        out.putBoolean("keyEditing", keyEditing)
        out.putBoolean("keyBusy", keyBusy)
    }

    private fun dp(value: Int) = (resources.displayMetrics.density * value).toInt()

    private fun show(next: Page, rebuild: Boolean = false) {
        if (::page.isInitialized && page == next && !rebuild) return
        offerWidget = false
        page = next
        settingsView = null
        keyView = null
        openRouterPanel = null
        val intro = (current as? WelcomeView)?.takeIf {
            next == Page.KEY && it.width > 0 && ValueAnimator.areAnimatorsEnabled()
        }
        if (intro == null) pages.removeAllViews()
        val screen: View = when (next) {
            Page.WELCOME -> WelcomeView(this, unwrapped) {
                unwrapped = true
                setup.edit().putBoolean("welcomed", true).apply()
                keyReturn = Page.WELCOME
                keyEditing = false
                show(Page.KEY)
            }
            Page.KEY -> KeySetupView(
                this,
                ::goBack,
                ::testKey,
                ::openApiKeyPage,
                keyEditing,
                hasOpenRouterKey = settings.hasOpenRouterKey(),
                openRouterEnabled = settings.openRouterFallbackEnabled,
                openRouterModel = settings.openRouterModel.takeIf { it.isNotBlank() },
                onPickOpenRouter = { keyInput -> pickOpenRouter(keyInput) },
                onOpenRouterStart = { keyView?.let(::startWithOpenRouter) },
            ).also { keyView = it; openRouterPanel = it.openRouterPanel }
            Page.ACCESS -> SetupView(this, true, ::goBack, ::enableAccess, ::skip)
            Page.HOME -> HomeView(
                this,
                { if (live) SkydiveForeground.active?.end() else startVoice() },
                ::options,
                ::openSettings,
            )
            Page.SETTINGS -> GeminiSettingsView(
                this,
                currentUiSettings(),
                back = { message = ""; show(Page.HOME) },
                save = ::saveSettings,
                changeKey = ::changeKey,
                isLive = live,
                openRouterModel = settings.openRouterModel.takeIf { it.isNotBlank() },
                hasOpenRouterKey = settings.hasOpenRouterKey(),
                onPickOpenRouter = { keyInput -> pickOpenRouter(keyInput) },
            ).also { settingsView = it; openRouterPanel = it.openRouterPanel }
        }
        pages.addView(screen, MATCH_PARENT, MATCH_PARENT)
        if (intro != null) {
            // Cover the greeting in place. Joy stays at his final pose until the new page passes.
            intro.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            screen.setBackgroundColor(Color.BLACK)
            screen.translationX = intro.width.toFloat()
            screen.animate().translationX(0f).setDuration(300).setInterpolator(DecelerateInterpolator())
                .withEndAction { pages.removeView(intro) }.start()
        }
        container.scrollTo(0, 0)
        onBackInvokedDispatcher.unregisterOnBackInvokedCallback(back)
        if (next == Page.KEY || next == Page.ACCESS || next == Page.SETTINGS)
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, back)
        refresh()
    }

    private fun goBack() {
        when (page) {
            Page.KEY -> {
                if (keyBusy) return
                when (keyReturn) {
                    Page.SETTINGS -> show(Page.SETTINGS)
                    Page.HOME -> show(Page.HOME)
                    else -> {
                        unwrapped = true
                        show(Page.WELCOME)
                    }
                }
            }
            Page.ACCESS -> {
                if (accessStep != AccessStep.INTRO && controlsEnabled) return finishSetup()
                when (accessStep) {
                    AccessStep.RETRY -> showAccessGuide()
                    AccessStep.GUIDE -> {
                        accessStep = AccessStep.INTRO
                        show(Page.ACCESS, rebuild = true)
                    }
                    AccessStep.INTRO -> if (pendingStart) skip() else {
                        keyEditing = false
                        keyReturn = Page.WELCOME
                        show(Page.KEY)
                    }
                }
            }
            Page.SETTINGS -> {
                message = ""
                show(Page.HOME)
            }
            else -> Unit
        }
    }

    private fun refresh() {
        if (page == Page.HOME && denialPending && !live) {
            denialPending = false
            widgetStart = false
            pendingStart = false
            controlsWait.deadline = 0L
            offerWidget = false
        }
        if ((page == Page.HOME || page == Page.ACCESS) && !canStart() && !live) {
            pendingStart = false
            controlsWait.deadline = 0L
            keyEditing = false
            keyReturn = Page.WELCOME
            return show(Page.KEY)
        }
        if (page == Page.ACCESS && (accessStep != AccessStep.INTRO || pendingStart) && controlsEnabled) return finishSetup()
        when (val view = current) {
            is SetupView -> if (page == Page.ACCESS) {
                val title = "I can use any app you ask me to"
                val controls = getString(R.string.controls_name)
                if (controlsEnabled) view.show(title, "You can turn off $controls in Accessibility at any time.", "Continue")
                else if (accessStep != AccessStep.INTRO)
                    view.showAccessHelp(accessStep == AccessStep.RETRY, ::openAppInfo, ::showAccessGuide, accessGuide)
                else view.show(title, getString(R.string.enable_controls, controls), "Enable app access", canSkip = true)
            }
            is HomeView -> {
                if (controlsWait.deadline != 0L && visible.value === this) {
                    main.removeCallbacks(reconnectTimeout)
                    when (controlsWait.advance(SystemClock.uptimeMillis(), connected, controlsEnabled)) {
                        ControlsWait.Result.ENABLE -> return show(Page.ACCESS)
                        ControlsWait.Result.WAIT -> main.postAtTime(reconnectTimeout, controlsWait.deadline)
                        ControlsWait.Result.READY -> requestVoicePermissions()
                        ControlsWait.Result.TIMEOUT -> {
                            pendingStart = false
                            message = getString(R.string.controls_timeout)
                        }
                        ControlsWait.Result.IDLE -> Unit
                    }
                }
                if (!widgetStart && !live && !pendingStart && message.isEmpty() && visible.value === this) {
                    offerWidget = offerWidget || StartWidget.takeOffer(this, setup)
                }
                val status = if (controlsWait.deadline != 0L) getString(R.string.controls_wait) else message
                view.show(live, pendingStart, status, if (offerWidget) ::addWidget else null)
            }
            else -> Unit
        }
    }

    private fun browse(uri: Uri) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "A web browser is required.", Toast.LENGTH_LONG).show()
        }
    }

    private fun openApiKeyPage() = browse(Uri.parse("https://aistudio.google.com/app/apikey"))

    private fun testKey(value: String) {
        if (keyBusy) return
        val view = current as? KeySetupView ?: return
        keyBusy = true
        view.showBusy()
        val model = settings.model
        scope.launch {
            val result = withContext(Dispatchers.IO) { GeminiLiveConnectionProbe.test(value, model) }
            withContext(Dispatchers.Main) {
                keyBusy = false
                if (page != Page.KEY) return@withContext
                val screen = current as? KeySetupView ?: return@withContext
                when (result) {
                    is GeminiLiveConnectionProbe.Result.Ok -> {
                        val saved = runCatching { settings.saveApiKey(value) }
                        if (saved.isFailure) {
                            screen.showError("키를 안전하게 저장하지 못했습니다: " + (saved.exceptionOrNull()?.message ?: "KeyStore"))
                            return@withContext
                        }
                        proceedAfterKeySaved()
                    }
                    is GeminiLiveConnectionProbe.Result.OkFallbackFreeTier -> {
                        // Free-tier key: save it cleanly and auto-switch to the free Bidi WebSocket model.
                        val saved = runCatching { settings.saveApiKey(value) }
                        if (saved.isFailure) {
                            screen.showError("키를 안전하게 저장하지 못했습니다: " + (saved.exceptionOrNull()?.message ?: "KeyStore"))
                            return@withContext
                        }
                        settings.model = GeminiLiveProtocol.MODEL_FREE_4_LIVE
                        val reason = GeminiLiveProtocol.shortenServerMessage(result.reason).ifBlank { "HTTP 400/403/429" }
                        screen.showNotice(
                            "무료 등급 키예요. 유료 WebRTC(gemini-live-1) 대신 무료 티어 Gemini 4 Live(WebSocket)로 자동 전환해서 저장했습니다. " +
                                "아래 버튼을 한 번 더 누르면 이 모델로 확인하고 계속합니다.\n사유: $reason",
                        )
                    }
                    is GeminiLiveConnectionProbe.Result.Failed -> screen.showError(result.message)
                }
            }
        }
    }

    /** Shared continuation after a key was stored (probe Ok or free-tier OpenRouter start). */
    private fun proceedAfterKeySaved() {
        val wasEditing = keyEditing
        keyEditing = false
        if (wasEditing && setup.getBoolean("finished", false)) {
            message = "API 키가 저장되었습니다."
            show(if (keyReturn == Page.SETTINGS) Page.SETTINGS else Page.HOME)
        } else {
            show(Page.ACCESS)
        }
    }

    private fun currentUiSettings() = LiveUiSettings(
        model = settings.model,
        voice = settings.voice,
        languageCode = settings.languageCode,
        thinkingLevel = settings.thinkingLevel,
        visionMode = settings.visionMode,
        visionProfile = settings.visionProfile,
        showAxOverlay = settings.showAxOverlay,
    )

    private fun saveSettings(ui: LiveUiSettings) {
        settings.model = ui.model
        settings.voice = ui.voice
        settings.languageCode = ui.languageCode
        settings.thinkingLevel = ui.thinkingLevel
        settings.visionMode = ui.visionMode
        settings.visionProfile = ui.visionProfile
        settings.showAxOverlay = ui.showAxOverlay
        var saveError: String? = null
        if (ui.openRouterKeyInput.isNotBlank()) {
            runCatching { settings.saveOpenRouterKey(ui.openRouterKeyInput) }.onFailure {
                saveError = "OpenRouter 키를 안전하게 저장하지 못했습니다: " + (it.message ?: "KeyStore")
            }
        }
        settings.openRouterFallbackEnabled = ui.openRouterFallbackEnabled
        SkydiveForeground.active?.setAxOverlayVisible(ui.showAxOverlay)
        message = saveError ?: if (live) "설정을 저장했습니다. 모델·보이스·화면 전송 모드 변경은 다음 세션부터 적용됩니다." else "설정을 저장했습니다."
        show(Page.HOME)
    }

    private fun pickOpenRouter(keyInput: String, onPicked: (() -> Unit)? = null) {
        if (openRouterBusy) return
        val view = openRouterPanel ?: return
        val key = keyInput.ifBlank { settings.openRouterKey().orEmpty() }.trim()
        if (key.isEmpty()) {
            view.showOpenRouterStatus("OpenRouter API 키를 먼저 입력하세요.")
            return
        }
        if (keyInput.isNotBlank()) {
            runCatching { settings.saveOpenRouterKey(keyInput) }.onFailure {
                view.showOpenRouterStatus("키를 안전하게 저장하지 못했습니다: " + (it.message ?: "KeyStore"))
                return
            }
        }
        openRouterBusy = true
        scope.launch {
            val picked = withContext(Dispatchers.IO) {
                val client = OkHttpClient.Builder().connectTimeout(8, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).build()
                val fetched = runCatching {
                    val request = Request.Builder()
                        .url(OpenRouterFreePicker.MODELS_URL)
                        .header("Authorization", "Bearer $key")
                        .header("HTTP-Referer", "https://joyride.local")
                        .header("X-Title", "Joyride Gemini Live")
                        .get().build()
                    client.newCall(request).execute().use { response ->
                        if (!response.isSuccessful) null else OpenRouterFreePicker.parseModelsJson(response.body?.string().orEmpty())
                    }
                }.getOrNull()
                runCatching { client.dispatcher.executorService.shutdown() }
                runCatching { client.connectionPool.evictAll() }
                val best = OpenRouterFreePicker.pickBest(fetched ?: emptyList())
                Triple(best, fetched != null && fetched.isNotEmpty(), fetched?.size ?: 0)
            }
            withContext(Dispatchers.Main) {
                openRouterBusy = false
                val (best, online, count) = picked
                if (best != null) {
                    settings.openRouterModel = best.id
                    view.showOpenRouterModel(best.id)
                    val origin = if (online) "실시간 목록 ${count}개 분석" else "오프라인 큐레이션 목록"
                    view.showOpenRouterStatus(
                        "선택됨: ${best.id} (점수 ${best.score}, 이미지 O" +
                            (if (best.hasAudio) ", 오디오 O" else "") +
                            (if (best.supportsTools) ", 도구 O" else "") + ") · $origin",
                    )
                    onPicked?.invoke()
                } else {
                    view.showOpenRouterStatus("모델을 고르지 못했습니다. 잠시 후 다시 시도하세요.")
                }
            }
        }
    }

    /**
     * First-screen `· 거지새끼를 위한 것 ·` → OpenRouter `:free` save & start right away
     * (no Gemini API key needed). Enables the fallback, auto-picks the best `:free` vision model
     * and goes straight to the accessibility/start flow.
     */
    private fun startWithOpenRouter(view: KeySetupView) {
        if (openRouterBusy) return
        val panel = view.openRouterPanel
        val keyInput = panel.keyText()
        val key = keyInput.ifBlank { settings.openRouterKey().orEmpty() }.trim()
        if (key.isEmpty()) {
            panel.showOpenRouterStatus("OpenRouter API 키를 먼저 입력하세요.")
            return
        }
        if (keyInput.isNotBlank()) {
            runCatching { settings.saveOpenRouterKey(keyInput) }.onFailure {
                panel.showOpenRouterStatus("키를 안전하게 저장하지 못했습니다: " + (it.message ?: "KeyStore"))
                return
            }
        }
        settings.openRouterFallbackEnabled = true
        panel.showOpenRouterStatus("OpenRouter :free 비전 모델을 고르는 중…")
        pickOpenRouter(keyInput) { beginOpenRouterSession() }
    }

    private fun beginOpenRouterSession() {
        settings.openRouterFallbackEnabled = true
        val wasEditing = keyEditing
        keyEditing = false
        message = "그지 폴백(OpenRouter :free)이 켜졌습니다. Gemini API 키 없이도 바로 시작합니다."
        if (wasEditing && setup.getBoolean("finished", false) && keyReturn != Page.SETTINGS) {
            show(Page.HOME)
            startVoice()
        } else if (keyReturn == Page.SETTINGS && wasEditing) {
            show(Page.SETTINGS)
        } else {
            pendingStart = true
            show(Page.ACCESS)
        }
    }

    private fun openSettings() {
        message = ""
        show(Page.SETTINGS)
    }

    private fun changeKey() {
        keyReturn = Page.SETTINGS
        keyEditing = true
        show(Page.KEY)
    }

    private fun showAccessGuide() {
        accessStep = AccessStep.GUIDE
        refresh()
    }

    private fun openAppInfo() {
        try {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
            accessStep = AccessStep.RETRY
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "Touch and hold Joyride, then tap App info.", Toast.LENGTH_LONG).show()
        }
    }

    private fun enableAccess() {
        if (controlsEnabled) return finishSetup()
        try {
            // Stock Settings scrolls to and highlights this preference. Other Settings apps can ignore it.
            startActivity(
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                    .putExtra(":settings:fragment_args_key", controls.flattenToString()),
            )
            accessStep = AccessStep.GUIDE
            val hint = if (accessGuide == AccessGuide.ANDROID) R.string.controls_hint else R.string.galaxy_hint
            Toast.makeText(this, getString(hint, getString(R.string.controls_name)), Toast.LENGTH_LONG).show()
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "Open Accessibility in Android Settings.", Toast.LENGTH_LONG).show()
        }
    }

    private fun skip() {
        pendingStart = false
        finishSetup()
    }

    private fun finishSetup() {
        accessStep = AccessStep.INTRO
        setup.edit().putBoolean("finished", true).apply()
        val resumeStart = pendingStart
        pendingStart = false
        show(Page.HOME)
        if (resumeStart) startVoice()
    }

    private fun addWidget() {
        offerWidget = false
        refresh()
        if (!StartWidget.requestPin(this, setup)) {
            dialog = AlertDialog.Builder(this).setTitle(R.string.add_widget).setMessage(R.string.manual_widget)
                .setPositiveButton(android.R.string.ok, null).show()
        }
    }

    private fun addTile() {
        val manager = getSystemService(StatusBarManager::class.java)
        if (manager == null) {
            Toast.makeText(this, R.string.manual_tile, Toast.LENGTH_LONG).show()
            return
        }
        manager.requestAddTileService(
            ComponentName(this, StartTile::class.java),
            getString(R.string.app_name),
            Icon.createWithResource(this, R.drawable.notification_cursor),
            mainExecutor,
        ) { result ->
            when (result) {
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED,
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED -> Unit
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED ->
                    Toast.makeText(this, R.string.tile_already_added, Toast.LENGTH_SHORT).show()
                else -> Toast.makeText(this, R.string.manual_tile, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun options(anchor: View) {
        if (pendingStart || popup != null) return
        val options = PopupMenu(this, anchor, Gravity.END, 0, R.style.InstantPopupMenu)
        val session = SkydiveForeground.active
        if (session != null) {
            val muted = session.muted ?: return
            options.menu.add(if (muted) R.string.unmute_microphone else R.string.mute_microphone).setOnMenuItemClickListener {
                session.setMicrophoneMuted(!muted)
                true
            }
            options.menu.add(if (session.axOverlayVisible) R.string.ax_overlay_hide else R.string.ax_overlay_show)
                .setOnMenuItemClickListener {
                    session.setAxOverlayVisible(!session.axOverlayVisible)
                    true
                }
            val mode = if (settings.visionMode == inc.`fun`.joyride.live.VisionMode.CONTINUOUS) "연속 1 FPS" else "말·작업 때만"
            options.menu.add("화면 프레임 ${session.framesSent}장 전송 · $mode").setEnabled(false)
            options.setOnDismissListener { popup = null }
            popup = options
            return options.show()
        }
        options.menu.add(R.string.add_widget).setOnMenuItemClickListener {
            addWidget()
            true
        }
        options.menu.add(R.string.add_tile).setOnMenuItemClickListener {
            addTile()
            true
        }
        options.menu.add(R.string.gemini_settings).setOnMenuItemClickListener {
            openSettings()
            true
        }
        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            options.menu.add(R.string.replay_setup).setOnMenuItemClickListener {
                unwrapped = false
                show(Page.WELCOME)
                true
            }
        }
        options.menu.add(R.string.change_api_key).setOnMenuItemClickListener {
            changeKey()
            true
        }
        options.menu.add(R.string.clear_api_key).setOnMenuItemClickListener {
            settings.clearApiKey()
            setup.edit().remove("finished").apply()
            message = ""
            keyEditing = false
            keyReturn = Page.WELCOME
            show(Page.KEY)
            true
        }
        options.setOnDismissListener { popup = null }
        popup = options
        options.show()
    }

    private fun startVoice() {
        if (page != Page.HOME || live || pendingStart) return
        offerWidget = false
        message = ""
        if (!canStart()) return show(Page.KEY)
        pendingStart = true
        controlsWait.begin(SystemClock.uptimeMillis())
        refresh()
    }

    private fun requestVoicePermissions() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MICROPHONE)
        else share()
    }

    private fun share() {
        // MediaProjection is preferred (warm latest-frame buffer, no screenshot throttle). If the user
        // declines, the session still starts and vision falls back to AccessibilityService.takeScreenshot.
        val manager = getSystemService(MediaProjectionManager::class.java)!!
        val prompt = if (Build.VERSION.SDK_INT >= 34) {
            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            manager.createScreenCaptureIntent()
        }
        startActivityForResult(prompt, SCREEN)
    }

    private fun startSession(projection: Intent?) {
        if (!canStart() || live) return
        if (!connected) {
            message = getString(R.string.controls_timeout)
            refresh()
            return
        }
        if (projection == null) {
            message = "화면 캡처 권한이 거부되어 접근성 스크린샷으로 대신 봅니다."
        }
        val intent = Intent(this, SkydiveForeground::class.java)
        if (projection != null) intent.putExtra("projection", projection)
        startForegroundService(intent)
        refresh()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != MICROPHONE || !pendingStart) return
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) share()
        else {
            pendingStart = false
            message = "Allow microphone access to start a Gemini Live session."
            refresh()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != SCREEN || !pendingStart) return
        pendingStart = false
        startSession(if (resultCode == RESULT_OK) data else null)
    }

    // Only the private widget alias may request Start. Recents and ordinary launches just open the UI.
    private fun isWidgetStart(source: Intent) = source.component?.className == "$packageName.WidgetStart" &&
        source.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        widgetStart = isWidgetStart(intent)
    }

    override fun onResume() {
        super.onResume()
        visible.value = this
        refresh()
        if (widgetStart) {
            widgetStart = false
            if (page == Page.HOME && !live && !pendingStart) {
                dialog?.dismiss()
                startVoice()
            }
        }
    }

    override fun onPause() {
        main.removeCallbacks(reconnectTimeout)
        popup?.dismiss()
        offerWidget = false
        visible.compareAndSet(this, null)
        super.onPause()
    }

    override fun onDestroy() {
        dialog?.dismiss()
        super.onDestroy()
    }

    companion object {
        internal fun isServiceEnabled(resolver: ContentResolver, service: ComponentName): Boolean {
            val enabled = Settings.Secure.getString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            return enabled?.split(':')?.any { ComponentName.unflattenFromString(it) == service } == true
        }

        private const val MICROPHONE = 1
        private const val SCREEN = 2
        private val visible = MutableStateFlow<MainActivity?>(null)
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("Gemini key test"))
        private var message = ""
        private var denialPending = false

        internal fun skydiveDenied() {
            denialPending = true
            update("")
        }

        fun update(text: String? = null) {
            if (text != null) message = text
            visible.value?.refresh()
        }
    }
}
