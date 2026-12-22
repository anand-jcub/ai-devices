# Surface map

Shared product facts and every place that must honor them.
Update this file when you add a view, service, or command path that reads a shared concept.

App root: `voice-tablet/`. Package: `com.aidevices.voicetablet`.

| Concept | Owner (write + read here) | Consumers | Notes |
|---------|---------------------------|-----------|-------|
| Spoken command → action | `CommandRouter` | `AgentController` | Offline phrases win. Gemini only for what the router does not match, and only if a key is set. |
| Action loop, confirm, cancel, step cap | `AgentController` | `VoiceAccessibilityService` | Max 8 planner steps. Confirm and cancel are not executed as device actions. |
| Device effects (tap, scroll, launch, type, volume, global) | `ActionExecutor` | `AgentController` | The only code that performs gestures and global actions. |
| What is on screen | `ScreenReader` | `ActionExecutor`, `AgentController` (planner snapshot) | Compact JSON for the planner. Do not scrape the tree in a second place. |
| Installed launchable apps | `AppIndex` | `CommandRouter` path via `ActionExecutor`, `GeminiPlanner` | Used for "open &lt;app&gt;". |
| Persisted settings and Gemini key | `AgentPrefs` | `MainActivity`, `VoiceAccessibilityService`, `WakeWordService`, `GeminiPlanner`, `GeminiLiveSession`, `AdbCommandReceiver` | One SharedPreferences file: `voice_tablet_prefs`. |
| Live UI phase | `AgentStateStore` | `MainActivity`, `StatusPillOverlay` | Phase, message, service connection, mic level, vision pulse. |
| Listen, speak, volume-key triggers | `VoiceAccessibilityService` | `MainActivity` (Talk Now / enable), `AdbCommandReceiver` | Long-press Volume Up toggles listen. Long-press Volume Down cancels. |
| Live Gemini audio session | `GeminiLiveSession` | `VoiceAccessibilityService` | Used when live mode is on. Mic foreground service holds the mic on Android 13. |
| Wake word "Friday" | `WakeWordService` | `VoiceAccessibilityService` | Offline Vosk. No model file in the repo. |
| Setup screen | `MainActivity` | User | Observes `AgentStateStore`. Does not execute actions. |
| On-screen status | `StatusPillOverlay` | `VoiceAccessibilityService` | Reads `AgentStateStore`. |
| Tap feedback | `TapRippleOverlay` | `ActionExecutor` | Visual only. |
| ADB setup bridge | `AdbCommandReceiver` | Host `adb shell` during setup | Exported, guarded by `android.permission.DUMP`. |

## How to use

- Changing a concept → touch the **owner**, then verify every **consumer**.
- Adding a consumer → add a row cell here in the same change.
- If two owners exist for one concept, that is a bug. Collapse them.
