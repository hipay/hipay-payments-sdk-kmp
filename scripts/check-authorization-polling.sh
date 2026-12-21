#!/usr/bin/env bash
# Each CMP card composable must follow the controller's authorizations while it is on screen.
#
# This is a static check because it cannot be a test: neither CMP module has a Compose UI-test
# harness, so nothing can observe what an actual composable launches. The controllers are tested; the
# one line that starts them is checked here.
#
# What it protects: the polling call is dropped from one actual. Everything compiles, `authorize()`
# still works, and on that platform an authorization captured by the backend is never seen as such.
set -euo pipefail

cd "$(dirname "$0")/.."

fail=0
POLL='LaunchedEffect(controller) { controller.pollAuthorizations() }'

check_actual() {
    local file="$1" found
    if [ ! -f "$file" ]; then
        echo "ERROR: $file not found. Did the module move? Update this check rather than deleting it." >&2
        fail=1
        return
    fi
    # Counted inside the composable only, and never on a commented-out line (`//`, `/*`, `*`).
    found=$(awk -v poll="$POLL" '
        /^actual fun HiPayCardEntry\(/ { inside = 1 }
        /^[[:space:]]*(\/\/|\/\*|\*)/ { next }
        inside && index($0, poll) { n++ }
        inside && /^}/ { inside = 0 }
        END { print n + 0 }
    ' "$file")
    if [ "$found" -ne 1 ]; then
        echo "ERROR: $file — expected one '$POLL' in HiPayCardEntry, found $found." >&2
        echo "       Without it, authorizations are not followed on this platform." >&2
        fail=1
    else
        echo "OK: ${file##*/} — the card view polls its authorizations"
    fi
}

check_actual hipaycard-cmp/src/androidMain/kotlin/com/hipay/card/cmp/HiPayCardEntry.android.kt
check_actual hipaycard-cmp/src/iosMain/kotlin/com/hipay/card/cmp/HiPayCardEntry.ios.kt

[ "$fail" -eq 0 ] || exit 1
echo "OK: every CMP card view follows its authorizations"
