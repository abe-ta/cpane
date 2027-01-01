# cpane

## 目的

Claude Code での開発セッション中の「ミッションサマリー」「TODO の進捗」「作業用メモ(留意事項・前提条件)」を、ローカルの Web ダッシュボードにリアルタイムで表示する。iTerm2 の右ペイン(縦長・幅 20〜30%)に常時表示して、AI の現在進行形の作業状況を目で追えるようにするのが狙い。

- 既存の MCP の多くは「AI に情報を入力する」用途。これは逆に「AI の進捗を外部画面へ出力する」用途に特化した、軽量なツール。
- 開発中に常駐させても Mac のリソースをほとんど使わないこと(極小フットプリント、即時起動)が最優先の非機能要件。

## 技術スタック

- **Java 21 + Helidon SE 4.x**。Virtual Threads ネイティブのため、SSE の長寿命接続を省メモリで多数扱える。
- **GraalVM Native Image** で単一バイナリ化できることを前提にする(目標は起動 数十 ms、メモリ 20〜30MB 程度)。
- **リフレクションを使わない。** JSON は Jakarta JSON-P(`jakarta.json`)に統一し、Jackson などは入れない。`reflect-config.json` を要らなくして、ネイティブビルドを素直に通すため。新しい依存を足すときも、native image で追加設定が要らないかを確認する。
- ビルドは Maven。ネイティブビルドは Docker 内(マルチステージ)でも行える。最適化レベルはビルド引数 `NATIVE_OPT`(compose の既定は開発用の `-Ob`、`docker-native` と `pom.xml` の既定は `-O2`)。`Dockerfile.native` は `~/.m2` をキャッシュマウントする。native-image の実行は、Helidon の親 POM の `build-native-image` の 1 回だけにしている(自前で execution を足すと 2 回ビルドされる)。
- フロントエンドは、サーバーのコードに埋め込んだ単一の HTML(Tailwind CSS CDN + 素の JavaScript)。ビルド工程は持たない。
- パッケージは `com.abeta.cpane`(Maven Group ID: `com.abeta`)。デフォルトポートは `8765`(環境変数 `PORT` で変更できる)。

## アーキテクチャ

一つのサーバープロセスに、画面配信・更新 API・MCP を同居させている。

- **状態の正はサーバーが持つ。** 状態は「タスク」ごとに分ける。タスク ID は `<ディレクトリ名>-<タスク名>` の形で、画面は `/tasks/{id}`、API は `/api/tasks/{id}` のようにパスで指定する(クエリパラメータは使わない)。更新は、HTTP API からでも MCP からでも、同じ `publish()` を通して保存と配信を行う。
- **永続化:** 環境変数 `CPANE_DATA_DIR` で指定したディレクトリに、タスクごとに 1 ファイル(`<タスク ID を URL エンコードした名前>.json`)で保存する。更新のたびに、一時ファイル経由で書き換える。読み込みは、そのタスクに初めてアクセスしたときに行う。未設定なら、永続化なしのメモリのみで動く。Docker では名前付きボリューム `cpane-data` を `/data` にマウントしている。不要なタスクは、ファイルを手で削除する。保存形式は、依存を増やさないため、JSON ファイルにしている(SQLite は使っていない)。
- **タスクの存在と完了:** 一度でも更新されたタスクだけが「存在する」(画面で開いただけでは作られない)。TODO の状態 `status` は `pending` / `done` / `cancelled`(旧形式の `done: true/false` は、保存ファイルの読み込み時だけ変換し、API では受け付けない)。進捗は `完了 / (全件 - 取消)`。タスクの完了は保存せず、未了が 0 件で完了が 1 件以上かどうかで導出する(全件取消は完了にしない。TODO が増えれば、自動で未完了に戻る)。更新時刻 `updatedAt` は、更新のたびに保存される。
- **テンプレート:** `CPANE_DATA_DIR/templates/` に 1 件 1 ファイルで保存する(`TemplateStore`)。HTTP は `GET /api/templates`、`GET|PUT|DELETE /api/templates/{name}`。画面は `/templates`(閲覧のみ)。
- **更新 API:** `POST /api/tasks/{id}` に `title` / `purpose` / `summary` / `todos` / `memories` を JSON で送る(省略した項目は現状のまま)。`title`(タスクタイトル)は必須で、更新後の状態にタイトルがなければ 400 になる(MCP の書き込みツールも同じ)。
- **MCP:** `POST /mcp` で、Streamable HTTP の MCP(JSON 応答のみ)を提供する。Claude Code は HTTP の MCP として接続する(ユーザー設定: `claude mcp add --scope user --transport http cpane http://localhost:8765/mcp`。プロジェクトの `.mcp.json` は置かない)。`purpose`(目的・経緯・ゴール。ほぼ変わらない)と `summary`(進捗サマリ)は別の項目。ツールは `update_dashboard` / `save_template` / `list_templates` / `get_template` / `delete_template`(タスクテンプレートの登録・閲覧・削除。テンプレートは名前・説明・todos の本文のリストで、memories は持たない) / `apply_template`(テンプレートの TODO をタスクの末尾に pending で追加。タイトルが先に必要) / `rename_task`(タスク ID の変更。旧 ID の SSE 接続は閉じる) / `add_todo` / `set_todo_status` / `add_memory` / `get_task` で、これらは `task`(タスク ID)を必須の引数に取る。TODO の本文は、`add_todo` の引数でも `todos` 配列の項目でも、`todo` というキー名で統一している(`task` はタスク ID に使うため)。`list_tasks` は `task` を取らず、過去のタスクを新しい順に返す(既定は未完了のみ。`include_done` と `prefix` で絞り込める)。`get_task` は、継続するタスクの全状態を読むためのもの。`update_dashboard` と `get_task` の結果には、そのタスクの画面の URL(`url`)が入る。URL は、リクエストの `Host` ヘッダーから組み立て、タスク ID はパーセントエンコードする(日本語やスペースも、そのまま開ける)。別プロセスの stdio MCP サーバーは作らない(同居を選んだ)。
- **配信:** `GET /api/tasks/{id}/events` で、ブラウザへ最新状態を SSE で流す(タスク一覧は `GET /api/tasks/events`。一覧は、どれかのタスクが更新されるたびに全体を再送する)。接続ごとに「最新 1 件だけ保持するキュー」を持ち、sink へ書き込むのは、その接続のハンドラのスレッドだけにする。クライアントの切断は、15 秒ごとのハートビート(名前付きイベント)で検出する。
- **画面:** `/` は `/tasks` へリダイレクトする。`/tasks` はタスク一覧(稼働中 / 完了の 2 セクション)、`/tasks/{id}` はタスク詳細で、ダークモードの縦長 4 段カード(Purpose / Mission Summary / Mission Status / Active Workspace Memory)を表示する。Purpose は未設定なら隠す。一覧の 1 行目はタイトル(濃い字)とタスク ID(薄い字)、2 行目は purpose の冒頭 1 行。

## 注意しておくこと

- Helidon 4.1.x の SSE は、公式ドキュメントに「長時間接続を保持する書き方」の記述がない。ハンドラを閉じずに保持する今の実装は、実機で挙動を確認して決めたもの。Helidon を更新するときは、`/sse` の動きを再確認する。
- Helidon 4.1.6 では、コメントだけの SSE イベントは書き込みに失敗する。ハートビートは名前付きイベントにしている。
- `/mcp` は、`Origin` が localhost 系でないリクエストを拒否する。ネットワークの公開範囲を変えるとき(Docker のポート公開など)は、この前提を見直す。
