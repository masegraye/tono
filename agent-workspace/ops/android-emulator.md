# The Android emulator, for real touch and a real on-screen keyboard

How to open the web app in Chrome on an emulated Android phone or tablet, with no window on the
desktop, and drive it by touch from the command line. A desktop browser's phone mode has touch
events but no on-screen keyboard; this has both. Worked out for backlog-055 on 2026-11-24, with
emulator 37.3.10 and the system image `android-35;google_apis;x86_64`, which has Chrome 124 and
Gboard in it.

## What there is

- The Android SDK is at `~/Android/Sdk`, and `/dev/kvm` works.
- Two devices (AVDs) of Tono's own, left in place between uses:

  | Name | Profile | Screen | In Chrome |
  |---|---|---|---|
  | `tono-phone` | Pixel 7 | 1080 by 2400, upright | 411 by 783 in the page's own units (2.625 pixels each) |
  | `tono-tablet` | Pixel Tablet | 2560 by 1600, on its side | 1280 wide (2 pixels each) |

  Each takes about 1.6 GB under `~/.android/avd/` once it has been booted.
- **The other AVDs (`feel-proto`, `s002-*`) are the Zenkai project's. Never start, change or
  delete them.** Zenkai's agents use the same SDK and the same `adb` server, so every `adb`
  call names its device with `-s`, and nobody runs `adb kill-server`.

To make the two again, should they be gone:

```bash
export ANDROID_HOME=~/Android/Sdk
A=$ANDROID_HOME/cmdline-tools/latest/bin/avdmanager
echo no | $A create avd -n tono-phone  -k "system-images;android-35;google_apis;x86_64" -d pixel_7
echo no | $A create avd -n tono-tablet -k "system-images;android-35;google_apis;x86_64" -d pixel_tablet
```

Both come with `hw.keyboard=no`, which is what makes Gboard come up. An AVD made in Android
Studio often has a hardware keyboard, and then no keyboard appears on the screen.

## What the page is served from

As for any check (see [subagents.md](subagents.md)): the web app built in your own worktree,
served on a port of your own, against a scratch Rex server of your own. One thing more: the
server asks the `tailscale` command for the tailnet's machines and offers them in Add Host, one
tap from Mase's real machines, and nothing in an emulator's browser can be stubbed. So give the
server a `tailscale` that knows nobody.

```bash
T=/tmp/<you>; mkdir -p $T/bin $T/rex-state $T/xdg/{config,state,data}
printf '#!/bin/sh\nexit 1\n' > $T/bin/tailscale && chmod +x $T/bin/tailscale

# The scratch Rex server, and something in it to look at
XDG_CONFIG_HOME=$T/xdg/config XDG_STATE_HOME=$T/xdg/state XDG_DATA_HOME=$T/xdg/data \
  rex server run --listen unix://$T/rex.sock --state-dir $T/rex-state > $T/rex-server.log 2>&1 &
S="-S unix://$T/rex.sock"                       # on every rex call, or it is Mase's server
rex session new $S <you>-a --window alpha -c $T
for n in bravo charlie delta echo foxtrot golf hotel india juliet kilo lima mike; do
  rex window new $S -s <you>-a $n --focus=false; done   # enough tabs for the sidebar to scroll on a phone

# The web app
./kotlin build -m webApp
PORT=<a free port>
PATH=$T/bin:$PATH REX_SERVER=unix://$T/rex.sock PORT=$PORT \
  WEB_DIR=$PWD/build/tasks/_webApp_buildWasmJsAppWasmJsDebug ./kotlin run -m server > $T/web-server.log 2>&1 &
curl -s http://127.0.0.1:$PORT/api/tono/tailnet    # must print []
```

## Booting with no window

