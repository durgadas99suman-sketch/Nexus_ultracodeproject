# NEXUS ULTRA CODE — Architecture Documentation (v0.1 Alpha)

## 1. High-Level System Architecture

```
┌────────────────────────────────────────────────────────────────────────────┐
│                        JETPACK COMPOSE PRESENTATION                        │
│  Persistent Command Header (Status Pill + Red EMERGENCY STOP / RESET)      │
│  [Home / Chat]  [Control Center]  [Model Hub]  [Task Manager]  [Settings]  │
└───────────────────────────────┬──────────────────────────┬─────────────────┘
                                │ StateFlow / Intents      │ Direct Hard Override
                                ▼                          ▼
┌──────────────────────────────────────────┐   ┌─────────────────────────────┐
│             AI AGENT ENGINE              │   │  EMERGENCY STOP CONTROLLER  │
│  VisionEngine ──► PlanningEngine         │◄──┤  • Cancels Coroutine Jobs   │
│       ▲                 │                │   │  • Cancels OkHttp Calls     │
│       │                 ▼                │   │  • Invokes Stop Listeners   │
│  Verification ◄── ActionEngine           │   │  • Locks Until User Reset   │
│  & Recovery       & ActionValidator      │   └─────────────────────────────┘
│       ▲                 │                │
│       └──────MemoryEngine (Room)─────────┘
└────────┬─────────────────────┬───────────┘
         │ Structured Prompts  │ Validated Tool Calls
         ▼                     ▼
┌─────────────────────┐  ┌───────────────────────────────────────────────────┐
│  AI PROVIDER LAYER  │  │           ANDROID-NATIVE CONTROL LAYER            │
│  • GeminiProvider   │  │  • NexusAccessibilityService (Tree + Gestures)    │
│  • OpenAiCompatible │  │  • ScreenCaptureService (MediaProjection API14+)  │
│    (Groq/OpenAI/3P) │  │  • AutomationForegroundService (specialUse + Stop)│
│  • Keystore Vault   │  │  • AppLauncher (PackageManager + Intent APIs)     │
│    (AES-256-GCM)    │  │  • PrivacyRedactor (Masks Passwords/OTP/Payment)  │
└─────────────────────┘  └───────────────────────────────────────────────────┘
```

## 2. Module Responsibilities

### Security & Privacy (`com.example.security`)
- `EmergencyStopController`: Process-wide singleton latch (`StateFlow<EmergencyStopState>`). Independent of any AI provider or network call. The latch flip and Job/Call registration are mutually atomic (one lock), so a Job/Call registered while or after a stop is cancelled immediately and can never slip through. `launchStoppable` registers a Job *before* it can run a single instruction. Stop listeners (orchestrator, foreground-service teardown, screen-capture teardown) and reset listeners are supported; `throwIfStopped()` is the cooperative checkpoint. The latch is deliberately not persisted: nothing is ever resumed from disk, so there is nothing to stop after a restart.
- `AndroidKeystoreVault`: Generates a non-exportable 256-bit AES-GCM secret key inside `AndroidKeyStore` and stores only encrypted ciphertext + IV in private preferences. `allowBackup="false"` plus explicit exclude-everything `data_extraction_rules.xml` / `backup_rules.xml`.
- `PrivacyRedactor`: TOKEN-based (word / camelCase / snake_case) detection of password, PIN, OTP and payment concepts in hints, view IDs and content descriptions; regex redaction of cards, SSNs, OTPs and API-key-like secrets; protected-package list (system UI, permission/credential UIs, Play-services sheets, password managers, authenticators, wallets).
- `BaseUrlPolicy` / `ApiKeyPolicy`: validate provider endpoints and keys before they reach OkHttp. Cleartext `http://` is limited to `localhost`, `127.0.0.1`, `10.0.2.2` — the same list as `res/xml/network_security_config.xml`, which enforces it at the platform level.

