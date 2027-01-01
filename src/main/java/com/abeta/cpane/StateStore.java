package com.abeta.cpane;

import jakarta.json.Json;
import jakarta.json.JsonArray;
import jakarta.json.JsonArrayBuilder;
import jakarta.json.JsonObject;
import jakarta.json.JsonReader;
import jakarta.json.JsonValue;

import java.io.IOException;
import java.io.StringReader;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * Persists each task's state as {@code <dir>/<task>.json}.
 * Disabled (all operations are no-ops) when no directory is configured.
 * Persistence failures are logged and never fail the request: the in-memory state stays authoritative.
 */
final class StateStore {

    private static final String SUFFIX = ".json";
    private static final int MAX_FILE_NAME = 200;

    private final Path dir; // null when disabled

    private StateStore(Path dir) {
        this.dir = dir;
    }

    /** Reads the directory from env CPANE_DATA_DIR; unset or blank disables persistence. */
    static StateStore fromEnv() {
        String value = System.getenv("CPANE_DATA_DIR");
        if (value == null || value.isBlank()) {
            return new StateStore(null);
        }
        Path dir = Path.of(value).toAbsolutePath();
        try {
            Files.createDirectories(dir);
            return new StateStore(dir);
        } catch (IOException e) {
            System.err.println("⚠️ Cannot create data dir " + dir + ": " + e + " (persistence disabled)");
            return new StateStore(null);
        }
    }

    boolean enabled() {
        return dir != null;
    }

    Path dir() {
        return dir;
    }

    Optional<JsonObject> load(String task) {
        Path file = fileFor(task);
        if (file == null || !Files.isRegularFile(file)) {
            return Optional.empty();
        }
        try (JsonReader reader = Json.createReader(new StringReader(Files.readString(file, StandardCharsets.UTF_8)))) {
            JsonObject state = reader.readObject();
            if (!state.containsKey("summary") || !state.containsKey("todos") || !state.containsKey("memories")) {
                System.err.println("⚠️ Ignoring state file without summary/todos/memories: " + file);
                return Optional.empty();
            }
            return Optional.of(Json.createObjectBuilder(state).remove("session").add("task", task)
                    .add("todos", migrateTodos(state.getJsonArray("todos"))).build());
        } catch (Exception e) {
            System.err.println("⚠️ Cannot read state file " + file + ": " + e);
            return Optional.empty();
        }
    }

    /** Files written before the status field hold {@code done: true/false}; read them as done / pending. */
    private static JsonArray migrateTodos(JsonArray todos) {
        JsonArrayBuilder out = Json.createArrayBuilder();
        for (JsonValue v : todos) {
            JsonObject t = v.asJsonObject();
            if (t.containsKey("status")) {
                out.add(t);
            } else {
                out.add(Json.createObjectBuilder().add("todo", t.getString("todo", ""))
                        .add("status", t.getBoolean("done", false) ? "done" : "pending").build());
            }
        }
        return out.build();
    }

    /** Ids of all tasks that have a state file. */
    List<String> listTaskIds() {
        if (dir == null) {
            return List.of();
        }
        try (Stream<Path> files = Files.list(dir)) {
            return files.map(p -> p.getFileName().toString())
                    .filter(n -> n.endsWith(SUFFIX))
                    .map(n -> URLDecoder.decode(n.substring(0, n.length() - SUFFIX.length()), StandardCharsets.UTF_8))
                    .toList();
        } catch (IOException e) {
            System.err.println("⚠️ Cannot list data dir " + dir + ": " + e);
            return List.of();
        }
    }

    /** Writes via a temp file and rename so a crash never leaves a half-written state file. */
    synchronized void save(String task, JsonObject state) {
        Path file = fileFor(task);
        if (file == null) {
            return;
        }
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        try {
            Files.writeString(tmp, state.toString(), StandardCharsets.UTF_8);
            try {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            System.err.println("⚠️ Cannot save state file " + file + ": " + e);
        }
    }

    synchronized void delete(String task) {
        Path file = fileFor(task);
        if (file == null) {
            return;
        }
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            System.err.println("⚠️ Cannot delete state file " + file + ": " + e);
        }
    }

    /** The task id is user input: URL-encode it so it can never contain a path separator. */
    private Path fileFor(String task) {
        if (dir == null) {
            return null;
        }
        String name = URLEncoder.encode(task, StandardCharsets.UTF_8) + SUFFIX;
        if (name.length() > MAX_FILE_NAME) {
            System.err.println("⚠️ Task id too long to persist: " + task.length() + " chars");
            return null;
        }
        return dir.resolve(name);
    }
}
