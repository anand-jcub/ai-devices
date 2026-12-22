# Constitution — AI Devices

Lasting product taste. Agents follow this without being reminded.
When the user states a durable preference, add it here.

## What this is

A tablet you can run when the touchscreen is a bad fit. Voice and the volume keys do the work. The screen is for setup and a small status, not for driving the device.

## UI

- One setup screen. One primary button: enable the accessibility service, or Talk Now once it is on.
- Status is one line. The pill and the tap ripple are the only always-on chrome.
- No second home, no command catalog on screen, no settings maze. Rare controls stay behind a chip until needed.
- If a control can be spoken or done with Volume Up / Volume Down, do not add a button for it.

## Behavior

- Spoken commands hit the offline router first. Gemini plans only what the router does not already know.
- The accessibility service is the runtime. Views do not tap, scroll, type, or speak on their own.
- Confirm before a destructive or sending step that the planner flags. Cancel is always Volume Down long-press, and the words cancel / stop.
- Wake word is the offline spotter ("Friday"). It does not call a model to notice its own name.
- Keys live in device preferences, provisioned from the setup screen or ADB. They are not in the repo.

## Scope

- Do not couple this to Second Brain, expenses, Mind Model, or Care Coordination.
- Do not add a cloud account, a second backend, or a queue of actions that run when the tablet is off.
- A new device app in this folder is a sibling. It does not reach into `voicetablet` packages.

## When in doubt

1. Cut UI first.
2. Keep the offline command working with no key and no network.
3. Re-read this file before finishing user-facing work.
