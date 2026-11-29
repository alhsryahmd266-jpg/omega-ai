#!/usr/bin/env bash
# Runs Omega Sight on an Android emulator (called by the emulator action):
#   1. the screens, 2. the model self-test with a tiny generated model, 3. the image test, 4. the accessibility service,
#   5. an end-to-end run: the app captures the screen of a stand-in game (testgame), finds its bots and aims at them with real gestures.
# Everything is best effort: a failing step is logged and the next one still runs. Screenshots and logs go to $OUT.
set -u
OUT="${OUT:-preview-out}"
APK="${APK:?path of the app debug apk}"
GAME="${GAME:?path of the test game apk}"
MODEL="${MODEL:-}"
PKG=com.omega.sight
GPKG=com.omega.sight.testgame
HERE="$(cd "$(dirname "$0")" && pwd)"
mkdir -p "$OUT"
exec > >(tee -a "$OUT/preview.log") 2>&1

step() { echo; echo "=== $(date +%T) $*"; }
shot() { adb exec-out screencap -p > "$OUT/$1.png" 2> /dev/null; echo "shot $1: $(stat -c %s "$OUT/$1.png" 2> /dev/null) bytes"; }
# the command string is quoted for the device's shell too (it may contain ";")
app() { adb shell "am start -W -n $PKG/.ui.MainActivity --es sight_cmd '$1'" > /dev/null; }
tags() { adb logcat -d -s "$@" | tail -n "${LINES_MAX:-4}"; }
# the emulator draws everything in software and is slow: now and then its launcher shows "isn't responding" over the game. That is a
# message of the system (the app rightly stops under it, see the window guard); close it with "Wait" so the run can go on, and say so
anr() {
  if adb shell dumpsys window windows 2> /dev/null | grep -q "Application Not Responding"; then
    echo "a system 'not responding' message was over the screen ($1): tapping Wait"
    # by position, not with uiautomator: while uiautomator is connected Android switches the other accessibility services off, and the
    # app's gesture service with them (its hands-off test stops for good). uiautomator is only the fallback
    if ! python3 "$HERE/anr.py"; then
      echo "  (the position did not close it: falling back to uiautomator)"
      python3 "$HERE/ui.py" tap '^Wait$' || true
    fi
    sleep 1
  fi
}
# wait about N seconds, looking at the screen for that message every second or so (it stops the app for as long as it is there)
nap() {
  local n=$1
  while [ "$n" -gt 0 ]; do
    sleep 1
    anr "$2"
    n=$((n - 1))
  done
}

step "device"
adb wait-for-device
adb shell getprop ro.build.version.sdk
adb shell wm size
adb shell wm density
adb logcat -G 16M > /dev/null 2>&1 || true
adb shell settings put system accelerometer_rotation 0
adb shell settings put system user_rotation 0
# the emulator draws everything in software: no animations, so the launcher and the system have less to do
adb shell settings put global window_animation_scale 0
adb shell settings put global transition_animation_scale 0
adb shell settings put global animator_duration_scale 0
# the system's first-time message "Viewing full screen - Got it" would sit over the game and (rightly) stop the aim: mark it as seen
adb shell settings put secure immersive_mode_confirmations confirmed
adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard 2> /dev/null || true
# three-button navigation: with the gesture navigation the launcher watches every touch, and this slow emulator often does not answer in
# time ("Pixel Launcher isn't responding" over the game, many times). A phone has more than enough power; this only keeps the run honest
adb shell cmd overlay enable com.android.internal.systemui.navbar.threebutton || echo "(three-button navigation could not be set)"
sleep 6

step "install"
adb install -r -g "$APK" || { echo "the app did not install"; exit 1; }
adb install -r -g "$GAME" || echo "the test game did not install"
adb shell pm list packages | grep omega
adb shell dumpsys package "$PKG" | grep -E "granted=true|requested permissions" | head -20

step "screens"
adb logcat -c
adb shell am start -W -n "$PKG/.ui.MainActivity" > /dev/null
sleep 5
shot 01-top
app "open_all"; sleep 2
app "scroll:setup"; sleep 1; shot 02-setup
app "scroll:files"; sleep 1; shot 03-files
app "scroll:tests"; sleep 1; shot 04-tests
app "scroll:reward"; sleep 1; shot 04b-reward
app "scroll:tuning"; sleep 1; shot 05-tuning
adb shell input swipe 540 1900 540 600 300; sleep 1; shot 06-tuning-2
adb shell input swipe 540 1900 540 600 300; sleep 1; shot 07-tuning-3
app "scroll:limits"; sleep 1; shot 08-limits

step "model self-test"
if [ -n "$MODEL" ] && [ -f "$MODEL" ]; then
  adb push "$MODEL" /data/local/tmp/vision.tflite > /dev/null
  adb shell "run-as $PKG sh -c 'mkdir -p files/models && cat /data/local/tmp/vision.tflite > files/models/vision.tflite'"
  adb shell "run-as $PKG ls -la files/models"
  adb logcat -c
  app "scroll:files"; sleep 2; shot 10-files-with-model
  app "test_vision"; sleep 10; shot 11-vision-test
  adb shell input keyevent KEYCODE_BACK; sleep 1
  # that model ignores the picture and always answers the same boxes: left in, the app would chase boxes that never move on the screen.
  # The game runs below use the app's own detectors only (motion, far motion, the red glow, the screen furniture).
  adb shell "run-as $PKG rm -f files/models/vision.tflite"
  echo "the test model is removed again"
