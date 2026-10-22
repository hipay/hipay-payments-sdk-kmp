#!/usr/bin/env bash
# No binary may reference the `PKRecurringPaymentRequest` class symbol, or an app embedding the SDK
# fails to launch on iOS 15.
#
# The SDK supports iOS 15 but builds the recurring request, a class that only exists from iOS 16.
# Kotlin/Native links an Objective-C class reference strongly, and in a static framework (the CMP
# hosts) no linker option can make it weak: the dynamic loader then refuses the whole app on iOS 15,
# before any SDK code runs. The builder therefore looks the class up by name at runtime. No test can
# see a regression: the simulators run iOS 16 or later, where every class resolves.
#
# Any reference fails the gate, weak or strong: a weak one is safe today but means the runtime lookup
# was bypassed. Strong ones are named as such.
#
# Usage: check-ios15-safe-linking.sh [binary...]   (default: the dynamic XCFramework slices)
#
# A CMP host links the SDK into its own static framework, which the default targets do not cover.
# Pass that binary instead, from the host's project:
#   ./gradlew :shared:linkReleaseFrameworkIosSimulatorArm64
#   check-ios15-safe-linking.sh shared/build/bin/iosSimulatorArm64/releaseFramework/Shared.framework/Shared
# or the app Xcode linked, e.g. `<DerivedData>/…/Debug-iphonesimulator/<App>.app/<App>.debug.dylib`.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
# Exact symbol names, matched as a whole field of `nm -m` (lines may end in "(from PassKit)"), never
# as a substring.
FORBIDDEN='^_OBJC_(CLASS|METACLASS)_[$]_PKRecurringPaymentRequest$'
SANITY='^_OBJC_CLASS_[$]_PKPaymentRequest$'

# Prints the `nm -m` lines holding a field that matches the regex $1.
symbol_lines() {
    awk -v re="$1" '{ for (i = 1; i <= NF; i++) if ($i ~ re) { print; next } }'
}

if [ "$#" -eq 0 ]; then
    shopt -s nullglob
    set -- "$ROOT"/HiPay_Payments_SDK_iOS/HiPayPayments.xcframework/*/HiPayPayments.framework/HiPayPayments
    shopt -u nullglob
    if [ "$#" -eq 0 ]; then
        echo "ERROR: no XCFramework binary found. Run ./scripts/build-xcframework.sh first." >&2
        exit 1
    fi
fi

fail=0
for binary in "$@"; do
    if [ ! -f "$binary" ]; then
        echo "ERROR: $binary not found." >&2
        fail=1
        continue
    fi
    if ! symbols=$(xcrun nm -m "$binary" 2>&1); then
        echo "ERROR: $binary — xcrun nm failed, the binary cannot be inspected:" >&2
        echo "$symbols" >&2
        fail=1
        continue
    fi
    # A binary that does not even build a payment request is not one this check understands.
    if [ -z "$(symbol_lines "$SANITY" <<<"$symbols")" ]; then
        echo "ERROR: $binary — no PKPaymentRequest reference. This check no longer understands the binary." >&2
        fail=1
        continue
    fi
    refs=$(symbol_lines "$FORBIDDEN" <<<"$symbols")
    if [ -z "$refs" ]; then
        echo "OK: ${binary#"$ROOT"/} — no PKRecurringPaymentRequest class reference"
        continue
    fi
    strong=$(grep -v 'weak external' <<<"$refs" || true)
    if [ -n "$strong" ]; then
        echo "ERROR: $binary — STRONG PKRecurringPaymentRequest reference (fails to launch on iOS 15):" >&2
        echo "$strong" >&2
    else
        echo "ERROR: $binary — weak PKRecurringPaymentRequest reference: the runtime lookup was bypassed:" >&2
        echo "$refs" >&2
    fi
    fail=1
done

[ "$fail" -eq 0 ] || exit 1
echo "OK: no binary references PKRecurringPaymentRequest directly"
