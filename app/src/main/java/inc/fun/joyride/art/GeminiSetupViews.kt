package inc.`fun`.joyride.art

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.EditorInfo
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import inc.`fun`.joyride.R
import inc.`fun`.joyride.live.GeminiLiveProtocol
import inc.`fun`.joyride.live.VisionMode
import inc.`fun`.joyride.live.VisionProfile

internal data class LiveUiSettings(
    val model: String,
    val voice: String,
    val languageCode: String,
    val thinkingLevel: String,
    val visionMode: VisionMode,
    val visionProfile: VisionProfile,
    val showAxOverlay: Boolean,
    val openRouterKeyInput: String = "",
    val openRouterFallbackEnabled: Boolean = false,
)

private fun Context.inputField(hintText: String, value: String): EditText = EditText(this).apply {
    hint = hintText
    setText(value)
    textSize = 15.5f
    typeface = Typeface.MONOSPACE
    setTextColor(Color.WHITE)
    setHintTextColor(0xff6f6f76.toInt())
    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
    imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
    isSingleLine = true
    importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
    includeFontPadding = false
    setPadding(context.dp(14), context.dp(13), context.dp(14), context.dp(13))
    background = GradientDrawable().apply {
        cornerRadius = context.dp(12).toFloat()
        setColor(0xff1b1b21.toInt())
        setStroke(maxOf(1, context.dp(1) - 1), 0xff3a3a44.toInt())
    }
}

private fun Context.fieldRow(label: String, control: View, helper: String? = null): LinearLayout = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    addView(context.label(label, 13, 0xffa1a1a6.toInt(), 600).apply { gravity = Gravity.START }, MATCH_PARENT, WRAP_CONTENT)
    addView(control, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(6) })
    if (!helper.isNullOrBlank()) {
        addView(context.label(helper, 12, 0xff7d7d86.toInt()).apply { gravity = Gravity.START },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(4) })
    }
}

/**
 * Shared OpenRouter `:free` fallback panel (the "거지새끼를 위한 것" easter egg).
 * Used both by Settings (`· 그지를 위한 메뉴 ·`) and at the bottom of the very first API-key screen
 * (`· 거지새끼를 위한 것 ·`) so a user with no Gemini key can pick & save an OpenRouter `:free` vision
 * model and start right away. Auto-ranking lives in OpenRouterFreePicker: 1 속도 > 2 지능 > 3 audio > 4 live.
 */
