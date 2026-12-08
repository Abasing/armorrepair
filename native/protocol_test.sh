#!/bin/bash
# Protocol test for the ArmorRepairHelper mock build (HELPER_MOCK).
# Feeds every protocol command plus malformed/unknown lines and asserts the
# exact response; every would-be Win32 call is verified on stderr.
#
# v4.1.0: the shared normalizeAbsolute() SendInput math, the dpiPlan()
# selection logic (DIAGDPI), the MHOVER post-move readback (OK <ax> <ay>
# <px> <py> / ERR MOVE) and the 9-field WINRECT (virtual desktop appended)
# are exercised here as well - fault knobs (env vars) let the same mock
# binary model negative virtual-desktop origins, invalid geometry and a
# cursor that fails to arrive.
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

check  1 "OK 4.3.0-mock"
check  2 "PONG"
check  3 "OK"                                   # MSAVE
check  4 "OK 100 200 100 200"                   # MHOVER + readback (arrived exactly)
check  5 "OK"                                   # MKEY 0x52
check  6 "OK"                                   # MCHAR
check  7 "OK"                                   # MREST
check  8 "OK"                                   # SLEEP
check  9 "OK 100 50 854 480 0 0 0 1920 1080"    # WINRECT + virtual desktop
check 10 "ERR ARGS"                             # MHOVER without coordinates
check 11 "ERR VK"                               # MKEY with an invalid vk
check 12 "ERR UNKNOWN"                          # unknown command
check 13 "OK"                                   # QUIT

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

# MKEY without a vk must fail on the parse path.
OUT3=$(printf 'MKEY\nQUIT\n' | ./helper_mock 2>/dev/null)
[ "$(echo "$OUT3" | sed -n 1p)" = "ERR ARGS" ] && echo "ok   MKEY without vk" || { echo "FAIL MKEY parse"; fail=1; }

# ---- v4.2.0: MCHORD - hold modifier, tap key, release modifier (Ctrl+Q)
ERRC_TMP=$(mktemp); ERRC2_TMP=$(mktemp)
OUTC=$(printf 'MCHORD 0xA2 0x51\nQUIT\n' | ./helper_mock 2>"$ERRC_TMP"; true)
ERRC=$ERRC_TMP
[ "$(echo "$OUTC" | sed -n 1p)" = "OK" ] && echo "ok   MCHORD 0xA2 0x51: OK" || { echo "FAIL MCHORD: got [$(echo "$OUTC" | sed -n 1p)]"; fail=1; }
# the exact message order: mod down, key down, key up, mod up
order=$(grep -o "POST msg=[0-9]* wp=[0-9]*" "$ERRC" | tr '\n' '|')
case "$order" in
  "POST msg=256 wp=162|POST msg=256 wp=81|POST msg=257 wp=81|POST msg=257 wp=162|"*)
    echo "ok   MCHORD posts Ctrl down, Q down, Q up, Ctrl up - in order";;
  *) echo "FAIL MCHORD message order: [$order]"; fail=1;;
esac
# parse/validation refusals - and the modifier must NEVER be left down
OUTC2=$(printf 'MCHORD 0xA2\nMCHORD\nMCHORD 0xA2 0x999\nMCHORD 0xA2 0xA2\nMCHORD 0x0 0x51\nQUIT\n' \
    | ./helper_mock 2>"$ERRC2_TMP"; true)
