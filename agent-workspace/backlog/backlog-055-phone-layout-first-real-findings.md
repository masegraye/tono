# backlog-055: The phone layout, as first tried for real

| | |
|---|---|
| Status | captured (being fixed) |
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