internal class OpenRouterPanelView(
    context: Context,
    hasOpenRouterKey: Boolean,
    fallbackEnabled: Boolean,
    initialModel: String?,
    private val onPick: (String) -> Unit,
) : LinearLayout(context) {
    private val keyField = context.inputField(
        if (hasOpenRouterKey) "저장됨 — 새 키 입력 시 교체" else "sk-or-v1-...",
        "",
    )
    val switch = Switch(context).apply {
        isChecked = fallbackEnabled
        setTextColor(Color.WHITE)
        textSize = 14f
        text = "그지 폴백 사용 (OpenRouter :free · 기본 엔진은 Gemini Live)"
        showText = true
        setOnCheckedChangeListener { _, _ -> }
    }
    private val modelLabel = TextView(context).apply {
        textSize = 13f
        setTextColor(0xff67b3ff.toInt())
        text = "현재 자동 선택된 모델: " + (initialModel?.takeIf { it.isNotBlank() } ?: "아직 없음 — 다시 고르기/테스트를 눌러 주세요")
    }
    private val status = TextView(context).apply {
        textSize = 12f
        setTextColor(0xffa1a1a6.toInt())
        visibility = GONE
    }
    val pickButton = Button(context).apply {
        text = "다시 고르기 / 테스트"
        setOnClickListener {
            status.visibility = VISIBLE
            status.text = "OpenRouter :free 모델 목록을 확인하고 속도 > 지능 > audio > live 순으로 :free 비전 모델을 고릅니다…"
            onPick(keyField.text?.toString()?.trim().orEmpty())
        }
    }

    init {
        orientation = VERTICAL
        visibility = GONE
        setPadding(context.dp(14), context.dp(14), context.dp(14), context.dp(14))
        background = GradientDrawable().apply {
            cornerRadius = context.dp(16).toFloat()
            setColor(0x14ffffff)
            setStroke(1, 0x33ffffff)
        }
        addView(context.label("거지새끼를 위한 무료 폴백 (OpenRouter :free)", 15, Color.WHITE).apply { gravity = Gravity.START })
        addView(
            context.label(
                "Gemini API 키 없이도 OpenRouter :free 비전 모델(:free + 이미지 입력 가능 필수 · 1 속도 > 2 지능 > 3 audio > 4 live 순 자동 선택)로 화면을 보고 조작합니다. " +
                    "음성은 Android 음성인식(ko-KR)+TTS로 듣고 말하며, 오디오 입력을 지원하는 모델이면 최근 8초 녹음(WAV)도 함께 보냅니다. " +
                    "429/503/404/타임아웃이면 다음 :free 모델로 즉시 넘어가고 60초 동안 식혀 둡니다.",
                12,
                0xffa1a1a6.toInt(),
            ).apply { gravity = Gravity.START },
            LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(6) },
        )
        addView(keyField, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(10) })
        addView(switch, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(10) })
        addView(modelLabel, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(8) })
        addView(pickButton, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(8) })
        addView(status, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(6) })
    }

    fun keyText(): String = keyField.text?.toString()?.trim().orEmpty()

    fun fallbackEnabled(): Boolean = switch.isChecked

    fun toggle() {
        visibility = if (visibility == VISIBLE) GONE else VISIBLE
    }

    fun showOpenRouterModel(id: String?) {
        modelLabel.post {
            modelLabel.text = "현재 자동 선택된 모델: " + (id?.takeIf { it.isNotBlank() } ?: "없음 — :free 비전 모델을 찾지 못했습니다")
        }
    }

    fun showOpenRouterStatus(text: String) {
        status.post {
            status.visibility = VISIBLE
            status.text = text
        }
    }
}