else
  echo "no test model: skipped"
fi

step "accessibility service"
adb shell settings put secure enabled_accessibility_services "$PKG/com.omega.sight.input.SightService"
adb shell settings put secure accessibility_enabled 1
sleep 5
adb shell dumpsys accessibility | grep -i -B1 -A6 "omega" | head -30
app "scroll:setup"; sleep 2; shot 12-setup-accessibility

# a smaller screen for the game part: the emulator draws with its CPU, and a real phone has a GPU for that. It also makes the screen
# size differ from the panel's own size, as it does on phones whose owner changed the display size.
adb shell wm size 720x1600
adb shell wm density 280
sleep 3

step "the stand-in game alone (baseline: nothing aims)"
adb shell am force-stop "$GPKG"
adb logcat -c
adb shell am start -W -n "$GPKG/.GameActivity" > /dev/null
sleep 18
shot 20-game-baseline
cp "$OUT/20-game-baseline.png" "$OUT/20-game-baseline-keep.png"
adb logcat -d -s SightTestGame:I > "$OUT/game-baseline.log"
tail -n 2 "$OUT/game-baseline.log"
adb shell wm size

step "image test on that picture"
adb push "$OUT/20-game-baseline-keep.png" /data/local/tmp/still.png > /dev/null
adb shell "run-as $PKG sh -c 'cat /data/local/tmp/still.png > files/still.png'"
adb logcat -c
app "still:/data/data/$PKG/files/still.png"; sleep 12; shot 21-image-test
tags AndroidRuntime:E System.err:W
adb shell input keyevent KEYCODE_BACK; sleep 1

step "pick the stand-in game and start the capture"
adb shell appops set "$PKG" PROJECT_MEDIA allow
adb shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS 2> /dev/null
adb shell am force-stop "$GPKG"
app "game:$GPKG;scroll:setup"; sleep 2
adb logcat -c
app "start_capture"
started=0
for i in $(seq 1 20); do
  sleep 2
  if adb logcat -d -s SightLive:I | grep -q "capture: started"; then started=1; break; fi
  if [ "$i" -eq 3 ] || [ "$i" -eq 7 ] || [ "$i" -eq 11 ]; then
    echo "no capture yet ($i): looking for the system dialog"
    shot "30-dialog-$i"
    python3 "$HERE/ui.py" texts | head -30
    python3 "$HERE/ui.py" consent || true
  fi
done
echo "capture started: $started"
shot 31-capture-started
tags SightLive:I

step "motion test: the app aims at the bots of the stand-in game"
# the number of gestures the app has sent so far (the app writes its numbers to the log every two seconds)
sent() { adb logcat -d -s SightLive:I | grep "strokes sent=" | tail -n 1 | sed -E 's/.*strokes sent=([0-9]+).*/\1/'; }
focus() { adb shell dumpsys window | grep -E "mCurrentFocus" | head -1; }
anr "before the motion test"
adb logcat -c
# the game first, alone, until it draws: the app must not start touching a window that is still opening (the system drops such touches)
adb shell am start -W -n "$GPKG/.GameActivity" > /dev/null
f=0
for i in $(seq 1 30); do
  sleep 1
  anr "game start"
  f=$(adb logcat -d -s SightTestGame:I | tail -n 1 | sed -nE 's/.* frames=([0-9]+) .*/\1/p')
  [ "${f:-0}" -ge 20 ] && break
done
echo "the game is up: ${f:-?} pictures drawn"
app "motion_test"
nap 8 "aim 10 s"; shot 40-aim-10s; focus
adb shell top -b -n 1 -m 14 2> /dev/null | head -n 22 > "$OUT/top-10s.txt"
nap 16 "aim 30 s"; shot 41-aim-30s
sent_a=$(sent)
echo "--- the notification shade is pulled down over the game: the app must stop touching"
adb shell cmd statusbar expand-notifications
sleep 5; shot 44-shade-over-game; focus
sent_b=$(sent)
sleep 8
sent_c=$(sent); focus
echo "--- the shade is closed again: the app may go on"
adb shell cmd statusbar collapse
sleep 8; shot 45-shade-closed; focus
sent_d=$(sent)
echo "SHADE CHECK: gestures before the shade ${sent_a:-?}; at +5 s under the shade ${sent_b:-?}; at +13 s under the shade ${sent_c:-?}; 8 s after closing it ${sent_d:-?}"
echo "(a good run: the number stays the same while the shade is down, and grows again after it is closed)"
adb logcat -d -s SightLive:I | grep "guard:" | tail -n 12 | cut -c1-300
nap 12 "aim 65 s"; shot 42-aim-65s
nap 16 "aim 80 s"; shot 43-aim-80s
LINES_MAX=3 tags SightTestGame:I
LINES_MAX=2 tags SightLive:I

