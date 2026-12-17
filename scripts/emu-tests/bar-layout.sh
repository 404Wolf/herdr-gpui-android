#!/usr/bin/env bash
# The bottom-right input while typing to an agent (PR-B): typing in the composer on a
# claude-labelled pane must keep the quick buttons (type, talk, send), never the shell's
# Ctrl/Esc bar, through what can briefly make the pane's kind unknown. Only a pane that really
# is proven a shell (no agent label, a shell in the foreground, on the pane the core attached)
# gets the Ctrl keys, and then the keyboard goes too.
#   lease-run --kind android --outputs <dir> -- scripts/emu-test.sh scripts/emu-tests/bar-layout.sh
# summary.tsv: one row per shot with what showed (quick buttons, Ctrl, keyboard); exit 1 if any
# check FAILed. Screenshots: typing, clear-relabel, offline, reconnected, label-gone,
# label-back, quit, shell-pane. Run it with the APK before and after the change.

fixtures() {
    # The "agent" is cat until it gets EOF, then a shell: its quit, as a real agent's.
    hc run --bg --label agent.kind=claude --name bar-agent -- sh -c 'printf "Bar agent\n\n> "; cat; exec sh -i' \
        > "$EMU_OUT/hc-agent.log" 2>&1 || return 1
    hc run --bg --name bar-shell -- sh -i > "$EMU_OUT/hc-shell.log" 2>&1
}
here=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
# shellcheck source=lib-host.sh
. "$here/lib-host.sh"

QUICK='Send, or press Enter'
TYPE='Type a message, or put the keyboard away'

open_agent() {
    launch
    if wait_ui 'Window [0-9]+, bar-agent, current' 8 > /dev/null; then quiet 4; return 0; fi
    tap_ui "Computer tbhost" 40 > /dev/null || return 1
    tap_ui 'tbhost.* agents?' 15 > /dev/null || true
    quiet 6
    find_ui 'bar-agent' > /dev/null 2>&1 || tap_ui 'Other agents' 15 > /dev/null || true
    quiet 2
    tap_ui 'bar-agent' 30 > /dev/null || return 1
    wait_ui 'Window [0-9]+, bar-agent, current' 20 > /dev/null || return 1
    quiet 4
}

# What the bottom shows now: "quick=yes|no ctrl=yes|no keyboard=yes|no".
seen() {
    local q=no c=no k=no
    dump > /dev/null 2>&1 || true
    [[ -s "$EMU_OUT/ui.xml" ]] && $ui find "$EMU_OUT/ui.xml" "$QUICK" > /dev/null 2>&1 && q=yes
    [[ -s "$EMU_OUT/ui.xml" ]] && $ui find "$EMU_OUT/ui.xml" '^Ctrl$' > /dev/null 2>&1 && c=yes
    ime_shown && k=yes
    echo "quick=$q ctrl=$c keyboard=$k"
}

