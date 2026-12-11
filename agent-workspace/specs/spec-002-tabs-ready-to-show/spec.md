# spec-002: Tabs ready to show again

| | |
|---|---|
| Status | done |
| Promoted from | backlog-035 |
| Builds on | backlog-044 (one stream per terminal, refusals asked again) |
| Asked for by | Mase, 2026-12-11 ("every tab switch forces a long recovery"; 685: yes) |

## What

Going back to a tab shows it at once, or as near as the network allows, instead of fetching the
terminal's whole snapshot again. Each tab is kept at one of four levels, by how likely it is to be
shown next:

| Level | Stream | Local terminal | Drawn | Showing it again |
|---|---|---|---|---|
| **Active** | open | yes | yes | — |
| **Warm** | open, output taken in | yes | no | at once |
| **Parked** | dropped without ending; the server holds it for 60 s | yes | no | RESUME: only the bytes missed |
| **Off** | none | no; a tab that was shown keeps its last frame | no | a fresh snapshot, under the last frame faded |

## Why

`RexHost` keeps a terminal open only for the panes of the tab on screen. Every switch closes the
streams of the tab left (status 1000, which ends them on the server) and opens the new tab's from a
ticket, a data connection and a full snapshot.

A snapshot holds the whole scrollback and the images in it, and a terminal keeps about 64 MiB of
scrollback. In a scratch run, 200,000 colored lines made a 23.6 MB snapshot; over a unix socket a
switch to it took 130 ms, against 11–20 ms for a small terminal. Over the tailnet that is seconds.
Mase sees it from omamac on `zenkai-agents` / `zenkai-product-pi`: a Pi tab whose text is only
107 lines, so most of its snapshot is probably Pi's image previews (Kitty images, carried as
pixels). Not measured yet; Tono's debug log says "restored from a N-byte snapshot" for each open.

What the reference clients do:

- **Rex for Mac** ends the stream on every switch too. A Rex Beta feedback post, "Switching tabs on a
  remote host resends the whole tab every time" (active, 2026-10-27), asks it to park and resume, or
  keep neighbours open like iOS. The Mac does resume streams after a dropped connection
  (mac/0.1.0-preview.7) and holds the last screen under "Reconnecting…".
- **Rex for iOS** keeps "only the tab on screen and the tabs on either side of it" open
  (ios/0.1.0-1422), and shows a recently visited tab's last screen, faded, while it reconnects
  (ios/0.1.0-1687).

This spec goes further than both: iOS's neighbours, plus recent tabs, plus parking.

## Decided

### Which tab is at which level

One recency list of the tabs shown, across sessions and hosts, newest first. Each time the tab on
screen changes, the levels are worked out again:

1. **Active:** every pane of the tab on screen.
2. **Warm:** the three most recently shown tabs other than the active one, and the tabs either side
   of the active one in its session's tab order. That is 3 to 5 tabs.
   - A neighbour is warmed only once the active tab has been on screen for about half a second, so
     flicking through tabs with Next Tab doesn't fetch each one passed.
   - Neighbours are warmed whether or not they've been shown before (685).
3. **Parked:** the next six or so in the recency list, while within the server's 60 s.
4. **Off:** every other tab, and those never shown that aren't neighbours.

The counts are constants, not settings.

### Moving between levels

- A tab leaving warm or active is **parked**, never dropped.
- A parked tab that becomes active or warm is **resumed**.
- A parked tab whose 60 s run out goes **off**. One the server won't resume (close 1013 "data
  reconnect required", or a refused RESUME) goes off too, and is opened afresh if it is wanted.
- A tab that goes off keeps its last drawn frame, if it had one. Its local terminal is closed.
- A tab closed on the server leaves every level.
- When a data connection drops by itself (network, sleep), active and warm tabs resume; parked
  ones just go on waiting.

### Parking and resuming (the protocol)

From the server's `/llms.txt`, "Resuming a Data Connection":

- Closing with any status other than 1000, or a dropped connection, leaves the stream waiting for
  a resume for 60 s, with its output held.
- A RESUME is 25 bytes: `0x02`, the 16-byte reconnect token from the latest WELCOME, then the number
  of stream bytes used so far as a 64-bit integer. It needs no ticket and no control connection.
- The count must be exact: every stream byte the client used, the snapshot included, across every
  connection of the stream. Bytes read ahead and not used don't count. A wrong count ends the
  stream.
- Each WELCOME carries a new token; the nonce stays the same.

So `RexTerminalStream` keeps the token and counts bytes as `TerminalSession` uses them.
`TerminalSession` can park (close its connection with a status other than 1000, keep everything
else) and resume (new connection, RESUME, carry on feeding the same terminal).

