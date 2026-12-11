# Handoff 2026-12-11: tabs ready to show again (spec-002)

## What happened

Mase: in Tono, switching to a tab on a remote host (omamac → omwork) takes a long time, every time.
`zenkai-agents` / `zenkai-product-pi` is his example. This session looked into why and wrote the fix
up as a spec. No code was changed.

- **Cause.** `RexHost` keeps terminals open only for the tab on screen. A switch closes the streams of
  the tab left with status 1000, which ends them on the server. Going back takes a new ticket, a new data
  connection and a **full Ghostty snapshot**. A snapshot holds the whole scrollback (a terminal keeps
  about 64 MiB) and the Kitty images in it.
- **Measured**, against a scratch server with a throwaway JVM test that drove `RexHost.showTab` (the test
  was deleted):
  - 200,000 colored lines came to a **23.6 MB snapshot**.
  - Switching to it took 130 ms over a unix socket, against 11–20 ms for a small terminal.
  - Over the tailnet that is seconds.
- **`zenkai-product-pi`.** `rex capture` shows only 107 lines of text (about 20 KB), so most of its
  snapshot is probably Pi's image previews. Not measured: no stream was opened on Mase's server. Tono's
  debug log prints "restored from a N-byte snapshot" for each terminal it opens.
- **The reference clients:**
  - **Rex for Mac** also ends the stream on every switch. A feedback post asks it to park and resume:
    "Switching tabs on a remote host resends the whole tab every time" (active).
  - **Rex for iOS** keeps the tab on screen and its neighbours open, and shows a recent tab's last screen
    faded while it reconnects.
- **The protocol already allows parking.** A data connection closed with any status other than 1000
  leaves its stream waiting 60 s for a RESUME, which continues from an exact byte count with no snapshot.
- **Decided with Mase** (waitlist 685: yes), written up as
  [spec-002](../specs/spec-002-tabs-ready-to-show/spec.md):
  - **Active:** the tab on screen.
  - **Warm:** the 3 most recent tabs plus the active tab's neighbours. Neighbours are warmed after 0.5 s
    on a tab, even if they've never been shown.
  - **Parked:** the next ~6 most recent tabs, for up to 60 s.
  - **Off:** every other tab; one that was shown keeps its last frame, drawn faded while its snapshot
    reloads.
  - **Three phases:** parking and RESUME; the faded last frame; warm tabs.
- backlog-035 is marked promoted to spec-002.

## Current state

- Branch `main`, pushed to `origin` (github.com/masegraye/tono). Nothing running, nothing installed.
- spec-002 is `accepted`. No phase has started.

## Next steps

Build **spec-002 phase 1: parking and resuming**. Read the spec first, then:

1. **Read the protocol** from a scratch server's `/llms.txt`: "Data Connections", "Resuming a Data
   Connection" and "When a Data Connection Closes". Fetch it with
   `curl --unix-socket /tmp/<you>/rex.sock http://x/llms.txt`.
2. **`rex/src/RexTerminalStream.kt`:**
   - Keep the reconnect token from WELCOME. The bytes are laid out in the comment at `open`, and today
     only the nonce is read.
   - Count the stream bytes used.
   - Add a `resume(client, endpoint, token, count)` next to `open`: a 25-byte RESUME, `0x02` + token +
     u64 count. Little-endian, like every handshake integer.
   - Add a way to close that parks: any status but 1000, with 1001 the first choice.
3. **`rex/src/TerminalSession.kt`:**
   - Park and resume on the same `GhosttyTerminal`. Today `run()` owns the stream and the terminal
     together, and `finally` closes both, so this needs restructuring.
   - When a data connection drops by itself, try a RESUME before starting afresh.
4. **`rex/src/RexHost.kt`:**
   - `matchTerminals` (under `terminalsLock`, see backlog-044) closes the terminals that left the tab.
     Park them instead, keep a recency list, cap the parked set at about 6, and resume a parked terminal
     when its tab is shown again within 60 s.
   - Phase 3 extends this list to warm tabs, so shape it for that.
5. **Tests:**
   - Extend the stand-in server in `rex/test@jvm/TerminalStreamsTest.kt` to keep parked streams and honour
     RESUME, and write the cases spec-002 lists under "How it is checked".
   - Then check against a scratch Rex server: a long terminal switched away and back within 60 s
     resumes; after 60 s it restores afresh.
6. **Write it down:**
   - A CHANGELOG line under Unreleased.
   - Correct the "Connections" section of `docs/how-it-works.md`, which says streams are never resumed.
   - Fill in spec-002's open questions.
   - Mark the phase in the spec.

Mase will try it himself from omamac against a real remote host. Agents never connect to his servers.

## Gotchas

- **The rules in `agent-workspace/readme.md` and `ops/subagents.md` are binding.**
  - Test only against your own scratch server: `rex server run --listen unix:///tmp/<you>/rex.sock`, with
    sessions named `kt-*`.
  - Never touch the Rex sessions of the machine you're on, omranchy included: you are running inside one.
  - No real desktop, and no `task install`.
- **The byte count must be exact**, or the server ends the stream. Count the snapshot too, and count
  everything used across every connection of the stream.
  - Frames still sitting in Ktor's `incoming` channel when you park haven't been used. Either feed them to
    the terminal before closing, or don't count them. The server resends from the count.
  - `RexStreamScanner` may hold a partial APC marker in `carry`. Those bytes were received and are owed to
    the scanner, so keep the scanner with the terminal across a park.
- **Reason 2.** The server's notes disagree on whether a fresh HELLO for a block with a parked stream is
  refused with reason 2 ("send a RESUME, which replaces it") or ends the parked stream. Find out on the
  scratch server. `openPatiently` already asks again after a reason 2.
- **One thread.** All terminals run on `terminalDispatcher`, a single thread, because libghostty-vt isn't
  thread-safe. Phase 1 doesn't add load, but phase 3 does.
- **A side issue, not measured.** Once a snapshot passes 1 MB, `receiveSnapshot` copies the whole buffer
  and walks its records again every time the stream pauses. On a slow link that happens after almost every
  chunk, so the cost grows with the square of the snapshot size. Parsing the record headers as they arrive
  would fix it, and is worth doing while you're in there.
- **Timing a switch.** A throwaway test like the one this session used is quick to write:
  - a `RexHost` with `SavedHost("scratch", "unix:///tmp/<you>/rex.sock")` and `rememberedSession`;
  - `showTab` back and forth;
  - wait for `state.terminals` and `TerminalSession.status == Live`;
  - read the "restored from" lines in `RexLog`.
