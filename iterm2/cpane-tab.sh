#!/usr/bin/env bash
# iTerm2 に CPane 用の新規タブを作る。
#   左      : 指定ディレクトリ(既定は現在のディレクトリ)で claude を起動
#   右上    : ブラウザペイン(プロファイル "CPane Browser" → http://localhost:8765/tasks 固定)
#   右下    : 左と同じディレクトリのターミナル
# 事前に iterm2/cpane-browser.dynamic-profile.json を
#   ~/Library/Application Support/iTerm2/DynamicProfiles/ へコピーしておくこと。
# 使い方: cpane-tab.sh [ディレクトリ]
#   ディレクトリを省略すると、入力を促す(何も入力せず Enter なら現在のディレクトリ)。
#   PATH の通ったディレクトリへシンボリックリンクを置けば、どこからでも呼べる。
#     ln -s "$(pwd)/iterm2/cpane-tab.sh" ~/.local/bin/cpane-tab
set -euo pipefail

if [ $# -ge 1 ]; then
    input="$1"
else
    read -r -p "作業ディレクトリ [${PWD}]: " input
    input="${input:-$PWD}"
fi
input="${input/#\~/$HOME}" # 先頭の ~ を展開する

if [ ! -d "$input" ]; then
    echo "ディレクトリが見つかりません: $input" >&2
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
