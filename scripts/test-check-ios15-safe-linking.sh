#!/usr/bin/env bash
# Self-test of check-ios15-safe-linking.sh: the gate must fail on every unsafe binary and pass on a safe one.
#
# The gate guards a failure no simulator can show (an app that cannot launch on iOS 15), so a regex or
# awk change that left it always green would only surface on a customer's device. This runs it against
# a fake `xcrun` on PATH: each "binary" is a text file holding the `nm -m` output to simulate, and a file
# starting with NM_FAILS makes the fake `nm` fail. No build and no real binary are needed.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
GATE="$ROOT/scripts/check-ios15-safe-linking.sh"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

mkdir -p "$WORK/bin"
cat > "$WORK/bin/xcrun" <<'EOF'
#!/usr/bin/env bash
# Fake `xcrun nm -m <binary>`: prints the binary's content as the symbol table.
[ "${1:-}" = "nm" ] || { echo "fake xcrun: unexpected tool $1" >&2; exit 2; }
binary="${!#}"
if head -1 "$binary" | grep -q '^NM_FAILS'; then
    echo "nm: error: $binary: The file was not recognized as a valid object file" >&2
    exit 1
fi
cat "$binary"
EOF
chmod +x "$WORK/bin/xcrun"

BUILDER='                 (undefined) external _OBJC_CLASS_$_PKRecurringPaymentSummaryItem (from PassKit)'

# Writes a fake binary named $1 whose symbol table is the remaining arguments, one line each.
binary() {
    local name="$1"
    shift
    printf '%s\n' "$@" > "$WORK/$name"
    echo "$WORK/$name"
}

fail=0

# Runs the gate on the given binaries; expects exit code $2 and the text $3 in its output.
expect() {
    local label="$1" code="$2" text="$3"
    shift 3
    local output status=0
    output=$(PATH="$WORK/bin:$PATH" "$GATE" "$@" 2>&1) || status=$?
    if [ "$status" -ne "$code" ]; then
        echo "FAIL: $label — exit $status, expected $code" >&2
        echo "$output" >&2
        fail=1
    elif ! grep -qF -- "$text" <<<"$output"; then
        echo "FAIL: $label — output lacks: $text" >&2
        echo "$output" >&2
        fail=1
    else
        echo "OK: $label"
    fi
}

safe=$(binary safe "$BUILDER")

expect "strong class reference" 1 "STRONG PKRecurringPaymentRequest reference" \
    "$(binary strong "$BUILDER" '                 (undefined) external _OBJC_CLASS_$_PKRecurringPaymentRequest (from PassKit)')"
expect "metaclass reference alone" 1 "STRONG PKRecurringPaymentRequest reference" \
    "$(binary metaclass "$BUILDER" '                 (undefined) external _OBJC_METACLASS_$_PKRecurringPaymentRequest (from PassKit)')"
expect "weak class reference" 1 "the runtime lookup was bypassed" \
    "$(binary weak "$BUILDER" '                 (undefined) weak external _OBJC_CLASS_$_PKRecurringPaymentRequest (from PassKit)')"
expect "recurring builder absent" 1 "recurring builder absent from" \
    "$(binary absent '                 (undefined) external _OBJC_CLASS_$_PKPaymentRequest (from PassKit)')"
expect "nm fails" 1 "xcrun nm failed" "$(binary broken NM_FAILS)"
expect "missing binary" 1 "not found" "$WORK/missing"
expect "second binary unsafe" 1 "STRONG PKRecurringPaymentRequest reference" \
    "$safe" "$(binary second "$BUILDER" '                 (undefined) external _OBJC_CLASS_$_PKRecurringPaymentRequest (from PassKit)')"
expect "lookalike class name" 0 "OK: no binary references PKRecurringPaymentRequest directly" \
    "$(binary lookalike "$BUILDER" '                 (undefined) external _OBJC_CLASS_$_PKRecurringPaymentRequestX (from PassKit)')"
expect "safe binary" 0 "OK: no binary references PKRecurringPaymentRequest directly" "$safe"

[ "$fail" -eq 0 ] || exit 1
echo "OK: the iOS 15 gate fails on every unsafe binary and passes on a safe one"
