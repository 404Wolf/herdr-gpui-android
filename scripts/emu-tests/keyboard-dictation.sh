#!/usr/bin/env bash
# Keyboard hide, dictation stop-and-send and cancel, and the offline black region, on the job's emulator.
#   lease-run --kind android --outputs <dir> -- scripts/emu-test.sh scripts/emu-tests/keyboard-dictation.sh
# Runs entirely inside the job: a scratch herdr-core and sshd from the android-emu shell, the app
# connecting to them at 10.0.2.2, a fake dictation server. Screenshots and summary.tsv (name,
# PASS|FAIL|SKIP, detail) go to $EMU_OUT; the exit status is 1 if any check FAILed.
set -uo pipefail

: "${ADB_SERIAL:?Run through scripts/emu-test.sh}"
: "${EMU_OUT:?Run through scripts/emu-test.sh}"
: "${EMU_APK:?Run through scripts/emu-test.sh}"
here=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
ui="python3 $here/ui.py"
SUMMARY="$EMU_OUT/summary.tsv"
: > "$SUMMARY"
FAILS=0

# Every adb call is bounded: a lost emulator (an OOM kill on a small job) makes calls fail fast
# instead of blocking the job; once the device is gone the script stops with a FAIL row.
a() { timeout -k 2 90 adb -s "$ADB_SERIAL" "$@"; }
device_alive() { [[ "$(timeout 10 adb -s "$ADB_SERIAL" get-state 2> /dev/null)" == device ]]; }
record() { # name status detail
    if ! device_alive && [[ "$1" != emulator-lost ]]; then
        printf '%s\t%s\t%s\n' emulator-lost FAIL "the emulator is gone (ADB transport ended; check emulator.log and the job's oom_kill)" >> "$SUMMARY"
        echo "[FAIL] emulator-lost" >&2
        exit 1
    fi
    printf '%s\t%s\t%s\n' "$1" "$2" "${3:-}" >> "$SUMMARY"
    echo "[$2] $1 ${3:-}"
    [[ "$2" == FAIL ]] && FAILS=$((FAILS + 1))
    return 0
}
shot() { a exec-out screencap -p > "$EMU_OUT/$1.png"; }
dump() { # -> a FRESH $EMU_OUT/ui.xml (retried: uiautomator is flaky right after a transition)
    # No dump, no file. Each attempt dumps to a device path nobody used before and only a dump that
    # said it was written is pulled, so a failed attempt can never hand back an earlier screen's XML.
    local i path out
    rm -f "$EMU_OUT/ui.xml"
    for i in 1 2 3; do
        path="/sdcard/ui-$$-$SECONDS-$i.xml"
        out=$(a shell "uiautomator dump $path" 2>&1) || { sleep 1; continue; }
        grep -q 'dumped to' <<< "$out" || { sleep 1; continue; }
        if a pull "$path" "$EMU_OUT/ui.xml" > /dev/null 2>&1 && [[ -s "$EMU_OUT/ui.xml" ]]; then
            a shell rm -f "$path" > /dev/null 2>&1
            return 0
        fi
        rm -f "$EMU_OUT/ui.xml"
        sleep 1
    done
    return 1
}
# A system "isn't responding" dialog (System UI on a small, busy guest) covers the app and hides
# its controls from the dump: wait it out (Wait, never Close app) and let the caller look again.
dismiss_anr() {
    local hit
    hit=$($ui find "$EMU_OUT/ui.xml" "isn.t responding" 2> /dev/null) || return 1
    echo "[anr] $($ui text "$EMU_OUT/ui.xml" "isn.t responding" 2> /dev/null)" >> "$EMU_OUT/anr.log"
    hit=$($ui find "$EMU_OUT/ui.xml" '^Wait$' 2> /dev/null) || return 1
    local x y; read -r x y <<< "$hit"
    a shell input tap "$x" "$y"
    sleep 2
    return 0
}
find_ui() {
    dump || return 1
    $ui find "$EMU_OUT/ui.xml" "$1" && return 0
    dismiss_anr
    return 1
}
wait_ui() { # regex [seconds=25]  -> "x y"
    local end=$((SECONDS + ${2:-25})) hit
    while (( SECONDS < end )); do
        hit=$(find_ui "$1") && { echo "$hit"; return 0; }
        sleep 1
    done
    return 1
}
tap_ui() { # regex [seconds]
    local hit x y
    hit=$(wait_ui "$1" "${2:-25}") || return 1
    read -r x y <<< "$hit"
    a shell input tap "$x" "$y"
}
# One count (grep -c prints 0 and fails on no match: never add a second 0 with ||).
count() { # pattern file
    local n
    n=$(grep -c -- "$1" "$2" 2> /dev/null) || true
    echo "${n:-0}"
}
partials() { count 'sent partial: fixture partial' "$EMU_OUT/dictation.log"; }
# True once the fake server has sent a partial newer than count $1: the app's session is LISTENING
# (a partial only exists after the server said ready), not still connecting.
wait_partial() { # count-before [seconds=25]
    local end=$((SECONDS + ${2:-25})) now
    while (( SECONDS < end )); do
        now=$(partials)
        (( now > $1 )) && return 0
        sleep 1
    done
    return 1
}
# The app's own last layout hint (what the renderer drew): "ids: ... | cols N | draft CELLS".
layout_now() {
    a logcat -d -s herdr-tap > "$EMU_OUT/herdr-tap.log" 2>&1
    $ui layout "$EMU_OUT/herdr-tap.log"
}
# True when the hint's control ids include every id given (the recording state, on the app side).
has_ids() {
    local line; line=$(layout_now) || return 1
    local id
    for id in "$@"; do [[ " ${line#ids: } " == *" $id "* ]] || return 1; done
    return 0
}
draft_cells() { layout_now | sed -n 's/.*draft \([0-9]*\).*/\1/p'; }
# Waits until the draft is exactly N cells (seed + space + the partial) in the app's own layout.
wait_draft_cells() { # cells [seconds=20]
    local end=$((SECONDS + ${2:-20})) c
    while (( SECONDS < end )); do
        c=$(draft_cells)
        [[ "$c" == "$1" ]] && return 0
        sleep 1
    done
    return 1
}
# Waits until the draft is at least N cells: after a typed character the keyboard may add its own
# (an auto-space), so the exact count is judged by what the agent finally receives.
wait_draft_at_least() { # cells [seconds=20]
    local end=$((SECONDS + ${2:-20})) c
    while (( SECONDS < end )); do
        c=$(draft_cells)
        [[ "$c" =~ ^[0-9]+$ ]] && (( c >= $1 )) && return 0
        sleep 1
    done
    return 1
}
# The terminal screen of a named agent as the core sees it.
agent_screen() { # name
    local addr
    addr=$(hc ls 2> /dev/null | NAME="$1" python3 -c 'import json,os,sys; d=json.load(sys.stdin); print(next(t["address"] for t in d["terminals"] if t.get("name")==os.environ["NAME"]))' 2> /dev/null) || return 1
    hc read "$addr" 2> /dev/null
}
quiet() { sleep "${1:-2}"; }
wait_ime() { # seconds=12: the keyboard can take a few seconds to appear on a loaded guest
    local end=$((SECONDS + ${1:-12}))
    while (( SECONDS < end )); do ime_shown && return 0; sleep 1; done
    return 1
}
ime_shown() { a shell dumpsys input_method 2> /dev/null | grep -q 'mInputShown=true'; }

