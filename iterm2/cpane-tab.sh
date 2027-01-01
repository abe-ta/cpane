#!/usr/bin/env bash
# Create a new iTerm2 tab for cpane.
#   Left         : run claude in the given directory (default: the current directory)
#   Top right    : browser pane (profile "CPane Browser", fixed to http://localhost:8765/tasks)
#   Bottom right : a terminal in the same directory as the left pane
# Before running, copy iterm2/cpane-browser.dynamic-profile.json to
#   ~/Library/Application Support/iTerm2/DynamicProfiles/
# Usage: cpane-tab.sh [directory]
#   Without a directory, it prompts for one (press Enter to use the current directory).
#   Symlink it into a directory on your PATH to call it from anywhere.
#     ln -s "$(pwd)/iterm2/cpane-tab.sh" ~/.local/bin/cpane-tab
set -euo pipefail

if [ $# -ge 1 ]; then
    input="$1"
else
    read -r -p "Working directory [${PWD}]: " input
    input="${input:-$PWD}"
fi
input="${input/#\~/$HOME}" # expand a leading ~

if [ ! -d "$input" ]; then
    echo "Directory not found: $input" >&2
    exit 1
fi
dir="$(cd "$input" && pwd)"

osascript - "$dir" <<'APPLESCRIPT'
on run argv
    set workDir to item 1 of argv
    set cdCmd to "cd " & quoted form of workDir
    tell application "iTerm2"
        activate
        if (count of windows) = 0 then
            create window with default profile
        end if
        tell current window
            set newTab to (create tab with default profile)
            tell current session of newTab
                write text cdCmd & " && claude"
                set browserPane to (split vertically with profile "CPane Browser")
            end tell
            tell browserPane
                set terminalPane to (split horizontally with default profile)
            end tell
            tell terminalPane
                write text cdCmd
            end tell
        end tell
    end tell
end run
APPLESCRIPT
