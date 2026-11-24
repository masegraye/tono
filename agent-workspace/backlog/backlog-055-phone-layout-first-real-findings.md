# backlog-055: The phone layout, as first tried for real

| | |
|---|---|
| Status | done (commits `be0a162`, `3e9718a`, `f5aeca5`, 2026-11-24) |
| Area | The web app |
| Size | small |
| Source | Mase, 2026-11-24, the web app at a phone's width (backlog-029's first findings) |

## What

1. **The sidebar can't be scrolled by touch.** A swipe on a tab or session row starts dragging it (reordering) instead of scrolling the list. On touch, reordering should need a long press first, and a plain swipe should scroll; the mouse keeps its immediate drag.
2. **"Allow Notifications" doesn't look like a button.** In the bar at the bottom ("A tab you weren't looking at had new…  Allow Notifications  No Thanks") it is plain coloured text on the background. It should look like the dialog buttons (filled or outlined, design-001 and backlog-052's treatment), with No Thanks quieter. On a narrow screen the message is cut off: it should wrap, or sit above the buttons.
3. **The on-screen keyboard couldn't be tried** in a desktop browser's responsive mode, which has none. It needs a real device or an emulator (backlog-029; the tablet work sets up an Android emulator).

## Builds on

`tono/src/Reorder.kt` (`reorderHandle`, `detectDragGestures`), its uses in `tono/src/RexApp.kt`; `tono/src/Notifications.kt` (the bar, ~line 256) and the same button in `tono/src/Settings.kt` (~line 861); `tono/src/Dialogs.kt` (`PrimaryDialogButton`, `SecondaryDialogButton`).

## Promote when

Now.

## What was built

Built by a worker, in the web app, and checked by real touch in Chrome 124 on two emulated
Android devices (a Pixel 7 and a Pixel Tablet, Android 15, Gboard), against a scratch Rex
server. How to run them again is in [ops/android-emulator.md](../ops/android-emulator.md).

1. **A finger's swipe scrolls the sidebar; a finger that rests drags.** `reorderHandle`
   (`tono/src/Reorder.kt`) now looks at what pressed. A mouse drags at its first move, as
   before. Anything else (a finger, a pen) has to rest for a long press first; until then the
   list is free to take the swipe. Once a row is picked up, the list doesn't scroll and lifting
   the finger is not a click on the row, so it neither goes to the tab nor counts towards the
   second click that renames it. `tono/test@jvm/ReorderTouchTest.kt` holds the rule: a swipe
   scrolls and moves nothing, a rested finger drags and scrolls nothing, a rest with no move
   does nothing at all, a tap is a click, and a mouse is as it was.
2. **Allow Notifications is a filled button**, with No Thanks quiet on its left, both with the
   ring for the keyboard: they are the dialogs' two buttons (`tono/src/Dialogs.kt`) without
   their key hints, which the buttons now take as an argument. Narrower than 640 the bar puts
   its line above the buttons and lets it wrap; wider, the line is beside them and wraps if it
   must, where it used to be cut at two lines. The same button in Settings > Notifications is
   filled too. `tono/test@jvm/NotificationBarRenderTest.kt` draws the bar at 360, 520 and 1100
   wide in two themes (pictures in `build/notification-bar-renders/`).
3. **The on-screen keyboard was tried**: see below.

### Seen on the emulators

Pictures are in [images/](images/), named `backlog-055-phone-*` and `backlog-055-tablet-*`.

| | Phone (upright, 411 wide) | Tablet (on its side, 1280 wide) |
|---|---|---|
| A swipe on the sidebar | scrolled the list; no row moved | the same |
| A rest of 0.9 s on a tab, then a drag | the tab was outlined, followed the finger, and `rex window ls` had the new order; the sidebar stayed, and no rename opened | the same |
| The same on a session's name | the session moved with its tabs (`rex session ls`), and didn't fold | not tried |
| A rest with no drag | nothing: no tab opened, no rename | not tried |
| A tap on a terminal | Gboard came up, the page shrank to fit above it (49×42 became 49×22), the row of extra keys was at the foot of the pane and the prompt stayed in view | the same; on its side Gboard takes over half the screen and leaves 12 rows of 35 |
| Typing on Gboard | letters, a capital with Shift, Space, Backspace, Enter, and `- / " $ 1 ;` from the symbols page all reached the shell, in order | letters and Enter did |
| The row | Ctrl lit when tapped and went out after the next key; Ctrl+C, Ctrl+U and Ctrl+L did what they do in a shell; Tab completed `ech` to `echo`; the up arrow brought back the last command; the last key put the keyboard away | Ctrl+L and the left arrow did |
| The notification bar | the line on two lines above the buttons, all of it readable, with the keyboard up as well | the line beside the buttons; turned upright (800 wide) the line wrapped to two beside them |
| Allow Notifications | Chrome asked ("localhost wants to send you notifications"), and the bar went when it was allowed | in Settings: a filled button beside the line that says the browser hasn't been asked |
| No Thanks | not tried | the bar went |
| Turning it | not tried | upright it was 68×59 with the sidebar still beside the terminal, and back on its side 130×35; with the keyboard up, turning put the keyboard away and left the row of keys showing until the next tap, which brought the keyboard back |

### Decisions made while building, none of them asked for

- Filled, not outlined: in the bar it is the one thing to press, and it read well in both themes.
- No Thanks is left of Allow Notifications, as Cancel is left of a dialog's action. It used to be on the right.
- The bar is 60 high where it was 48, since the buttons bring their margin for the ring.
- A pen needs a long press as a finger does. Only a mouse drags at once.
- The ≡ a host is dragged by in Settings > Remote Hosts still drags at once under a finger
  (`touchNeedsLongPress = false`): it is there for nothing else, and it isn't shown in a narrow window.
- The pane dividers drag at once under a finger too. They aren't in anything that scrolls.

### Other text-only actions found, and left alone

None of these is cut off, and none was changed:

- The debug log's heading: **Clear** and **Close**.
- A form shown as a sheet in a narrow window (`FormDialog.kt`): **Cancel** and the action
  (**Rename**, **Save**…) in its top bar, and **Keep Editing** and **Discard** when it asks.
  The action there is the nearest to the same problem: it is what the sheet is for, and it is plain text.
- Settings > Shortcuts: **Reset All Shortcuts**.
- Settings > Remote Hosts: **Try Again Now**, **Move Up**, **Move Down**, **Remove**, **Add Another Address**.
- Settings > Server: the commands that start a server, **How to Install Rex on Linux**, and **Edit…** beside the client's name.

The palette, the path browser and the pane menu scroll under a finger already: their rows are only clicked, never dragged.

### Found on the way, and not fixed

These are written up in backlog-029, which is where they belong:

- A notification is never shown in Chrome on Android, though the page is allowed them.
- A swipe on a terminal doesn't scroll its history.
- Keys that arrive with no gap between them (a hardware keyboard's, as `adb shell input text` sends) are typed twice now and then.

### Not checked

- A real phone or tablet, iOS and Safari: only the two emulators, in Chrome.
- The desktop app in a window. The rule for the mouse is held by the offscreen test; no real window was opened.
- A pen.
- Typing by swiping across Gboard's keys, its suggestions, and dictation.