# ---- the scratch host: herdr-core + sshd from Nix, in a short private directory ----
work=$(mktemp -d /tmp/p48.XXXXXX)
mkdir -p "$work/home" "$work/run" "$work/ssh"
cat > "$work/env.sh" << ENV
export HOME=$work/home XDG_RUNTIME_DIR=$work/run XDG_CONFIG_HOME=$work/home/.config
export XDG_STATE_HOME=$work/home/.local/state XDG_DATA_HOME=$work/home/.local/share
export XDG_CACHE_HOME=$work/home/.cache HC_SESSION=kbdict TMPDIR=$work/run SHELL=$(command -v sh) TERM=xterm-256color
export PATH='$PATH'
unset HC_SCOPE HC_TERMINAL_ID HC_TERMINAL_NAME HC_SOCKET
ENV
# shellcheck disable=SC1091
. "$work/env.sh"
free_port() { python3 -c 'import socket; s = socket.socket(); s.bind(("127.0.0.1", 0)); print(s.getsockname()[1])'; }
SSH_PORT=$(free_port)
DICT_PORT=$(free_port)
ssh-keygen -q -t ed25519 -N '' -f "$work/ssh/host" || { record setup FAIL "ssh-keygen"; exit 1; }
: > "$work/ssh/authorized_keys"
cat > "$work/ssh/wrap.sh" << WRAP
#!$(command -v sh)
. $work/env.sh
if [ -n "\$SSH_ORIGINAL_COMMAND" ]; then exec $(command -v sh) -c "\$SSH_ORIGINAL_COMMAND"; fi
exec $(command -v sh) -i
WRAP
chmod +x "$work/ssh/wrap.sh"
cat > "$work/ssh/sshd.conf" << CONF
Port $SSH_PORT
ListenAddress 127.0.0.1
HostKey $work/ssh/host
PidFile $work/ssh/sshd.pid
AuthorizedKeysFile $work/ssh/authorized_keys
PasswordAuthentication no
KbdInteractiveAuthentication no
PubkeyAuthentication yes
UsePAM no
StrictModes no
ForceCommand $work/ssh/wrap.sh
AllowUsers $(id -un)
AllowTcpForwarding no
PermitTTY yes
CONF
SSHD=$(command -v sshd) || { record setup FAIL "no sshd in the shell"; exit 1; }
start_sshd() { "$SSHD" -f "$work/ssh/sshd.conf" -E "$work/ssh/sshd.log"; }
stop_sshd() { [[ -s "$work/ssh/sshd.pid" ]] && kill "$(cat "$work/ssh/sshd.pid")" 2> /dev/null; return 0; }
dict_pid=
mem_pid=
cleanup_host() {
    [[ -n "$mem_pid" ]] && kill "$mem_pid" 2> /dev/null
    stop_sshd
    hc server stop > /dev/null 2>&1 || true
    [[ -n "$dict_pid" ]] && kill "$dict_pid" 2> /dev/null
    cp "$work/ssh/sshd.log" "$EMU_OUT/sshd.log" 2> /dev/null || true
    rm -rf -- "$work"
}
trap cleanup_host EXIT