### Warm terminals

- A warm terminal takes in output but is never drawn, and never claims its size (backlog-035).
- All terminals share one thread (`terminalDispatcher`; libghostty-vt isn't thread-safe). A warm
  terminal takes output in smaller amounts than the active one, so busy agents in warm tabs don't
  hold up scrolling on screen.

### Off, with the last frame

- Showing a tab that is off, but was shown before, draws its last frame faded, with "Restoring…",
  until the new snapshot has been restored. A tab never shown keeps today's "Restoring…".

## Found in phase 1

Against a scratch Rex server (2026-12-11, API 12), with a throwaway JVM check driving
`RexTerminalStream` and `RexHost`:

- **A HELLO for a block whose stream is parked is welcomed**, and ends the parked stream: a RESUME
  with the old token is then refused with reason 3. Reason 2 comes only while a connection to the
  stream is still open. A RESUME while the old connection is still open is welcomed, and replaces it.
- **Parking closes with 1001 "parked".** The server logs "data connection lost, waiting for resume".
- **The count must be every byte the server sent**, not only those used: a RESUME counting fewer
  (196,608 of a 12.5 MB snapshot; 0 after a few chunks had arrived; part of live output) is
  refused with reason 3, and one more is refused with reason 5. The server's notes say bytes read
  ahead and not used needn't be counted; it doesn't behave that way. Worth raising with Rex.
  - So a park reads the connection to its end after closing it, and counts what comes. The server
    finished sending a 12.5 MB snapshot it had queued before closing, and a RESUME counting all of
    it was welcomed.
  - Output on its way as the connection closes can still be lost: a browser drops messages that
    arrive after `close()`, and Ktor dropped a frame in about one run in ten in a probe. Such a
    terminal is restored afresh when next shown (the stand-in tests cover it). A terminal printing
    every 50 ms was parked and resumed five times out of five on the scratch server.
- **Detaching from a session ends its streams**, parked ones included (a RESUME after
  `session.detach`, even after attaching again, is refused with reason 3). Tono detaches from the
  session it leaves, so parking works within the selected session only: the terminals of a session
  left are closed, as before. Keeping recent sessions attached would change who owns their blocks
  (a detach passes them on), and is left for later.
- **Measured** on the scratch server over a unix socket: a terminal with 200,000 colored lines
  (a 12.5 MB snapshot) took 136 ms to open from its snapshot, and 9 ms to resume. After 65 s away
  it was restored afresh.

## Found in phases 2 and 3

- **Levels are per session.** Since detaching ends a session's streams (phase 1), the recency
  list still spans sessions, but only the selected session's tabs are kept warm or parked. A
  session's tabs go off when another session is shown, keeping their last frames, which are
  shown faded when it is shown again.
- **Neighbours don't take a warm place.** The three warm recent tabs are counted after the
  neighbours, so up to five tabs are warm, as the spec said. A tab that is a neighbour and recent
  is counted once.
- **The panes a zoom hides** in the tab on screen are kept warm, not parked.
- **A last frame is kept for every terminal let go**, the 48 most recent, and also when the
  control connection drops: after a reconnect, each tab shows its last frame faded while it is
  restored. A closed block's frame is forgotten.
- **A frame restored afresh** (a resume refused) keeps the terminal's own last frame up, faded,
  too: whatever isn't live and has a frame is drawn faded.
- **Five warm terminals on one thread are not too many.** `WarmLoadMeasureTest` scrolls the
  terminal on screen a row at a time and times the wait for the frame that shows it, with the five
  warm terminals quiet and then printing (JVM, a stand-in server, 2026-12-11):

  | Warm output, in all | median | p90 | p99 | worst |
  |---|---|---|---|---|
  | none | 0.71 ms | 1.21 ms | 1.75 ms | 6.67 ms |
  | 0.5 MB/s | 0.46 ms | 0.80 ms | 1.09 ms | 1.68 ms |
  | 5 MB/s | 0.13 ms | 0.28 ms | 0.62 ms | 0.65 ms |
  | 37.8 MB/s (as fast as they could) | 0.08 ms | 0.17 ms | 0.41 ms | 0.53 ms |

  An undrawn terminal takes 128 KiB at a time and then yields the thread, and draws nothing.
  (Faster under load because the thread is never asleep.) The stand-in's terminals are 40×5, so
  the frames drawn here cost less than a full-size one; the share of the thread warm terminals
  take doesn't depend on that. ScrollTelemetry in the real app, over a real link, is still to do.
- **Seen.** The faded frame in an offscreen render test (`StaleFrameRenderTest`) and in the desktop
  app on a nested display against a scratch server behind a link slowed to 1.5 MB/s: after a
  reconnect, and for a tab let go after 60 s, the 12.5 MB terminal showed its last frame faded with
  "Restoring…" for the seconds the snapshot took ([designs/last-frame-faded-desktop.png](designs/last-frame-faded-desktop.png)).
  Going back to a tab that was warm was instant. The web app, built and run against a scratch
  server in headless Chromium, showed its terminal live and warmed the neighbouring tab; switching
  tabs by key wasn't driven there.

## Decided after phase 3

- **Tabs are kept across the three most recent sessions per host**
  ([adr-003](../../decisions/adr-003-attached-to-recent-sessions-owning-nothing-there.md), superseding
  adr-002). A session left is disowned (`session.disown_block`), not detached from: Tono gives up its
  terminals there, so other devices keep them, and stays attached, so its streams go on. adr-002 had
  kept tabs within the session on screen only; Mase's debug log showed a 42 MB tab refetched, 45 s,
  on going to another session on the same host and back.
- **The tab on screen is restored first.** No warm terminal is opened while a terminal is restoring;
  then they are opened one at a time, neighbours first, then by recency. In the same log, the tab
  on screen shared the link with a 36 MB warm tab's snapshot, both times.
- **Nor while input is being sent.** No warm terminal is opened within 3 s of keys, text, a paste
  or a mouse report being sent to a program (`inputQuietMillis`). Mase's scroll recording on
  omamac, over a relayed link: round trips of 150-790 ms (median per second) while a warm tab's
  21 MB snapshot arrived, 10-50 ms once it was done. A snapshot can't be paused once begun (a
  scratch server sent a whole 12.5 MB one after the connection was closed), so only starting one
  can wait. A restore under way goes on, such as that of a tab left before it was restored, for as
  long as the tab is warm.

