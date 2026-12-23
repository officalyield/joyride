# Joyride Gemini Live ⚡

**Gemini Live 전용 초고속 포크** — 원본 [fundotinc/joyride](https://github.com/fundotinc/joyride) (MIT)의 Android 껍데기(호일 파우치 오프닝, Joy 오브, 포인터/잉크 오버레이, 홈 위젯, Quick Settings 타일, 접근성 서비스 `Joyride Controls`)는 그대로 살리고, ChatGPT/Skydive 엔진을 **Gemini Live Interactions WebRTC 전용 엔진**으로 완전히 갈아엎었습니다.

> 이 프로젝트는 Google 또는 OpenAI와 제휴/후원 관계가 없습니다. 원본 Joyride © fun.inc (MIT License) — `LICENSE` 유지.

---

## 핵심 특징

### 1. Gemini Live Interactions WebRTC (기본 · 메인 엔진)
- **엔드포인트 (`v1beta`)** — 2026-12-23 공식 문서·SDK 소스로 검증:
  - `POST https://generativelanguage.googleapis.com/v1beta/interactions` (`x-goog-api-key`, `store: false`) → `{ "id": "..." }`
  - (선택) `POST /v1beta/interactions/{id}/auth_tokens` → 단기 `auth_tokens/...` 토큰
  - `POST /v1beta/interactions/{id}:webrtc` — `{ "offer_sdp": "..." }` → `{ "answer_sdp": "..." }`
  - 클라이언트가 SDP offer **전에** `"events"` DataChannel을 만들고, JSON 이벤트를 교환합니다.
- **모델**: `gemini-live-1` (GA 기본, 한국어 70+ 언어, `thinking_level: "minimal"` 기본) · `gemini-live-duplex-1` (풀듀플렉스 v1beta 옵션, `low/medium/high`, `minimal` 자동 보정). WebRTC Live Interactions는 **유료 등급 Gemini API 키**가 필요하고, 무료 키는 아래 `gemini-4-live` BidiGenerateContent WebSocket으로 자동 전환됩니다.
- **HTTP 400 수정**: 이전 버전은 검증되지 않은 `generation_config.audio_config`를 보내 유효한 키도 `HTTP 400 Unknown name "audio_config"`로 실패했습니다. 지금은 검증된 `thinking_level` + `speech_config` 배열만 보내고, 실패 시 Google의 실제 `error.message`를 항상 에러 문구에 붙입니다.
- **무료 티어 자동 폴백 (`gemini-4-live` · BidiGenerateContent WebSocket)**:
  - 엔드포인트 `wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=…`
  - `setup`: `model: models/gemini-4-live`, `generationConfig.responseModalities: ["AUDIO"]`, `speechConfig.voiceConfig.prebuiltVoiceConfig.voiceName`, `systemInstruction`, `tools: [{ functionDeclarations }]`, `inputAudioTranscription`/`outputAudioTranscription`
  - 오디오: `AudioRecord` 16 kHz 모노 PCM16(`VOICE_COMMUNICATION` + `AcousticEchoCanceler`) → `realtimeInput.audio`(`audio/pcm;rate=16000`) 40 ms 청크, 음소거 시 `audioStreamEnd`. 출력은 `AudioTrack` 24 kHz 모노 PCM16 저지연 스트리밍 ← `serverContent.modelTurn.parts[].inlineData`, `interrupted` 시 즉시 플러시.
  - 영상·도구·오버레이·`SafetyGate`·컴팩트 AX 트리·`OnDemandVisionGate`는 WebRTC 엔진과 100% 동일한 파이프라인을 재사용합니다(`realtimeInput.video`, `toolCall.functionCalls[]` → `toolResponse.functionResponses[]`).
  - **`Test connection & save` (`GeminiLiveConnectionProbe`)**: 먼저 `GET /v1beta/models`로 키 자체를 검증 → `gemini-4-live`면 바로 저장 가능 → 유료 모델(`gemini-live-1`/`gemini-live-duplex-1`)이 HTTP 400/403/429로 거부되면 키를 저장하고 모델을 `gemini-4-live`로 자동 전환한 뒤 사유(Google 메시지)를 보여 줍니다.
  - **세션 시작 (`SkydiveForeground`)**: 유료 WebRTC `POST /v1beta/interactions`가 HTTP 400/403/429로 실패하면 같은 웜 캡처·오버레이·도구 실행기 위에서 `GeminiBidiLiveSession`으로 **1회** 자동 전환하고 한국어로 짧게 알립니다.
- **보이스**: 기본 `Fola` (공식 기본값), 언어 `ko-KR`. `speech_config`는 배열 규격 `[{ "voice": "...", "language": "..." }]`.
- **오디오**: Joyride의 WebRTC 스택(`JavaAudioDeviceModule` + 하드웨어 AEC/NS)으로 **Opus RTP 트랙** 송수신. 음소거는 `micTrack.enabled=false`로만 처리(WebRTC DataChannel에서 `input.audio.*`는 서버가 거부).
- **영상**: 연속 RTP 비디오 트랙을 붙이지 않고, **On-Demand Burst Vision** 게이트가 허용한 순간에만 `input.video.append` JPEG(DataChannel, raw < 48 KiB)로 보냅니다. → 유휴 시 **0프레임**.
- **네이티브 도구 호출**: `function_call` ↔ `function_result` (`call_id`, `name`, `is_error`, `result`). 13개 도구:
  `tap_element`, `tap_xy`, `long_press`, `swipe`, `scroll`, `press_global`, `open_app`, `type_text`, `point_at`, `draw_ink`, `clear_ink`, `refresh_screen`, `wait_ms`.
  JSON-in-text 파싱 없이 strict한 `{ "type": "function", "name", "description", "parameters" }` 스키마(소문자 JSON Schema 타입).
- **세션 수명**: `interaction.requires_reconnection` 수신 시 로컬 오디오 트랙·마이크를 유지한 채 같은 `interaction.id`로 새 SDP 핸드셰이크(PeerConnection + DataChannel만 재생성, 최대 3회 재시도). `interaction.status_update(idle)`·`output.transcript.*`·`output.interrupted`·`error` 처리. `usage_update`/`step.*`는 안전 무시.

### 2. On-Demand Burst Vision (무료 등급 할당량 절약 — 기본)
> **"화면을 계속 쏘지 말고, 사용자가 말을 시작할 때랑 작업할 때만 쏘게 해 — 난 무료유저야"**
- **화면 공유는 세션 내내 유지**(MediaProjection + VirtualDisplay + ImageReader), 최신 프레임이 항상 메모리에 **웜(warm)** 상태 → 0ms 급 캡처.
  - MediaProjection 권한을 거부하거나 도중에 중지되면 자동으로 `AccessibilityService.takeScreenshot()` 폴백(무팝업).
- **전송만 게이트**: `OnDemandVisionGate` 상태 머신
  - `IDLE` → **0 FPS · 0프레임**
  - 사용자 말 시작(`output.transcript.start(source=user)` / 사용자 델타 / `output.interrupted`) → **1프레임** (같은 발화 동안 디바운스, 발화 간 2초 쿨다운)
  - 작업 중(`function_call`) → UI 변경 도구 실행 후 스마트 정착 폴링(최소 90ms, 최대 600ms, 조용 70ms) → **액션당 1프레임**, 프레임 해시(`FrameHash` 16×16 luma)로 동일 화면이면 생략
  - `refresh_screen` → 강제 1프레임, `wait_ms` → 화면이 바뀐 경우에만 1프레임
  - `interaction.status_update → idle` + 대기 중 `function_call` 없음 → 즉시 **0 FPS** 복귀
- JPEG은 640/768/1024px · q60~72 프로필(Eco/Balanced/Turbo) + 품질→해상도 자동 강하로 **DataChannel 64 KiB SCTP 한도 이하**(base64 팽창·JSON 봉투까지 계산해 raw 약 47 KiB)를 보장.
- 설정에서 `Continuous 1 FPS`(유료 등급용 옵션)로 전환 가능. 기본값은 `On-Demand 절약`.
- 홈/옵션 메뉴에 **전송한 화면 프레임 수**(`framesSent`)를 표시해 얼마나 아꼈는지 확인 가능.

### 3. 빠르고 정확한 제어 코어 (원본 Skydive 초월 목표)
- **컴팩트 AX 트리**: `#N [Role] "text" (cx,cy) [flags]` — 0..1000 정규화 좌표, 중복 제거, 컨테이너 제외, `#id` 정확 탭(가장 작은 클릭 가능 노드의 `ACTION_CLICK` 우선 → 실패 시 같은 좌표의 `dispatchGesture` 탭 70 ms 폴백). 모든 도구 응답에 최신 AX 상태 포함(`tree_changed` + `CompactAxTree.NO_CHANGE`, 앱 전환 시 `before_package → after_package`).
- **스마트 UI 정착 폴링**: `windowContentChanged`/`viewScrolled` 이벤트 + contentVersion 추적, 내용이 바뀌고 조용해지는 즉시 종료(고정 2초 슬립 없음, 최소 90ms 플로어, 최대 600ms).
- **안전 게이트 (`SafetyGate.kt`, 온디바이스 강제)**:
  - 비밀번호/PIN/OTP/CVC/카드번호 필드(`inputType 0x81/0x91/0xe1/0x12`, 힌트·viewId·password 플래그)에는 `type_text` **무조건 차단**.
  - 결제/송금/삭제/제거/초기화/로그아웃/transfer/delete/uninstall 등 위험 동작은 접근성 오버레이 **물리 확인 탭**을 받아야만 진행.
- **암호화 키 저장**: Gemini API 키와 OpenRouter API 키 모두 `AndroidKeyStore` AES-256-GCM(alias 분리)으로 암호화 저장.

### 4. 이스터에그: `그지를 위한 메뉴` / `거지새끼를 위한 것` — OpenRouter `:free` 폴백
- **첫 API 키 화면 맨 아래의 `· 거지새끼를 위한 것 ·`** 을 누르면 같은 OpenRouter `:free` 패널(키 입력 · `그지 폴백 사용` 스위치 · 자동 선택 모델 · `다시 고르기 / 테스트` · `OpenRouter :free 저장하고 바로 시작`)이 열립니다. **Gemini API 키 없이도** 모델을 자동 선택해 저장하고 바로 세션을 시작합니다.
- 설정 맨 아래의 **`· 그지를 위한 메뉴 ·`** 도 같은 패널을 엽니다(기본은 꺼짐 · 기본 엔진은 항상 Gemini Live).
- **암호화된 OpenRouter API 키** 입력 + `그지 폴백 사용` 스위치 + **`다시 고르기 / 테스트`** 버튼.
- **`OpenRouterFreePicker.kt`**:
  - `https://openrouter.ai/api/v1/models`를 동적 조회(10분 캐시, 오프라인 시 큐레이션 목록).
  - `:free`(또는 prompt·completion 가격 $0) + **이미지 입력 가능(비전)** 이 필수 기본 필터. 그 위에서 **속도 > 지능 > audio > live** 우선순위의 자리값 티어 점수로 자동 선택: `점수 = 속도(0..99)×10,000 + 지능(0..99)×100 + audio(0..9)×10 + live(0..9)` → 상위 티어 1점이 하위 티어 전체를 항상 이깁니다.
    - **1 속도**: `flash/lite/mini/nano/instant/turbo/fast/haiku/small/tiny/micro…` 이름 토큰(단어 경계 매칭이라 `gemini`는 `mini`로 오인하지 않음), 작은 파라미터 티어(≤8B·≤15B·≤30B), 저지연·고처리량 힌트 가점 / `pro·max·ultra·opus·thinking·reasoning·r1·o1~o4`·70B 초과는 감점.
    - **2 지능**: 모델 패밀리(gemini/gpt/claude/deepseek/qwen/llama…), 파라미터 티어, reasoning 키워드, 플래그십 토큰, 네이티브 도구 지원, 컨텍스트 길이, 최신성.
    - **3 audio**: 네이티브 audio 입력(+6)·출력(+3) 모달리티.
    - **4 live**: `live/realtime/duplex/omni/native-audio/streaming` 힌트(이름·설명).
  - UI에 **현재 자동 선택된 모델** · 점수 · 온/오프라인 출처 표시.
- **`OpenRouterFallbackSession.kt`** (토글 시에만 활성):
  - 동일한 **웜 MediaProjection 버퍼 + On-Demand Burst Vision 게이트 + 컴팩트 AX 트리 + `SafetyGate` + Joyride 오버레이**를 그대로 공유.
  - **지속 OkHttp HTTP/2 연결 풀 + SSE 스트리밍(`stream: true`)**으로 첫 토큰 지연 최소화.
  - 네이티브 OpenAI `tools` 호출 우선(`toolsToOpenAi`), 도구 미지원 모델은 엄격한 컴팩트 JSON(`{"tool":"...","arguments":{...}}` / `{"speak":"..."}`) 폴백.
  - **제로 스톨 페일오버**: `429/404/5xx/타임아웃` → 즉시 다음 순위 `:free` 모델로 재시도 + 실패 모델 60초 쿨다운 기억 → 다음 턴도 지연 없음.
  - 음성: Android `SpeechRecognizer(ko-KR)` + `TextToSpeech`. 선택 모델이 `audio` 입력을 지원하면 최근 8초 16kHz PCM16을 WAV(`input_audio`)로 함께 첨부(`OpenRouterAudio.kt`).

---

## 프로젝트 구조

```
joyride-gemini-live/
├─ app/                                   # Android 앱 (applicationId: inc.fun.joyride.gemini)
│  ├─ src/main/java/inc/fun/joyride/
│  │  ├─ MainActivity.kt                  # 페이지 전환, 키 테스트, MediaProjection 요청, 설정 저장, OpenRouter 픽커
│  │  └─ art/GeminiSetupViews.kt          # API 키 온보딩 · Gemini 설정 · 그지를 위한 메뉴(이스터에그)
│  ├─ src/main/res/xml/accessibility.xml  # canTakeScreenshot(폴백 캡처) + windowContentChanged/viewScrolled
│  └─ src/test/java/inc/fun/joyride/      # JUnit 테스트 18개 클래스 (92개 테스트)
├─ kernel/service/src/inc/fun/joyride/
│  ├─ live/
│  │  ├─ GeminiLiveProtocol.kt            # Live Interactions REST/SDP/DataChannel 프로토콜 (순수 Kotlin)
│  │  ├─ GeminiLiveSession.kt             # WebRTC 오디오 + "events" DataChannel + 재연결 (LiveEngine)
│  │  ├─ GeminiLiveTools.kt               # 13개 function 도구 선언/인자 헬퍼
│  │  ├─ GeminiLiveToolExecutor.kt        # 도구 실행, 스마트 정착 폴링, AX 포함 function_result
│  │  ├─ GeminiLiveSettings.kt            # AndroidKeyStore AES-GCM (Gemini/OpenRouter 키), 설정
│  │  ├─ GeminiLiveSystemPrompt.kt        # 한국어/영어 초고속 폰 제어 시스템 프롬프트 (+Duplex 애드endum)
│  │  ├─ GeminiLiveConnectionProbe.kt     # "Test connection" — Live Interactions 세션 생성 후 즉시 취소
│  │  ├─ CompactAxTree.kt / CoordinateMapper.kt / AccessibilityAxReader.kt
│  │  ├─ SafetyGate.kt                    # 비밀번호/OTP 입력 차단 + 위험 동작 물리 확인
│  │  ├─ OnDemandVision.kt                # OnDemandVisionGate 상태머신 + FrameHash
│  │  ├─ OnDemandScreenCapture.kt         # 웜 MediaProjection 버퍼 + takeScreenshot 폴백 + JPEG<48KiB(자동 계산)
│  │  ├─ VisionProfile.kt                 # VisionMode(ON_DEMAND/CONTINUOUS), VisionProfile(Eco/Balanced/Turbo)
│  │  ├─ OpenRouterFreePicker.kt          # :free 비전 모델 파싱·랭킹·페일오버·SSE 스트림 누적기
│  │  ├─ OpenRouterAudio.kt               # PCM16 링버퍼 + WAV 인코더 + 멀티모달 파트
│  │  ├─ OpenRouterFallbackSession.kt     # 이스터에그 OpenRouter :free 폴백 엔진 (LiveEngine)
│  │  └─ LiveEngine.kt                    # 공통 엔진 인터페이스
│  └─ skydive/
│     ├─ SkydiveForeground.kt             # 세션 호스트 (엔진 선택, 비전 파이프라인, 오버레이)
│     ├─ SkydiveWindows.kt                # AccessibilityService (제스처, AX, takeScreenshot 폴백)
│     ├─ SkydiveOverlays.kt / SkydivePointer.kt / SkydiveInk.kt / SkydiveGesture.kt / SkydiveEditor.kt
│     └─ SessionMicrophone.kt             # 음소거 상태 머신 (micTrack.enabled 제어)
├─ .github/workflows/android-apk.yml      # JDK 21 + Android SDK 37 + Gradle 캐시 + APK 아티팩트
└─ LICENSE                                # 원본 MIT License 유지
```

---

## 빌드 · 설치

요구 도구: **JDK 21**, **Android SDK Platform 37.0 / Build-Tools 37.0.0**, Gradle Wrapper 9.6.1 (AGP 9.4.1, Kotlin 2.3.10, minSdk 33).

```bash
export JAVA_HOME=/path/to/jdk-21
export ANDROID_HOME=/path/to/android-sdk
./gradlew testDebugUnitTest --console=plain     # 단위 테스트
./gradlew assembleDebug --console=plain         # app/build/outputs/apk/debug/app-debug.apk
```

- **Debug APK**: `app/build/outputs/apk/debug/app-debug.apk` (applicationId `inc.fun.joyride.gemini.debug`, 원본 Joyride와 공존 가능).
- **Release**: `GEMINI_KEYSTORE`, `GEMINI_KEYSTORE_PASSWORD`, (선택) `GEMINI_KEY_ALIAS`, `GEMINI_KEY_PASSWORD` 환경변수를 주면 서명됩니다. 없으면 unsigned release APK가 생성됩니다.
- **GitHub Actions**: `Android APK` 워크플로가 푸시/PR/수동 실행 시 테스트 후 debug+release APK를 빌드해 `joyride-gemini-live-apk` 아티팩트로 업로드합니다.

### 기기 설치 및 사용
1. `adb install -r app/build/outputs/apk/debug/app-debug.apk`
2. 앱 실행 → 접근성 설정에서 **Joyride Controls** 사용 → **Gemini API 키** 붙여넣고 `Test connection & save`. 무료 등급 키도 동작하며(자동으로 `gemini-4-live` 무료 티어 WebSocket), 유료 등급 키는 `gemini-live-1` WebRTC로 연결됩니다. Gemini 키가 없으면 첫 화면 맨 아래 `· 거지새끼를 위한 것 ·`에서 OpenRouter `:free`로 바로 시작하세요.
3. Joyride 오브/위젯/타일로 세션 시작 → 마이크 권한 허용 → 화면 공유(MediaProjection) 동의(거부해도 접근성 스크린샷 폴백으로 동작) → 말로 지시.
4. 무료 등급 절약: 설정에서 `On-Demand 절약`(기본) 유지.

---

## 검증 상태
- **로컬 검증 완료**: `./gradlew testDebugUnitTest` — 19개 테스트 클래스 / 103개 테스트 모두 통과 (그중 `inc.fun.joyride.live.*` 8개 클래스 / 67개). `./gradlew assembleDebug` — 약 29 MB debug APK 생성 확인. `./gradlew compileReleaseKotlin` 성공.
- **로컬 미검증**: 실제 기기에서의 Bidi WebSocket/WebRTC 미디어 실주행, 무료 키 실호출(네트워크/키 필요), `assembleRelease`의 R8 최소화 단계(이 샌드박스의 Gradle 데몬 JVM이 R8 중 크래시 — 코드 컴파일은 통과).
- **문서 검증 시점**: 2026-12-23. Gemini Live Interactions API는 `v1beta` 실험적 단계이므로 변경될 수 있습니다.

## 라이선스
MIT — 원본 Joyride (© fun.inc) 저작권·라이선스 유지. `LICENSE` 참고.