### AI Provider Layer (`com.example.ai`)
- `AiProvider`: Unified interface for `testConnection`, `streamChat`, and `complete`.
- `AiProviderRegistry`: Extensible registry keyed by `AiProviderType`, pre-populated with `GEMINI`, `GROQ`, `OPENAI`, and `OPENAI_COMPATIBLE`.
- `OpenAiCompatibleProvider` & `GeminiProvider`: OkHttp-based REST and SSE streaming clients with clear HTTP status diagnostics (400/401/403/404/429/5xx) and `EmergencyStopController` call registration. Gemini's key is sent in the `x-goog-api-key` header (never in the URL). Every request path is cancellable: cancelling the calling coroutine (or an Emergency Stop) immediately cancels the HTTP call (`runCancellable` / a watcher coroutine for streams), and a cancelled caller always sees a `CancellationException` (never a fake "network error").

### Agent Engine (`com.example.agent`)
- `AgentToolCall` & `ToolCallParser`: Strict sealed command vocabulary preventing arbitrary code/command execution.
- `ActionValidator`: Enforces Emergency Stop locks, display bounds checks, protected-package denial, credential-field denial, a ban on driving NEXUS's own control panel, label sanity checks, and word-boundary sensitive-action classification (`SEND_MESSAGE`, `DELETE_CONTENT`, `PURCHASE`, `SENSITIVE_SETTINGS`) for `tap_node` **and** `tap_coordinates`.
- `StaleActionGuard`: compares the screen the model planned against a fresh observation; re-binds the target node (ids are list indexes) or drops the plan.
- `AgentOrchestrator`: Observe → Plan → **Fresh re-observe + Stale guard** → Validate → (Blocking Confirmation with timeout, then re-observe + re-guard) → Act → Verify → Recover. One automation task at a time; pause is honoured right before acting; every outcome (blocked / dropped / failed / unverified) is fed back to the model; the loop ends honestly (step limit, no progress, repeated blocks). Final bookkeeping runs in `NonCancellable` so Emergency Stop / user abort always reach the database and tear down the service.
- `AutomationPreflight`: refuses live tasks without Accessibility, an API key (unless local server) or a reachable stop control.
- `DemoScenarioEngine`: Deterministic state machine modeling a 3D game engine workflow with unexpected modal injection so every phase can be audited offline without API credentials.

### Phone Control Layer (`com.example.control`)
- `NexusAccessibilityService`: Retrieves redacted window node hierarchies and dispatches gestures (`dispatchGesture`) and `ACTION_SET_TEXT` / `GLOBAL_ACTION_BACK`.
- `ScreenCaptureService` & `ScreenCaptureStore`: Android 14+ `mediaProjection` foreground service. It *holds* the newest `ImageReader` image and encodes a downscaled JPEG only when the agent asks (no per-frame copying, no stale frame). Stopped by the Emergency Stop. Screenshots are only attached when `ScreenshotPolicy` allows (no protected app, no redacted content).
- `AutomationForegroundService`: Android 14+ `specialUse` foreground service (never sticky) with an ongoing, immediately-shown notification carrying a direct `ACTION_EMERGENCY_STOP` button, and an optional `TYPE_APPLICATION_OVERLAY` stop button. If the service is destroyed unexpectedly (Task Manager "Stop") or NEXUS is swiped from Recents while a task runs, the task is halted via the Emergency Stop.
- `AppLauncher`: Resolves installed launchable apps via `PackageManager` (`<queries>`) with deterministic ranking (`AppMatcher`: exact > prefix > word > substring) and re-checks the *resolved* package against the protected list.

### Persistence (`com.example.data`)
- `NexusDatabase` / `NexusDao` / `NexusMemoryRepository`: Room persistence for chat history, tasks, task steps, action logs, learned UI patterns, and non-secret provider metadata.
- `NexusPreferencesRepository`: DataStore preferences for UI settings, Demo Mode, Memory toggle, Privacy Guardrails, and consent state.

## 3. Future Implementation Plan (v0.2+)
- Normalized `[0..1000]` screen coordinate grounding for game-engine canvas UIs.
- Multi-task queue scheduling with per-app permission profiles.
- Exportable JSON/Markdown audit logs from Action History.