start_sshd || { record setup FAIL "sshd did not start (see sshd.log)"; exit 1; }
# Agent A fills its screen with coloured lines (a saved grid with real output); B is a plain prompt.
hc run --bg --label agent.kind=claude --name agent-a -- sh -c \
    'i=0; while [ $i -lt 140 ]; do printf "\033[48;5;%dm line %03d %-100s\033[0m\n" $((17 + i % 200)) $i ""; i=$((i + 1)); done; printf "> "; exec cat' \
    > "$EMU_OUT/hc-a.log" 2>&1 || { record setup FAIL "hc run A (see hc-a.log)"; exit 1; }
hc run --bg --label agent.kind=claude --name agent-b -- sh -c 'printf "Claude Code (fixture B)\n\n> "; exec cat' \
    > "$EMU_OUT/hc-b.log" 2>&1 || { record setup FAIL "hc run B (see hc-b.log)"; exit 1; }
nohup python3 -u "$here/fake-dictation.py" "$DICT_PORT" --final="fixture final words" "fixture" "fixture partial" > "$EMU_OUT/dictation.log" 2>&1 &
dict_pid=$!
# Memory: the job's cgroup (cap 6 GiB) and its biggest processes, every 5 s, so an OOM kill can be
# read off rss.log; the peak is recorded as a row at the end.
( while :; do printf '%s %s\n' "$(date +%T)" "$($ui mem 2> /dev/null)" >> "$EMU_OUT/rss.log"; sleep 5; done ) &
mem_pid=$!
record setup PASS "ssh $SSH_PORT, dictation $DICT_PORT"
# The dictation fixture is reached through the job's own ADB (adb reverse), not through the
# emulator's 10.0.2.2 alias, which did not carry it on the job host; the scratch SSH stays at 10.0.2.2.
# A probe from the device must reach it, or every later dictation check would measure the harness.
a reverse "tcp:$DICT_PORT" "tcp:$DICT_PORT" > "$EMU_OUT/adb-reverse.log" 2>&1 \
    || echo "adb reverse failed" >> "$EMU_OUT/adb-reverse.log"
# Wait for the server's own listening line, then probe from the device, retrying: a node can be slow
# to start the server or to carry the first connection, and that is not a verdict on the app.
reach=0
end=$((SECONDS + 40))
while (( SECONDS < end )); do
    if grep -q 'listening on' "$EMU_OUT/dictation.log" 2> /dev/null; then
        a shell "echo ping | nc -w 2 127.0.0.1 $DICT_PORT" > /dev/null 2>&1 || true
        sleep 2
        if grep -q 'connection accepted' "$EMU_OUT/dictation.log"; then reach=1; break; fi
    else
        sleep 1
    fi
done
if (( reach )); then
    record dictation-reach PASS "the emulator reached the fake dictation server at 127.0.0.1:$DICT_PORT through adb reverse"
else
    record dictation-reach SKIP "no probe connection within 40 s (see dictation.log, adb-reverse.log); the cancel check still waits for the app's own partial and FAILs there if none comes"
fi

# ---- the phone: provisioned host + settings, microphone, first launch ----
pkg=$("$ANDROID_HOME/build-tools/35.0.0/aapt2" dump badging "$EMU_APK" | sed -n "s/^package: name='\([^']*\)'.*/\1/p")
[[ -n "$pkg" ]] || { record setup FAIL "no package name"; exit 1; }
fp=$(ssh-keygen -lf "$work/ssh/host.pub" | awk '{print $2}')
cat > "$work/hosts.json" << JSON
{"format": "remote-for-herdr-hosts", "version": 1, "hosts": [{"transport": "tcp", "host": "10.0.2.2", "port": $SSH_PORT, "endpoint_id": "", "endpoint_ticket": "", "relay_url": "", "username": "$(id -un)", "session": "kbdict", "expected_fingerprint": "$fp", "name": "kbhost", "shortcuts": "", "quickCommands": []}]}
JSON
cat > "$work/settings.json" << JSON
{"format":"remote-for-herdr-settings","version":1,"capturable":true,"dictationUrl":"ws://127.0.0.1:$DICT_PORT/v1/dictate"}
JSON
files=/sdcard/Android/data/$pkg/files
a shell mkdir -p "$files"
a push "$work/hosts.json" "$files/remote-for-herdr-hosts.json" > /dev/null
a push "$work/settings.json" "$files/remote-for-herdr-settings.json" > /dev/null
a shell pm grant "$pkg" android.permission.RECORD_AUDIO
a shell settings put global window_animation_scale 0
a shell settings put global transition_animation_scale 0
a shell settings put global animator_duration_scale 0
a shell input keyevent KEYCODE_WAKEUP
a shell wm dismiss-keyguard
launch() { a shell am force-stop "$pkg"; a shell am start -n "$pkg/dev.herdr.android.HomeActivity" > /dev/null; }
# Disabling Google's services (tried in 3b66180) makes Digital Wellbeing post "Enable Google Play
# services" as a heads-up notification that covers the top bar, so the overflow tap hit the
# notification (run 5922). They stay enabled; heads-up notifications are turned off instead, and the
# shade is collapsed before the steps that tap the top bar.
a shell settings put global heads_up_notifications_enabled 0
a shell cmd statusbar collapse > /dev/null 2>&1 || true
# A just-booted guest is still busy (System UI ANRs on the first dumps). Wait until boot has
# completed, the package manager answers, and 30 s pass with a fresh dump showing no "isn't
# responding" window; each one met is dismissed with Wait and counted. Up to 150 s.
settle_ui() {
    local end=$((SECONDS + 150)) calm_since=-1 anrs=0
    while (( SECONDS < end )); do
        if [[ "$(a shell getprop sys.boot_completed 2> /dev/null | tr -d '\r')" == 1 ]] \
            && a shell cmd package list packages > /dev/null 2>&1 && dump; then
            if dismiss_anr; then anrs=$((anrs + 1)); calm_since=-1
            elif (( calm_since < 0 )); then calm_since=$SECONDS
            elif (( SECONDS - calm_since >= 30 )); then
                (( anrs > 0 )) && record settle WARN "$anrs System UI/Play ANR dialog(s) were dismissed with Wait while the guest settled (anr.log)"
                return 0
            fi
        else
            calm_since=-1
        fi
        sleep 3
    done
    record settle WARN "the guest did not stay calm for 30 s within 150 s ($anrs ANR dialog(s) dismissed); continuing"
    return 1
}
settle_ui || true