ERRC2=$ERRC2_TMP
[ "$(echo "$OUTC2" | sed -n 1p)" = "ERR ARGS" ] && echo "ok   MCHORD with one vk: ERR ARGS" || { echo "FAIL MCHORD 1vk: [$(echo "$OUTC2" | sed -n 1p)]"; fail=1; }
[ "$(echo "$OUTC2" | sed -n 2p)" = "ERR ARGS" ] && echo "ok   MCHORD without vks: ERR ARGS" || { echo "FAIL MCHORD 0vk: [$(echo "$OUTC2" | sed -n 2p)]"; fail=1; }
[ "$(echo "$OUTC2" | sed -n 3p)" = "ERR VK" ] && echo "ok   MCHORD with invalid key vk: ERR VK" || { echo "FAIL MCHORD badvk: [$(echo "$OUTC2" | sed -n 3p)]"; fail=1; }
[ "$(echo "$OUTC2" | sed -n 4p)" = "ERR VK" ] && echo "ok   MCHORD mod==key: ERR VK" || { echo "FAIL MCHORD samevk: [$(echo "$OUTC2" | sed -n 4p)]"; fail=1; }
[ "$(echo "$OUTC2" | sed -n 5p)" = "ERR VK" ] && echo "ok   MCHORD mod=0: ERR VK" || { echo "FAIL MCHORD mod0: [$(echo "$OUTC2" | sed -n 5p)]"; fail=1; }
if grep -q "msg=257 wp=162" "$ERRC2" || grep -q "msg=256 wp=162" "$ERRC2"; then
    echo "FAIL MCHORD refusals left the modifier state touched (posted a Ctrl event)"
    fail=1
else
    echo "ok   MCHORD refusals never touch the modifier"
fi
rm -f "$ERRC_TMP" "$ERRC2_TMP" 2>/dev/null || true

# ---- v4.3.0: MBTN - press/release a mouse button with SendInput.
# The happy path answers OK for down AND up; the stderr log shows the
# exact SendInput events.
ERRB_TMP=$(mktemp)
OUTB=$(printf 'MBTN R 1\nMBTN R 0\nQUIT\n' | ./helper_mock 2>"$ERRB_TMP"; true)
ERRB=$ERRB_TMP
[ "$(echo "$OUTB" | sed -n 1p)" = "OK" ] && echo "ok   MBTN R 1: OK" || { echo "FAIL MBTN down: [$(echo "$OUTB" | sed -n 1p)]"; fail=1; }
[ "$(echo "$OUTB" | sed -n 2p)" = "OK" ] && echo "ok   MBTN R 0: OK" || { echo "FAIL MBTN up: [$(echo "$OUTB" | sed -n 2p)]"; fail=1; }
err_expect_in() { # <file> <pattern>
    if grep -q "$2" "$1"; then echo "ok   stderr: $2"; else echo "FAIL stderr missing: $2"; fail=1; fi
}
err_expect_in "$ERRB" "SENDINPUT btn=R down"
err_expect_in "$ERRB" "SENDINPUT btn=R up"
# parse/validation refusals
OUTB2=$(printf 'MBTN R\nMBTN\nMBTN X 1\nMBTN R 2\nMBTN RR 1\nMBTN R 11\nQUIT\n' | ./helper_mock 2>/dev/null)
for i in 1 2 3 4 5 6; do
    [ "$(echo "$OUTB2" | sed -n "${i}p")" = "ERR ARGS" ] \
        && echo "ok   MBTN refusal $i: ERR ARGS" \
        || { echo "FAIL MBTN refusal $i: [$(echo "$OUTB2" | sed -n "${i}p")]"; fail=1; }
