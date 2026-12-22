# Invariants

These must remain true after any implement or repair. If a task conflicts, change the design — do not ship the conflict.

- This repo does not read or write Second Brain, expenses, Mind Model, or Care Coordination.
- A repair in one class must not change neighbor behavior unless the change contract says so.
- The setup screen stays one primary action. No new permanent panel, badge, or stacked control without removing one.

## Control

- `CommandRouter.route` is the only utterance → `DeviceAction` mapping for offline speech.
- `ActionExecutor.execute` is the only performer of taps, scrolls, typing, launches, media, volume, and global actions.
- `AgentController` owns confirm, cancel, and the planner loop. `ActionExecutor` refuses `CancelAll`, `ConfirmPending`, `AskConfirm`, and `UseAi`.
- Planner steps stop at 8. A step the model marks `ask_confirm` waits for a spoken confirm. It does not run inside the same turn.
- Volume Down long-press cancels listening, a live session, and the controller. Cancel words do the same.
- With no Gemini key, known offline commands still run. Unknown speech gets a short spoken fallback, not a network call.

## Secrets and device

- No API key, token, or wake model in source, gradle, or docs.
- `AdbCommandReceiver` stays permission-gated with `DUMP`. Do not widen it to a normal exported receiver.
- `local.properties` stays out of version control.

## State

- `AgentStateStore` is the only live phase. `MainActivity` and `StatusPillOverlay` render it. They do not keep a second phase.
- `AgentPrefs` is the only persisted settings owner. Defaults: planner `gemini-2.5-flash`, live `models/gemini-4-live`, mic gain 2–10, idle timeout 20–180 seconds, long-press 250–1200 ms.
