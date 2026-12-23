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
import android.widget.TextView
import android.widget.Spinner
import android.widget.Switch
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

/** Clean Gemini Live API key onboarding: paste → real Live Interactions create test → encrypted save. */
internal class KeySetupView(
    context: Context,
    private val back: () -> Unit,
    private val test: (String) -> Unit,
    private val getKey: () -> Unit,
    editing: Boolean,
) : LinearLayout(context) {
    private val heading = context.title(if (editing) "Gemini Live API 키 변경" else "I'm powered by Gemini Live")
    private val detail = context.label(
        if (editing) "새 API 키를 입력하고 연결을 확인한 뒤 저장합니다."
        else "Google AI Studio(유료 등급)에서 발급받은 Gemini API 키를 붙여넣으세요. WebRTC 직결로 음성·화면이 Google Gemini Live에 흐릅니다. 키는 AndroidKeyStore AES‑GCM으로 암호화되어 이 기기에만 저장됩니다.",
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
        "세션 중 마이크 오디오(RTP Opus)와 화면 비디오(RTP H.264)가 WebRTC로 Google Gemini Live에 직접 전송됩니다. 화면 공유는 시작할 때마다 한 번 더 동의합니다.",
        12,
        0xff7d7d86.toInt(),
    ).apply { gravity = Gravity.START }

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
        action.text = "Gemini Live 연결 확인 중…"
        status.visibility = VISIBLE
        status.setTextColor(0xffa1a1a6.toInt())
        status.text = "Live Interactions 세션을 생성해 API 키와 모델을 확인합니다."
    }

    fun showError(message: String) {
        action.isEnabled = true
        action.alpha = 1f
        action.text = "Test connection & save"
        status.visibility = VISIBLE
        status.setTextColor(0xffff6b6b.toInt())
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
    private val openRouterModel: String? = null,
    private val hasOpenRouterKey: Boolean = false,
    private val onPickOpenRouter: (String) -> Unit = {},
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

    // ---- Easter egg: OpenRouter :free fallback panel ------------------------------------
    private val openRouterKeyField = context.inputField(
        if (hasOpenRouterKey) "저장됨 — 새 키 입력 시 교체" else "sk-or-v1-...",
        "",
    )
    private val openRouterSwitch = Switch(context).apply {
        isChecked = current.openRouterFallbackEnabled
        setTextColor(Color.WHITE)
        textSize = 14f
        text = "그지 폴백 사용 (OpenRouter :free · 기본 엔진은 Gemini Live WebRTC)"
        showText = true
        setOnCheckedChangeListener { _, _ -> }
    }
    private val openRouterModelLabel = TextView(context).apply {
        textSize = 13f
        setTextColor(0xff67b3ff.toInt())
        text = "현재 자동 선택된 모델: " + (openRouterModel?.takeIf { it.isNotBlank() } ?: "아직 없음 — 다시 고르기/테스트를 눌러 주세요")
    }
    private val openRouterStatus = TextView(context).apply {
        textSize = 12f
        setTextColor(0xffa1a1a6.toInt())
        visibility = GONE
    }
    private val openRouterPickButton = Button(context).apply {
        text = "다시 고르기 / 테스트"
        setOnClickListener {
            openRouterStatus.visibility = VISIBLE
            openRouterStatus.text = "OpenRouter :free 모델 목록을 확인하고 속도 > 지능 > audio > live 순으로 :free 비전 모델을 고릅니다…"
            onPickOpenRouter(openRouterKeyField.text?.toString()?.trim().orEmpty())
        }
    }
    private val openRouterPanel = LinearLayout(context).apply {
        orientation = VERTICAL
        visibility = GONE
        setPadding(context.dp(14), context.dp(14), context.dp(14), context.dp(14))
        setBackgroundColor(0x14ffffff)
        addView(context.label("그지를 위한 무료 폴백 (OpenRouter :free)", 15, Color.WHITE))
        addView(
            context.label(
                "이 메뉴는 이스터에그예요. Gemini Live 없이도 OpenRouter :free 비전 모델(:free + 이미지 필수 기본 · 속도 > 지능 > audio > live 순 자동 선택)로 화면을 보고 조작합니다. " +
                    "음성은 Android 음성인식(ko-KR)+TTS로 듣고 말하며, 오디오 입력을 지원하는 모델이면 최근 8초 녹음(WAV)도 함께 보냅니다. " +
                    "429/503/404/타임아웃이면 다음 :free 모델로 즉시 넘어가고 60초 동안 식혀 둡니다.",
                12,
                0xffa1a1a6.toInt(),
            ),
            LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(6) },
        )
        addView(openRouterKeyField, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(10) })
        addView(openRouterSwitch, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(10) })
        addView(openRouterModelLabel, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(8) })
        addView(openRouterPickButton, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(8) })
        addView(openRouterStatus, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(6) })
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
        addView(context.title("Gemini Live 설정"), MATCH_PARENT, WRAP_CONTENT)
        val body = LinearLayout(context).apply { orientation = VERTICAL }

        body.addView(
            context.fieldRow(
                "모델 (Live Interactions · WebRTC)",
                modelSpinner,
                "WebRTC가 기본 전송입니다. Gemini Live 1(GA)은 한국어·멀티스텝 도구 호출에 최적, Duplex 1은 겹쳐 말하는 풀듀플렉스(영어 최적화).",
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
                "Live Interactions는 소문자(minimal/low/medium/high). Duplex 1은 minimal을 거부합니다.",
            ),
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(16) },
        )
        body.addView(
            context.fieldRow(
                "화면 전송 모드 (무료 등급 절약)",
                visionModeSpinner,
                "On-Demand(기본): 화면 공유는 계속 유지하지만 프레임은 사용자가 말을 시작할 때와 작업(도구 호출) 중에만 1장씩 전송합니다. 유휴 상태에서는 0프레임.",
            ),
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(16) },
        )
        body.addView(
            context.fieldRow(
                "화면 화질 프로필 (DataChannel JPEG)",
                visionProfileSpinner,
                "input.video.append 프레임 해상도/품질(640~1024px, q60~72, 48 KiB 이하 자동 압축). 화면이 그대로면 해시 비교로 전송을 건너뜁니다.",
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
            setOnClickListener {
                openRouterPanel.visibility = if (openRouterPanel.visibility == VISIBLE) GONE else VISIBLE
            }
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
                openRouterKeyInput = openRouterKeyField.text?.toString()?.trim().orEmpty(),
                openRouterFallbackEnabled = openRouterSwitch.isChecked,
            ),
        )
    }

    fun showOpenRouterModel(id: String?) {
        openRouterModelLabel.post {
            openRouterModelLabel.text = "현재 자동 선택된 모델: " + (id?.takeIf { it.isNotBlank() } ?: "없음 — :free 비전 모델을 찾지 못했습니다")
        }
    }

    fun showOpenRouterStatus(text: String) {
        openRouterStatus.post {
            openRouterStatus.visibility = VISIBLE
            openRouterStatus.text = text
        }
    }
}
