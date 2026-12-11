# Handoff 2026-12-11 (3): spec-002 done

## What happened

Finished [spec-002](../specs/spec-002-tabs-ready-to-show/spec.md), phases 2 and 3, after phase 1
([handoff 2](handoff-2026-12-11-2-spec-002-phase-1.md)). The spec's "Found in phases 2 and 3" has the
details and the measurements.

- **Levels** (`rex/src/TabLevels.kt`): `tabLevels` gives active, warm (neighbours after `neighbourWaitMillis`,
  then the three most recent), parked (next six) and off. `TabKeeping` holds the counts; tests pass their own
  (`ONLY_PARKING` in `ParkedStreamsTest.kt` keeps the parking tests as they were).
- **`RexHost.matchTerminals`** now keeps `kept` (warm and parked terminals, with their tab and since when) and
  `lastFrames` (the last frame of each terminal let go, 48 at most). Only the selected session's tabs are kept.
  A timer re-runs it half a second after the tab changes, to warm the neighbours.
- **`TerminalSession`** has `draw(on)`: undrawn, it takes output 128 KiB at a time, yields the thread, and
  renders nothing; turned on, it draws at once. It starts from `lastFrame` when given one.
- **UI:** `TerminalWithStatus` in `tono/src/RexApp.kt` draws a frame that isn't live at 35 % with the message
  on a chip. `StaleFrameRenderTest` checks it.
- **Tests:** `WarmTabsTest`, `WarmLoadMeasureTest` (`TONO_WARM_MEASURE=<label>` for the table), and the
  stand-in server moved to `StandInRexServer.kt` (it can hold snapshots back, and reports bytes sent).
- **Seen:** desktop app on a nested Xwayland display (`:77`, hidden workspace) against a scratch server behind
  a link throttled to 1.5 MB/s: the faded frame after a reconnect and for a tab let go after 60 s; a warm tab
  switched to instantly. Web app run in headless Chromium against a scratch server: live, neighbour warmed.
- `task native:wasm` was run in this checkout (it hadn't been), so `native/out-wasm/` exists now.

## Current state

- Branch `main`, committed, not pushed. Nothing running, nothing installed. Scratch servers, the nested
  display and the browser were all stopped.

## Next steps

- Mase tries it from omamac on a real remote host: tab switches, the debug log's "parked after", "resumed
  after", "restored from", and how a busy agent tab behaves when left and come back to.
- ScrollTelemetry in the real app with warm tabs busy, over a slow link (`tools/scroll/proxy.py`).
- The question left in the spec: raising the RESUME count rule with Rex. Staying attached to recent sessions
  was turned down (adr-002).

## Gotchas

- **`pgrep -f`/`pkill -f` with a pattern that appears in your own command line kill your own shell.** Anchor
  the pattern (`^java `, `^rex server run --listen unix:///tmp/...`), and never `pkill` broadly.
- **There is no `xdotool` on this machine.** The nested-display check used a few lines of Python calling
  XTEST through ctypes, opening `:77` explicitly, never the default display.
- **The packaged jar needs `GHOSTTY_VT_LIB`** pointing at `native/out/lib/libghostty-vt.so` when run outside
  `task`.
- **`tools/scroll/proxy.py` delays, it doesn't throttle**: a 12.5 MB snapshot still arrives in under a second.
  A link slow enough to see a restore needs a byte-rate limit.
- **Driving the web app over CDP:** key events went through, but `Runtime.evaluate` and mouse events hung on
  the page; switching tabs in the browser wasn't checked.
