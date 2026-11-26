#!/usr/bin/env bash
# Self-test of check-no-logging.sh: the gate must pass on the real sources and fail on a logging call
# injected into each scanned area.
#
# The gate guards what no test can see (a token or a password written to a log), so a pattern or path
# change that left it always green would go unnoticed. This runs it on a temporary copy of the scanned
# sources: the clean copy must pass, then each injected line, one at a time, must fail it.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

mkdir -p "$WORK/scripts"
cp "$ROOT/scripts/check-no-logging.sh" "$WORK/scripts/"
for dir in hipaycore/src hipaycard/src hipaycard-cmp/src hipay-applepay-cmp/src HiPay_Payments_SDK_iOS/Sources; do
    mkdir -p "$WORK/$dir"
    rsync -a --include='*/' --include='*.kt' --include='*.swift' --exclude='*' "$ROOT/$dir/" "$WORK/$dir/"
done
GATE="$WORK/scripts/check-no-logging.sh"

fail=0

# Runs the gate; expects exit code $2.
expect() {
    local label="$1" code="$2" status=0 output
    output=$(bash "$GATE" 2>&1) || status=$?
    if [ "$status" -ne "$code" ]; then
        echo "FAIL: $label — exit $status, expected $code" >&2
        echo "$output" >&2
        fail=1
    else
        echo "OK: $label"
    fi
}

# Appends line $3 to file $2 of the copy, runs the gate expecting a failure, then restores the file.
inject() {
    local label="$1" file="$WORK/$2" line="$3"
    [ -f "$file" ] || { echo "FAIL: $label — $2 not found; update this self-test" >&2; fail=1; return; }
    cp "$file" "$file.orig"
    printf '%s\n' "$line" >> "$file"
    expect "$label" 1
    mv "$file.orig" "$file"
}

expect "clean sources pass" 0

inject "println in the core card path" \
    hipaycore/src/commonMain/kotlin/com/hipay/card/authorization/HiPayAuthorization.kt 'private fun leak(t: String) = println(t)'
inject "Log.d in the core 3DS path" \
    hipaycore/src/commonMain/kotlin/com/hipay/core/threeds/ThreeDSResolver.kt 'private fun leak(t: String) = Log.d("HiPay", t)'
inject "Log.d in the Android card controller" \
    hipaycard/src/main/kotlin/com/hipay/card/HiPayCardEntryController.kt 'private fun leak(t: String) = Log.d("HiPay", t)'
inject "println in the CMP card controller" \
    hipaycard-cmp/src/commonMain/kotlin/com/hipay/card/cmp/CmpCardController.kt 'private fun leak(t: String) = println(t)'
inject "println in the CMP Apple Pay module" \
    hipay-applepay-cmp/src/commonMain/kotlin/com/hipay/card/applepay/cmp/HiPayApplePayPayment.kt 'private fun leak(t: String) = println(t)'
inject "print in the Swift card module" \
    HiPay_Payments_SDK_iOS/Sources/HiPayCard/HiPayCardAuthorization.swift 'func leak(_ t: String) { print(t) }'
inject "NSLog in the Swift Apple Pay module" \
    HiPay_Payments_SDK_iOS/Sources/HiPayApplePay/HiPayApplePayPayment.swift 'func leak(_ t: String) { NSLog("%@", t) }'
inject "os_log in the Swift core module" \
    HiPay_Payments_SDK_iOS/Sources/HiPayCore/HiPayPayment.swift 'func leak(_ t: String) { os_log("%@", t) }'
inject "Ktor Logging plugin" \
    hipaycore/src/commonMain/kotlin/com/hipay/core/http/HipayHttpClient.kt 'private fun leak() = install(Logging)'

# A commented-out call is not a call.
cp "$WORK/hipaycore/src/commonMain/kotlin/com/hipay/card/authorization/HiPayAuthorization.kt" "$WORK/keep"
printf '%s\n' '// println(token)' >> "$WORK/hipaycore/src/commonMain/kotlin/com/hipay/card/authorization/HiPayAuthorization.kt"
expect "a commented-out call passes" 0
mv "$WORK/keep" "$WORK/hipaycore/src/commonMain/kotlin/com/hipay/card/authorization/HiPayAuthorization.kt"

[ "$fail" -eq 0 ] || exit 1
echo "OK: the anti-logging gate passes on the sources and fails on every injected log"
