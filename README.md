# NEXUS ULTRA CODE — v0.1 Alpha

**AI • CONTROL • CREATE**  
*An AI-powered Android phone operator built with Kotlin, Jetpack Compose, AccessibilityService, MediaProjection, and local Emergency Stop safeguards.*

- **Application ID / Android Package**: `com.nexusultracode.operator`
- **Minimum SDK**: Android 8.0 (API 26)
- **Target / Compile SDK**: Android 16 (API 36), tested for Android 14+ foreground service compliance
- **Version**: `0.1-alpha`

> **Audit status (see [`docs/AUDIT_REPORT.md`](docs/AUDIT_REPORT.md))** — this project was independently audited and corrected.
> The agent loop, Emergency Stop, validators, providers and persistence were tested on the JVM (130 tests). **The Gradle/AGP
> build, the Compose UI tests and every on-device behaviour (Accessibility gestures, MediaProjection, notification stop
> button, overlay) were NOT executed by the auditor** — build it in CI (below) and run the on-device checklist in the
> audit report before trusting it with a real phone.

---

## Core Capabilities

1. **Modular 6-Engine Agent Architecture**
   - **Vision Engine**: Combines redacted Accessibility UI hierarchies with optional user-approved MediaProjection screenshots.
   - **Planning Engine**: Emits structured JSON tool calls (`tap_node`, `tap_coordinates`, `scroll`, `swipe`, `type_text`, `press_back`, `open_app`, `wait_and_observe`, `complete_task`, `request_user_help`).
   - **Action Engine**: Executes actions via native Accessibility gestures or Intent launches. *Every* action — including recovery actions — is first validated by the deterministic `ActionValidator` against a **freshly re-observed** screen (`StaleActionGuard` drops plans whose target moved or disappeared while the model was thinking or the user was deciding).
   - **Verification Engine**: Compares a content-aware screen fingerprint before/after each action. "Ran but nothing visibly changed" is reported to the model as *unverified* (it is not treated as proof of failure).
   - **Recovery Engine**: Conservative: waits for transitions, taps only unambiguous dismiss controls (`Dismiss`, `Close`, `Not now`, `Skip`, ...), never presses Back by itself, and escalates to manual takeover after 3 consecutive failures.
   - **Memory Engine**: Persists tasks, step outcomes, action logs, and learned interface patterns locally in Room.

2. **BYOK Multi-Provider AI System**
   - Supports **Google Gemini**, **Groq**, **OpenAI**, and **OpenAI-Compatible** endpoints.
   - SSE streaming responses, model presets + custom model IDs, live API connection testing with clear HTTP/network diagnostics.
   - API keys are encrypted locally using **Android Keystore AES-256-GCM** (`AndroidKeystoreVault`) and never hardcoded or stored in Room.

3. **Critical Local Emergency Stop & Safety Gates**
   - Always-accessible red **EMERGENCY STOP** button in the persistent top Command Header, in the ongoing Foreground Notification, and as an optional draggable Floating Stop Overlay. Live automation is refused unless at least one stop control that stays reachable over other apps exists (notification permission *or* the overlay).
   - Local and AI-independent (`EmergencyStopController`): immediately cancels coroutine jobs, aborts active OkHttp calls, denies pending confirmations, tears down the foreground service **and screen capture**, and locks automation until manually reset. Nothing is ever resumed after a restart (tasks left RUNNING are marked `INTERRUPTED`).
   - **Blocking Confirmation Dialog** pauses automation before sending messages, deleting content, making purchases, or changing sensitive settings.
   - **Privacy Redactor** strips password fields, OTPs, payment numbers, API-key-like secrets and protected OS screens (lock screens, permission controllers, Play-services sign-in sheets, password managers, authenticators, wallets). Screenshots are withheld whenever a screen contains redacted material.

4. **Interactive Demo Mode (Zero API Key Required)**
   - Enabled by default for immediate testing and auditing.
   - Simulates *"Create a 3D horror game using this game engine."* end-to-end—including Vision inspection, Planning, unexpected modal Recovery, Sensitive Action Confirmation Dialog, and Emergency Stop.

---

## Application Sections

