package com.abeta.cpane;

import io.helidon.common.media.type.MediaTypes;
import io.helidon.http.HeaderNames;
import io.helidon.webserver.http.HttpRules;
import io.helidon.webserver.http.ServerRequest;
import io.helidon.webserver.http.ServerResponse;
import jakarta.json.Json;
import jakarta.json.JsonArray;
import jakarta.json.JsonArrayBuilder;
import jakarta.json.JsonObject;
import jakarta.json.JsonObjectBuilder;
import jakarta.json.JsonReader;
import jakarta.json.JsonString;
import jakarta.json.JsonValue;

import java.io.StringReader;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Set;

/**
 * Minimal MCP server (Streamable HTTP, JSON responses only) mounted at /mcp.
 * Every tool takes a required {@code task} argument (<directory>-<task name>); a missing task is an error.
 */
final class McpEndpoint {

    private static final Object LOCK = new Object();
    private static final Set<String> LOCAL_HOSTS = Set.of("localhost", "127.0.0.1", "[::1]", "::1");

    private McpEndpoint() {
    }

    static void register(HttpRules rules) {
        rules.post("/mcp", McpEndpoint::post);
        rules.get("/mcp", (req, res) -> res.status(405).send());
        rules.delete("/mcp", (req, res) -> res.status(405).send());
    }

    private static void post(ServerRequest req, ServerResponse res) {
        if (!originAllowed(req)) {
            res.status(403).send("forbidden origin");
            return;
        }
        JsonObject msg;
        try (JsonReader r = Json.createReader(new StringReader(req.content().as(String.class)))) {
            msg = r.readObject();
        } catch (Exception e) {
            sendJson(res, error(JsonValue.NULL, -32700, "parse error"));
            return;
        }
        if (!msg.containsKey("id")) { // notification or response
            res.status(202).send();
            return;
        }
        JsonValue id = msg.get("id");
        String method = msg.getString("method", "");
        JsonObject params = msg.containsKey("params") && msg.get("params").getValueType() == JsonValue.ValueType.OBJECT
                ? msg.getJsonObject("params") : Json.createObjectBuilder().build();

        JsonObject reply;
        switch (method) {
            case "initialize" -> reply = result(id, Json.createObjectBuilder()
                    .add("protocolVersion", params.getString("protocolVersion", "2025-06-18"))
                    .add("capabilities", Json.createObjectBuilder().add("tools", Json.createObjectBuilder()))
                    .add("serverInfo", Json.createObjectBuilder().add("name", "cpane").add("version", "0.1.0"))
                    .build());
            case "ping" -> reply = result(id, Json.createObjectBuilder().build());
            case "tools/list" -> reply = result(id, Json.createObjectBuilder().add("tools", toolList()).build());
            case "tools/call" -> reply = callTool(id, params, baseUrl(req));
            default -> reply = error(id, -32601, "method not found: " + method);
        }
        sendJson(res, reply);
    }

    /** Where the client reached us (Host header), so the URLs we hand out open from the client's side. */
    private static String baseUrl(ServerRequest req) {
        return "http://" + req.headers().first(HeaderNames.HOST).orElse("localhost:8765");
    }

