# backlog-056: Keys that arrive with no gap between them are typed twice

| | |
|---|---|
| Status | captured |
| Area | Typing and keys |
| Size | medium |
| Source | found by the phone-touch worker on the Android emulator, 2026-11-24 (backlog-055, backlog-029) |

## What

On Android Chrome, keys arriving back to back reached the shell doubled: `adb shell input text 'echo hello'` came out as `eecechecho  h he hel hell hello`. The same keys half a second apart were fine, and Gboard taps never doubled (adb can only tap about twice a second, so fast typing on the on-screen keyboard wasn't tested).

## Why

A tablet with a hardware keyboard, or a fast typist, sends keys this quickly. Doubled input in a terminal is serious.

## Builds on

The on-screen keyboard's hidden field (`tono/src/ScreenKeyboard.kt`) and `webApp/resources/page-keys.js`. The worker's reading, not confirmed: the field isn't emptied before the next key, so its whole contents are sent again. backlog-029 has the details.

## Promote when

Before the tablet work relies on a hardware keyboard: soon.
