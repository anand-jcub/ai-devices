# Agent law — AI Devices

Read these before planning or editing. Do not wait to be reminded.

1. **Constitution** — `CONSTITUTION.md`.
2. **Surface map** — `SURFACE_MAP.md`. A shared fact is unfinished until every consumer uses its owner.
3. **Invariants** — `INVARIANTS.md`.
4. **Change Contract** — on implement/fix, write `.grok/change-contract.md` first.

## Working agreements

- This project is standalone. Do not import, call, or write into Second Brain, expenses, Mind Model, Care Coordination, or other apps.
- The only app today is `voice-tablet` (`com.aidevices.voicetablet`). It operates an Android tablet by voice and the hardware volume keys, through one accessibility service.
- Offline commands run without a network. Gemini is optional and only runs when a key is stored on the device.
- Never put an API key, wake-word model, or `local.properties` in source.
- Keep the setup screen quiet. One primary action. Status is a line, not a dashboard.
- If you discover a consumer missing from `SURFACE_MAP.md`, add it in the same change.