# owns_draft MARK: the keyboard up is the composer's: MARK typed now grows the draft by its
# length in the app's own layout hint (the draft-cell probe; the editor itself is invisible
# to UIAutomator). The program's own keyboard would send it to the terminal instead.
owns_draft() {
    local before
    before=$(draft_cells)
    [[ "$before" =~ ^[0-9]+$ ]] || return 1
    a shell input text "$1"
    wait_draft_at_least $((before + ${#1})) 10
}

# look NAME WANT: a shot and the controls on screen, PASS when they are WANT; while typing, the
# draft must also still take what is typed.
look() {
    local got
    a shell cmd statusbar collapse > /dev/null 2>&1 || true
    shot "$1"
    got=$(seen)
    [[ -s "$EMU_OUT/ui.xml" ]] && $ui list "$EMU_OUT/ui.xml" > "$EMU_OUT/$1-controls.txt" 2>&1
    if [[ "$got" == "$TYPING" && "$2" == "$TYPING" ]] && ! owns_draft "zq${1//-/}"; then
        record "$1" FAIL "$got, but the draft did not get what was typed ($1.png)"
    elif [[ "$got" == "$2" ]]; then record "$1" PASS "$got ($1.png)"
    else record "$1" FAIL "$got, wanted $2 ($1.png)"; fi
}

# wait_log REGEX [seconds=40]: the app logged REGEX since the last `a logcat -c`.
wait_log() {
    local end=$((SECONDS + ${2:-40}))
    while (( SECONDS < end )); do
        a logcat -d -s herdr-reconnect:I herdr-switch:W 2> /dev/null | grep -Eq "$1" && return 0
        quiet 1
    done
    return 1
}

# Typing into the agent's composer with a few words in the draft, whatever the screen was: a
# keyboard is the composer's only if the draft takes what is typed.
typing() {
    if ime_shown && { [[ "$(seen)" != "quick=yes ctrl=no keyboard=yes" ]] || ! owns_draft zqtyping; }; then
        # A keyboard left up without the composer's buttons: put it away first.
        a shell input keyevent KEYCODE_BACK
        quiet 2
    fi
    if ! ime_shown; then
        tap_ui "$TYPE" 20 > /dev/null || return 1
        wait_ime 25 || return 1
        a shell input text "hello"
        quiet 2
    fi
}

TYPING='quick=yes ctrl=no keyboard=yes'

open_agent || { shot open-fail; record open FAIL "could not open bar-agent (open-fail.png)"; exit 1; }
record open PASS "bar-agent open"

# 1. Typing to the agent.
typing || record typing-start FAIL "the composer did not open"
look typing "$TYPING"

# 2. Claude's /clear as its hooks do it: SessionEnd (reason clear) keeps the labels, SessionStart
# sets them again with a new session.
hc label bar-agent agent.kind=claude agent.session=11111111-2222-3333-4444-555555555555 \
    > /dev/null 2>&1 || record clear-relabel FAIL "hc label"
quiet 6
look clear-relabel "$TYPING"

# 3. The connection drops and comes back while typing: the link is seen down (the badge says
# offline), then the pane attaches again (its first paint is logged).
typing || record typing-start FAIL "the composer did not open again"
a logcat -c
a shell cmd connectivity airplane-mode enable > /dev/null 2>&1
wait_ui 'Offline\.' 40 > /dev/null || record offline FAIL "the link never showed offline"
look offline "$TYPING"
a shell cmd connectivity airplane-mode disable > /dev/null 2>&1
wait_log 'live: first paint of' 60 || record reconnected FAIL "no new attach was logged"
quiet 3
look reconnected "$TYPING"

# 4. The label goes and comes back while the agent still runs (a quit and restart, or a row
# listed before SessionStart): no proof of a shell, so typing goes on.
typing || record typing-start FAIL "the composer did not open again"
hc label bar-agent agent.kind= agent.session= > /dev/null 2>&1 || record label-gone FAIL "hc label"
quiet 6
look label-gone "$TYPING"
hc label bar-agent agent.kind=claude > /dev/null 2>&1 || record label-back FAIL "hc label"
quiet 6
look label-back "$TYPING"

# 5. The agent quits for good: its hook clears the label and a shell is in the foreground. The
# pane is proven a shell: the keyboard goes and the shell's keys come.
typing || record typing-start FAIL "the composer did not open again"
hc keys bar-agent ctrl+d > /dev/null 2>&1 || record quit FAIL "hc keys"
hc label bar-agent agent.kind= agent.session= > /dev/null 2>&1 || record quit FAIL "hc label"
quiet 8
look quit 'quick=no ctrl=yes keyboard=no'

# 6. While typing to an agent, the plain shell's tab: once the core attaches it, its keys and
# no keyboard left up.
hc label bar-agent agent.kind=claude > /dev/null 2>&1
quiet 6
typing || record typing-start FAIL "the composer did not open again"
a logcat -c
tap_ui 'Window [0-9]+, bar-shell[.,]' 15 > /dev/null || record shell-pane FAIL "no bar-shell tab"
wait_log 'pane .* shown .* after the tap' 20 || record shell-pane FAIL "the core never attached bar-shell"
quiet 3
look shell-pane 'quick=no ctrl=yes keyboard=no'

a logcat -b all -d > "$EMU_OUT/logcat-test.log" 2>&1
echo "--- summary ---"
cat "$SUMMARY"
(( FAILS == 0 ))
