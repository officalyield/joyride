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
- **영상 (기본: 실시간 Continuous 1 FPS)**: 세션이 연결되자마자 **매초(1000 ms) 신선한 JPEG을 `input.video.append`(DataChannel, raw < 48 KiB)로 실시간 전송**합니다. 화면이 그대로여도 하트비트 프레임을 계속 쏘아 모델이 "화면이 안 보여요 / 갱신해 볼게요"라고 멈추지 않습니다. 유료 WebRTC(`GeminiLiveSession`)와 무료 티어 WebSocket(`GeminiBidiLiveSession`) 모두 동일합니다. (수동으로 `On-Demand 절약` 선택 가능)
- **네이티브 도구 호출**: `function_call` ↔ `function_result` (`call_id`, `name`, `is_error`, `result`). 20개 도구(v7):
  `tap_element`, `tap_xy`, `double_tap`, `long_press`, `drag`, `swipe`, `pinch`, `scroll`, `press_global`, `press_key`, `open_app`, `type_text`, `editor_action`, `point_at`, `draw_ink`, `draw_strokes`, `clear_ink`, `refresh_screen`, `wait_ms`, `batch`.
  JSON-in-text 파싱 없이 strict한 `{ "type": "function", "name", "description", "parameters" }` 스키마(소문자 JSON Schema 타입). 3개 엔진(WebRTC · Bidi WS · OpenRouter)이 `GeminiLiveTools.declarations()` 하나를 공유합니다.
- **v7 복합 작업 도구** (모두 `GestureGeometry.kt` / `BatchSteps.kt` / `KeyComboParser.kt` 순수 헬퍼로 단위 테스트):
  - `drag` — `hold_ms` 눌러잡기(아이콘·드래그 핸들·3D 기즈모) → 이징 샘플링 경로로 드래그 → 릴리스. 커서가 실제 경로를 실시간 추적.
  - `draw_strokes` — 최대 12개 스트로크·스트로크당 120점, 중점 `quadTo` 베지어 스무딩으로 손그림 곡선.
  - `pinch` — 두 손가락 줌·회전(`rotate_deg`, +시계방향)·팬(`pan_dx`, `pan_dy`) 동시 스트로크 2개.
  - `double_tap`(단어/객체 선택), `type_text` `mode: paste|replace|append`+`press_enter`(멀티라인 코드는 클립보드 페이스트, 이전 클립보드 복원), `editor_action`(select_all/copy/paste/cut/undo/redo/enter/clear/move_cursor), `press_key`(내장 경량 `JoyrideIme` 또는 접근성 폴백), `batch`(최대 12단계 순차 실행, 중첩 불가, 단계별 `SafetyGate`, 마지막에 신선한 AX 트리 1개).
  - 도구 실행 배지(`▶ ...`)는 logcat에만 기록하고 상단 `SkydiveAnnouncement` 배너에는 띄우지 않습니다(배너는 실제 AI 발화·인사·전사만).
- **세션 수명**: `interaction.requires_reconnection` 수신 시 로컬 오디오 트랙·마이크를 유지한 채 같은 `interaction.id`로 새 SDP 핸드셰이크(PeerConnection + DataChannel만 재생성, 최대 3회 재시도). `interaction.status_update(idle)`·`output.transcript.*`·`output.interrupted`·`error` 처리. `usage_update`/`step.*`는 안전 무시.

### 2. 실시간 Continuous 1 FPS 화면 스트림 (기본) + On-Demand 절약 (수동 옵션)
> **"절약이고 뭐고 1fps로 실시간 쏴줘."**
- **기본값은 `CONTINUOUS` (1 FPS)**: `VisionMode.DEFAULT = CONTINUOUS`, `GeminiLiveSettings.visionMode` 기본값 · `OnDemandVisionGate` 기본값 모두 CONTINUOUS. 기존 설치에 저장된 `ON_DEMAND` 기본값은 1회성 prefs 마이그레이션(`vision_default_migrated_1fps`)으로 CONTINUOUS로 자동 전환되며, 이후 사용자가 설정에서 직접 `On-Demand 절약`으로 되돌리면 그 선택이 유지됩니다.
- **연결 즉시 시작**: `SkydiveForeground.onConnected`가 `vision?.start()` 직후 `vision?.startContinuous()`를 호출 → 첫 프레임을 **바로(0 ms)** 전송하고, 이후 마지막 전송 시각 기준 **1000 ms마다** 자가 스케줄링 루프(`OnDemandScreenCapture.continuousRunnable`)로 새 프레임을 쏩니다. 말 시작/도구 상태를 기다리지 않고, 화면 해시가 같아도 건너뛰지 않습니다(1 FPS 하트비트). WebRTC(유료) · Bidi WebSocket(무료 티어) · 재연결 후 모두 동일. 연결 재사용 시 MediaProjection 토큰을 다시 쓰지 않도록 `start()`는 1회만 초기화합니다.
- **화면 공유는 세션 내내 유지**(MediaProjection + VirtualDisplay + ImageReader), 최신 프레임이 항상 메모리에 **웜(warm)** 상태 → 0ms 급 캡처.
  - MediaProjection 권한을 거부하거나 도중에 중지되면 자동으로 `AccessibilityService.takeScreenshot()` 폴백(무팝업).