/** Clean Gemini Live API key onboarding: paste → real key/model check → encrypted save. */
internal class KeySetupView(
    context: Context,
    private val back: () -> Unit,
    private val test: (String) -> Unit,
    private val getKey: () -> Unit,
    editing: Boolean,
    hasOpenRouterKey: Boolean = false,
    openRouterEnabled: Boolean = false,
    openRouterModel: String? = null,
    onPickOpenRouter: (String) -> Unit = {},
    private val onOpenRouterStart: () -> Unit = {},
) : LinearLayout(context) {
    private val heading = context.title(if (editing) "Gemini Live API 키 변경" else "I'm powered by Gemini Live")
    private val detail = context.label(
        if (editing) "새 API 키를 입력하고 연결을 확인한 뒤 저장합니다."
        else "Google AI Studio에서 발급받은 Gemini API 키를 붙여넣으세요. 무료 등급 키는 Gemini 4 Live(무료 티어 · WebSocket)로, 유료 등급 키는 gemini-live-1 WebRTC로 바로 연결됩니다. 키는 AndroidKeyStore AES‑GCM으로 암호화되어 이 기기에만 저장됩니다.",
        color = 0xffa1a1a6.toInt(),
    ).apply { gravity = Gravity.START }
    private val input = context.inputField("AIza...", "").apply {
        textSize = 16f
        setPadding(context.dp(16), context.dp(16), context.dp(16), context.dp(16))
        imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                submit()
                true
            } else false
        }
    }
    private val status = context.label("", 13, 0xffa1a1a6.toInt()).apply {
        gravity = Gravity.START
        visibility = INVISIBLE
        accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val action = context.pill("Test connection & save", tap = ::submit)
    private val link = context.label("Google AI Studio에서 API 키 발급받기 →", 14, 0xff67b3ff.toInt(), 600).apply {
        minimumHeight = context.dp(48)
        gravity = Gravity.CENTER
        setOnClickListener { getKey() }
    }
    private val note = context.label(
        "세션 중 마이크 오디오와 화면(필요할 때만 JPEG)이 Google Gemini Live로 직접 전송됩니다. 화면 공유는 시작할 때마다 한 번 더 동의합니다.",
        12,
        0xff7d7d86.toInt(),
    ).apply { gravity = Gravity.START }

    // ---- Bottom easter egg: `· 거지새끼를 위한 것 ·` → OpenRouter :free right on the first screen ----
    val openRouterPanel = OpenRouterPanelView(context, hasOpenRouterKey, openRouterEnabled, openRouterModel, onPickOpenRouter)
    private val openRouterStart = context.pill("OpenRouter :free 저장하고 바로 시작", primary = false) {
        onOpenRouterStart()
    }.apply { visibility = GONE }
    private val eggLink = TextView(context).apply {
        text = "· 거지새끼를 위한 것 ·"
        textSize = 12f
        gravity = Gravity.CENTER
        setTextColor(0x99a1a1a6.toInt())
        minimumHeight = context.dp(48)
        setPadding(context.dp(8), context.dp(20), context.dp(8), context.dp(6))
        setOnClickListener {
            openRouterPanel.toggle()
            openRouterStart.visibility = if (openRouterPanel.visibility == VISIBLE) VISIBLE else GONE
        }
    }

    init {
        orientation = VERTICAL
        setPadding(context.dp(30), context.dp(4), context.dp(30), context.dp(24))
        addView(ImageButton(context).apply {
            setImageResource(R.drawable.back)
            contentDescription = "Back"
            background = null
            setOnClickListener { back() }
        }, LayoutParams(context.dp(48), context.dp(48)).apply { marginStart = -context.dp(18) })
        addView(heading, MATCH_PARENT, WRAP_CONTENT)
        addView(detail, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(12) })
        addView(input, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(20) })
        addView(status, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(12) })
        addView(action, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(8) })
        addView(link, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(8) })
        addView(note, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(16) })
        addView(eggLink, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(10) })
        addView(openRouterPanel, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(6) })
        addView(openRouterStart, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(8) })
    }

    private fun submit() {
        val value = input.text?.toString()?.trim().orEmpty()
        if (value.isEmpty()) {
            showError("API 키를 입력하세요.")
            return
        }
        test(value)
    }

    fun value(): String = input.text?.toString()?.trim().orEmpty()

    fun showBusy() {
        action.isEnabled = false
        action.alpha = 0.6f
        action.text = "연결 확인 중…"
        status.visibility = VISIBLE
        status.setTextColor(0xffa1a1a6.toInt())
        status.text = "API 키와 모델 연결을 확인합니다."
    }

    fun showError(message: String) {
        action.isEnabled = true
        action.alpha = 1f
        action.text = "Test connection & save"
        status.visibility = VISIBLE
        status.setTextColor(0xffff6b6b.toInt())
        status.text = message
    }

    /** Free-tier auto-switch notice: the key is already saved and the model is now gemini-4-live. */
    fun showNotice(message: String) {
        action.isEnabled = true
        action.alpha = 1f
        action.text = "무료 티어로 계속 →"
        status.visibility = VISIBLE
        status.setTextColor(0xff67b3ff.toInt())
        status.text = message
    }

    fun showIdle() {
        action.isEnabled = true
        action.alpha = 1f
        action.text = "Test connection & save"
        status.visibility = INVISIBLE
    }
}