done
# left and middle buttons are valid too
OUTB3=$(printf 'MBTN L 1\nMBTN M 1\nQUIT\n' | ./helper_mock 2>/dev/null)
[ "$(echo "$OUTB3" | sed -n 1p)" = "OK" ] && echo "ok   MBTN L 1: OK" || { echo "FAIL MBTN L: [$(echo "$OUTB3" | sed -n 1p)]"; fail=1; }
[ "$(echo "$OUTB3" | sed -n 2p)" = "OK" ] && echo "ok   MBTN M 1: OK" || { echo "FAIL MBTN M: [$(echo "$OUTB3" | sed -n 2p)]"; fail=1; }
# the focus discipline: with the user alt-tabbed away every DOWN answers
# ERR FOCUS - but the UP must STILL succeed (a held button can never stay
# stuck; the Java cleanup paths rely on this)
OUTB4=$(printf 'MBTN R 1\nMBTN R 0\nQUIT\n' | AR_MOCK_FOCUS=0 ./helper_mock 2>/dev/null)
[ "$(echo "$OUTB4" | sed -n 1p)" = "ERR FOCUS" ] && echo "ok   MBTN down unfocused: ERR FOCUS" || { echo "FAIL MBTN focus: [$(echo "$OUTB4" | sed -n 1p)]"; fail=1; }
[ "$(echo "$OUTB4" | sed -n 2p)" = "OK" ] && echo "ok   MBTN up unfocused: still OK (never stuck)" || { echo "FAIL MBTN unfocused up: [$(echo "$OUTB4" | sed -n 2p)]"; fail=1; }
# a failed SendInput answers ERR SEND for both directions
OUTB5=$(printf 'MBTN R 1\nMBTN R 0\nQUIT\n' | AR_MOCK_SENDFAIL=1 ./helper_mock 2>/dev/null)
[ "$(echo "$OUTB5" | sed -n 1p)" = "ERR SEND" ] && echo "ok   MBTN down sendfail: ERR SEND" || { echo "FAIL MBTN sendfail down: [$(echo "$OUTB5" | sed -n 1p)]"; fail=1; }
[ "$(echo "$OUTB5" | sed -n 2p)" = "ERR SEND" ] && echo "ok   MBTN up sendfail: ERR SEND" || { echo "FAIL MBTN sendfail up: [$(echo "$OUTB5" | sed -n 2p)]"; fail=1; }
rm -f "$ERRB_TMP" 2>/dev/null || true

# MREST without a previous MSAVE: protocol 4.1.0 answers ERR NOSAVE on both
# builds (the mock tracks the save state now).
OUT3b=$(printf 'MREST\nQUIT\n' | ./helper_mock 2>/dev/null)
[ "$(echo "$OUT3b" | sed -n 1p)" = "ERR NOSAVE" ] && echo "ok   MREST without MSAVE refused" || { echo "FAIL MREST without MSAVE"; fail=1; }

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
    if [ "$(echo "$OUTW" | sed -n "${i}p")" = "OK 100 50 854 480 0 0 0 1920 1080" ]; then
        echo "ok   winrect read $i: OK 100 50 854 480 0 +0 0 1920 1080 (real conversion path, repeated reads agree)"
    else
        echo "FAIL winrect read $i: got [$(echo "$OUTW" | sed -n "${i}p")]"
        fail=1
    fi
done
if grep -q "CLIENTTOSCREEN uninitialized pt" "$ERRW"; then
    echo "FAIL winrect: ClientToScreen received an uninitialized POINT (4.2.0-13 bug reintroduced)"
    fail=1
else
    echo "ok   winrect: ClientToScreen got the initialized client origin"
fi
rm -f "$ERRW"

# ---- v4.1.0: the SendInput normalization math (shared with the real build)
OUTN=$(printf 'DIAGNORM 0 0\nDIAGNORM 1919 1079\nDIAGNORM 960 540\nDIAGNORM -1 540\nDIAGNORM 1920 540\nDIAGNORM 960 -1\nDIAGNORM 960 1080\nQUIT\n' \
    | AR_MOCK_DESK="0 0 1920 1080" ./helper_mock 2>/dev/null)
checkn() { # <line-no> <expected>
    if [ "$(echo "$OUTN" | sed -n "${1}p")" = "$2" ]; then
        echo "ok   diagorm $1: $2"
    else
        echo "FAIL diagorm $1: expected [$2] got [$(echo "$OUTN" | sed -n "${1}p")]"
        fail=1
    fi
}
checkn 1 "N 0 0"              # top-left corner maps to 0,0
checkn 2 "N 65535 65535"      # bottom-right corner maps to 65535,65535
checkn 3 "N 32785 32798"      # center (960*65535/1919 = 32784.6, 540*65535/1079 = 32798.0)
checkn 4 "ERR RANGE"          # one pixel left of the desktop refused
checkn 5 "ERR RANGE"          # one pixel right of the desktop refused
checkn 6 "ERR RANGE"          # above the desktop refused
checkn 7 "ERR RANGE"          # below the desktop refused