- **On-Demand 절약 모드 (수동 선택 가능)**: `OnDemandVisionGate` 상태 머신이 `IDLE` → **0 FPS**; 사용자 말 시작 → **1프레임**(발화 간 2초 쿨다운); 작업 중(`function_call`) → 액션당 1프레임(동일 화면 해시 생략); `refresh_screen` → 강제 1프레임; `interaction.status_update → idle` → **0 FPS** 복귀.
- JPEG은 640/768/1024px · q60~72 프로필(Eco/Balanced/Turbo) + 품질→해상도 자동 강하로 **DataChannel 64 KiB SCTP 한도 이하**(base64 팽창·JSON 봉투까지 계산해 raw 약 47 KiB)를 보장.
- 홈/옵션 메뉴에 **전송한 화면 프레임 수**(`framesSent`) 표시.
- **"화면 갱신" 스톨 완전 차단**: 시스템 프롬프트가 "You continuously receive a live 1 FPS screen stream … NEVER stall or complain about refreshing the screen" 규칙을 넣고, `StallGuard`가 `화면 갱신 / 화면을 갱신 / 새로고침 / 화면 다시 / 화면을 확인 / 화면이 안 보 / 안 보이네 / 보이지 않` 같은 핵심 멈춤 문구를 감지해 도구 호출이 없는 턴이면 즉시 **새 AX 트리 + 강제 새 스크린샷**으로 조용히 재촉합니다. 도구 결과는 항상 신선한 `state.ax` 트리를 담고 `"UI tree unchanged"` 같은 부정 문구 대신 중립적인 `· done` / `· screen updated`만 반환합니다. OpenRouter 폴백은 매 사용자 턴 · 매 도구 라운드마다 게이트/해시와 무관하게 강제 새 웜 프레임 + 새 AX 트리를 첨부합니다.

### 3. 빠르고 정확한 제어 코어 (원본 Skydive 초월 목표)
- **컴팩트 AX 트리**: `#N [Role] "text" (cx,cy) [flags]` — 0..1000 정규화 좌표, 중복 제거, 컨테이너 제외, `#id` 정확 탭(가장 작은 클릭 가능 노드의 `ACTION_CLICK` 우선 → 실패 시 같은 좌표의 `dispatchGesture` 탭 70 ms 폴백). 모든 도구 응답에 최신 AX 상태 포함(`tree_changed` + `CompactAxTree.NO_CHANGE`, 앱 전환 시 `before_package → after_package`).
- **스마트 UI 정착 폴링**: `windowContentChanged`/`viewScrolled` 이벤트 + contentVersion 추적, 내용이 바뀌고 조용해지는 즉시 종료(고정 2초 슬립 없음, 최소 90ms 플로어, 최대 600ms).
- **안전 게이트 (`SafetyGate.kt`, 온디바이스 강제)**:
  - 비밀번호/PIN/OTP/CVC/카드번호 필드(`inputType 0x81/0x91/0xe1/0x12`, 힌트·viewId·password 플래그)에는 `type_text` **무조건 차단**.
  - 결제/송금/삭제/제거/초기화/로그아웃/transfer/delete/uninstall 등 위험 동작은 접근성 오버레이 **물리 확인 탭**을 받아야만 진행.