- **Home / Chat**: Conversational AI chat, quick-start scenario chips, active provider/model pill, streaming responses, Stop Generation button, and Run Automation launcher.
- **Control Center**: Automation start/stop controls, Emergency Stop trigger, live permission & service status grid, Vision snapshot summary, and real-time Action History stream.
- **Model Hub**: Provider cards (Gemini, Groq, OpenAI, OpenAI-Compatible), encrypted BYOK API key entry, endpoint & model configuration, streaming toggle, and live API connection tests.
- **Task Manager**: Active task details, Planned / Completed / Failed step breakdown, Pause / Resume / Abort controls, and local Memory Engine stats.
- **Settings**: Neon glow intensity, Demo Mode toggle, Memory Engine controls, Accessibility/Overlay permission shortcuts, Privacy Redaction & Safety Gate toggles, and API Credential Wipe.

---

## Installation & Permission Setup

1. Build and install `app-debug.apk` on a device running Android 8.0+ (API 26+).
2. To run **Demo Mode** (no permissions or API keys needed): open **Chat** and tap **"Try: Create a 3D horror game using this game engine"**.
3. To run **Live Device Automation**:
   - Open **Model Hub**, select a provider, paste your BYOK API key, and tap **Save Config** + **Test API**. (A local OpenAI-compatible server must be reachable as `http://localhost`, `http://127.0.0.1` or `http://10.0.2.2` — e.g. via `adb reverse tcp:11434 tcp:11434` — or over **https**. Plain `http://` to any other host is rejected so API keys are never sent unencrypted.)
   - Open **Settings** and disable **Interactive Demo Mode**.
   - Open **Control Center** and enable **Accessibility Operator** (redirects to Android Accessibility Settings) and **Foreground Stop Notification** (Android 13+ asks for notification permission). The task will not start without Accessibility, an API key (not needed for a local server) and a reachable stop control.
   - Optionally enable **MediaProjection Screen Vision** for screenshot-assisted multimodal models, and **Floating Stop Overlay** for an on-screen stop button over other apps.

---

## Build Instructions

### Prerequisites
- JDK 21 (Temurin or equivalent)
- Android SDK (API 36)

### Run Tests & Build Debug APK

```bash
chmod +x gradlew
./gradlew testDebugUnitTest --no-daemon
./gradlew assembleDebug --no-daemon
```

The debug APK is generated at:
`app/build/outputs/apk/debug/app-debug.apk`

### GitHub Actions CI
See `.github/workflows/build.yml` (validated with `actionlint` + ShellCheck; not yet executed on GitHub).

| Trigger | Result |
|---|---|
| push / PR / manual run | `debug-apk` job → **`nexus-ultra-code-debug-apk`** artifact (installable, no secrets needed) and, in parallel, `unit-tests` job → test reports |
| manual run with *build_release*, or tag `v*` | additional `release-apk` job (signed with secrets `KEYSTORE_BASE64`, `STORE_PASSWORD`, `KEY_PASSWORD` [alias `upload`], or a throw-away key if absent) |
| tag `v*` | `publish` job creates a GitHub pre-release with the APK(s) |

The APK is in the run's **Artifacts** section. Gradle debug signing falls back to the standard debug keystore when the AI-Studio-only, git-ignored `debug.keystore` is absent (a clean checkout otherwise fails `validateSigningDebug`).

---

## Known Limitations (v0.1 Alpha)

1. **Custom-Rendered Game Canvases (OpenGL / Vulkan / Unity / Godot / Unreal)**:
   - Android's `AccessibilityService` only exposes standard Android `View` / Compose semantics nodes. Game engines that render menus directly inside a single `SurfaceView`/`GLSurfaceView` expose minimal Accessibility nodes.
   - *Current Mitigation*: Pair a vision-capable model (Gemini or GPT-4o) with MediaProjection screen capture and `tap_coordinates`.
   - *Next Step*: Add normalized coordinate grounding prompts + on-device OCR overlay mapping in v0.2.
2. **Coordinate-Relative Scaling Across Screen Rotations**:
   - If the device rotates mid-step between Vision observation and gesture dispatch, raw pixel coordinates may shift.
   - *Next Step*: Normalize tool-call coordinates to `[0..1000]` screen ratios and map against live display metrics at dispatch time.
3. **Android 14+ MediaProjection Consent Persistence**:
   - Android requires explicit user consent via the system MediaProjection prompt per capture session; the consent token cannot be persisted across app restarts.
4. **Local-Only Memory**:
   - Task history and learned UI patterns are stored solely on-device in Room (`nexus_ultra_code.db`, not encrypted at rest, excluded from cloud backup / device transfer) with no cloud sync.
5. **Sensitive-action detection is English-only keyword matching** (`ActionValidator`); labels in other languages bypass the confirmation gate. `type_text` replaces the field's existing text. There is no `press_home` / long-press tool yet. See the audit report for the full list.

See [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md) for system diagrams, security boundaries, and module contracts.
