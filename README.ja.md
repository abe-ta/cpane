# cpane

[English](README.md) | 日本語

> 英語版([README.md](README.md))が正です。内容がずれていたら、英語版を優先してください。

Claude Code の作業状況(目的・進捗サマリ・TODO・作業メモ)を、ローカルの Web ダッシュボードにリアルタイム表示するツールです。iTerm2 の右ペイン(縦長)に常駐させて、Claude Code が今何をしているかを目で追えます。常駐しても Mac の負荷はごく小さいです。

開発する人向けの情報(ビルド、構成、設計上の注意)は [DEVELOPMENT.md](DEVELOPMENT.md) にあります。

## はじめかた

### 1. 起動する

```bash
docker run -d --name cpane --restart unless-stopped \
  -p 127.0.0.1:8765:8765 -e CPANE_DATA_DIR=/data -v cpane-data:/data \
  ghcr.io/abe-ta/cpane:latest
```

ブラウザで <http://localhost:8765/tasks> を開くと、タスク一覧が出ます。

- タスクのデータは、ボリューム `cpane-data` に残ります。コンテナを作り直しても消えません。
- ポートを変えるときは、`-p 127.0.0.1:<ポート>:8765` にします。
- 止める: `docker stop cpane` / 削除する: `docker rm -f cpane`
- ソースからビルドして使う方法は、[DEVELOPMENT.md](DEVELOPMENT.md) を見てください。

### 2. Claude Code とつなぐ

Claude Code に、次のコマンドで MCP サーバーを登録します。ユーザー設定に入るので、どのディレクトリで Claude Code を起動しても使えます。

```bash
claude mcp add --scope user --transport http cpane http://localhost:8765/mcp
```

設定ファイルに直接書く場合は、次の内容です。

```json
{"mcpServers": {"cpane": {"type": "http", "url": "http://localhost:8765/mcp"}}}
```

つながると、Claude Code が次のツールでダッシュボードを更新できます。

| ツール | 内容 |
|---|---|
| `update_dashboard` | `title` / `purpose` / `summary` / `todos` / `memories` を更新する(省略した項目は今のまま)。結果に、そのタスクの画面の `url` を含む |
| `add_todo` | TODO を追加する |
| `set_todo_status` | TODO の状態(`pending` / `done` / `cancelled`)を変える。`index`(1 始まり)か `match`(本文の一部)で指定する |
| `add_memory` | 作業メモを追加する |
| `save_template` | タスクテンプレートを登録・更新する(`name`, `description`, `todos`)。同じ名前があれば置き換える |
| `list_templates` / `get_template` | テンプレートの一覧 / 1 件を読む |
| `delete_template` | テンプレートを削除する(使ったタスクは変わらない) |
| `apply_template` | テンプレートの TODO を、タスクの末尾にすべて未了(`pending`)で追加する。先にタスクの `title` が必要 |
| `rename_task` | タスク ID を変更する(`task`, `new_task`)。新しい ID が既にあればエラー。結果に新しい `url` を含む |
| `list_tasks` | タスクを新しい順に返す。既定は未完了のみ。`include_done` と `prefix` で絞り込む |
| `get_task` | タスクの全状態を読む(続きから作業するとき用)。結果に `url` を含む |

`list_tasks` 以外は、`task`(タスク ID)が必須です。

### 3. 使い方を Claude Code に伝える(おすすめ)

新規タスクでは最初に `title` と `purpose` を設定する、作業が終わるたびに TODO を更新する、といった運用を `CLAUDE.md` に書いておくと、Claude Code が自動でダッシュボードを更新してくれます。

### 4. (任意)`/cpane` スキルを登録する

ダッシュボードの反映漏れを、会話の内容に合わせて直すスキルです。`/cpane` で呼べます。スキルの中身は [.agents/skills/cpane/SKILL.md](.agents/skills/cpane/SKILL.md) で読めます。

```bash
mkdir -p ~/.claude/skills/cpane && curl -fsSL \
  https://raw.githubusercontent.com/abe-ta/cpane/main/.agents/skills/cpane/SKILL.md \
  -o ~/.claude/skills/cpane/SKILL.md
```

## 画面

| URL | 内容 |
|---|---|
| `/tasks` | タスク一覧。「稼働中」と「完了」(折りたたみ)に分け、更新が新しい順に並ぶ。1 行目にタイトル(濃い字)とタスク ID(薄い字)、2 行目に purpose の冒頭 1 行、その下に TODO の進捗と最終更新の相対時間。行をクリックすると詳細へ移る |
| `/templates` | タスクテンプレートの一覧と中身(閲覧のみ)。タスク一覧のヘッダーからも行ける |
| `/tasks/{id}` | タスク詳細。ヘッダーにタイトル、タスク ID、最終更新の時刻、「← タスク一覧」のリンク。その下に Purpose(未設定なら非表示) / Mission Summary / Mission Status(TODO と進捗バー) / Active Workspace Memory の 4 段のカード |

