#!/usr/bin/env bash
# A test copy of Stream for the TV app's emulator check: the released server with made-up videos, an in-memory
# database and a stand-in sign-in service of its own (auth.py), on this machine only. Nothing here touches the real site or its videos.
#
# Usage: server.sh <folder>      (the folder gets srv.log, srv.pid, auth.pid, the sign-in "cookie" and the data folder)
# Takes from the environment: JAR (the Stream jar; fetched from the newest release when not given),
# STATIC (the page's files; this checkout's by default), PORT (18330).
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
W="$(mkdir -p "$1" && cd "$1" && pwd)"
PORT="${PORT:-18330}"
STATIC="${STATIC:-$here/../../src/main/resources/static}"
H2_VERSION=2.4.240

if [ -z "${JAR:-}" ]; then
  gh release download --repo "${GITHUB_REPOSITORY:?set JAR or GITHUB_REPOSITORY}" --pattern 'stream-*.jar' --dir "$W" --clobber
  JAR="$(ls "$W"/stream-*.jar | head -1)"
fi
[ -f "$W/h2.jar" ] || curl -fsSL -o "$W/h2.jar" "https://repo1.maven.org/maven2/com/h2database/h2/$H2_VERSION/h2-$H2_VERSION.jar"

# Made-up videos: six to fill the TV's rows, of the kinds the TV app must play.
videos="$W/data/videos"
mkdir -p "$videos" "$W/data/app"
mk() { # name, picture, seconds, then how to pack it
  local name="$1" src="$2" secs="$3"; shift 3
  [ -f "$videos/$name" ] && return 0
  ffmpeg -v error -y -f lavfi -i "$src=size=1280x720:rate=24" -f lavfi -i "sine=frequency=330:duration=$secs" -t "$secs" "$@" "$videos/$name"
}
x264=(-c:v libx264 -preset ultrafast -pix_fmt yuv420p -g 48 -c:a aac -movflags +faststart)
mk "Harbour at dusk.mp4" testsrc2 180 "${x264[@]}"
mk "Mountain hike.mp4" smptebars 90 "${x264[@]}"
mk "Garden party.mp4" rgbtestsrc 60 "${x264[@]}"
# The kind a browser cannot play and the TV's own player can: an MKV file with HEVC picture.
mk "Old test tape.mkv" pal75bars 60 -c:v libx265 -preset ultrafast -x265-params log-level=error -pix_fmt yuv420p -c:a aac
# (Its picture in the ordinary 4:2:0 form: the test pattern's own 4:4:4 makes a kind of VP9 no TV decodes.)
mk "Cooking show episode 4.webm" yuvtestsrc 60 -c:v libvpx-vp9 -pix_fmt yuv420p -b:v 300k -deadline realtime -cpu-used 8 -c:a libopus
# Short enough to be watched to its end during the check.
mk "Ten seconds.mp4" testsrc 10 "${x264[@]}"
# Old enough for the folder scan to take them at once.
touch -d '5 minutes ago' "$videos"/*

# A sign-in for this copy only: its key is made here and dies with the copy. Stream holds no key; it asks the
# stand-in sign-in service, which answers this one cookie as the owner.
key="$(head -c 32 /dev/urandom | od -An -tx1 | tr -d ' \n')"
KEY="$key" python3 -c '
import base64, hashlib, hmac, os, time
key, user, exp = os.environ["KEY"].encode(), "owner", int(time.time()) + 3600
print(base64.urlsafe_b64encode((f"{user}:{exp}:" + hmac.new(key, f"{user}:{exp}".encode(), hashlib.sha256).hexdigest()).encode()).decode())
' > "$W/cookie"

if [ -f "$W/srv.pid" ]; then kill "$(cat "$W/srv.pid")" 2>/dev/null || true; sleep 1; fi
if [ -f "$W/auth.pid" ]; then kill "$(cat "$W/auth.pid")" 2>/dev/null || true; sleep 1; fi
AUTH_PORT=$((PORT + 2))
nohup python3 "$here/auth.py" "$AUTH_PORT" "$W/cookie" > "$W/auth.log" 2>&1 &
echo $! > "$W/auth.pid"
nohup java -Xmx256m -cp "$JAR" -Dloader.path="$W/h2.jar" org.springframework.boot.loader.launch.PropertiesLauncher \
  --server.port="$PORT" --management.server.port=$((PORT + 1)) \
  --spring.datasource.url="jdbc:h2:mem:check;DB_CLOSE_DELAY=-1" --spring.datasource.username=sa --spring.datasource.password= \
  --spring.datasource.driver-class-name=org.h2.Driver \
  --stream.data-dir="$W/data" --stream.scan-first-ms=1500 --stream.scan-ms=5000 --stream.keep-free=1GB \
  --spring.web.resources.static-locations="file:$STATIC/" \
  --osmosis.auth.domain=example.test \
  --osmosis.auth.lookup-url="http://127.0.0.1:$AUTH_PORT/api/me" > "$W/srv.log" 2>&1 &
echo $! > "$W/srv.pid"

for _ in $(seq 1 90); do
  if grep -q "Started StreamApplication" "$W/srv.log"; then break; fi
  if ! kill -0 "$(cat "$W/srv.pid")" 2>/dev/null; then echo "the test copy stopped"; tail -40 "$W/srv.log"; exit 1; fi
  sleep 1
done
grep -q "Started StreamApplication" "$W/srv.log" || { echo "the test copy did not start"; tail -40 "$W/srv.log"; exit 1; }

# Ready when every video has been read (its length known), so the check never meets a half-filled library.
for _ in $(seq 1 90); do
  ready="$(curl -fsS -H "Cookie: osmosis_sso=$(cat "$W/cookie")" "http://127.0.0.1:$PORT/api/library" \
    | python3 -c 'import json,sys; v=json.load(sys.stdin)["videos"]; print(sum(1 for x in v if x.get("duration")))' 2>/dev/null || echo 0)"
  [ "$ready" = 6 ] && { echo "test copy ready on $PORT with 6 videos"; exit 0; }
  sleep 1
done
echo "the test copy did not finish reading its videos (ready: $ready)"; tail -20 "$W/srv.log"; exit 1