# step TAP-REGEX EXPECT-REGEX [tries=3]: tap, then wait for the NEXT screen's element; if it did not
# appear (the tap landed on a screen that was still re-laying out, as on a first launch) look again
# and tap once more. Succeeds at once if the expected element is already on screen.
step() {
    local tap=$1 expect=$2 tries=${3:-3} n
    for (( n = 1; n <= tries; n++ )); do
        a shell cmd statusbar collapse > /dev/null 2>&1 || true
        wait_ui "$expect" 2 > /dev/null && return 0
        tap_ui "$tap" 20 > /dev/null || { sleep 2; continue; }
        wait_ui "$expect" 10 > /dev/null && return 0
    done
    return 1
}
device_key_fail() {
    shot device-key-fail
    dump > /dev/null 2>&1 || true
    {
        echo "what the screen showed when '$1' failed (labelled nodes):"
        [[ -s "$EMU_OUT/ui.xml" ]] && $ui list "$EMU_OUT/ui.xml"
        echo "--- window focus:"
        a shell dumpsys window 2> /dev/null | grep -E "mCurrentFocus|mFocusedApp" | head -3
        echo "--- notifications on screen:"
        a shell dumpsys notification --noredact 2> /dev/null | grep -E "NotificationRecord|android.title" | head -8
    } > "$EMU_OUT/device-key-fail.txt" 2>&1
    record device-key FAIL "$1 (see device-key-fail.png, device-key-fail.txt, ui.xml, anr.log)"
    exit 1
}

# Device key: create it in Hosts, copy its public key, paste it into a text field to read it back.
launch
# Home must be rendered and have finished its first rebuild ("Added 1 provisioned host") before the first tap.
wait_ui 'Hosts, device key and settings' 60 > /dev/null || device_key_fail "Home did not render"
quiet 4
# The overflow opens Remote hosts directly (or, on older builds, a menu with "Hosts and keys").
step 'Hosts, device key and settings' 'Create a new device SSH key|Copy the device SSH public key|Hosts and keys|Add host' \
    || device_key_fail "the overflow did not open the hosts screen"
wait_ui 'Create a new device SSH key|Copy the device SSH public key' 2 > /dev/null \
    || step 'Hosts and keys' 'Create a new device SSH key|Copy the device SSH public key' 2 \
    || device_key_fail "no Create key"
step 'Create a new device SSH key' 'Copy the device SSH public key' || device_key_fail "creating the key did not show Copy public key"
tap_ui 'Copy the device SSH public key' 15 > /dev/null || device_key_fail "no Copy public key"
quiet 1
# "Add host" opens a form whose first field is the host name.
step '^Add host$' 'SSH hostname or IP' || device_key_fail "Add host did not open the form"
tap_ui 'SSH hostname or IP' 15 > /dev/null || device_key_fail "no host field"
a shell input keyevent KEYCODE_PASTE
quiet 1
pub=$(wait_ui 'ssh-ed25519 ' 10 > /dev/null && $ui text "$EMU_OUT/ui.xml" 'ssh-ed25519 ') || device_key_fail "public key not readable"
echo "restrict,pty $pub" > "$work/ssh/authorized_keys"
record device-key PASS "authorized"

# ---- connect and open agent A, then switch to B (this saves A's grid) ----
launch
open_agent() { # name
    tap_ui "Computer kbhost" 40 || return 1
    tap_ui 'kbhost.* agents?' 15 || true   # the machine entry connects it
    quiet 6
    # "Other agents" is folded at first.
    find_ui "$1" > /dev/null 2>&1 || tap_ui 'Other agents' 15 || true
    quiet 2
    tap_ui "$1" 30
}
if open_agent agent-a; then
    quiet 8
    shot a-open
    record connect PASS "agent-a open"
