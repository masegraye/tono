# How it works

Tono is a Kotlin Multiplatform app. Its interface is built with Compose and its terminal emulation comes from
Ghostty. The Rex client underneath has no interface of its own. The same code runs in a desktop window and in a
browser.

## The protocol

A Rex server documents its own API at `GET /llms.txt` on its socket. The [rex](../rex/src) module implements it,
using one JSON control connection per server and one binary data connection for each terminal on screen.

## Terminal emulation

A terminal's stream starts with a snapshot in Ghostty's format. Tono uses Ghostty's terminal core, libghostty-vt,
to restore that snapshot and to interpret the output that follows.

- [native/](../native) builds the library from the Ghostty source pinned in [GHOSTTY.lock](../native/GHOSTTY.lock).
- [ghostty](../ghostty/src) calls it. On the desktop it goes through Java's foreign function API, using bindings
  generated from the library's headers. In a browser the library is a WebAssembly module, described in
  [Tono in a browser](web.md#what-the-server-does-for-the-page).

## Drawing

libghostty-vt reports which rows have changed. [TerminalView.kt](../tono/src/TerminalView.kt) draws their cells on
a Compose canvas in the Omarchy font and colors, and redraws in the new colors when the desktop's theme changes.

## Typing

Tono sends key events to the server as they came from the keyboard. The server applies key bindings and encodes the
keys for the terminal. Pasted text goes through libghostty-vt's paste encoder, which makes it safe and brackets it
when the program has asked for bracketed paste.

[RexActions.kt](../tono/src/RexActions.kt) lists what the app can do and the default key for each. The server's own
actions, such as Clear Terminal, show up in the palette too.

## Images

![An image shown in a terminal with the Kitty graphics protocol](images/terminal.webp)

Programs can show images with the Kitty graphics protocol, as `kitten icat`, file manager previews and plotting
tools do. libghostty-vt stores the images and works out where each one goes. Tono decodes PNGs for it and draws
them, scaled to cover the same cells as they do for the terminal's owner. Images are included in a terminal's
snapshot, so they're still there when you switch to another tab and back.

Tono only accepts pixels sent in the output itself. The parts of the protocol that name a file or shared memory to
read are turned off, so nothing a remote program prints can make your machine read its own files.

## The mouse

Programs that track the mouse, such as Neovim, htop and tmux, turn it on by setting terminal modes, which
libghostty-vt keeps track of. Its mouse encoder turns each click, drag, movement and wheel notch into the report
the program asked for, and sends nothing if the program didn't ask. When the program under the pointer isn't
tracking the mouse, the wheel scrolls the terminal's own history, or, on the alternate screen, which has none, is
sent as the up and down keys (xterm's alternate scroll, mode 1007).

## Scrolling

After the view scrolls, libghostty-vt hands back every row as changed, so every row is read again. Laying out a
screen of colored text takes longer than a frame, so the layouts are kept by what a row draws and not by which
row object it is: two rows that draw the same are equal, and a row that only moved finds its layout again. A turn
of the wheel then lays out the three rows it brought in. The same goes for a full-screen program that draws its
screen again a few lines on.

What the wheel says differs by toolkit. On the desktop a notch is 1, and a touchpad arrives as notches under X11.
In a browser the event says how far in pixels, which become the rows they cover. Small moves add up until they come
to a row (`tono/src/TerminalScroll.kt`).

With Smooth Scrolling on, the renderer asks libghostty-vt for a few rows past the view's top and bottom
(overscan). Each frame says how many rows the wheel has moved the view in all. When a frame arrives that has
moved, it is drawn that far back, which is where the picture was, and the distance is let out a share at a time
with each frame of the window. The rows past the edges are what shows on the way.

## The clipboard

A program can put text on your clipboard by writing OSC 52. Neovim does this when it yanks to the clipboard, and so
do tmux and the copy buttons in agents. Tono follows the same rules as Rex Rune:

- Only the terminal you're using can copy. That means the pane with keyboard focus, in the tab on screen, while the
  window has focus and neither the palette nor a dialog is open. Tono drops a copy from anywhere else, so a program
  you can't see can't replace what you were about to paste.
- Tono refuses text over 8 MiB. If several copies arrive at once, it keeps the last one.
- Tono never answers a program's request to read the clipboard, so nothing a program prints can get at what you've
  copied.

A browser only lets a page write to the clipboard when the page is served securely (localhost counts) and has
focus, and some browsers only allow it right after a key press or a click. When a browser refuses, the debug log
says so.

## Connections

Tono retries a dropped control connection and reloads everything when it comes back, and every terminal with it.

A terminal's stream starts with a snapshot of the whole terminal, its scrollback and the images in it, which on a
remote host can take seconds. So Tono keeps the tabs you're likely to go back to ready, at one of four levels
(spec-002), worked out again each time the tab on screen changes:

- **Active:** the tab on screen.
- **Warm:** your ten most recently shown tabs, and the tabs either side of the one on screen, once it has been
  there half a second (so flicking through tabs doesn't open each one passed). Their terminals stay connected and
  take in their programs' output, a little at a time so they don't hold up the one you're using, but draw
  nothing. Showing one is instant.
- **Parked:** the next six most recent. A terminal whose program is printing is parked only once it has been quiet
  for a second and a half (or after 30 seconds regardless), since output on its way as the connection closes can be
  lost, and then the server won't resume it. Their data connections are closed in a way that leaves the stream waiting
  on the server, which holds it, and what its program writes, for 60 seconds. Going back within that time sends a
  RESUME, and the server sends only what was missed.
- **Off:** every other tab, and parked ones after their 60 seconds. Their terminals are closed. Going back opens
  one afresh from a new snapshot, and meanwhile the tab shows its last frame, faded, under "Restoring…".

Tabs are kept across the three sessions most recently shown on each host. Going to another session gives up Tono's
terminals in the one you leave (`session.disown_block`), so your other devices keep them, but Tono stays attached
to it, which keeps its streams alive. Showing a fourth session detaches from the least recent, which ends its
streams on the server. A data connection that drops by itself is resumed the same way as a parked one.

The tab on screen goes first: while a terminal is restoring, no warm one is opened, and then they are opened one
at a time, so a big warm tab's snapshot never shares the link with the one you're waiting for. Nor is one opened
within three seconds of typing, pasting or scrolling into a program, since on a slow link your input would wait
behind it. A restore already under way goes on in the background, including one of a tab you left before it had
finished, for as long as that tab stays warm.

A RESUME has to count every byte the server sent on the stream's connections, or the server refuses it. Output on
its way as a connection closes can be lost (a browser drops it), so a terminal that was printing at that moment is
restored afresh rather than resumed. The code is `Link` in [TerminalSession.kt](../rex/src/TerminalSession.kt),
`matchTerminals` in [RexHost.kt](../rex/src/RexHost.kt) and `tabLevels` in
[TabLevels.kt](../rex/src/TabLevels.kt).

A machine that goes to sleep doesn't close its connections, so they look open for as long as nobody writes to them.
To catch this, Tono asks a server for its status once it has been silent for ten seconds. Any reply counts. If
nothing arrives in the next ten seconds, Tono treats the server as down. The code is `awaitSilence` in
[RexControl.kt](../rex/src/RexControl.kt).

## The keymap

Key bindings aren't built into the app. Tono sends its actions and their default keys to your home server, which
applies your Rex configuration on top and replies with the final bindings. Changes take effect when Rex reloads its
configuration.

## Tab names

Rex stores one label per window, and until someone sets it the label is a placeholder such as `Window 89abcdef`.
Each client decides what to show in place of the placeholder. Tono builds a name from the process the server
reports for the terminal, using the foreground program of the focused pane and that program's directory.

## Where things are

| Module | What it is |
|---|---|
| [tono](../tono) | The interface, shared by the desktop and the web |
| [rex](../rex) | The Rex client, with no interface: connections, sessions and live terminals |
| [ghostty](../ghostty) | libghostty-vt, as a shared library on the desktop and as WebAssembly in a browser |
| [desktopApp](../desktopApp) | Puts Tono in a window |
| [webApp](../webApp), [server](../server) | Put Tono on a web page and serve it |
| [omarchy-theme](../omarchy-theme), `-compose`, `-ktor` | Read the Omarchy theme, turn it into a Compose theme, and serve it to web pages |

[Working on Tono](development.md) covers the rest.
