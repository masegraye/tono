# backlog-029: Try the web app in Safari and on real phones

| | |
|---|---|
| Status | captured |
| Area | The web app |
| Size | small |
| Source | earlier sessions |

## What

Open the web app in Safari on a Mac, and on a real iPhone and Android phone, and fix what breaks.

## Why

None of these has been tried. The keyboard on a screen is tested only with made-up input, and the code that keeps the prompt above an iPhone's keyboard has never run on one.

## Builds on

`tono/src/ScreenKeyboard.kt` and `webApp/resources/page-keys.js`. `docs/web.md`'s "What's been tested".

## Promote when

Before relying on the web app from a phone.

## Not known yet

Sounds are Ogg files, which older Safari versions don't play.

## Tried so far

**2026-11-24, Chrome 124 on emulated Android 15 (a Pixel 7 and a Pixel Tablet), with Gboard**, by real
touch, for backlog-055. No real device yet, and nothing of Apple's. The whole of what was seen is in
backlog-055; how to run the emulators is in [ops/android-emulator.md](../ops/android-emulator.md).

What worked: the sidebar by touch (a swipe scrolls, a rested finger drags a tab or a session);
a tap on a terminal brings up Gboard, the page shrinks to fit above it and the prompt stays in
view; everything typed on Gboard reached the shell in order, capitals and symbols too; the row
of extra keys (Escape, Tab, Ctrl with the next key, the arrows, and the key that puts the keyboard
away); the notification bar and its buttons; turning the tablet.

What didn't, none of it fixed yet:

1. **No notification is ever shown in Chrome on Android.** The page asks, Chrome asks, and it is
   allowed (`Notification.permission` is `granted`), but showing one fails: `new Notification(…)`
   throws "Illegal constructor. Use ServiceWorkerRegistration.showNotification() instead." The
   page shows them that way in `tono/src@wasmJs/TonoPlatform.wasmJs.kt`. So on Android the bar
   offers something that can't happen. Either show them through a service worker, or don't offer
   them where the constructor isn't there. Small to medium.
2. **A swipe on a terminal doesn't scroll its history.** With 200 lines above the screen, a
   finger dragged down the terminal changed nothing. There is no other way to scroll on a phone.
   Medium: it has to be told from selecting, and from a program that takes the mouse.
3. **Keys with no gap between them are typed twice now and then.** With the on-screen keyboard's
   field in use, `adb shell input text 'echo hello'` (a hardware keyboard's keys, sent at once)
   reached the shell as `eecechecho  h he hel hell hello`, and three letters sent half a second
   apart arrived right. Each key is added to the hidden field before the field has been emptied
   of the last, so `ScreenTyping` sees the earlier letters again and types them again. Gboard's
   own keys, tapped at the pace `adb` can tap (two a second), were never doubled; a fast typist
   or a tablet with a keyboard attached may be. Medium, and the first thing to settle before the
   tablet work leans on a hardware keyboard.
4. **The row of extra keys is above the status line**, inside the pane, not directly on the
   keyboard: the pane's status line and, when it shows, the notification bar are between them.
   It works; whether it is wanted is a design question.
5. **On its side, a tablet's keyboard leaves 12 rows** of the terminal (9 with the notification
   bar showing). Upright it leaves 37.
6. **Turning the tablet with the keyboard up** puts the keyboard away (Chrome does that) and
   leaves the row of extra keys showing with no keyboard under it, until the next tap.
7. Answering the notification bar puts the keyboard away, since the focus goes back to the
   terminal and not to its hidden field. A tap brings it back.

Still untried: a real Android phone, an iPhone, an iPad, Safari on a Mac, sounds anywhere but
Chromium on a desktop, typing by swiping, and Gboard's suggestions.