step "results"
adb logcat -d -s SightTestGame:I > "$OUT/game.log"
adb logcat -d -s SightLive:I SightCmd:I > "$OUT/sight.log"
adb logcat -d -s SightTrace:I SightGameTrace:I > "$OUT/trace.log"
echo "trace lines: $(wc -l < "$OUT/trace.log")"
# the app writes one SightTrace line per picture while its hands-off test runs and the game is in front: a test that ran all the time
# has some for the whole length of the run (a test that stopped early shows its last line long before the end)
echo "app trace lines: $(grep -c 'SightTrace: f=' "$OUT/trace.log"); first: $(grep -m1 'SightTrace: f=' "$OUT/trace.log" | cut -c1-18); last: $(grep 'SightTrace: f=' "$OUT/trace.log" | tail -n 1 | cut -c1-18); run ended: $(date +%m-%d\ %T)"
echo "capture events:"; grep "capture:" "$OUT/sight.log" | tee "$OUT/capture-events.txt"
echo "baseline:"; python3 "$HERE/analyze.py" "$OUT/game-baseline.log" | tee "$OUT/analysis-baseline.txt"
echo "with the app aiming:"; python3 "$HERE/analyze.py" "$OUT/game.log" | tee "$OUT/analysis-aim.txt"
adb logcat -d | grep -E "AndroidRuntime|FATAL|SIGSEGV|Fatal signal|tflite|litert|TfLite|omega\.sight" | tail -n 120 > "$OUT/errors.log"
echo "error log lines: $(wc -l < "$OUT/errors.log")"
# why the system said "not responding": its own report (which app, which input) with the load of the machine
adb logcat -d | grep -E "ANR in|Reason:|Load:|CPU usage" -A 3 | cut -c1-240 | head -n 80 > "$OUT/anr-reasons.log"
echo "anr report lines: $(wc -l < "$OUT/anr-reasons.log")"

step "what the app really saw (pictures kept by its debug build, and its numbers about them)"
mkdir -p "$OUT/frames"
for f in $(adb shell "run-as $PKG ls files/dbg" 2> /dev/null | tr -d '\r'); do
  adb exec-out "run-as $PKG cat files/dbg/$f" > "$OUT/frames/$f" 2> /dev/null
  echo "picture $f: $(stat -c %s "$OUT/frames/$f") bytes"
done
adb logcat -d -s SightLive:I | grep "dbg=" | sed -E 's/^(.{18}).*inGame=([a-z]+) covered=([^ ]+) .*\| (motion=[0-9]+ far=[0-9]+ glow=[0-9]+ model=[0-9]+ tracks=[0-9]+).* \| dbg=(.*)$/\1 inGame=\2 cov=\3 \4 | \5/' > "$OUT/seen.txt"
echo "numbers lines: $(wc -l < "$OUT/seen.txt")"; head -n 40 "$OUT/seen.txt" | cut -c1-260

step "smart rewards: switched on, the app goes on aiming at the bots for a while"
# the main run above is read and saved already; this is only to see that the learner runs in the real app without a fault and counts
adb logcat -c
app "reward_on"
# the app came to the front to take that command: the game goes back in front, and the hands-off test (still on) goes on aiming
adb shell am start -f 0x20000 -n "$GPKG/.GameActivity" > /dev/null
nap 60 "rewards 60 s"; shot 46-rewards-on
adb logcat -d -s SightTestGame:I > "$OUT/reward-game.log"
adb logcat -d -s SightLive:I | grep "strokes sent=" | sed -E 's/.*(strokes sent=[0-9]+ done=[0-9]+ cancelled=[0-9]+ failed=[0-9]+).*(reward on=.*)/\1 | \2/' | tail -n 6 | tee "$OUT/reward-live.txt" | cut -c1-300
echo "with the rewards on:"; python3 "$HERE/analyze.py" "$OUT/reward-game.log" | tee "$OUT/analysis-reward.txt"
adb logcat -d | grep -E "AndroidRuntime|FATAL|SIGSEGV|Fatal signal" | tail -n 40 > "$OUT/errors-reward.log"
echo "crash lines while the rewards were on: $(wc -l < "$OUT/errors-reward.log")"
app "reward_off"

app "scroll:tests"; sleep 5; shot 50-main-after
LINES_MAX=3 tags SightLive:I
adb logcat -d -s SightLive:I | grep "capture:" | tee "$OUT/capture-events.txt"
app "stop_capture"; sleep 3
shot 51-main-stopped
# one tall picture of the whole page (a very tall virtual display); last, because it is the riskiest thing here
adb shell wm size 1080x7000 > /dev/null 2>&1 && { sleep 4; app "open_all"; sleep 3; shot 52-whole-page; }
adb shell wm size reset > /dev/null 2>&1
adb shell wm density reset > /dev/null 2>&1
sleep 2
adb logcat -d -v time > "$OUT/logcat-full.txt" 2> /dev/null
gzip -f "$OUT/logcat-full.txt" 2> /dev/null
step "done"
sleep 1
