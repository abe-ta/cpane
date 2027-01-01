#!/usr/bin/env bash
set -euo pipefail

APP_NAME="cpane"
PORT="${PORT:-8765}"

usage() {
    cat <<EOHELP
Usage: ./build.sh [command]

Commands:
  jar            Build a plain JAR with Maven (target/${APP_NAME}.jar)
  native         Build a GraalVM native binary (falls back to Docker if the host can't)
  run-jar        Run the JAR
  run-native     Run the locally built native binary
  docker-jvm     Build the lightweight JVM Docker image
  docker-native  Build the GraalVM native Docker image (multi-stage)
  up             Start in the background with docker compose
  stop           Stop the container (the container and saved data are kept)
  down           Remove the container and network (the data volume is kept)
  test-push      Send sample data to the running dashboard (argument: task ID)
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
        # Check that the current JDK (JAVA_HOME) is really GraalVM and the build succeeds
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
        # The volume is external in docker-compose.yml, so create it first (no-op if it exists)
        docker volume inspect cpane-data >/dev/null 2>&1 || docker volume create cpane-data >/dev/null
        docker compose up -d --build
        echo "🚀 Dashboard is running at http://localhost:${PORT}"
        ;;
    stop)
        docker compose stop
        echo "🛑 Dashboard stopped (container and saved data are kept). Start again with: ./build.sh up"
        ;;
    down)
        # No -v: keep the saved data in the named volume (cpane-data)
        docker compose down
        echo "🧹 Container and network removed (saved data volume 'cpane-data' is kept)."
        ;;
    test-push)
        TASK="${2:-test-task}"
        echo "📡 Pushing sample mission data to task '${TASK}'..."
        curl -s -X POST "http://localhost:${PORT}/api/tasks/${TASK}" \
             -H "Content-Type: application/json" \
             -d '{
               "title": "Sample task",
               "purpose": "Sample data for checking how the dashboard renders",
               "summary": "A sample task. See how the purpose, summary, TODOs and memories appear on screen",
               "todos": [
                 {"todo": "Example of a done TODO", "status": "done"},
                 {"todo": "Example of a cancelled TODO", "status": "cancelled"},
                 {"todo": "Example of a pending TODO", "status": "pending"}
               ],
               "memories": [
                 "Example of a note about assumptions or constraints"
               ]
             }'
        echo -e "\n✅ Pushed! Check http://localhost:${PORT}/tasks/${TASK}"
        ;;
    *)
        usage
        ;;
esac