else
    shot connect-fail
    record connect FAIL "could not open agent-a (see connect-fail.png)"
    exit 1
fi
cols_now() { a logcat -d -s herdr-tap > "$EMU_OUT/herdr-tap.log" 2>&1; $ui cols "$EMU_OUT/herdr-tap.log"; }

# (a) recording controls at 46 and 98 columns
# Sets the pane's column count by display WIDTH (wm size, narrower than the default: a smaller
# framebuffer, so no memory cost). Display density is left alone: density 900 (tried in 33e28c8)
# made the renderer fail ("Texture with 'atlas' label is invalid") and stay black for the rest of
# the run, and a low density opens the tablet rail. The width is rescaled from the columns the
# renderer reports (herdr-tap layout lines); echoes nothing, sets COLS_NOW (no subshell).
COLS_NOW=?
set_cols() { # 46: cover-like, band 44..48
    local target=$1 w=${PPC_W:-760} c i
    for i in 1 2 3 4; do
        a shell wm size "${w}x2400"
        quiet 4
        c=$(cols_now) || c=
        if [[ "$c" =~ ^[0-9]+$ ]]; then
            if (( c >= target - 2 && c <= target + 2 )); then PPC_W=$w; COLS_NOW=$c; return 0; fi
            w=$(python3 -c "print(max(500, min(1080, round($w * $target / $c))))")
        fi
    done
    COLS_NOW=${c:-?}
    return 1
}
check_recording_controls() { # label
    local label=$1 cols before
    cols=$(cols_now || echo '?')
    before=$(partials)
    tap_ui 'Dictate; tap again to stop' 20 || { record "recording-$label" FAIL "no Talk control at $cols columns"; return; }
    # Connecting also shows cancel/send/type, so the controls prove nothing yet: wait until the fake
    # server has sent a partial (the session is LISTENING), then require the timer to tick.
    if ! wait_partial "$before" 25; then
        shot "recording-$label"
        record "recording-$label" FAIL "$cols columns: dictation never became active (no partial from the fake server; still connecting?)"
        tap_ui 'Stop and discard what was dictated' 10 || a shell input keyevent KEYCODE_BACK
        quiet 2
        return
    fi
    quiet 2
    shot "recording-$label-a"
    layout_now > "$EMU_OUT/recording-$label-layout.txt" 2> /dev/null || true
    # One dump, taken while recording, kept as this check's evidence under its own name: the controls
    # and the controls' row for the timer region both come from it, and nothing later can delete it.
    local udump="$EMU_OUT/recording-$label-ui.xml" have_dump=0 try
    for try in 1 2 3; do
        if dump; then cp "$EMU_OUT/ui.xml" "$udump"; have_dump=1; break; fi
        sleep 1
    done
    sleep 3
    shot "recording-$label"
    sleep 3
    shot "recording-$label-c"
    local moved ticking=0 state="" missing=""
    # App side: the renderer's own control ids. Recording has cancel, the timer (status), stop (talk), send and type.
    # The timer ("status") is dropped by the app's ladder when img and clear take the room (above ~50
    # columns), so it is required only on the narrower line.
    local needs="cancel talk send type" cols_n=${cols//[^0-9]/}
    [[ -n "$cols_n" ]] && (( cols_n <= 50 )) && needs="cancel status talk send type"
    # shellcheck disable=SC2086
    has_ids $needs || state=" [the app's layout lacks $needs: $(layout_now)]"
    # The timer's own region (from the layout hint) must change between the two screenshots.
    # The hint's rows are relative to the terminal surface; the controls' row on the device is read
    # from the accessibility dump (the Send target's centre), so no surface origin is guessed.
    if (( have_dump )); then
        # Two intervals of 3 s: a single sampling hiccup on a loaded guest must not decide it.
        local m1 m2
        m1=$($ui timer "$EMU_OUT/herdr-tap.log" "$EMU_OUT/recording-$label-a.png" "$EMU_OUT/recording-$label.png" "$udump" 2> /dev/null || echo 0)
        m2=$($ui timer "$EMU_OUT/herdr-tap.log" "$EMU_OUT/recording-$label.png" "$EMU_OUT/recording-$label-c.png" "$udump" 2> /dev/null || echo 0)
        moved=$(python3 -c "print(max(float('$m1'), float('$m2')))")
        if python3 -c "import sys; sys.exit(0 if float('$moved') > 0 else 1)"; then ticking=1; fi
        for need in 'Stop and discard what was dictated' 'Send, or press Enter' 'Type a message, or put the keyboard away'; do
            $ui find "$udump" "$need" > /dev/null || missing="$missing [$need]"
        done
    else
        missing=" [no UI dump while recording after 3 attempts]"
    fi
    if [[ -n "$missing$state" ]]; then
        record "recording-$label" FAIL "$cols columns, missing:$missing$state"
    elif [[ " $needs " != *" status "* ]]; then
        record "recording-$label" PASS "$cols columns: recording is active (partials flowing; layout has $needs); the timer is not on the line at this width, so it is not checked"
    elif (( ! ticking )); then
        record "recording-$label" FAIL "$cols columns: the timer's own region did not change in 3 s (changed: $moved); not recording"
    else
        record "recording-$label" PASS "$cols columns: recording is active (partials flowing, layout has cancel/status/stop/send/type, the timer's region changed $moved in 3 s)"
    fi
    # Cancel ends it.
    tap_ui 'Stop and discard what was dictated' 10 || a shell input keyevent KEYCODE_BACK
    quiet 2
}
# 98 columns cannot be reached on this 1080 px guest by density (a lower one opens the rail and takes
# pane width: 51 columns at density 120); the default density is the widest, so that is the "wide" case.
a shell wm density reset
quiet 4
WIDE_COLS=$(cols_now || echo 0)
if [[ "$WIDE_COLS" =~ ^[0-9]+$ ]] && (( WIDE_COLS >= 56 )); then
    record width-98 PASS "default width: $WIDE_COLS columns (about 100 is not reachable on a 1080 px display; the timer is judged only at 46 columns; see README)"
else
    record width-98 FAIL "the default density gave $WIDE_COLS columns (expected 56 or more)"
fi
check_recording_controls 98cols
if set_cols 46; then record width-46 PASS "$COLS_NOW columns (display ${PPC_W} px wide)"; else record width-46 FAIL "got $COLS_NOW columns"; fi
check_recording_controls 46cols
a shell wm size reset
quiet 4

# Which pane is on screen: the strip's active tab, "Window N, <name>, current".
pane_is() { dump && $ui find "$EMU_OUT/ui.xml" "Window [0-9]+, $1, current" > /dev/null; }
# Another terminal: its tab (retried), else through the overflow menu's Panes; asserts it is now on
# screen, so nothing later runs against the wrong pane.
switch_to() { # name
    local n
    pane_is "$1" && return 0
    for n in 1 2 3; do
        tap_ui "Window [0-9]+, $1[.,]" 8 || tap_ui "$1" 8 || true
        quiet 4
        pane_is "$1" && return 0
    done
    tap_ui 'Panes, hosts and terminal actions' 10 && tap_ui '^Panes$' 10 && { quiet 1; tap_ui "$1" 15; }
    quiet 4
    pane_is "$1"
}

# switch to B (A's grid is saved), then (b) the 'seed' + partial + 'z' case on B
quiet 4
if switch_to agent-b; then
    record switch-b PASS "agent-b is the active pane"
    B_OK=1
else
    record switch-b FAIL "agent-b did not become the active pane (switch-fail.png)"
    shot switch-fail
    B_OK=0
fi
shot b-open
FINAL_WORDS="fixture final words"
stop_and_send() {
    # Talk, wait until the session is active, press Send DURING recording: the app stops, waits for
    # the final transcript and sends the draft. The fake server's final is NOT the last partial
    # ("fixture final words" vs "fixture partial"), so only an app that waits for the final and sends
    # it passes; one that sends the partial early would put "fixture partial" in the agent.
    local before
    before=$(partials)
    tap_ui 'Dictate; tap again to stop' 20 || { record stop-and-send FAIL "no Talk control"; return; }
    if ! wait_partial "$before" 25; then
        record stop-and-send FAIL "dictation never became active (no partial from the fake server); Send was not exercised"
        tap_ui 'Stop and discard what was dictated' 10 || a shell input keyevent KEYCODE_BACK
        return
    fi
    has_ids cancel status talk send || { record stop-and-send FAIL "the app is not in the recording state: $(layout_now)"; return; }
    quiet 2
    shot stop-and-send-recording
    # Everything that arrives must arrive AFTER this tap: snapshot the agent and count the server's
    # finals right before it.
    local before_tap_finals
    before_tap_finals=$(count "sent final: $FINAL_WORDS" "$EMU_OUT/dictation.log")
    agent_screen agent-b > "$EMU_OUT/agent-b-before-send.txt" 2> /dev/null || : > "$EMU_OUT/agent-b-before-send.txt"
    # Tap Send from a dump taken just now, and keep what was tapped, so a miss can be told from an app
    # that ignores a correct tap: the dump, the coordinates, and the screen before and after.
    dump || { record stop-and-send FAIL "no UI dump before the Send tap"; return; }
    cp "$EMU_OUT/ui.xml" "$EMU_OUT/stop-and-send-ui.xml"
    local sendxy
    sendxy=$($ui find "$EMU_OUT/stop-and-send-ui.xml" 'Send, or press Enter') || { record stop-and-send FAIL "no Send control while recording"; return; }
    echo "send target tapped at $sendxy; bounds: $($ui bounds "$EMU_OUT/stop-and-send-ui.xml" 'Send, or press Enter' 2> /dev/null)" > "$EMU_OUT/stop-and-send-tap.txt"
    shot stop-and-send-before-tap
    local sx sy; read -r sx sy <<< "$sendxy"
    a shell input tap "$sx" "$sy"
    sleep 4
    shot stop-and-send-after-tap
    # If the app is still recording (cancel + timer in its layout, no new final), the tap did nothing.
    if has_ids cancel status && (( $(count "sent final: $FINAL_WORDS" "$EMU_OUT/dictation.log") <= before_tap_finals )); then
        echo "after the tap the layout still says: $(layout_now)" >> "$EMU_OUT/stop-and-send-tap.txt"
        record stop-and-send FAIL "the Send tap did not register: 4 s later the app is still recording and no final was requested (see stop-and-send-tap.txt, stop-and-send-ui.xml, stop-and-send-before/after-tap.png)"
        tap_ui 'Stop and discard what was dictated' 10 || a shell input keyevent KEYCODE_BACK
        return
    fi
    local end=$((SECONDS + 30)) got=0 screen="" added=""
    while (( SECONDS < end )); do
        screen=$(agent_screen agent-b) || screen=
        echo "$screen" > "$EMU_OUT/stop-and-send-screen.txt"
        added=$($ui newlines "$EMU_OUT/agent-b-before-send.txt" "$EMU_OUT/stop-and-send-screen.txt")
        # Exactly the final, as a line of its own (the prompt may precede it): not a longer or other text.
        if grep -Eq "^(> )?$FINAL_WORDS *$" <<< "$added"; then got=1; break; fi
        sleep 2
    done
    echo "$added" > "$EMU_OUT/stop-and-send-new-lines.txt"
    shot stop-and-send-after
    local now_finals
    now_finals=$(count "sent final: $FINAL_WORDS" "$EMU_OUT/dictation.log")
    if (( got )) && (( now_finals > before_tap_finals )) && ! grep -q 'fixture partial' <<< "$added"; then
        record stop-and-send PASS "Send during recording stopped it, took the final transcript and sent exactly '$FINAL_WORDS' (not the partial) to agent-b, after the Send tap"
    elif [[ "$(draft_cells)" == "${#FINAL_WORDS}" ]]; then
        record stop-and-send FAIL "the final arrived (server logged it, app logged 'desktop final') and is sitting in the DRAFT: Send during recording stopped it but did not send it (see stop-and-send-after.png, herdr-tap.log)"
    else
        record stop-and-send FAIL "expected new agent-b output '$FINAL_WORDS' from this run's final and no 'fixture partial' (see stop-and-send-new-lines.txt, dictation.log)"
    fi
}

cancel_z() {
    # type 'seed', hide the keyboard with the hide control
    tap_ui 'Type a message, or put the keyboard away' 20 || { record cancel-z FAIL "no composer"; return; }
    quiet 2
    a shell input text seed
    quiet 1
    tap_ui 'Type a message, or put the keyboard away' 10   # now says hide
    quiet 2
    agent_screen agent-b > "$EMU_OUT/agent-b-before-cancel.txt" 2> /dev/null || : > "$EMU_OUT/agent-b-before-cancel.txt"
    # dictate: the fake server says "fixture", then "fixture partial"
    local before
    before=$(partials)
    tap_ui 'Dictate; tap again to stop' 20 || { record cancel-z FAIL "no Talk control"; return; }
    if ! wait_partial "$before" 25; then
        shot cancel-z-dictating
        record cancel-z FAIL "the fake dictation server never sent the partial (harness connectivity, see dictation.log and logcat); Cancel was not exercised"
        tap_ui 'Stop and discard what was dictated' 10 || a shell input keyevent KEYCODE_BACK
        return
    fi
    # The CURRENT draft must hold "seed fixture partial" (4 + 1 + 15 = 20 characters; the layout's draft
    # span adds the caret's cell, so 21) before the IME is opened or anything is typed.
    if ! wait_draft_cells 21 20; then
        shot cancel-z-dictating
        record cancel-z FAIL "the draft does not hold 'seed fixture partial' (the app's layout says: $(layout_now)); Cancel was not exercised"
        tap_ui 'Stop and discard what was dictated' 10 || a shell input keyevent KEYCODE_BACK
        return
    fi
    shot cancel-z-dictating
    # keyboard up, cursor to just before "fixture" (15 characters back), type 'z'
    tap_ui 'Type a message, or put the keyboard away' 15
    wait_ime 25 || { record cancel-z FAIL "the keyboard did not come up within 25 s; Cancel was not exercised"; tap_ui 'Stop and discard what was dictated' 10 || a shell input keyevent KEYCODE_BACK; return; }
    quiet 1
    for _ in $(seq 15); do a shell input keyevent KEYCODE_DPAD_LEFT; done
    a shell input text z
    quiet 1
    shot cancel-z-before
    if ! wait_draft_at_least 22 10; then
        record cancel-z FAIL "after typing z the draft did not grow to at least 22 cells (21 characters + the caret) (the app's layout says: $(layout_now)); Cancel was not exercised"
        tap_ui 'Stop and discard what was dictated' 10 || a shell input keyevent KEYCODE_BACK
        return
    fi
    # Put the keyboard away first (Back hides it before anything else): its window can hide the
    # composer's controls from the accessibility dump, and Cancel must be reachable as a person would.
    a shell input keyevent KEYCODE_BACK
    quiet 3
    if ! tap_ui 'Stop and discard what was dictated' 20; then
        shot cancel-z-no-cancel
        dump > /dev/null 2>&1 || true
        { echo "Cancel not found; labelled nodes of a fresh dump:"; [[ -s "$EMU_OUT/ui.xml" ]] && $ui list "$EMU_OUT/ui.xml"; echo "layout: $(layout_now)"; } > "$EMU_OUT/cancel-z-no-cancel.txt" 2>&1
        record cancel-z FAIL "no Cancel control after hiding the keyboard (see cancel-z-no-cancel.txt/.png)"
        return
    fi
    quiet 2
    shot cancel-z-after
    # send the draft; the agent (cat) echoes it into its terminal, which the core can read back
    tap_ui 'Send, or press Enter' 15
    quiet 4
    local screen added
    screen=$(agent_screen agent-b)
    echo "$screen" > "$EMU_OUT/agent-b-screen.txt"
    # Every line that is NEW since before the dictation (a sequence diff: a new repeat of an old
    # line still counts), looking at what was added, not at the whole terminal.
    added=$($ui newlines "$EMU_OUT/agent-b-before-cancel.txt" "$EMU_OUT/agent-b-screen.txt")
    echo "$added" > "$EMU_OUT/cancel-z-new-lines.txt"
    if grep -Eq 'seed z *$' <<< "$added" && ! grep -qi 'fixture' <<< "$added"; then
        record cancel-z PASS "draft after Cancel was 'seed z': the typed z stayed, the dictated words went"
    else
        record cancel-z FAIL "expected a new line 'seed z' and no 'fixture' in what was added (see cancel-z-new-lines.txt, cancel-z-*.png)"
    fi
}
if (( B_OK )); then
    stop_and_send
    cancel_z
else
    record stop-and-send SKIP "agent-b was not the active pane"
    record cancel-z SKIP "agent-b was not the active pane"
fi
# Put the keyboard away only if it is still up: with it already hidden, Back opens the rail over
# the tab strip (and the offline step then taps the rail instead of the tabs).
if ime_shown; then a shell input keyevent KEYCODE_BACK; quiet 2; fi

# (c) offline: A's grid was saved when B was opened; cut the host, open A from the cache
stop_sshd
hc server stop > /dev/null 2>&1
quiet 8
shot offline-b
# Open A from the tab strip, as the passing run 5835 did (a cold relaunch with the core down shows
# Home with no agents, so it cannot enter a saved pane); the saved grid is drawn for the pane.
switch_to agent-a || record offline-open FAIL "no agent-a tab while offline"
quiet 6
shot offline-a-before-keyboard
base=$($ui blank "$EMU_OUT/offline-a-before-keyboard.png" 18 80)
if ! pane_is agent-a; then
    record offline-open FAIL "agent-a is not the active pane while offline"
elif python3 -c "import sys; sys.exit(0 if float('$base') < 0.9 else 1)"; then
    record offline-open PASS "a rendered saved grid: blank rows in the terminal band $base"
else
    record offline-open FAIL "no saved grid is drawn (blank rows $base): agent-a was probably not saved, so the checks below test a stand-in"
fi

keyboard_cycle() { # name how
    local name=$1 how=$2 y0 y1 y2 blank
    y0=$(wait_ui 'Type a message, or put the keyboard away' 10 | awk '{print $2}')
    tap_ui 'Type a message, or put the keyboard away' 10
    wait_ime 25 || { record "offline-$name" FAIL "the keyboard did not come up within 12 s"; return; }
    quiet 1
    y1=$(wait_ui 'Type a message, or put the keyboard away' 10 | awk '{print $2}')
    shot "offline-$name-up"
    case "$how" in
        hide) tap_ui 'Type a message, or put the keyboard away' 10 ;;
        back) a shell input keyevent KEYCODE_BACK ;;
        navkey) tap_ui '^(Back|Hide keyboard)$' 5 || { record "offline-$name" SKIP "no navigation-bar key (gesture navigation)"; a shell input keyevent KEYCODE_BACK; quiet 2; return; } ;;
    esac
    quiet 3
    y2=$(wait_ui 'Type a message, or put the keyboard away' 10 | awk '{print $2}')
    shot "offline-$name-down"
    blank=$($ui blank "$EMU_OUT/offline-$name-down.png" 18 80)
    local detail="composer target y: $y0 down, $y1 up, $y2 after; blank rows $blank (before $base)"
    if ime_shown; then
        record "offline-$name" FAIL "the keyboard is still up; $detail"
    elif [[ -z "$y0" || -z "$y2" ]] || (( y0 - y2 > 6 || y2 - y0 > 6 )); then
        record "offline-$name" FAIL "the composer did not return to its place; $detail"
    elif python3 -c "import sys; sys.exit(0 if float('$blank') <= float('$base') + 0.05 else 1)"; then
        record "offline-$name" PASS "$detail"
    else
        record "offline-$name" FAIL "a blank region appeared; $detail"
    fi
}
keyboard_cycle hide-control hide
keyboard_cycle back-key back
keyboard_cycle ime-nav-key navkey

if [[ -s "$EMU_OUT/anr.log" ]]; then
    record anr WARN "$(wc -l < "$EMU_OUT/anr.log") ANR dialog(s) were dismissed with Wait during the run (anr.log)"
fi
peak=$($ui mem 2> /dev/null)
record memory PASS "job cgroup at the end: $peak (samples in rss.log; the cap is 6144 MiB)"
shot final
a logcat -b all -d > "$EMU_OUT/logcat-test.log" 2>&1
echo "--- summary ---"
cat "$SUMMARY"
(( FAILS == 0 ))