# negative virtual-desktop origin (a monitor left of the primary): the
# normalization must anchor on the origin, not clamp
OUTN2=$(printf 'DIAGNORM -1920 0\nDIAGNORM -960 540\nDIAGNORM -1921 540\nQUIT\n' \
    | AR_MOCK_DESK="-1920 0 3840 1080" ./helper_mock 2>/dev/null)
checkn2() { # <line-no> <expected>
    if [ "$(echo "$OUTN2" | sed -n "${1}p")" = "$2" ]; then
        echo "ok   negdesk $1: $2"
    else
        echo "FAIL negdesk $1: expected [$2] got [$(echo "$OUTN2" | sed -n "${1}p")]"
        fail=1
    fi
}
checkn2 1 "N 0 0"             # the left monitor's top-left = absolute 0
checkn2 2 "N 16388 32798"     # middle of the LEFT half of the virtual desktop (960*65535/3839 = 16388.1)
checkn2 3 "ERR RANGE"         # one pixel beyond the left edge refused

# ---- v4.1.0: MHOVER post-move verification (OK carries the readback; a
# cursor that does not arrive must produce ERR MOVE with both points)
OUTM=$(printf 'MHOVER 500 400\nQUIT\n' | AR_MOCK_MISS="37 -12" ./helper_mock 2>/dev/null)
[ "$(echo "$OUTM" | sed -n 1p)" = "ERR MOVE 500 400 537 388" ] \
    && echo "ok   mhover miss: ERR MOVE reports requested + actual" \
    || { echo "FAIL mhover miss: got [$(echo "$OUTM" | sed -n 1p)]"; fail=1; }

# 1 px is inside the rounding slack (normalization rounding)
OUTM2=$(printf 'MHOVER 500 400\nQUIT\n' | AR_MOCK_MISS="1 0" ./helper_mock 2>/dev/null)
[ "$(echo "$OUTM2" | sed -n 1p)" = "OK 501 400 501 400" ] \
    && echo "ok   mhover 1px slack accepted (rounding)" \
    || { echo "FAIL mhover 1px slack: got [$(echo "$OUTM2" | sed -n 1p)]"; fail=1; }

# ---- v4.1.0: invalid geometry must be refused, not sent to the mod
OUTG=$(printf 'WINRECT\nQUIT\n' | AR_MOCK_RECT="0 0 0 480" ./helper_mock 2>/dev/null)
[ "$(echo "$OUTG" | sed -n 1p)" = "ERR RECT 100 50 0 480" ] \
    && echo "ok   zero-width client rect refused (ERR RECT)" \
    || { echo "FAIL zero-width rect: got [$(echo "$OUTG" | sed -n 1p)]"; fail=1; }
OUTG2=$(printf 'WINRECT\nQUIT\n' | AR_MOCK_RECT="0 0 854 0" ./helper_mock 2>/dev/null)
[ "$(echo "$OUTG2" | sed -n 1p)" = "ERR RECT 100 50 854 0" ] \
    && echo "ok   zero-height client rect refused" \
    || { echo "FAIL zero-height rect: got [$(echo "$OUTG2" | sed -n 1p)]"; fail=1; }
# a client rect bigger than the virtual desktop is refused by rectSane
OUTG3=$(printf 'WINRECT\nQUIT\n' | AR_MOCK_RECT="0 0 4000 5000" AR_MOCK_DESK="0 0 1920 1080" ./helper_mock 2>/dev/null)
[ "$(echo "$OUTG3" | sed -n 1p)" = "ERR RECT 100 50 4000 5000" ] \
    && echo "ok   oversized client rect refused (the raw garbage goes back verbatim)" \
    || { echo "FAIL oversized rect: got [$(echo "$OUTG3" | sed -n 1p)]"; fail=1; }
