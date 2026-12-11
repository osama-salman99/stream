#!/usr/bin/env bash
# The TV app, tried on an Android TV 12 emulator the way its owner will use it: with the remote's keys only.
# It installs a test build, checks that signed out it heads for the sign-in page, then works against a test copy of Stream
# (server.sh): moving through the library, playing, jumping, pausing, leaving and resuming a film, choosing a place
# on the time bar with its picture of the film there, a film that ends,
# an MKV file, updating itself to a newer build, losing the connection, and the screen staying awake through a
# film. Every step leaves a screenshot and a PASS or FAIL line in tv-check-out/; the run fails when any line says FAIL.
#
# Needs: a running emulator on adb, one.apk and two.apk (the same test build, two a version higher) and the test
# copy's folder tv-check-srv/, all in the repo's top folder. The workflow "TV app check" sets these up.
set -u
cd "$(dirname "$0")/../.."
OUT=tv-check-out
SRV=tv-check-srv
PKG=work.osmosis.stream.tv
COPY=http://10.0.2.2:18330
COOKIE="$(cat "$SRV/cookie")"
# The test build carries the app's own number; the second build (two.apk) is one higher, the workflow builds it so.
BASE="$(sed -n 's/^ *versionCode = \([0-9]*\)$/\1/p' tv/app/build.gradle | head -1)"
NEXT=$((BASE + 1))
rm -rf "$OUT"; mkdir -p "$OUT"
: > "$OUT/results.txt"

