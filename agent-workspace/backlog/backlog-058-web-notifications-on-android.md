# backlog-058: No notification can show in Chrome on Android

| | |
|---|---|
| Status | captured |
| Area | The web app |
| Size | small |
| Source | found by the phone-touch worker on the Android emulator, 2026-11-24 (backlog-055, backlog-029) |

## What

Chrome on Android grants the notification permission, then `new Notification(…)` throws "Illegal constructor. Use ServiceWorkerRegistration.showNotification()". So the bar asks for something that can't happen there.

## Why

The bar and Settings offer notifications that never come.

## Builds on

`tono/src@wasmJs/TonoPlatform.wasmJs.kt` (`showNotification`). Android Chrome (and iOS home-screen web apps) need a service worker: register one, and show notifications through `registration.showNotification`, with clicks coming back through the worker. Or don't offer notifications where only a service worker could show them.

## Promote when

When the web app is used on Android, or with backlog-048 (Tono serving its web client).