どちらの画面も、更新は自動で反映されます。サーバーとの接続が切れると画面が薄くなり、つながり直すと戻ります。

## タスクと TODO

- 作業は「タスク」ごとに管理します。タスク ID は、`<作業ディレクトリ名>-<タスク名>` の形にします。
- 1 つのタスクは、次の項目を持ちます。
  - `title`: タスクタイトル(必須。タイトルのないタスクは更新できません)
  - `purpose`: 目的・経緯・ゴール(ほぼ変わりません)
  - `summary`: 進捗サマリ(今どこまで進んでいるか)
  - `todos`: TODO の一覧(本文 `todo` と状態 `status`)
  - `memories`: 前提や留意事項のメモ
- TODO の `status` は、`pending`(未了)/ `done`(完了)/ `cancelled`(取消)です。省略すると `pending` になります。
- 進捗は、`完了 / (全件 - 取消)` です。取消した TODO は数えません。
- タスクは、未了の TODO が 0 件で、完了が 1 件以上あれば完了です(全件取消のタスクは完了になりません)。TODO を足すと、未完了に戻ります。
- 一度でも更新されたタスクだけが、一覧に出ます。画面を開いただけでは作られません。

## タスクテンプレート

どのタスクにも共通する TODO(セルフレビュー、PR 作成、検証など)を、テンプレートとして登録しておけます。

- テンプレートは、名前・説明・TODO の本文のリストです。タスクの種類ごとに、好きな数だけ登録できます。
- 登録・更新・削除は、Claude Code に頼みます(`save_template` / `delete_template`)。例:「チケット開発用のテンプレートとして、セルフレビュー、PR 作成、PR レビュー、…を登録して」
- タスクに使うときは `apply_template` です。TODO が、タスクの末尾に追加されます。その作業に当てはまらない項目は、`cancelled` にすると、進捗に数えません。
- `/templates` で、登録済みのテンプレートの中身を見られます(閲覧のみ)。

## データの保存

- タスクは、更新のたびに、タスクごとに 1 ファイル(JSON)で保存されます。テンプレートも、テンプレートごとに 1 ファイルで、同じボリュームに保存されます。コンテナを止めても、作り直しても残ります(Docker のボリューム `cpane-data`)。
- 不要になったタスクは、ボリューム内のファイルを手で削除してください。自動では消えません。

## HTTP API(スクリプトから使う場合)

| メソッドとパス | 内容 |
|---|---|
| `GET /api/tasks` | タスク一覧(JSON) |
| `POST /api/tasks/{id}` | `title` / `purpose` / `summary` / `todos` / `memories` を JSON で送って更新する(省略した項目は今のまま。更新後の状態に `title` が必要) |
| `GET /api/tasks/events` | タスク一覧の SSE |
| `GET /api/templates` / `GET /api/templates/{name}` | テンプレートの一覧 / 1 件 |
| `PUT /api/templates/{name}` | テンプレートを登録・更新する(`{"description": "...", "todos": ["..."]}`) |
| `DELETE /api/templates/{name}` | テンプレートを削除する |
| `GET /api/tasks/{id}/events` | タスク 1 件の SSE |

`todos` の項目は、`{"todo": "本文", "status": "pending"}` の形です。

## iTerm2 のタブ(任意)

左に Claude Code、右上にダッシュボード(ブラウザペイン)、右下にターミナルを並べた新規タブを作れます。iTerm2 3.7 以降の「Browser」プロファイルを使います。

1. `iterm2/cpane-browser.dynamic-profile.json` を `~/Library/Application Support/iTerm2/DynamicProfiles/` へコピーします。プロファイル `CPane Browser` ができ、`http://localhost:8765/tasks` を固定で開きます。
2. `iterm2/cpane-tab.sh [ディレクトリ]` を実行します。そのディレクトリで、左のペインに `claude` を起動し、右下のターミナルも同じディレクトリで開きます。ディレクトリを省略すると、入力を促します(何も入力せず Enter なら、今のディレクトリ)。
3. どこからでも呼べるようにするには、PATH の通ったディレクトリにシンボリックリンクを置きます。例: `ln -s "$(pwd)/iterm2/cpane-tab.sh" ~/.local/bin/cpane-tab`

ペインの幅は、作成後に手でドラッグして調整してください。

## 注意

- このサーバーは、自分の Mac からの利用だけを想定しています。`Origin` が localhost 系でない MCP リクエストは拒否します。

## ライセンス

MIT です。[LICENSE](LICENSE) を見てください。
