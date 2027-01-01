package com.abeta.cpane;

import jakarta.json.Json;
import jakarta.json.JsonArray;
import jakarta.json.JsonArrayBuilder;
import jakarta.json.JsonObject;
import jakarta.json.JsonReader;
import jakarta.json.JsonString;
import jakarta.json.JsonValue;

import java.io.IOException;
import java.io.StringReader;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/**
 * Task templates: a name, a description and a list of TODO texts that can be added to a task.
 * Stored as one JSON file per template in {@code <CPANE_DATA_DIR>/templates}; kept in memory when
 * persistence is disabled.
 */
final class TemplateStore {

    private static final String SUFFIX = ".json";
    private static final int MAX_FILE_NAME = 200;

    private final Path dir; // null when disabled
    private final Map<String, JsonObject> memory = new ConcurrentHashMap<>();

    private TemplateStore(Path dir) {
        this.dir = dir;
    }

    /** Uses the templates directory under env CPANE_DATA_DIR; unset or blank keeps templates in memory only. */
    static TemplateStore fromEnv() {
        String value = System.getenv("CPANE_DATA_DIR");
        if (value == null || value.isBlank()) {
            return new TemplateStore(null);
        }
        Path dir = Path.of(value).toAbsolutePath().resolve("templates");
        try {
            Files.createDirectories(dir);
            return new TemplateStore(dir);
        } catch (IOException e) {
            System.err.println("⚠️ Cannot create template dir " + dir + ": " + e + " (templates kept in memory)");
            return new TemplateStore(null);
        }
    }

    /** Validates and builds a template; throws IllegalArgumentException with a message for the client. */
    static JsonObject build(String name, String description, JsonArray todos) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("template name is required");
        }
        if (todos == null || todos.isEmpty()) {
            throw new IllegalArgumentException("todos is required: a non-empty list of TODO texts");
        }
        JsonArrayBuilder out = Json.createArrayBuilder();
        for (JsonValue v : todos) {
            if (!(v instanceof JsonString text) || text.getString().isBlank()) {
                throw new IllegalArgumentException("each item of todos must be a non-empty string");
            }
            out.add(text.getString());
        }
        return Json.createObjectBuilder()
                .add("name", name)
                .add("description", description == null ? "" : description)
                .add("todos", out)
                .add("updatedAt", Instant.now().toString())
                .build();
    }

    /** Creates or replaces the template of that name. */
    synchronized void save(JsonObject template) {
        String name = template.getString("name");
        if (dir == null) {
            memory.put(name, template);
            return;
        }
        Path file = fileFor(name);
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        try {
            Files.writeString(tmp, template.toString(), StandardCharsets.UTF_8);
            try {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            throw new IllegalStateException("cannot save template: " + e.getMessage());
        }
    }

    Optional<JsonObject> get(String name) {
        if (dir == null) {
            return Optional.ofNullable(memory.get(name));
        }
        Path file = fileFor(name);
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        return read(file);
    }

    /** Returns false if there was no template of that name. */
    synchronized boolean delete(String name) {
        if (dir == null) {
            return memory.remove(name) != null;
        }
        try {
            return Files.deleteIfExists(fileFor(name));
        } catch (IOException e) {
            throw new IllegalStateException("cannot delete template: " + e.getMessage());
        }
    }

    /** All templates, by name. */
    List<JsonObject> list() {
        if (dir == null) {
            return memory.values().stream().sorted(Comparator.comparing(t -> t.getString("name"))).toList();
        }
        try (Stream<Path> files = Files.list(dir)) {
            return files.filter(p -> p.getFileName().toString().endsWith(SUFFIX))
                    .map(this::read).flatMap(Optional::stream)
                    .sorted(Comparator.comparing((JsonObject t) -> t.getString("name"))).toList();
        } catch (IOException e) {
            System.err.println("⚠️ Cannot list template dir " + dir + ": " + e);
            return List.of();
        }
    }

    private Optional<JsonObject> read(Path file) {
        try (JsonReader reader = Json.createReader(new StringReader(Files.readString(file, StandardCharsets.UTF_8)))) {
            JsonObject t = reader.readObject();
            if (!t.containsKey("name") || !t.containsKey("todos")) {
                System.err.println("⚠️ Ignoring template file without name/todos: " + file);
                return Optional.empty();
            }
            return Optional.of(t);
        } catch (Exception e) {
            System.err.println("⚠️ Cannot read template file " + file + ": " + e);
            return Optional.empty();
        }
    }

    /** The name is user input: URL-encode it so it can never contain a path separator. */
    private Path fileFor(String name) {
        String file = URLEncoder.encode(name, StandardCharsets.UTF_8) + SUFFIX;
        if (file.length() > MAX_FILE_NAME) {
            throw new IllegalArgumentException("template name is too long");
        }
        return dir.resolve(file);
    }
}
