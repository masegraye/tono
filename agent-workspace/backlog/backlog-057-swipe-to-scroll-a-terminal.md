# backlog-057: A swipe on a terminal doesn't scroll its history

| | |
|---|---|
| Status | captured |
| Area | Reading a terminal |
| Size | medium |
| Source | found by the phone-touch worker on the Android emulator, 2026-11-24 (backlog-055, backlog-029) |

## What

On a touch screen, swiping up or down on a terminal does nothing; with 200 lines above, nothing moved. There's no other way to scroll on a phone or tablet without a mouse.

## Why

Reading back through output is basic. backlog-053 made wheel scrolling smooth; touch has nothing yet.

## Builds on

`rex/src/TerminalPointer.kt` and `tono/src/TerminalScroll.kt` (smooth scrolling, backlog-053), and the selection rule from backlog-002 (a finger drag currently selects). Decide, as Rex for iOS does, what a vertical swipe means (scroll) and how selection starts (long press, as on iOS and Android). A program that uses the mouse gets wheel reports, as the wheel does.

## Promote when

With the tablet work.