```bash
export ANDROID_HOME=~/Android/Sdk
EMU=5600                                         # the emulator's own port: even, 5554 to 5682, and not one in `adb devices`
ADB="$ANDROID_HOME/platform-tools/adb -s emulator-$EMU"
env -u DISPLAY -u WAYLAND_DISPLAY QT_QPA_PLATFORM=offscreen \
  $ANDROID_HOME/emulator/emulator -avd tono-phone -port $EMU \
  -no-window -no-audio -no-boot-anim -no-snapshot-save -gpu swiftshader_indirect > $T/emulator.log 2>&1 &
$ADB wait-for-device
until [ "$($ADB shell getprop sys.boot_completed | tr -d '\r')" = 1 ]; do sleep 3; done
```

- `-no-window` is what keeps it off Mase's screen; taking `DISPLAY` and `WAYLAND_DISPLAY` away
  as well means it couldn't open one if it tried. Never start it without both.
- A cold boot took about 20 seconds. `-no-snapshot-save` keeps each start a clean one.
- One at a time is plenty: each takes 2 GB of memory. The phone ran on 5600 and the tablet on 5602.

## Opening the page

```bash
$ADB reverse tcp:$PORT tcp:$PORT                 # the emulator's localhost:$PORT is now the host's
# Chrome without its first-run screens
$ADB shell 'echo "chrome --disable-fre --no-default-browser-check --no-first-run" > /data/local/tmp/chrome-command-line'
$ADB shell am set-debug-app --persistent com.android.chrome
$ADB shell am start -n com.android.chrome/com.google.android.apps.chrome.Main \
  -a android.intent.action.VIEW -d "http://localhost:$PORT/"
```

- **Use `adb reverse` and `http://localhost`, not `http://10.0.2.2`.** The emulator does reach
  the host's 127.0.0.1 as 10.0.2.2, but a page from there isn't a secure one to Chrome, and
  the things that need one (notifications, the clipboard) aren't offered to it.
- The page takes about 25 seconds to appear the first time (12 MB, and software drawing).
- On its first start Chrome asks to send notifications of its own ("Chrome notifications make
  things easier", then Android's "Allow Chrome to send you notifications?"). Tap Continue and
  Allow: without that, no page can be allowed notifications either.

## Touching, typing and looking

```bash
$ADB exec-out screencap -p > $T/shot.png         # a picture, in the screen's pixels: tap where the picture shows
$ADB shell input tap 540 1200                    # a tap
$ADB shell input swipe 400 1900 400 900 400      # a swipe, over 400 milliseconds
# A long press and then a drag, a step at a time (input swipe can't do this: it never rests first)
$ADB shell 'input motionevent DOWN 400 1018; sleep 0.9
            for y in 980 940 900 860 820 780 760; do input motionevent MOVE 400 $y; done
            input motionevent UP 400 760'
# Turning the tablet: 0 is as the device is built (the tablet on its side, the phone upright), 1 a quarter turn
$ADB shell 'settings put system accelerometer_rotation 0; settings put system user_rotation 1'
```

What to know:

- **Type by tapping Gboard's keys**, found in a screenshot. That is the real path: the keyboard
  edits a hidden field and Tono types what changed. `input text` and `input keyevent` are
  something else, a hardware keyboard's keys; they arrive with no gap between them, and Tono
  types some of them twice (see backlog-029).
- Each `input` takes about half a second to start, so taps can't be made faster than that.
- Read what reached the shell from the server, not from the picture:
  `rex capture $S -s <session> -w <tab's number>`; and what a drag did with `rex window ls $S -s <session>`.
- **Don't attach Chrome's developer tools** (`adb forward tcp:N localabstract:chrome_devtools_remote`)
  to a page you are typing into. After one `Runtime.evaluate` the page no longer counted as
  focused (`document.hasFocus()` false): the keyboard came up and nothing typed arrived, and
  the terminal's size was no longer taken, until Chrome was stopped (`am force-stop
  com.android.chrome`) and started again. It is still the way to ask the page a question
  (it showed why notifications don't appear); ask it last, and restart Chrome after.
- The emulator's clock, and so the terminal's `ls` dates, are the host's.

## Tearing down

```bash
$ADB emu kill                                    # the emulator; the AVD stays
# then the web server, the scratch Rex server's sessions, and the Rex server, as in subagents.md
```

`adb reverse` and the forward go with the emulator. Leave the `tono-*` AVDs where they are.