- **암호화 키 저장**: Gemini API 키와 OpenRouter API 키 모두 `AndroidKeyStore` AES-256-GCM(alias 분리)으로 암호화 저장.
- **스피커폰 오디오 라우팅 (`AudioRouter.kt`, 3개 엔진 공통)**: `MODE_IN_COMMUNICATION` + 음성 통신 포커스 요청 후, API 31+는 `availableCommunicationDevices`에 블루투스/유선/USB/BLE 헤드셋이 없을 때만 `setCommunicationDevice(BUILTIN_SPEAKER)`(+`isSpeakerphoneOn=true` 보강)로 스피커폰을 강제합니다. 헤드셋이 연결돼 있으면 그 라우트를 존중합니다. API<31은 `isSpeakerphoneOn` 플래그로 동일 처리합니다. WebRTC 연결/재연결(`onConnected`/`onReconnected` + 350ms 뒤)마다 재적용하고 세션 `end()`에서 모드·스피커폰·포커스를 원복합니다. Bidi `AudioTrack`은 `USAGE_VOICE_COMMUNICATION`(스피커폰 통신 디바이스), OpenRouter TTS는 `USAGE_MEDIA`로 재생합니다. (매니페스트 `MODIFY_AUDIO_SETTINGS` 추가)
- **셀프 에코 / 끼어들기 무한루프 차단**: Bidi는 `AudioRecord(VOICE_COMMUNICATION)` + 하드웨어 AEC/NS를 `MODE_IN_COMMUNICATION`에서 사용하고, 모델 발화 재생 중(+300ms 테일)에는 에코로 들어온 입력 전사로 화면 UI 텍스트를 다시 주입하지 않습니다. 4초 안에 `interrupted`가 2회 이상 반복되면(자기 스피커 소리로 끼어들기 루프) 다음 발화가 끝날 때까지(+350ms)만 마이크 전송을 잠시 보류했다가 자동 해제합니다(영구 뮤트 아님 — 이후 barge-in 정상 동작). WebRTC 엔진에도 동일한 루프 감지 + 2초 마이크 게이트를 넣었습니다. `StallGuard`는 "안녕하세요. 무엇을 도와드릴까요?" 같은 순수 인사/도움 제안 문장을 스톨로 오인하지 않습니다(pureGreeting 화이트리스트).
- **발화 캡션 유지**: 모델 전사 배너는 발화가 끝난 뒤(또는 `interrupted`로 끊긴 뒤) **3.5초** 동안 유지되고 부드럽게 페이드아웃됩니다 — "안녕하세요. 무엇을 도와드릴"이 1초 만에 사라지던 문제 수정.

### 4. 이스터에그: `그지를 위한 메뉴` / `거지새끼를 위한 것` — OpenRouter `:free` 폴백
- **첫 API 키 화면 맨 아래의 `· 거지새끼를 위한 것 ·`** 을 누르면 같은 OpenRouter `:free` 패널(키 입력 · `그지 폴백 사용` 스위치 · 자동 선택 모델 · `다시 고르기 / 테스트` · `OpenRouter :free 저장하고 바로 시작`)이 열립니다. **Gemini API 키 없이도** 모델을 자동 선택해 저장하고 바로 세션을 시작합니다.
- 설정 맨 아래의 **`· 그지를 위한 메뉴 ·`** 도 같은 패널을 엽니다(기본은 꺼짐 · 기본 엔진은 항상 Gemini Live).
- **암호화된 OpenRouter API 키** 입력 + `그지 폴백 사용` 스위치 + **`다시 고르기 / 테스트`** 버튼.
- **`OpenRouterFreePicker.kt`**:
  - `https://openrouter.ai/api/v1/models`를 동적 조회(10분 캐시, 오프라인 시 큐레이션 목록).
  - `:free`(또는 prompt·completion 가격 $0) + **이미지 입력 가능(비전)** 이 필수 기본 필터. 그 위에서 **속도·지능 균형 > audio > live** 우선순위의 자리값 티어 점수로 자동 선택: `combined = 속도(0..99) + 지능(0..99)` (50/50 균형) → `점수 = combined×100 + audio(0..9)×10 + live(0..9)` → 상위 티어 1점이 하위 티어 전체를 항상 이깁니다.
    - **1 속도·지능 균형(50/50)**: 빠르면서 똑똑한 모델(예: Gemini Flash)이 느린 대형 모델과 빠르지만 무식한 초소형 모델을 모두 이깁니다.
      - 속도 구성: `flash/lite/mini/nano/instant/turbo/fast/haiku/small/tiny/micro…` 이름 토큰(단어 경계 매칭이라 `gemini`는 `mini`로 오인하지 않음), 작은 파라미터 티어(≤8B·≤15B·≤30B), 저지연·고처리량 힌트 가점 / `pro·max·ultra·opus·thinking·reasoning·r1·o1~o4`·70B 초과는 감점.
      - 지능 구성: 모델 패밀리(gemini/gpt/claude/deepseek/qwen/llama…), 파라미터 티어, reasoning 키워드, 플래그십 토큰, 네이티브 도구 지원, 컨텍스트 길이, 최신성.
    - **2 audio**: 네이티브 audio 입력(+6)·출력(+3) 모달리티.
    - **3 live**: `live/realtime/duplex/omni/native-audio/streaming` 힌트(이름·설명).
  - UI에 **현재 자동 선택된 모델** · 점수 · 온/오프라인 출처 표시.