/** Settings for model, voice, thinking depth, adaptive FPS profile and the AX debug overlay. */
internal class GeminiSettingsView(
    context: Context,
    current: LiveUiSettings,
    private val back: () -> Unit,
    private val save: (LiveUiSettings) -> Unit,
    private val changeKey: () -> Unit,
    isLive: Boolean,
    openRouterModel: String? = null,
    hasOpenRouterKey: Boolean = false,
    onPickOpenRouter: (String) -> Unit = {},
) : LinearLayout(context) {
    private val models = GeminiLiveProtocol.MODELS.map { it.id }
    private val labels = GeminiLiveProtocol.MODELS.map { "${it.label}\n${it.note}" }
    private val modelSpinner = Spinner(context).apply {
        adapter = ArrayAdapter(context, android.R.layout.simple_spinner_item, labels).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        setSelection(models.indexOf(current.model).takeIf { it >= 0 } ?: 0)
    }
    private val voiceField = context.inputField("Fola", current.voice)
    private val languageField = context.inputField("ko-KR (비우면 자동)", current.languageCode)
    private val thinkingValues = GeminiLiveProtocol.THINKING_LEVELS
    private val thinkingLabels = listOf(
        "minimal — 최저 지연 (추천 · gemini-live-1)",
        "low — 가벼운 백그라운드 추론",
        "medium — 멀티스텝 추론 (Duplex 기본)",
        "high — 깊은 추론",
    )
    private val thinkingSpinner = Spinner(context).apply {
        adapter = ArrayAdapter(context, android.R.layout.simple_spinner_item, thinkingLabels).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        setSelection(
            GeminiLiveProtocol.normalizeThinking(current.model, current.thinkingLevel)
                .let { thinkingValues.indexOf(it).coerceAtLeast(0) },
        )
    }
    private val visionModeSpinner = Spinner(context).apply {
        adapter = ArrayAdapter(context, android.R.layout.simple_spinner_item, VisionMode.entries.map { it.label }).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        setSelection(VisionMode.entries.indexOf(current.visionMode).coerceAtLeast(0))
    }
    private val visionProfileSpinner = Spinner(context).apply {
        adapter = ArrayAdapter(context, android.R.layout.simple_spinner_item, VisionProfile.entries.map { it.label }).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        setSelection(VisionProfile.entries.indexOf(current.visionProfile).coerceAtLeast(0))
    }
    private val axSwitch = Switch(context).apply {
        isChecked = current.showAxOverlay
        setTextColor(Color.WHITE)
        textSize = 14f
        text = "AX 화면 맵 오버레이 표시"
        showText = true
        setOnCheckedChangeListener { _, _ -> }
    }

    // ---- Easter egg: OpenRouter :free fallback panel (shared with the first API-key screen) ----
    val openRouterPanel = OpenRouterPanelView(
        context,
        hasOpenRouterKey,
        current.openRouterFallbackEnabled,
        openRouterModel,
        onPickOpenRouter,
    )

    init {
        orientation = VERTICAL
        setPadding(context.dp(30), context.dp(4), context.dp(30), context.dp(24))
        addView(ImageButton(context).apply {
            setImageResource(R.drawable.back)
            contentDescription = "Back"
            background = null
            setOnClickListener { back() }
        }, LayoutParams(context.dp(48), context.dp(48)).apply { marginStart = -context.dp(18) })
        addView(context.title("Gemini Live 설정"), MATCH_PARENT, WRAP_CONTENT)
        val body = LinearLayout(context).apply { orientation = VERTICAL }

        body.addView(
            context.fieldRow(
                "모델 (Gemini Live)",
                modelSpinner,
                "무료 등급 키 → Gemini 4 Live(무료 티어 · WebSocket). 유료 등급 키 → gemini-live-1 / gemini-live-duplex-1(WebRTC). 유료 모델이 거부되면 무료 티어로 자동 전환합니다.",
            ),
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(20) },
        )
        body.addView(
            context.fieldRow("보이스", voiceField, "프리셋 보이스 이름 (Fola 기본, Kore, Puck, Charon, Fenrir, Aoede, Leda, Orus, Zephyr …)"),
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(16) },
        )
        body.addView(
            context.fieldRow("언어 코드", languageField, "BCP‑47. ko‑KR이면 한국어 발음으로 고정됩니다. 비우면 모델 기본(en‑US) 조건."),
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(16) },
        )
        body.addView(
            context.fieldRow(
                "생각 수준 (thinkingLevel)",
                thinkingSpinner,
                "Live Interactions(WebRTC)는 소문자(minimal/low/medium/high). Duplex 1은 minimal을 거부합니다. gemini-4-live(WebSocket)는 이 값을 쓰지 않습니다.",
            ),
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(16) },
        )
        body.addView(
            context.fieldRow(
                "화면 전송 모드 (실시간 1 FPS 기본)",
                visionModeSpinner,
                "Continuous 1 FPS(기본): 세션이 연결되자마자 화면 프레임을 매초(1000ms) 실시간으로 전송합니다 (화면이 그대로여도 하트비트 프레임). On-Demand: 말을 시작할 때와 작업 중에만 1장씩 전송해 무료 등급 할당량을 아끼는 수동 옵션.",
            ),
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(16) },
        )
        body.addView(
            context.fieldRow(
                "화면 화질 프로필 (JPEG)",
                visionProfileSpinner,
                "프레임 해상도/품질(640~1024px, q60~72, 48 KiB 이하 자동 압축). 1 FPS 모드는 매초 하트비트 프레임을 전송하고, On-Demand만 동일 화면 해시 비교로 전송을 건너뜁니다.",
            ),
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(16) },
        )
        body.addView(
            context.fieldRow("AX 트리 오버레이", axSwitch, "켜면 Gemini가 받는 압축 UI 트리를 화면 아래에 반투명하게 표시합니다."),
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(16) },
        )
        if (isLive) {
            body.addView(
                context.label("세션 중에는 음소거·AX 맵만 즉시 적용됩니다. 모델·보이스·화면 전송 모드 변경은 다음 세션부터 적용됩니다.", 12, 0xff67b3ff.toInt())
                    .apply { gravity = Gravity.START },
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(16) },
            )
        }
        body.addView(openRouterPanel, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(18) })
        val eggButton = TextView(context).apply {
            text = "· 그지를 위한 메뉴 ·"
            textSize = 11f
            setTextColor(0x55a1a1a6)
            setPadding(context.dp(8), context.dp(16), context.dp(8), context.dp(4))
            setOnClickListener { openRouterPanel.toggle() }
        }
        body.addView(eggButton, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(8) })
        addView(body, MATCH_PARENT, WRAP_CONTENT)
        addView(context.pill("저장", tap = ::submit), LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(24) })
        addView(context.pill("API 키 변경", false, changeKey), LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(12) })
    }

    private fun submit() {
        val modelIndex = modelSpinner.selectedItemPosition.coerceIn(0, models.size - 1)
        val thinkingIndex = thinkingSpinner.selectedItemPosition.coerceIn(0, thinkingValues.size - 1)
        val modeIndex = visionModeSpinner.selectedItemPosition.coerceIn(0, VisionMode.entries.size - 1)
        val profileIndex = visionProfileSpinner.selectedItemPosition.coerceIn(0, VisionProfile.entries.size - 1)
        save(
            LiveUiSettings(
                model = models[modelIndex],
                voice = voiceField.text?.toString()?.trim().orEmpty().ifEmpty { GeminiLiveProtocol.DEFAULT_VOICE },
                languageCode = languageField.text?.toString()?.trim().orEmpty(),
                thinkingLevel = thinkingValues[thinkingIndex],
                visionMode = VisionMode.entries[modeIndex],
                visionProfile = VisionProfile.entries[profileIndex],
                showAxOverlay = axSwitch.isChecked,
                openRouterKeyInput = openRouterPanel.keyText(),
                openRouterFallbackEnabled = openRouterPanel.fallbackEnabled(),
            ),
        )
    }

    fun showOpenRouterModel(id: String?) = openRouterPanel.showOpenRouterModel(id)

    fun showOpenRouterStatus(text: String) = openRouterPanel.showOpenRouterStatus(text)
}
