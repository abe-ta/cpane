#!/usr/bin/env bash
set -euo pipefail

APP_NAME="cpane"
PORT="${PORT:-8765}"

usage() {
    cat <<EOHELP
Usage: ./build.sh [command]

Commands:
  jar            Maven で通常の JAR をビルドします (target/${APP_NAME}.jar)
  native         GraalVM でネイティブバイナリをビルド (ローカル未対応時は Docker へ自動フォールバック)
  run-jar        JAR を起動します
  run-native     ローカルビルドしたネイティブバイナリを起動します
  docker-jvm     JVM 版の軽量 Docker イメージをビルドします
  docker-native  マルチステージで GraalVM Native Docker イメージをビルドします
  up             docker compose でバックグラウンド起動します
  stop           コンテナを停止します (コンテナは残る。保存データも残る)
  down           コンテナとネットワークを削除します (保存データのボリュームは残る)
  test-push      起動中のダッシュボードにテスト用データを送信します (引数: タスク ID)
EOHELP
}

cmd="${1:-help}"

case "$cmd" in
    jar)
        echo "🔨 Building JAR with Maven..."
        mvn clean package -DskipTests
        echo "✅ Built: target/${APP_NAME}.jar"
        ;;
    native)
        echo "⚡ Building GraalVM Native Executable..."
        # 現在の JDK (JAVA_HOME) が実際に GraalVM かつビルドが成功するか検証
        if java -version 2>&1 | grep -qi "GraalVM" && mvn clean package -Pnative-image -DskipTests; then
            echo "✅ Built native binary on host: ./target/${APP_NAME}"
        else
            echo "⚠️  Current JAVA_HOME is not a GraalVM distribution or host build failed."
            echo "🐳 Falling back to Docker multi-stage build (Dockerfile.native)..."
            docker build -f Dockerfile.native -t "${APP_NAME}:native" .
            echo "✅ Built Docker native image: ${APP_NAME}:native"
            echo "👉 Run with: ./build.sh up  or  docker run -d -p ${PORT}:${PORT} ${APP_NAME}:native"
        fi
        ;;
    run-jar)
        PORT="$PORT" java -Xmx64m -jar "target/${APP_NAME}.jar"
        ;;
    run-native)
        if [ -f "./target/${APP_NAME}" ]; then
            PORT="$PORT" "./target/${APP_NAME}"
        else
            echo "⚠️ Local native binary not found. Running Docker native image..."
            docker run --rm -p "${PORT}:${PORT}" "${APP_NAME}:native"
        fi
        ;;
    docker-jvm)
        echo "🐳 Building JVM Docker Image..."
        docker build -f Dockerfile.jvm -t "${APP_NAME}:jvm" .
        echo "✅ Built image: ${APP_NAME}:jvm"
        ;;
    docker-native)
        echo "🐳 Building GraalVM Native Docker Image..."
        docker build -f Dockerfile.native -t "${APP_NAME}:native" .
        echo "✅ Built image: ${APP_NAME}:native"
        ;;
    up)
        # docker-compose.yml では external なので、先に作っておく(既にあれば何もしない)
        docker volume inspect cpane-data >/dev/null 2>&1 || docker volume create cpane-data >/dev/null
        docker compose up -d --build
        echo "🚀 Dashboard is running at http://localhost:${PORT}"
        ;;
    stop)
        docker compose stop
        echo "🛑 Dashboard stopped (container and saved data are kept). Start again with: ./build.sh up"
        ;;
    down)
        # -v は付けない: 名前付きボリューム (cpane-data) の保存データを消さないため
        docker compose down
        echo "🧹 Container and network removed (saved data volume 'cpane-data' is kept)."
        ;;
    test-push)
        TASK="${2:-test-task}"
        echo "📡 Pushing sample mission data to task '${TASK}'..."
        curl -s -X POST "http://localhost:${PORT}/api/tasks/${TASK}" \
             -H "Content-Type: application/json" \
             -d '{
               "title": "サンプルタスク",
               "purpose": "ダッシュボードの表示を確かめるための、サンプルのデータ",
               "summary": "サンプルのタスクです。目的・進捗サマリ・TODO・メモが、画面にどう出るかを確認できます",
               "todos": [
                 {"todo": "完了した TODO の例", "status": "done"},
                 {"todo": "取り消した TODO の例", "status": "cancelled"},
                 {"todo": "未了の TODO の例", "status": "pending"}
               ],
               "memories": [
                 "前提や留意事項のメモの例"
               ]
             }'
        echo -e "\n✅ Pushed! Check http://localhost:${PORT}/tasks/${TASK}"
        ;;
    *)
        usage
        ;;
esac