## Changed after Mase's first use (2026-12-11)

- **Ten warm recent tabs, not three.** Working across five or six tabs for a few minutes pushed the
  tab gone back to past the third most recent, then past the server's minute for a parked stream,
  and it was restored afresh. `TabKeeping.warmRecent` is 10.
- **A terminal is parked once its output has stopped for 1.5 s** (`parkQuietMillis`), and taken in
  undrawn until then; one that never stops is parked after 30 s (`parkHoldMillis`). Parking a
  terminal mid-output usually lost bytes in flight, and then the server refused to resume it.
- **Checked against a scratch server** that tab 1 stays warm through tab 1, 2, 1, 3, 1, 4, 1:
  the same terminal, live throughout, fetched once, over a unix socket and behind a link
  throttled to 3 MB/s. A switch back before the tab's first snapshot has arrived still says
  "Restoring…": that snapshot is the one first asked for, and on a slow link it shares the link
  with the warm tabs' snapshots.

## Not decided

- Whether Rex's server should take a RESUME count short of what it sent, as its notes say. If it
  does, a terminal busy as it is parked would resume instead of restoring afresh.

## Phases

1. **Parking and resuming** (done, 2026-12-11). `RexTerminalStream`: reconnect token, byte count, RESUME. `TerminalSession`:
   park and resume, and resume after a drop. `RexHost`: the tab left is parked instead of closed,
   and resumed when shown again within 60 s; a recency list; the parked cap. This also mends
   dropped data connections, which today always start afresh (backlog-044, "No RESUME").
2. **The last frame, faded** (done, 2026-12-11). A tab that is off but was shown keeps its last frame and shows it
   faded while its snapshot comes.
3. **Warm tabs** (done, 2026-12-11). The recency list and neighbours decide which terminals stay open; warm terminals
   take output without drawing; the half-second wait before warming neighbours.

Each phase leaves both apps working and adds a line under Unreleased in `CHANGELOG.md`.

## How it is checked

- **Stand-in server tests** (`rex/test@jvm`, Ktor with real sockets, as `TerminalStreamsTest`),
  extended to RESUME: a parked stream resumes with the bytes missed and no snapshot; the count is
  exact across several parks; a resume after 60 s or one refused falls back to a fresh snapshot;
  quick switches never leave a stream open or parked twice; a closed tab leaves every level.
- **The level rules** as plain unit tests: recency list, neighbours, caps, the half-second wait.
- **A scratch Rex server** (`rex server run --listen unix:///tmp/<you>/rex.sock`, sessions `kt-*`):
  a long terminal, switched away and back within 60 s, resumes; after 60 s it restores afresh.
- **ScrollTelemetry** (phase 3): scrolling the tab on screen while four or five warm terminals
  stream output.
- **Seen:** the faded last frame in an offscreen render test, and in the desktop app on a nested
  display. The web app is built and run against the scratch server.
- **Over the network:** Mase, from omamac, on a real remote tab. Agents don't connect to his
  servers.
