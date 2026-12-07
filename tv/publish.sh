#!/usr/bin/env bash
# Publishes the TV app: builds it here, signs it on the VPS and puts it where https://stream.example.test/tv.apk
# serves it. From then on the page offers "Update the app" on every TV running an older version.
#
# Before running: raise versionCode and versionName in app/build.gradle, and run the "TV app check" workflow.
#
# The signing key lives on the server only (KEY_DIR/stream-tv.jks) and is made on the first publish. A TV
# only accepts an update signed with the same key as the app it has. If the key is ever lost, publish with
# --new-key: the app then has to be removed from the TV once and installed afresh.
set -euo pipefail
cd "$(dirname "$0")"

new_key=no
[ "${1:-}" = "--new-key" ] && new_key=yes

SDK="${ANDROID_HOME:-/home/coder/android-sdk}"
export ANDROID_HOME="$SDK"
export JAVA_HOME="${JAVA_HOME:-/usr/lib/jvm/java-25-openjdk-amd64}"
tools="$(ls -d "$SDK"/build-tools/* | sort -V | tail -1)"

code="$(sed -n "s/^ *versionCode = \([0-9][0-9]*\) *$/\1/p" app/build.gradle | head -1)"
name="$(sed -n "s/^ *versionName = '\([0-9A-Za-z._-]*\)' *$/\1/p" app/build.gradle | head -1)"
[ -n "$code" ] && [ -n "$name" ] || { echo "Could not read versionCode and versionName from app/build.gradle."; exit 1; }

# (Nothing published yet is not a fault: the first publish finds no file here.)
published="$(ssh server 'cat /opt/stream/data/app/app.json 2>/dev/null || true' | sed -n 's/.*"versionCode" *: *\([0-9][0-9]*\).*/\1/p')"
if [ -n "$published" ] && [ "$code" -le "$published" ]; then
  echo "Version $code is not newer than the published one ($published): raise versionCode and versionName in app/build.gradle."
  exit 1
fi

./gradlew clean assembleRelease --parallel
apk=app/build/outputs/apk/release/app-release-unsigned.apk
"$tools/zipalign" -c 4 "$apk"

ssh server 'mkdir -p /opt/stream/tools /opt/stream/data/app'
scp -q "$tools/lib/apksigner.jar" server:/opt/stream/tools/apksigner.jar
scp -q "$apk" server:/opt/stream/data/app/.incoming.apk

ssh server bash -s -- "$code" "$name" "$new_key" <<'ON_THE_VPS'
set -euo pipefail
code="$1"; name="$2"; new_key="$3"
key=/root/.secrets/stream-tv.jks
pass=/root/.secrets/stream-tv.pass
app=/opt/stream/data/app
signer() { java -jar /opt/stream/tools/apksigner.jar "$@" 2> >(grep -v '^WARNING: ' >&2); }
certificate() { signer verify --min-sdk-version 26 --print-certs "$1" | sed -n 's/^Signer #1 certificate SHA-256 digest: //p'; }
trap 'rm -f /opt/stream/data/app/.incoming.apk /opt/stream/data/app/.signed.apk /opt/stream/data/app/.app.json' EXIT
umask 077

if [ ! -f "$key" ]; then
  if [ -f "$app/stream-tv.apk" ] && [ "$new_key" != yes ]; then
    echo "The signing key is gone but an app is published. Run again with --new-key; the app then has to be"
    echo "removed from the TV once and installed afresh."
    exit 1
  fi
  mkdir -p /root/.secrets
  head -c 24 /dev/urandom | base64 > "$pass"
  keytool -genkeypair -keystore "$key" -storetype PKCS12 -storepass:file "$pass" -alias stream-tv \
    -keyalg RSA -keysize 4096 -validity 20000 -dname "CN=Stream TV" 2>/dev/null
  echo "Made the signing key (on the VPS only)."
fi

signer sign --ks "$key" --ks-pass "file:$pass" --ks-key-alias stream-tv --min-sdk-version 26 \
  --v4-signing-enabled false --out "$app/.signed.apk" "$app/.incoming.apk"
new="$(certificate "$app/.signed.apk")"
[ -n "$new" ] || { echo "The signed app did not verify."; exit 1; }
if [ -f "$app/stream-tv.apk" ] && [ "$new_key" != yes ]; then
  old="$(certificate "$app/stream-tv.apk")"
  if [ "$old" != "$new" ]; then
    echo "This app is signed with a different key than the published one: TVs would refuse the update. Not published."
    exit 1
  fi
fi

chmod 600 "$app/.signed.apk"
mv "$app/.signed.apk" "$app/stream-tv.apk"
printf '{"versionCode": %s, "versionName": "%s"}\n' "$code" "$name" > "$app/.app.json"
mv "$app/.app.json" "$app/app.json"
echo "Published version $name (number $code), $(stat -c %s "$app/stream-tv.apk") bytes."
ON_THE_VPS

echo "Check: $(curl -fsS -A curl/8 -o /dev/null -w '%{http_code}, %{size_download} bytes' https://stream.example.test/tv.apk)"
