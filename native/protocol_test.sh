#!/bin/bash
# Protocol test for the ArmorRepairHelper mock build (HELPER_MOCK).
# Feeds every protocol command plus malformed/unknown lines and asserts the
# exact response; every would-be Win32 call is verified on stderr.
#
# Run:  bash protocol_test.sh          (builds helper_mock, runs the checks)

set -u
cd "$(dirname "$0")"

echo "== building mock helper =="
cc -DHELPER_MOCK -O2 -Wall -Wextra -Werror -o helper_mock ArmorRepairHelper.c || exit 1

OUT=$(mktemp)
ERR=$(mktemp)

printf '%s\n' \
    "HELLO" \
    "PING" \
    "MSAVE" \
    "MHOVER 100 200" \
    "MKEY 0x52" \
    "MCHAR /repair hand" \
    "MREST" \
    "SLEEP 5" \
    "WINRECT" \
    "MHOVER" \
    "MKEY 0x999" \
    "BOGUS x" \
    "QUIT" \
    | ./helper_mock >"$OUT" 2>"$ERR"

echo "-- stdout --"; cat "$OUT"
echo "-- stderr (mocked Win32 calls) --"; cat "$ERR"

fail=0
check() { # <line-no> <expected>
    if [ "$(sed -n "${1}p" "$OUT")" = "$2" ]; then
        echo "ok   line $1: $2"
    else
        echo "FAIL line $1: expected [$2] got [$(sed -n "${1}p" "$OUT")]"
        fail=1
    fi
}

check  1 "OK 4.0.0-mock"
check  2 "PONG"
check  3 "OK"
check  4 "OK"                 # MHOVER 100 200 (inside the mock 1920x1080 desktop)
check  5 "OK"                 # MKEY 0x52
check  6 "OK"                 # MCHAR
check  7 "OK"                 # MREST
check  8 "OK"                 # SLEEP
check  9 "OK 100 50 854 480 0"
check 10 "ERR ARGS"           # MHOVER without coordinates
check 11 "ERR VK"             # MKEY with an invalid vk
check 12 "ERR UNKNOWN"        # unknown command
check 13 "OK"                 # QUIT

err_expect() { # <pattern>
    if grep -q "$1" "$ERR"; then echo "ok   stderr: $1"; else echo "FAIL stderr missing: $1"; fail=1; fi
}
err_expect "SENDINPUT move screen 100 200"
err_expect "SETCURSORPOS 111 222"
err_expect "POST msg=256 wp=82"      # WM_KEYDOWN R
err_expect "POST msg=257 wp=82"      # WM_KEYUP   R
err_expect "POST msg=258 wp=47"      # WM_CHAR '/'

# the off-desktop refusal (negative + beyond 1920x1080)
OUT2=$(printf 'MHOVER -5 100\nMHOVER 5000 100\nQUIT\n' | ./helper_mock 2>/dev/null)
[ "$(echo "$OUT2" | sed -n 1p)" = "ERR SEND" ] && echo "ok   off-desktop x refused" || { echo "FAIL off-desktop x accepted"; fail=1; }
[ "$(echo "$OUT2" | sed -n 2p)" = "ERR SEND" ] && echo "ok   beyond-desktop refused" || { echo "FAIL beyond-desktop accepted"; fail=1; }

# MREST without a previous MSAVE must fail on the real build; the mock keeps
# a cursor at all times, so only the parse path is asserted here.
OUT3=$(printf 'MKEY\nQUIT\n' | ./helper_mock 2>/dev/null)
[ "$(echo "$OUT3" | sed -n 1p)" = "ERR ARGS" ] && echo "ok   MKEY without vk" || { echo "FAIL MKEY parse"; fail=1; }

# WINRECT geometry regression (the live 4.2.0-13 bug): the mock build now
# runs the REAL winRect/readWindowRect/rectSane path against a geometry
# mock (a 854x480 client rect mapping to screen (100,50)), so two
# back-to-back reads must agree exactly - and the mock ClientToScreen must
# never log an uninitialized point. GetClientRect always reports left/top
# (0,0), so any other pt content reaching the Win32 call is stack garbage,
# exactly what produced "WINRECT: ERR RECT -1091305472 <y> 1920 1137" on
# live 4.2.0-13 (y drifted by 46 per attempt while the size stayed valid).
ERRW=$(mktemp)
OUTW=$(printf 'WINRECT\nWINRECT\nQUIT\n' | ./helper_mock 2>"$ERRW")
for i in 1 2; do
    if [ "$(echo "$OUTW" | sed -n "${i}p")" = "OK 100 50 854 480 0" ]; then
        echo "ok   winrect read $i: OK 100 50 854 480 0 (real conversion path)"
    else
        echo "FAIL winrect read $i: expected [OK 100 50 854 480 0] got [$(echo "$OUTW" | sed -n "${i}p")]"
        fail=1
    fi
done
if grep -q "CLIENTTOSCREEN uninitialized pt" "$ERRW"; then
    echo "FAIL winrect: ClientToScreen received an uninitialized POINT (4.2.0-13 bug reintroduced)"
    fail=1
else
    echo "ok   winrect: ClientToScreen got the initialized client origin"
fi
rm -f "$OUTW" 2>/dev/null
rm -f "$ERRW"

rm -f "$OUT" "$ERR"
if [ "$fail" = 0 ]; then echo "== protocol test PASSED =="; else echo "== protocol test FAILED =="; exit 1; fi
