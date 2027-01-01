# 開発者向けメモ

このツールを開発・改造する人向けの情報です。使い方は [README.md](README.md) を見てください。設計の背景と注意点は [CLAUDE.md](CLAUDE.md)(Claude Code 向けのプロジェクト説明)にもあります。

## 技術スタック

- Java 21 + Helidon SE 4.1(Virtual Threads)、Maven、GraalVM Native Image
- JSON は Jakarta JSON-P のみ。リフレクションを使わない(native image に追加設定を要らなくするため)
- フロントは、サーバーのコードに埋め込んだ単一 HTML(Tailwind CDN + 素の JavaScript)。ビルド工程なし
- パッケージは `com.abeta.cpane`

## 構成

一つのサーバープロセスに、画面配信・更新 API・MCP を同居させている。

| ファイル | 役割 |
|---|---|
| `CPane.java` | ルーティング、状態の保持と配信(`publish()`)、SSE、画面の HTML |
| `McpEndpoint.java` | `POST /mcp`(Streamable HTTP の MCP。JSON 応答のみ) |
| `StateStore.java` | タスクごとの JSON ファイルの読み書き |
| `TemplateStore.java` | タスクテンプレートの検証と、JSON ファイルの読み書き |

### 状態と永続化

- 状態の正はサーバーが持つ。更新は、HTTP API からでも MCP からでも、同じ `publish()` を通して保存と配信を行う。
- 環境変数 `CPANE_DATA_DIR` のディレクトリに、`<タスク ID を URL エンコードした名前>.json` で保存する。一時ファイル経由で書き換える。読み込みは、そのタスクに初めてアクセスしたとき。未設定ならメモリのみ。
- テンプレートは、`<CPANE_DATA_DIR>/templates/<名前を URL エンコードした名前>.json` に 1 件 1 ファイルで保存する(`{name, description, todos: [本文], updatedAt}`)。`CPANE_DATA_DIR` 未設定ならメモリのみ。タスクの一覧は `.json` のファイルだけを見るので、`templates/` ディレクトリは混ざらない。
- 旧形式(`todos[].done`)のファイルは、読み込み時に `status` へ変換する。API は旧形式を受け付けない。

### SSE

- 接続ごとに「最新 1 件だけ保持するキュー」を持ち、sink へ書き込むのは、その接続のハンドラのスレッドだけ。遅いクライアントがいても詰まらない。
- 15 秒ごとのハートビート(名前付きイベント)で切断を検出する。
- `rename_task` では、旧 ID の接続に終了の合図を渡して閉じる。

## ビルドと実行

`./build.sh` のコマンド:

| コマンド | 内容 |
|---|---|
| `jar` | Maven で JAR をビルドする(`target/cpane.jar`) |
| `run-jar` | JAR を起動する |
| `native` | GraalVM でネイティブバイナリをビルドする(ローカルが GraalVM でなければ Docker へ切り替え) |
| `run-native` | ローカルビルドしたネイティブバイナリを起動する |
| `docker-jvm` | JVM 版の Docker イメージをビルドする |
| `docker-native` | GraalVM Native の Docker イメージをビルドする(`-O2`) |
| `up` / `stop` / `down` | docker compose で起動 / 停止 / 削除する |
| `test-push <タスク ID>` | 起動中のダッシュボードに、テスト用データを送る |

### ソースからビルドして起動する

公開イメージ(README を参照)を使わず、手元のソースからビルドして起動するときは、docker compose を使う。

```bash
./build.sh up      # ビルドして起動する(ポートは PORT、既定 8765)
./build.sh stop    # 停止する(データは残る)
./build.sh down    # コンテナを削除する(データは残る)
```

- README の `docker run` と、コンテナ名(`cpane`)・ポートがぶつかる。併用せず、先に片方を止める。
- compose も、README の `docker run` と同じボリューム `cpane-data` を使う(`docker-compose.yml` では external にしていて、`./build.sh up` が無ければ作る。`down` でも消えない)。

### native image のビルド設定

- 最適化レベルはビルド引数 `NATIVE_OPT`。compose の既定は開発用の `-Ob`(ビルドが速い)で、`docker-native` と `pom.xml` の既定は `-O2`。リリース相当で起動するなら `NATIVE_OPT=-O2 ./build.sh up`。常駐時のメモリは、`-Ob` と `-O2` でほぼ同じ(約 75MB)だった。
- `Dockerfile.native` は `~/.m2` をキャッシュマウントしていて、依存のダウンロードは初回だけ。
- native-image の実行は、Helidon の親 POM のプロファイル `native-image` にある `build-native-image` の 1 回だけ。`pom.xml` で自前の execution を足すと 2 回ビルドされるので、足さない。
- 新しい依存を足すときは、native image で追加設定(reflect-config など)が要らないかを確認する。

## リリース(Docker イメージの公開)

`ghcr.io/abe-ta/cpane` に、GitHub Actions(`.github/workflows/docker-publish.yml`)が push する。

- `v*` タグを push すると、`Dockerfile.native` を `-O2` で、amd64(`ubuntu-24.04`)と arm64(`ubuntu-24.04-arm`)のネイティブランナーでビルドし、マルチアーキテクチャのマニフェストにまとめる。タグは、`v1.2.3` なら `1.2.3` / `1.2` / `latest`。`v1.2.3-rc.1` のようなプレリリースは `1.2.3-rc.1` だけで、`1.2` と `latest` は付かない(検証用)。
- native-image は QEMU 上だと極端に遅いので、arm64 もネイティブのランナーでビルドしている。
- `workflow_dispatch`(手動実行)では、ブランチ名のタグで push する(`latest` は付かない)。
- 初回 push のあと、GitHub のパッケージ設定(Packages → cpane → Package settings → Change visibility)で **Public** にする。リポジトリが private のままでも、パッケージだけ public にできる。これをしないと、認証なしの `docker pull` は 404 になる。
- private リポジトリで arm64 のランナーを使うと、課金対象になる場合がある(public リポジトリは無料)。

```bash
git tag v1.0.0-rc.1 && git push origin v1.0.0-rc.1   # 検証用。正式版は v1.0.0
```

## 設計上の注意

- Helidon 4.1.x の SSE は、公式ドキュメントに「長時間接続を保持する書き方」の記述がない。ハンドラを閉じずに保持する今の実装は、実機で挙動を確認して決めたもの。Helidon を更新するときは、`/sse` 相当(`/api/tasks/.../events`)の動きを再確認する。
- Helidon 4.1.6 では、コメントだけの SSE イベントは書き込みに失敗する。ハートビートは名前付きイベントにしている。
- `/mcp` は、`Origin` が localhost 系でないリクエストを拒否する。ネットワークの公開範囲を変えるとき(Docker のポート公開など)は、この前提を見直す。
- HTML の中の JavaScript は、Java のテキストブロックに入っている。`\n` のようなエスケープは、`\\n` と書く。