- **`OpenRouterFallbackSession.kt`** (토글 시에만 활성):
  - 동일한 **웜 MediaProjection 버퍼 + 실시간 1 FPS 캡처 + 컴팩트 AX 트리 + `SafetyGate` + Joyride 오버레이**를 그대로 공유. 매 사용자 턴 · 매 도구 라운드마다 `requestImmediateFrame()`으로 게이트/해시를 무시한 강제 새 스크린샷 + 새 AX 트리를 첨부합니다.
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
│  ├─ src/main/java/inc/fun/joyride/JoyrideIme.kt  # 내장 경량 IME(press_key 주입) + JoyrideImeBridge
│  └─ src/test/java/inc/fun/joyride/      # JUnit 테스트 (v7 도구·기하·키조합·랭킹 테스트 포함)
├─ kernel/service/src/inc/fun/joyride/
│  ├─ live/
│  │  ├─ GeminiLiveProtocol.kt            # Live Interactions REST/SDP/DataChannel 프로토콜 (순수 Kotlin)
│  │  ├─ GeminiLiveSession.kt             # WebRTC 오디오 + "events" DataChannel + 재연결 (LiveEngine)
│  │  ├─ GeminiLiveTools.kt               # 20개 function 도구 선언/인자 헬퍼 (3개 엔진 공유)
│  │  ├─ GestureGeometry.kt / BatchSteps.kt / KeyComboParser.kt  # v7 순수 기하·배치·키조합 헬퍼
│  │  ├─ GeminiLiveToolExecutor.kt        # 도구 실행, 스마트 정착 폴링, AX 포함 function_result
│  │  ├─ GeminiLiveSettings.kt            # AndroidKeyStore AES-GCM (Gemini/OpenRouter 키), 설정
│  │  ├─ GeminiLiveSystemPrompt.kt        # 경량 초고속 폰 제어 시스템 프롬프트 (+Duplex 애드endum)
│  │  ├─ GeminiLiveConnectionProbe.kt     # "Test connection" — Live Interactions 세션 생성 후 즉시 취소
│  │  ├─ CompactAxTree.kt / CoordinateMapper.kt / AccessibilityAxReader.kt
│  │  ├─ SafetyGate.kt                    # 비밀번호/OTP 입력 차단 + 위험 동작 물리 확인 (batch·editor_action·press_key 포함)
│  │  ├─ OnDemandVision.kt                # OnDemandVisionGate 상태머신 + FrameHash
│  │  ├─ OnDemandScreenCapture.kt         # 웜 MediaProjection 버퍼 + takeScreenshot 폴백 + JPEG<48KiB(자동 계산)
│  │  ├─ VisionProfile.kt                 # VisionMode(기본 CONTINUOUS 1 FPS / ON_DEMAND), VisionProfile(Eco/Balanced/Turbo)
│  │  ├─ OpenRouterFreePicker.kt          # :free 비전 모델 파싱·랭킹·페일오버·SSE 스트림 누적기
│  │  ├─ OpenRouterAudio.kt               # PCM16 링버퍼 + WAV 인코더 + 멀티모달 파트
│  │  ├─ OpenRouterFallbackSession.kt     # 이스터에그 OpenRouter :free 폴백 엔진 (LiveEngine)
│  │  └─ LiveEngine.kt                    # 공통 엔진 인터페이스
│  └─ skydive/
│     ├─ SkydiveForeground.kt             # 세션 호스트 (엔진 선택, 비전 파이프라인, 오버레이)
│     ├─ AudioRouter.kt                   # 스피커폰 강제 + 헤드셋 존중 + 세션 종료 시 원복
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
4. 기본은 **실시간 Continuous 1 FPS** 화면 스트림입니다. 무료 등급 할당량을 아끼고 싶으면 설정에서 `On-Demand 절약`을 직접 선택하세요(1회성 마이그레이션 이후 수동 선택 유지).

---

## 검증 상태
- **로컬 검증 완료**: `./gradlew testDebugUnitTest` — 21개 테스트 클래스 / 116개 테스트 모두 통과 (그중 `inc.fun.joyride.live.*` 10개 클래스 / 80개). `./gradlew assembleDebug` — 약 29 MB debug APK 생성 확인. `./gradlew compileReleaseKotlin` 성공.
- **로컬 미검증**: 실제 기기에서의 Bidi WebSocket/WebRTC 미디어 실주행, 무료 키 실호출(네트워크/키 필요), `assembleRelease`의 R8 최소화 단계(이 샌드박스의 Gradle 데몬 JVM이 R8 중 크래시 — 코드 컴파일은 통과).
- **문서 검증 시점**: 2026-12-23. Gemini Live Interactions API는 `v1beta` 실험적 단계이므로 변경될 수 있습니다.

## 라이선스
MIT — 원본 Joyride (© fun.inc) 저작권·라이선스 유지. `LICENSE` 참고.