say() { echo; echo "== $*"; }
note() { echo "INFO $1: $2" | tee -a "$OUT/results.txt"; }
same() { if [ "$2" = "$3" ]; then echo "PASS $1: $2"; else echo "FAIL $1: got '$2', wanted '$3'"; fi | tee -a "$OUT/results.txt"; }
holds() { if echo "$2" | grep -Eq -- "$3"; then echo "PASS $1: $2"; else echo "FAIL $1: got '$2', wanted something like '$3'"; fi | tee -a "$OUT/results.txt"; }
yes() { if [ "$2" = 0 ]; then echo "PASS $1"; else echo "FAIL $1"; fi | tee -a "$OUT/results.txt"; }
shot() { adb exec-out screencap -p > "$OUT/$1.png"; }
key() { adb shell input keyevent "$1"; sleep "${2:-1.2}"; }
js() { node tv/check/cdp.mjs "$1" 2>>"$OUT/cdp-errors.txt"; }
mark() { MARK=$(wc -l < "$OUT/app.log"); }
# Waits for a line of the app's own log written since the last mark.
seen() { local i; for i in $(seq 1 "$2"); do tail -n +"$((MARK + 1))" "$OUT/app.log" | grep -Eq -- "$1" && return 0; sleep 1; done; return 1; }
since() { tail -n +"$((MARK + 1))" "$OUT/app.log" | grep -E -- "$1" | tail -1; }
start() { adb shell am start -n "$PKG/.MainActivity" "$@" > /dev/null; }
start_copy() { start --es stream "$COPY" --es cookie "'$COOKIE'"; }
tile() { echo "[].indexOf.call(document.querySelectorAll('#pages .play'), document.activeElement)"; }
focus_named() { js "(function(){var b=[].find.call(document.querySelectorAll('#pages .grid .play, #pages .play'),function(x){return x.textContent.indexOf('$1')>=0});if(!b)return 'missing';b.focus();return 'ok'})()"; }
texts() { adb shell uiautomator dump /sdcard/ui.xml > /dev/null 2>&1; adb exec-out cat /sdcard/ui.xml > "$OUT/ui.xml"; python3 tv/check/ui.py texts "$OUT/ui.xml"; }
tap() { adb shell uiautomator dump /sdcard/ui.xml > /dev/null 2>&1; adb exec-out cat /sdcard/ui.xml > "$OUT/ui.xml"; local at; at="$(python3 tv/check/ui.py find "$OUT/ui.xml" "$1")" || return 1; adb shell input tap $at; }
version() { adb shell dumpsys package "$PKG" | grep -o 'versionCode=[0-9]*' | head -1; }
# The owner's phone, as the test copy sees it: signed in, with the page's own CSRF token kept in a cookie jar.
PHONE="http://127.0.0.1:18330"
JAR="$OUT/phone-jar.txt"
phone_token() { curl -fsS -c "$JAR" -b "$JAR" -H "Cookie: osmosis_sso=$COOKIE" "$PHONE/api/csrf" | python3 -c 'import json,sys; t=json.load(sys.stdin); print(t["headerName"] + ": " + t["token"])'; }
# phone_send '<json>' prints the answer's HTTP code; phone_status prints one field of GET /api/tv (online, playing.id ...).
phone_send() { curl -sS -o "$OUT/phone-answer.json" -w '%{http_code}' -b "$JAR" -c "$JAR" -H "Cookie: osmosis_sso=$COOKIE" -H "$(phone_token)" -H 'Content-Type: application/json' -X POST --data "$1" "$PHONE/api/tv/command"; }
phone_status() { curl -fsS -b "$JAR" -H "Cookie: osmosis_sso=$COOKIE" "$PHONE/api/tv" | python3 -c 'import json,sys
s=json.load(sys.stdin)
for k in sys.argv[1].split("."):
    s = s.get(k) if isinstance(s, dict) else None
print("none" if s is None else str(s).lower())' "$1"; }
# Waits until a field of the status reads as wanted (up to $3 seconds); prints what it read last.
phone_wait() { local i v=""; for i in $(seq 1 "$3"); do v="$(phone_status "$1")"; [ "$v" = "$2" ] && break; sleep 1; done; echo "$v"; }
# 1 while the app is the one on screen (the TV lists it on one line or two, depending on its version).
front() { if adb shell dumpsys activity activities | grep -i 'resumedactivity' | grep -q "$PKG"; then echo 1; else echo 0; fi; }

adb logcat -G 16M
adb logcat -c
adb logcat -v time StreamTV:I '*:S' > "$OUT/app.log" &
LOGCAT=$!
MARK=0

say "Install"
adb install -r one.apk > /dev/null; yes "the test build installs" $?
holds "it is a TV app (the home screen can start it)" "$(adb shell cmd package resolve-activity --brief -c android.intent.category.LEANBACK_LAUNCHER "$PKG" | tail -1)" "$PKG/.MainActivity"
key KEYCODE_HOME 4
shot 00-tv-home

say "Signed out: the app heads for the sign-in page"
mark; start
seen "page: auth.$STREAM_SITE" 90; yes "signed out, the app goes to the sign-in page" $?
sleep 5
shot 01-sign-in
# The sign-in page itself is checked only on a run against a real site (STREAM_SITE set by hand). The workflow
# builds for the made-up example.test, so nothing about a real site lands in its log or its kept files.
if [ "$STREAM_SITE" = example.test ]; then
  note "sign-in page" "not checked: made-up site"
else
  same "the TV's account name is filled in" "$(js "document.getElementById('u').value")" "${TV_ACCOUNT:-tv}"
  same "the password field is ready for typing" "$(js "document.activeElement.id")" "p"
  same "the sign-in page is dark, like the app" "$(js "matchMedia('(prefers-color-scheme: dark)').matches")" "true"
fi
note "keyboard on screen" "$(adb shell dumpsys input_method | grep -o 'mInputShown=[a-z]*' | head -1)"
note "browser" "$(js "navigator.userAgent")"
adb shell am force-stop "$PKG"
adb shell pm clear "$PKG" > /dev/null

say "The library"
mark; start_copy
seen "page: 10.0.2.2" 90; yes "signed in, the app opens the library" $?
sleep 6
shot 02-library
same "the page is in its TV layout" "$(js "document.documentElement.classList.contains('tv')")" "true"
note "page size" "$(js "innerWidth + 'x' + innerHeight + ' at ' + devicePixelRatio + 'x'")"
same "six videos shown" "$(js "document.querySelectorAll('#pages .play').length")" "6"
same "posters loaded" "$(js "[].filter.call(document.querySelectorAll('#pages .play img'), function (i) { return i.complete && i.naturalWidth > 0 }).length")" "6"
same "the first video is lit" "$(js "$(tile)")" "0"
holds "the lit video has its ring" "$(js "getComputedStyle(document.activeElement.querySelector('.pic') || document.body).boxShadow")" "rgb\(63, 217, 203\) 0px 0px 0px 3px"
key KEYCODE_DPAD_RIGHT; same "Right moves one along" "$(js "$(tile)")" "1"
key KEYCODE_DPAD_DOWN; same "Down moves a row down" "$(js "$(tile)")" "5"
shot 03-library-moved
key KEYCODE_DPAD_UP; same "Up moves a row up" "$(js "$(tile)")" "1"
key KEYCODE_DPAD_LEFT; same "Left moves back" "$(js "$(tile)")" "0"

say "Playing"
focus_named "Harbour at dusk" > /dev/null
mark; key KEYCODE_DPAD_CENTER
seen "play [0-9]+ from 0 s" 10; yes "OK on a video starts the TV's own player" $?
seen ": playing[[:space:]]*$" 60; yes "the film plays" $?
sleep 7
shot 04-playing
mark; key KEYCODE_DPAD_RIGHT 3
holds "Right jumps 30 seconds on" "$(since 'jumped to' | grep -o 'to [0-9]* s')" "to (3[0-9]|4[0-9]) s"
shot 05-jumped
mark; key KEYCODE_DPAD_LEFT 3
holds "Left jumps 10 seconds back" "$(since 'jumped to' | grep -o 'to [0-9]* s')" "to (2[0-9]|3[0-9]) s"
# On the emulator a jump back can take ten seconds to fill again; OK pressed before then only cancels a start.
seen ": playing[[:space:]]*$" 30 || note "still filling after the jump back" "yes"
mark; key KEYCODE_DPAD_CENTER 2
seen "not playing" 5; yes "OK pauses" $?
shot 06-paused
same "paused, the lit button is Play/Pause" "$(grep -o 'remote on .*' "$OUT/app.log" | tail -1 | tr -d '\r')" "remote on play/pause"
mark; key KEYCODE_DPAD_CENTER 2
seen ": playing[[:space:]]*$" 10; yes "OK plays again" $?
key KEYCODE_DPAD_UP 1.5
shot 07-player-buttons
# The buttons put themselves away after four seconds, and the picture above takes about that long: Up once more
# brings them back, so the Back that follows meets them on screen.
key KEYCODE_DPAD_UP 0.5
mark; key KEYCODE_BACK 1.5
if seen "player closed" 1; then echo "FAIL the first Back only puts the player's buttons away" | tee -a "$OUT/results.txt"; else echo "PASS the first Back only puts the player's buttons away" | tee -a "$OUT/results.txt"; key KEYCODE_BACK 1; fi
seen "player closed" 8; yes "Back closes the film" $?
sleep 3
shot 08-back-in-library
same "the app is still open on the library" "$(front)" "1"
holds "the film is offered under Continue" "$(js "[].map.call(document.querySelectorAll('#continue .play'), function (b) { return b.textContent }).join('|')")" "Harbour at dusk"
holds "a video is lit again" "$(js "$(tile)")" "^[0-9]+$"

say "Continuing"
js "(function(){var b=document.querySelector('#continue .play');b.focus();return 'ok'})()" > /dev/null
mark; key KEYCODE_DPAD_CENTER
seen "play [0-9]+ from [1-9][0-9]* s" 10; yes "Continue starts where the film was left" $?
note "started" "$(since 'play [0-9]+ from')"
seen ": playing[[:space:]]*$" 60; yes "it plays from there" $?
mark; key KEYCODE_MEDIA_PLAY_PAUSE 2
seen "not playing" 5; yes "the remote's Play/Pause key pauses" $?
mark; key KEYCODE_MEDIA_STOP 2
seen "player closed" 5; yes "the remote's Stop key closes the film" $?
sleep 2

say "Choosing a place on the time bar"
# Left and right choose a place on the bar: a picture of the film there rides above it with the time, and the film
# goes there a second after the last press (at once on OK; Back leaves it where it was). The pictures are one sheet
# per film that the test copy makes the first time the film is opened (above), and the app fetches when it opens.
focus_named "Harbour at dusk" > /dev/null
mark; key KEYCODE_DPAD_CENTER
seen "play [0-9]+ from" 10
board="$(since 'play [0-9]+ from' | grep -o 'play [0-9]*' | grep -o '[0-9]*$')"
seen ": playing[[:space:]]*$" 60; yes "a film plays" $?
for _ in $(seq 1 150); do grep -Eq "storyboard $board: (ready|none|not fetched|still)" "$OUT/app.log" && break; sleep 1; done
holds "the film's small pictures arrive" "$(grep -E "storyboard $board:" "$OUT/app.log" | tail -1)" "storyboard $board: ready, [0-9]+ pictures"
# The film opens where it was last left, which differs from run to run: it is put 20 seconds in first (from the
# phone), so the presses below stay well inside its three minutes.
phone_send '{"action":"seek","to":20}' > /dev/null
sleep 6
# Two presses on and a picture of the screen straight after, all on the TV, inside the second before the film moves.
mark
adb shell "input keyevent KEYCODE_DPAD_RIGHT KEYCODE_DPAD_RIGHT; screencap -p /sdcard/preview.png"
adb pull /sdcard/preview.png "$OUT/21-preview.png" > /dev/null
seen "preview [0-9]+ at [0-9]+ s[[:space:]]*$" 3; yes "moving along the bar shows a picture of the film there" $?
shown="$(since 'preview [0-9]+ at' | grep -o 'preview [0-9]* at [0-9]* s')"
holds "it is that film's picture" "$shown" "^preview $board at [0-9]+ s$"
seen "jumped to" 5; yes "a second after the last press the film goes there" $?
went="$(since 'jumped to' | grep -o 'to [0-9]* s' | grep -o '[0-9]*')"
at="$(echo "$shown" | grep -o 'at [0-9]*' | grep -o '[0-9]*')"
same "it goes to the place the picture showed" "$went" "$at"
seen ": playing[[:space:]]*$" 30 || note "still filling after the jump" "yes"
sleep 3
shot 22-after-choosing
mark; adb shell input keyevent KEYCODE_DPAD_RIGHT KEYCODE_DPAD_CENTER; sleep 2
seen "jumped to" 1; yes "OK on a chosen place goes there" $?
same "and does not pause the film" "$(phone_wait playing.playing true 10)" "true"
seen ": playing[[:space:]]*$" 30 || note "still filling after the jump" "yes"
mark; adb shell input keyevent KEYCODE_DPAD_LEFT KEYCODE_BACK; sleep 3
seen "place not taken" 2; yes "Back while choosing leaves the film where it was" $?
if seen "jumped to|player closed" 1; then echo "FAIL and neither moves nor closes it: $(since 'jumped to|player closed')"; else echo "PASS and neither moves nor closes it"; fi | tee -a "$OUT/results.txt"
mark; key KEYCODE_MEDIA_STOP 2
seen "player closed" 5 || key KEYCODE_BACK 2
sleep 2

say "A film that ends"
focus_named "Ten seconds" > /dev/null
mark; key KEYCODE_DPAD_CENTER
seen "player closed at the end" 60; yes "at its end the film closes by itself" $?
sleep 3
shot 09-after-the-end
holds "a finished film is not offered under Continue" "$(js "'[' + [].map.call(document.querySelectorAll('#continue .play'), function (b) { return b.textContent }).join('|') + ']'")" "^\[[^T]*(Harbour at dusk)?[^T]*\]$"

say "An MKV file with HEVC picture"
focus_named "Old test tape" > /dev/null
mark; key KEYCODE_DPAD_CENTER
if seen ": playing[[:space:]]*$|player error" 60 && since ": playing[[:space:]]*$|player error" | grep -q ": playing[[:space:]]*$"; then echo "PASS the MKV file plays"; else echo "FAIL the MKV file plays: $(since 'player error')"; fi | tee -a "$OUT/results.txt"
sleep 5
shot 10-mkv
key KEYCODE_BACK 1.5
[ "$(front)" = 1 ] && seen "player closed" 3 || key KEYCODE_BACK 1.5
sleep 2

say "A WebM file"
focus_named "Cooking show" > /dev/null
mark; key KEYCODE_DPAD_CENTER
if seen ": playing[[:space:]]*$|player error" 60 && since ": playing[[:space:]]*$|player error" | grep -q ": playing[[:space:]]*$"; then echo "PASS the WebM file plays"; else echo "FAIL the WebM file plays: $(since 'player error')"; fi | tee -a "$OUT/results.txt"
sleep 3
mark; key KEYCODE_MEDIA_STOP 2
seen "player closed" 5 || key KEYCODE_BACK 2

say "From the phone"
same "the phone sees the TV app is open" "$(phone_wait online true 20)" "true"
harbour="$(curl -fsS -H "Cookie: osmosis_sso=$COOKIE" "$PHONE/api/library" | python3 -c 'import json,sys; print([v["id"] for v in json.load(sys.stdin)["videos"] if v["title"].startswith("Harbour")][0])')"
mark; same "the phone sends a film" "$(phone_send "{\"action\":\"play\",\"id\":$harbour}")" "200"
seen "play $harbour from" 15; yes "the TV starts that film" $?
seen ": playing[[:space:]]*$" 60; yes "and plays it" $?
same "the phone sees it playing" "$(phone_wait playing.playing true 15)" "true"
same "the phone sees which film" "$(phone_status playing.id)" "$harbour"
sleep 4
shot 11-from-the-phone
mark; same "the phone pauses" "$(phone_send '{"action":"pause"}')" "200"
seen "not playing" 10; yes "the TV pauses" $?
same "the phone sees it paused" "$(phone_wait playing.playing false 10)" "false"
mark; same "the phone jumps to a minute in" "$(phone_send '{"action":"seek","to":60}')" "200"
seen "jumped to" 10; holds "the TV jumps there" "$(since 'jumped to' | grep -o 'to [0-9]* s')" "to (59|60|61) s"
holds "the phone sees where it stands" "$(phone_wait playing.position 60.0 10)" "^(59|60|61)"
mark; same "the phone plays again" "$(phone_send '{"action":"resume"}')" "200"
seen ": playing[[:space:]]*$" 10; yes "the TV plays again" $?
mark; same "the phone stops" "$(phone_send '{"action":"stop"}')" "200"
seen "player closed" 10; yes "the TV closes the film" $?
same "the phone sees nothing playing" "$(phone_wait playing none 10)" "none"
same "the TV app is still on the library" "$(front)" "1"
key KEYCODE_HOME 3
same "with the app left, the phone sees no TV" "$(phone_wait online false 15)" "false"
same "and a press says so" "$(phone_send '{"action":"pause"}')" "409"
mark; start_copy
seen "page: 10.0.2.2" 60
same "back on screen, the phone sees the TV again" "$(phone_wait online true 30)" "true"
sleep 3

say "The TV's Continue watching row"
# Harbour at dusk was left a minute in (from the phone, above): the app puts it in the TV's own row, with where it
# was left, and choosing it there opens the app and plays it from that place.
for _ in $(seq 1 20); do grep -Eq 'watch next: [0-9]+ films' "$OUT/app.log" && break; sleep 1; done
holds "the app keeps the TV's row" "$(grep -E 'watch next: [0-9]+ films' "$OUT/app.log" | tail -1)" "watch next: [1-9][0-9]* films"
words() { adb shell uiautomator dump /sdcard/ui.xml > /dev/null 2>&1; adb exec-out cat /sdcard/ui.xml > "$OUT/ui.xml"; python3 tv/check/ui.py words "$OUT/ui.xml"; }
row="$(adb shell run-as "$PKG" content query --uri content://android.media.tv/watch_next_program --projection title:internal_provider_id:last_playback_position_millis:duration_millis:poster_art_uri:intent_uri 2>&1 | tr -d '\r')"
note "the row as the TV keeps it" "$(echo "$row" | head -3 | tr '\n' '|')"
key KEYCODE_HOME 6
shot 19-tv-home-row
home="$(words | tr '\n' '|')"
note "the TV's home screen" "$home"
holds "the film is in the TV's row on its home screen" "$home" "Harbour at dusk"
# Taken out of the row by the owner: only the TV itself may say so (a shell's message is refused), so that path is
# not driven here. The app does say which entry is the film's.
holds "the app says which entry the film is" "$(grep -oE "watch next: film $harbour is entry [0-9]+" "$OUT/app.log" | tail -1)" "entry [0-9]+"
# The film stays in the row while it plays: it never blinks out and back.
holds "the row did not lose the film while it played" "$(grep -cE 'watch next: 0 films' "$OUT/app.log")" "^0$"
mark; start -a work.osmosis.stream.tv.RESUME --es film "$harbour"
seen "resume $harbour" 10; yes "choosing it opens the app" $?
seen "play $harbour from [1-9][0-9]* s" 20; yes "and plays it from where it was left" $?
note "started" "$(since 'play [0-9]+ from')"
seen ": playing[[:space:]]*$" 60; yes "it plays" $?
sleep 3
shot 20-resumed-from-row
mark; same "watched to near its end" "$(phone_send '{"action":"seek","to":177}')" "200"
seen "player closed at the end" 40; yes "the film ends" $?
seen "watch next: 0 films" 20; yes "a film watched to the end leaves the row" $?
adb shell am force-stop "$PKG"
mark; start -a work.osmosis.stream.tv.RESUME --es film "$harbour" --es stream "$COPY"
seen "page: 10.0.2.2" 60
seen "play $harbour from 0 s" 20; yes "from a closed app, a film chosen there still plays (from the start once watched)" $?
mark; key KEYCODE_MEDIA_STOP 2
seen "player closed" 5 || key KEYCODE_BACK 2
sleep 2

say "Back on the library leaves the app"
key KEYCODE_BACK 3
same "Back on the library leaves the app" "$(front)" "0"

say "A newer app is offered and installs"
cp two.apk "$SRV/data/app/stream-tv.apk"
echo "{\"versionCode\": $NEXT, \"versionName\": \"$NEXT.0\"}" > "$SRV/data/app/app.json"
same "before the update the TV has the test build's number" "$(version)" "versionCode=$BASE"
mark; start_copy
seen "page: 10.0.2.2" 60; yes "the app opens again, still signed in" $?
sleep 6
holds "the page offers the update" "$(js "(document.querySelector('.tvnew') || {}).textContent || 'no button'")" "Update the app.*$NEXT\.0"
key KEYCODE_DPAD_UP 1.5
holds "Up reaches the update button" "$(js "document.activeElement.className")" "tvnew"
shot 11-update-offered
mark; key KEYCODE_DPAD_CENTER 1
seen "update handed to the TV's installer|update failed" 90; yes "the installer is fetched" $?
seen "install status -1" 30; yes "the TV is asked to install it" $?
sleep 4
shot 12-first-question
note "what the TV asks first" "$(texts | tr '\n' '|')"
# A TV asks once whether this app may install apps at all; the owner answers that in Settings. Here: allowed for them.
if [ "$(version)" != "versionCode=$NEXT" ] && ! texts | grep -Eiq '^(update|install)$'; then
  note "the TV wants its owner to allow installs from Stream first" "yes"
  tap '^cancel$' || true
  sleep 1
  adb shell appops set "$PKG" REQUEST_INSTALL_PACKAGES allow
  adb shell am force-stop "$PKG"
  mark; start_copy
  seen "page: 10.0.2.2" 60
  sleep 6
  key KEYCODE_DPAD_UP 1.5
  mark; key KEYCODE_DPAD_CENTER 1
  seen "install status -1" 120; yes "allowed, the TV is asked to install it" $?
  sleep 4
  shot 13-update-question
  note "what the TV asks then" "$(texts | tr '\n' '|')"
fi
tap '^(update|install)$'; yes "the TV's own question has an Update button" $?
for _ in $(seq 1 60); do [ "$(version)" = "versionCode=$NEXT" ] && break; sleep 1; done
same "after saying yes the TV has the newer number" "$(version)" "versionCode=$NEXT"
sleep 3
shot 14-after-update
note "what the TV shows after" "$(texts | tr '\n' '|')"
tap '^(open)$' || { mark; start_copy; }
mark; start_copy
sleep 10
same "the new app runs" "$(js "+window.StreamTV.version()")" "$NEXT"
same "the update is no longer offered" "$(js "!!document.querySelector('.tvnew')")" "false"
shot 15-updated

say "No connection"
adb shell am force-stop "$PKG"
mark; start --es stream http://10.0.2.2:18399
seen "page did not load" 30; yes "with Stream out of reach the app notices" $?
sleep 2
shot 16-no-connection
holds "it says so" "$(texts | tr '\n' '|')" "Can't reach Stream.*Try again"
mark; sleep 9
seen "page did not load" 5; yes "it tries again by itself" $?
mark; start --es stream "$COPY"
seen "page: 10.0.2.2$" 60; yes "with Stream back the library returns" $?
sleep 5
shot 17-back-online
same "and the library is shown" "$(js "document.querySelectorAll('#grid .play').length")" "6"
posters="(function(){var a=document.querySelectorAll('#pages .play img'),n=[].filter.call(a,function(i){return i.complete&&i.naturalWidth>0}).length;return n===a.length&&n>=6?'all':n+' of '+a.length})()"
same "with its posters" "$(js "$posters")" "all"

say "The screen stays awake through a film"
# A TV counts only remote presses as activity: without the app keeping the screen on, its screensaver covered a long
# film. Here the screensaver is set to start after 15 s; playing, the screen must stay awake well past that, and paused,
# the screensaver must come as usual (which also shows this check can see it).
old_timeout="$(adb shell settings get system screen_off_timeout | tr -d '\r')"
old_stayon="$(adb shell settings get global stay_on_while_plugged_in | tr -d '\r')"
note "the emulator's own screensaver settings" "after $old_timeout ms, stay on while charging: $old_stayon"
adb shell settings put global stay_on_while_plugged_in 0
adb shell settings put system screen_off_timeout 15000
awake() { adb shell dumpsys power | grep -o 'mWakefulness=[A-Za-z]*' | head -1 | cut -d= -f2; }
focus_named "Harbour at dusk" > /dev/null
mark; key KEYCODE_DPAD_CENTER
seen ": playing[[:space:]]*$" 60; yes "a film plays" $?
sleep 30
same "30 seconds in, the screen is still awake" "$(awake)" "Awake"
seen "not playing" 1 && note "the film stopped by itself during the wait" "$(since 'not playing')"
shot 18-awake-while-playing
mark; key KEYCODE_DPAD_CENTER 2
seen "not playing" 5; yes "OK pauses" $?
sleep 30
holds "paused, the TV's screensaver comes as usual" "$(awake)" "Dreaming|Dozing|Asleep"
adb shell input keyevent KEYCODE_WAKEUP
adb shell settings put system screen_off_timeout "$old_timeout"
adb shell settings put global stay_on_while_plugged_in "$old_stayon"

say "Done"
kill "$LOGCAT" 2>/dev/null
adb logcat -d -v time > "$OUT/logcat-all.txt" 2>/dev/null
gzip -f "$OUT/logcat-all.txt"
cp "$SRV/srv.log" "$OUT/server.log"
echo
echo "---- results ----"
cat "$OUT/results.txt"
fails=$(grep -c '^FAIL' "$OUT/results.txt")
echo "$fails failed, $(grep -c '^PASS' "$OUT/results.txt") passed"
[ "$fails" = 0 ]