    /** Dashboard page of a task; the id is percent-encoded (space as %20, not +). */
    static String taskUrl(String baseUrl, String task) {
        return baseUrl + "/tasks/" + URLEncoder.encode(task, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static boolean originAllowed(ServerRequest req) {
        var origin = req.headers().first(HeaderNames.ORIGIN);
        if (origin.isEmpty()) {
            return true; // non-browser client
        }
        try {
            String host = URI.create(origin.get()).getHost();
            return host != null && LOCAL_HOSTS.contains(host);
        } catch (Exception e) {
            return false;
        }
    }

    // ---- tools ----

    private static JsonArray toolList() {
        JsonObjectBuilder task = prop("string", "Task id: <directory name>-<task name>");
        JsonObject todoItem = Json.createObjectBuilder().add("type", "object")
                .add("properties", Json.createObjectBuilder()
                        .add("todo", Json.createObjectBuilder().add("type", "string"))
                        .add("status", statusProp("pending (default), done or cancelled")))
                .add("required", Json.createArrayBuilder().add("todo")).build();
        return Json.createArrayBuilder()
                .add(tool("update_dashboard", "Replace dashboard state. Omitted fields keep their current value. The result contains the dashboard url of the task.",
                        Json.createObjectBuilder()
                                .add("title", prop("string", "Title of the task (required: a task cannot be updated until it has one; shown in bold on the list and the detail page)"))
                                .add("purpose", prop("string", "Purpose of the task: background, aim and goal (shown at the top; set once, rarely changes)"))
                                .add("summary", prop("string", "Progress summary: where the work stands now"))
                                .add("todos", Json.createObjectBuilder().add("type", "array").add("items", todoItem))
                                .add("memories", Json.createObjectBuilder().add("type", "array")
                                        .add("items", Json.createObjectBuilder().add("type", "string")))
                                .add("task", task),
                        Json.createArrayBuilder().add("task")))
                .add(tool("add_todo", "Append a TODO item to the task.",
                        Json.createObjectBuilder()
                                .add("todo", prop("string", "TODO text"))
                                .add("status", statusProp("Initial status (default pending)"))
                                .add("task", task),
                        Json.createArrayBuilder().add("task").add("todo")))
                .add(tool("set_todo_status",
                        "Set the status of a TODO: pending, done or cancelled (cancelled TODOs are left out of the progress). "
                                + "Identify it by 1-based index or by TODO text substring.",
                        Json.createObjectBuilder()
                                .add("index", prop("integer", "1-based position"))
                                .add("match", prop("string", "Substring of the TODO text"))
                                .add("status", statusProp("New status"))
                                .add("task", task),
                        Json.createArrayBuilder().add("task").add("status")))
                .add(tool("list_tasks",
                        "List tasks that were published before, newest first (task, done, progress, updatedAt, summary). "
                                + "Unfinished tasks only unless include_done is true. Use it to pick a task to resume.",
                        Json.createObjectBuilder()
                                .add("prefix", prop("string", "Only tasks whose id starts with this (e.g. \"<directory name>-\")"))
                                .add("include_done", prop("boolean", "Also list finished tasks (default false)")),
                        Json.createArrayBuilder()))
                .add(tool("get_task",
                        "Read a task's full state (title, purpose, summary, todos, memories) plus derived done, progress and the dashboard url. "
                                + "Use it to resume a task. Error if the task does not exist.",
                        Json.createObjectBuilder().add("task", task),
                        Json.createArrayBuilder().add("task")))
                .add(tool("rename_task",
                        "Change the id of an existing task (keeps its state). Browsers watching the old id lose the connection. "
                                + "Error if the task does not exist or new_task is taken. The result contains the new dashboard url.",
                        Json.createObjectBuilder()
                                .add("new_task", prop("string", "New task id: <directory name>-<task name>"))
                                .add("task", task),
                        Json.createArrayBuilder().add("task").add("new_task")))
                .add(tool("save_template",
                        "Create or replace a task template: a name, a description and a list of TODO texts. "
                                + "Use apply_template to add its TODOs to a task.",
                        Json.createObjectBuilder()
                                .add("name", prop("string", "Template name (unique; saving an existing name replaces it)"))
                                .add("description", prop("string", "Which kind of task this template is for"))
                                .add("todos", Json.createObjectBuilder().add("type", "array")
                                        .add("description", "TODO texts, in order")
                                        .add("items", Json.createObjectBuilder().add("type", "string"))),
                        Json.createArrayBuilder().add("name").add("todos")))
                .add(tool("list_templates", "List the task templates (name, description, todos).",
                        Json.createObjectBuilder(), Json.createArrayBuilder()))
                .add(tool("get_template", "Read one task template. Error if it does not exist.",
                        Json.createObjectBuilder().add("name", prop("string", "Template name")),
                        Json.createArrayBuilder().add("name")))
                .add(tool("delete_template", "Delete a task template. Tasks that used it are not changed.",
                        Json.createObjectBuilder().add("name", prop("string", "Template name")),
                        Json.createArrayBuilder().add("name")))
                .add(tool("apply_template",
                        "Append the TODOs of a template to the end of a task's todos, all pending. "
                                + "The task needs a title first (set it with update_dashboard). Mark TODOs that do not apply as cancelled.",
                        Json.createObjectBuilder()
                                .add("template", prop("string", "Template name"))
                                .add("task", task),
                        Json.createArrayBuilder().add("task").add("template")))
                .add(tool("add_memory", "Append a note (caveat, premise, design decision) to Active Memory.",
                        Json.createObjectBuilder()
                                .add("memory", prop("string", "Note text"))
                                .add("task", task),
                        Json.createArrayBuilder().add("task").add("memory")))
                .build();
    }

    private static JsonObjectBuilder statusProp(String description) {
        return prop("string", description)
                .add("enum", Json.createArrayBuilder().add("pending").add("done").add("cancelled"));
    }

    private static JsonObjectBuilder prop(String type, String description) {
        return Json.createObjectBuilder().add("type", type).add("description", description);
    }

    private static JsonObject tool(String name, String description, JsonObjectBuilder props, JsonArrayBuilder required) {
        return Json.createObjectBuilder().add("name", name).add("description", description)
                .add("inputSchema", Json.createObjectBuilder().add("type", "object")
                        .add("properties", props).add("required", required))
                .build();
    }

    private static JsonObject callTool(JsonValue id, JsonObject params, String baseUrl) {
        String name = params.getString("name", "");
        JsonObject args = params.containsKey("arguments") && params.get("arguments").getValueType() == JsonValue.ValueType.OBJECT
                ? params.getJsonObject("arguments") : Json.createObjectBuilder().build();
        if ("list_tasks".equals(name)) {
            return toolResult(id, false, CPane
                    .listTasks(args.getString("prefix", ""), args.getBoolean("include_done", false)).toString());
        }
        switch (name) {
            case "list_templates" -> {
                return toolResult(id, false, Json.createArrayBuilder(CPane.templates.list()).build().toString());
            }
            case "get_template" -> {
                return CPane.templates.get(args.getString("name", ""))
                        .map(t -> toolResult(id, false, t.toString()))
                        .orElseGet(() -> toolResult(id, true, "template not found: " + args.getString("name", "")));
            }
            case "save_template" -> {
                try {
                    JsonObject template = TemplateStore.build(args.getString("name", ""), args.getString("description", ""),
                            args.containsKey("todos") ? args.getJsonArray("todos") : null);
                    CPane.templates.save(template);
                    return toolResult(id, false, "ok template [" + template.getString("name") + "] todos "
                            + template.getJsonArray("todos").size());
                } catch (Exception e) {
                    return toolResult(id, true, String.valueOf(e.getMessage()));
                }
            }
            case "delete_template" -> {
                try {
                    boolean deleted = CPane.templates.delete(args.getString("name", ""));
                    return toolResult(id, !deleted, deleted ? "ok deleted template [" + args.getString("name", "") + "]"
                            : "template not found: " + args.getString("name", ""));
                } catch (Exception e) {
                    return toolResult(id, true, String.valueOf(e.getMessage()));
                }
            }
            default -> { }
        }
        String task = args.getString("task", "");
        if (task.isBlank()) {
            return toolResult(id, true, "task is required (<directory name>-<task name>)");
        }
        if ("get_task".equals(name)) {
            return CPane.findState(task)
                    .map(s -> toolResult(id, false, Json.createObjectBuilder(CPane.withDerived(s)).add("url", taskUrl(baseUrl, task)).build().toString()))
                    .orElseGet(() -> toolResult(id, true, "task not found: " + task));
        }
        if ("rename_task".equals(name)) {
            try {
                String newTask = args.getString("new_task", "");
                CPane.renameTask(task, newTask);
                return toolResult(id, false, "ok renamed [" + task + "] -> [" + newTask + "]\nurl: " + taskUrl(baseUrl, newTask));
            } catch (Exception e) {
                return toolResult(id, true, String.valueOf(e.getMessage()));
            }
        }
        try {
            JsonObject updated;
            synchronized (LOCK) {
                JsonObject cur = CPane.getOrCreateState(task);
                updated = switch (name) {
                    case "update_dashboard" -> updateDashboard(cur, args);
                    case "add_todo" -> addTodo(cur, args);
                    case "set_todo_status" -> setTodoStatus(cur, args);
                    case "apply_template" -> applyTemplate(cur, args);
                    case "add_memory" -> addMemory(cur, args);
                    default -> null;
                };
                if (updated == null) {
                    return error(id, -32602, "unknown tool " + name);
                }
                CPane.requireTitle(updated);
                CPane.publish(task, updated);
            }
            JsonArray todos = updated.getJsonArray("todos");
            return toolResult(id, false, "ok [" + task + "] todos " + CPane.progress(updated)
                    + ", memories " + updated.getJsonArray("memories").size()
                    + (CPane.isDone(updated) ? " (DONE)" : "")
                    + ("update_dashboard".equals(name) ? "\nurl: " + taskUrl(baseUrl, task) : ""));
        } catch (Exception e) {
            return toolResult(id, true, String.valueOf(e.getMessage()));
        }
    }

    private static JsonObject with(JsonObject cur, String key, JsonValue value) {
        JsonObjectBuilder b = Json.createObjectBuilder(cur);
        b.add(key, value);
        return b.build();
    }

    private static JsonObject updateDashboard(JsonObject cur, JsonObject a) {
        JsonObject s = cur;
        if (a.containsKey("title")) {
            s = with(s, "title", a.get("title"));
        }
        if (a.containsKey("purpose")) {
            s = with(s, "purpose", a.get("purpose"));
        }
        if (a.containsKey("summary")) {
            s = with(s, "summary", a.get("summary"));
        }
        if (a.containsKey("todos")) {
            s = with(s, "todos", CPane.normalizeTodos(a.getJsonArray("todos")));
        }
        if (a.containsKey("memories")) {
            s = with(s, "memories", a.getJsonArray("memories"));
        }
        return s;
    }

    private static JsonObject applyTemplate(JsonObject cur, JsonObject a) {
        String name = a.getString("template", "");
        JsonObject template = CPane.templates.get(name)
                .orElseThrow(() -> new IllegalArgumentException("template not found: " + name));
        JsonArrayBuilder todos = Json.createArrayBuilder(cur.getJsonArray("todos"));
        for (JsonValue v : template.getJsonArray("todos")) {
            todos.add(CPane.todoItem(((JsonString) v).getString(), "pending"));
        }
        return with(cur, "todos", todos.build());
    }

    private static JsonObject addTodo(JsonObject cur, JsonObject a) {
        JsonArrayBuilder todos = Json.createArrayBuilder(cur.getJsonArray("todos"));
        todos.add(CPane.todoItem(a.getString("todo"), a.getString("status", "pending")));
        return with(cur, "todos", todos.build());
    }

    private static JsonObject setTodoStatus(JsonObject cur, JsonObject a) {
        JsonArray todos = cur.getJsonArray("todos");
        int idx = -1;
        if (a.containsKey("index")) {
            idx = a.getInt("index") - 1;
        } else if (a.containsKey("match")) {
            String m = a.getString("match");
            for (int i = 0; i < todos.size(); i++) {
                if (todos.getJsonObject(i).getString("todo").contains(m)) {
                    idx = i;
                    break;
                }
            }
        }
        if (idx < 0 || idx >= todos.size()) {
            throw new IllegalArgumentException("TODO not found");
        }
        String status = a.getString("status", "");
        JsonArrayBuilder out = Json.createArrayBuilder();
        for (int i = 0; i < todos.size(); i++) {
            out.add(i == idx ? CPane.todoItem(todos.getJsonObject(i).getString("todo"), status) : todos.get(i));
        }
        return with(cur, "todos", out.build());
    }

    private static JsonObject addMemory(JsonObject cur, JsonObject a) {
        JsonArrayBuilder mem = Json.createArrayBuilder(cur.getJsonArray("memories"));
        mem.add(a.getString("memory"));
        return with(cur, "memories", mem.build());
    }

    // ---- JSON-RPC helpers ----

    private static JsonObject result(JsonValue id, JsonObject result) {
        return Json.createObjectBuilder().add("jsonrpc", "2.0").add("id", id).add("result", result).build();
    }

    private static JsonObject error(JsonValue id, int code, String message) {
        return Json.createObjectBuilder().add("jsonrpc", "2.0").add("id", id)
                .add("error", Json.createObjectBuilder().add("code", code).add("message", message)).build();
    }

    private static JsonObject toolResult(JsonValue id, boolean isError, String text) {
        return result(id, Json.createObjectBuilder()
                .add("isError", isError)
                .add("content", Json.createArrayBuilder()
                        .add(Json.createObjectBuilder().add("type", "text").add("text", text)))
                .build());
    }

    private static void sendJson(ServerResponse res, JsonObject body) {
        res.headers().contentType(MediaTypes.APPLICATION_JSON);
        res.send(body.toString());
    }
}
