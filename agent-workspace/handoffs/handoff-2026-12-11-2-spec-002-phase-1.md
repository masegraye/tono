# Handoff 2026-12-11 (2): spec-002 phase 1, parking and resuming

## What happened

Built [spec-002](../specs/spec-002-tabs-ready-to-show/spec.md) phase 1. The spec's "Found in phase 1"
section has what the scratch server showed; the short of it:

- **`RexTerminalStream`** keeps each WELCOME's reconnect token and resume window, has `resume(…, token,
  used)` (a 25-byte RESUME) and `park()` (close 1001 "parked"). `SnapshotEnd` finds a snapshot's end as
  its bytes arrive, which ends the quadratic re-walk of large snapshots the last handoff noted.
- **`TerminalSession`** runs `follow()` per stream, with a `Link` that counts every stream byte taken
  and parks, resumes, and resumes after a drop on the same local terminal and scanner. Parking works
  mid-snapshot too. A stream that can't be resumed is started afresh (`Stop.Afresh`), keeping the last
  frame up under "Restoring…". `park()` / `resume()` are public; quick changes coalesce.
- **`RexHost.matchTerminals`** parks the terminals of the tab left (`parked`, keyed by block), resumes
  them when shown again, keeps a `RecentTabs` list and lets parked ones go after 60 s, past six tabs
  (`tabLevels` in `TabLevels.kt`, shaped for phase 3's warm level), on `block_closed`, and on leaving
  the session.
- **Tests:** `ParkedStreamsTest` (a stand-in that keeps the real server's resume rules, raw WebSocket
  on its side), `TabLevelsTest`; `TerminalStreamsTest`'s stand-in learned RESUME.
- **Checked on a scratch server** (`/tmp/spec002/rex.sock`, session `kt-park`): a 12.5 MB terminal
  resumed in 9 ms against 136 ms from its snapshot; a busy terminal parked and resumed 5/5; after 65 s
  it restored afresh. That check was a throwaway test, deleted.
- CHANGELOG line, `docs/how-it-works.md` "Connections", backlog-044's "No RESUME" note.

## Current state

- Branch `main`, committed, not pushed. Nothing running, nothing installed.
- spec-002 is `in-progress`, phase 1 done.
- Not looked at in a window, desktop or web: the change is in the client core. The web app was built
  but not run. Mase is to try it from omamac on a real remote tab; the debug log says "parked after",
  "resumed after", "couldn't resume" and "starting afresh".

## Next steps

- Mase's check over the network.
- **Phase 2**, the last frame faded: the frame is already kept through `Stop.Afresh`, since
  `mutableFrame` isn't cleared; a tab that goes off closes its `TerminalSession` and loses it, so the
  frame needs keeping in `RexHost` by block.
- **Phase 3**, warm tabs: extend `tabLevels` and `matchTerminals`; `parked` already records each
  terminal's tab.

## Gotchas

- **The server's count rule isn't what its notes say.** A RESUME must count every byte sent, not only
  those used, or it is refused with reason 3. Output in flight as a connection closes may be lost
  (browsers drop messages after `close()`; Ktor sometimes does), so such a terminal restores afresh.
  Worth raising with Rex.
- **`session.detach` ends the session's streams**, parked ones too, so parking is per session for now.
- **A stand-in server that sends with Ktor's buffered `send` must `flush()`**, or frames still queued
  when its handler returns are dropped and its byte count is wrong.
