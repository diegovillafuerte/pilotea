#!/usr/bin/env bash
# D-04: what CI asserts about the release APK it builds. Kompara's application id; not debuggable; every Kompara
# module's BuildConfig built as release (its DEBUG is then false, so the development sign-in, the debug premium
# override and the debug frame recorder are off; a debug BuildConfig computes DEBUG at run time, so the dex shows its
# BUILD_TYPE, not its DEBUG); the real API host; and no development host for the backend: no loopback or emulator
# address anywhere in the code, and no other development host form in a Kompara BuildConfig (libraries carry those
# words in their own code). Values are compared literally, never as patterns.
# Usage: check-release-apk.sh <apk> <Android build-tools directory>
set -euo pipefail
apk="$1"
tools="$2"
fail() { echo "release check failed: $*" >&2; exit 1; }

badging="$("$tools/aapt2" dump badging "$apk")"
package="$(sed -n "s/^package: name='\([^']*\)'.*/\1/p" <<<"$badging")"
[ "$package" = "mx.kompara.app" ] || fail "the application id is not mx.kompara.app: $package"
if grep -q "application-debuggable" <<<"$badging"; then fail "the app is debuggable"; fi

dexes="$(mktemp -d)"
trap 'rm -rf "$dexes"' EXIT
unzip -q "$apk" 'classes*.dex' -d "$dexes"
for host in 127.0.0.1 10.0.2.2; do
    if grep -aqF "$host" "$dexes"/classes*.dex; then fail "the code holds the development host $host"; fi
done

# One line per static field of a Kompara BuildConfig: class, name, value.
fields="$(for dex in "$dexes"/classes*.dex; do "$tools/dexdump" "$dex"; done | awk '
    /Class descriptor/ { config = ($4 ~ /^.Lmx\/kompara\/.*\/BuildConfig;.$/) ? $4 : "" }
    config != "" && $1 == "name" { name = $3 }
    config != "" && $1 == "value" { sub(/^ *value *: /, ""); print config, name, $0 }')"
grep -q " 'BUILD_TYPE' " <<<"$fields" || fail "no Kompara BuildConfig found"
others="$(grep " 'BUILD_TYPE' " <<<"$fields" | grep -v " \"release\"$" || true)"
[ -z "$others" ] || fail "a Kompara module is not built as release: $others"
for host in localhost '::1' 0.0.0.0; do
    if grep -qiF "$host" <<<"$fields"; then fail "a Kompara BuildConfig holds the development host $host"; fi
done
grep -qxF "'Lmx/kompara/sync/BuildConfig;' 'API_BASE_URL' \"https://api.kompara.mx\"" <<<"$fields" ||
    fail "the API host is not https://api.kompara.mx"
echo "release check passed: mx.kompara.app, not debuggable, $(grep -c " 'BUILD_TYPE' " <<<"$fields") release BuildConfigs, https://api.kompara.mx"