# negative window origin on a negative virtual desktop is plausible geometry
OUTG4=$(printf 'WINRECT\nQUIT\n' | AR_MOCK_ORIGIN="-3200 40" AR_MOCK_DESK="-3840 0 7680 1080" ./helper_mock 2>/dev/null)
[ "$(echo "$OUTG4" | sed -n 1p)" = "OK -3200 40 854 480 0 -3840 0 7680 1080" ] \
    && echo "ok   negative-origin window accepted with matching desk metrics" \
    || { echo "FAIL negative-origin rect: got [$(echo "$OUTG4" | sed -n 1p)]"; fail=1; }
# ... but the same negative origin on a desktop starting at 0 is NOT sane
OUTG5=$(printf 'WINRECT\nQUIT\n' | AR_MOCK_ORIGIN="-3200 40" ./helper_mock 2>/dev/null)
[ "$(echo "$OUTG5" | sed -n 1p)" = "ERR RECT -3200 40 854 480" ] \
    && echo "ok   origin far off the desktop refused" \
    || { echo "FAIL off-desktop origin: got [$(echo "$OUTG5" | sed -n 1p)]"; fail=1; }

# ---- v4.1.0: the DPI selection decision (DIAGDPI - the REAL dpiPlan logic)
dpi_case() { # <args> <expected>
    local args="$1" expected="$2"
    local got
    got=$(printf 'DIAGDPI %s\nQUIT\n' "$args" | ./helper_mock 2>/dev/null | sed -n 1p)
    if [ "$got" = "$expected" ]; then
        echo "ok   diagdpi [$args]: $expected"
    else
        echo "FAIL diagdpi [$args]: expected [$expected] got [$got]"
        fail=1
    fi
}
# parent unaware (the plain 1.8.9 JVM default): target unaware, matched
dpi_case "0 -1"        "PLAN target=0 verifiable=1 readback=0 matched=1"
# parent system-aware: target system
dpi_case "1 -1"        "PLAN target=1 verifiable=1 readback=1 matched=1"
# parent per-monitor: target per-monitor - NOT degraded to system
dpi_case "2 -1"        "PLAN target=2 verifiable=1 readback=2 matched=1"
# parent unknown (pre-Win8.1 query impossible): fall back to unaware
dpi_case "-1 -1"       "PLAN target=0 verifiable=1 readback=0 matched=1"
# the WINDOW's effective awareness wins over the process default: a
# per-monitor process running an unaware window must aim at unaware
dpi_case "2 0"         "PLAN target=0 verifiable=1 readback=0 matched=1"
dpi_case "0 1"         "PLAN target=1 verifiable=1 readback=1 matched=1"
dpi_case "1 2"         "PLAN target=2 verifiable=1 readback=2 matched=1"
# failed initialization: the setter was called but the readback says
# otherwise - the mismatch must NEVER be reported as matched
dpi_case "2 -1 1"      "PLAN target=2 verifiable=1 readback=1 matched=0"
dpi_case "1 -1 0"      "PLAN target=1 verifiable=1 readback=0 matched=0"
dpi_case "0 -1 2"      "PLAN target=0 verifiable=1 readback=2 matched=0"
# malformed DIAGDPI
OUTD=$(printf 'DIAGDPI\nQUIT\n' | ./helper_mock 2>/dev/null)
[ "$(echo "$OUTD" | sed -n 1p)" = "ERR ARGS" ] && echo "ok   diagdpi without args" || { echo "FAIL diagdpi parse"; fail=1; }

rm -f "$OUT" "$ERR"
if [ "$fail" = 0 ]; then echo "== protocol test PASSED =="; else echo "== protocol test FAILED =="; exit 1; fi
