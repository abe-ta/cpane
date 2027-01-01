package com.abeta.cpane;

import io.helidon.common.media.type.MediaTypes;
import io.helidon.http.sse.SseEvent;
import io.helidon.webserver.WebServer;
import io.helidon.webserver.http.HttpRules;
import io.helidon.webserver.http.ServerRequest;
import io.helidon.webserver.http.ServerResponse;
import io.helidon.webserver.sse.SseSink;
import jakarta.json.Json;
import jakarta.json.JsonArray;
import jakarta.json.JsonArrayBuilder;
import jakarta.json.JsonObject;
import jakarta.json.JsonObjectBuilder;
import jakarta.json.JsonReader;

import java.io.StringReader;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

public class CPane {

    private static final Map<String, JsonObject> taskStates = new ConcurrentHashMap<>();
    /** Per task: one single-slot queue per connected SSE client (holds only the latest snapshot). */
    private static final Map<String, List<BlockingQueue<String>>> taskClients = new ConcurrentHashMap<>();
    /** One single-slot queue per client watching the task list (holds only the latest list). */
    private static final List<BlockingQueue<String>> listClients = new CopyOnWriteArrayList<>();
    /** Handed to a client's queue to make its SSE handler return (the task was renamed). */
    private static final String CLOSE = "\u0000close";
    private static final int SSE_HEARTBEAT_SECONDS = 15;
    private static final StateStore store = StateStore.fromEnv();
    static final TemplateStore templates = TemplateStore.fromEnv();

    public static void main(String[] args) {
        int port = Integer.parseInt(System.getenv().getOrDefault("PORT", "8765"));

        WebServer.builder()
                .port(port)
                .routing(CPane::routing)
                .build()
                .start();

        System.out.println("🚀 cpane running at http://localhost:" + port);
        System.out.println(store.enabled()
                ? "💾 Persisting task state to " + store.dir()
                : "💾 Persistence disabled (set CPANE_DATA_DIR to enable)");
    }

    static JsonObject getOrCreateState(String task) {
        return taskStates.computeIfAbsent(task, k -> store.load(k).orElseGet(() -> initialState(k)));
    }

    private static JsonObject initialState(String task) {
        return Json.createObjectBuilder()
                .add("task", task)
                .add("title", "")
                .add("purpose", "")
                .add("summary", "Waiting for mission context from Claude Code...")
                .add("todos", Json.createArrayBuilder().build())
                .add("memories", Json.createArrayBuilder().build())
                .build();
    }

    /** A task needs a title: rejects (IllegalArgumentException) a state whose title is missing or blank. */
    static void requireTitle(JsonObject state) {
        if (state.getString("title", "").isBlank()) {
            throw new IllegalArgumentException(
                    "title is required: set the task title first (update_dashboard with title)");
        }
    }

    static final Set<String> TODO_STATUSES = Set.of("pending", "done", "cancelled");

    /** One TODO item {@code {todo, status}}; the status must be pending, done or cancelled. */
    static JsonObject todoItem(String text, String status) {
        if (!TODO_STATUSES.contains(status)) {
            throw new IllegalArgumentException("invalid TODO status \"" + status + "\" (pending, done or cancelled)");
        }
        return Json.createObjectBuilder().add("todo", text).add("status", status).build();
    }

    /** Validates a client-supplied todos array; a missing status means pending. */
    static JsonArray normalizeTodos(JsonArray in) {
        JsonArrayBuilder out = Json.createArrayBuilder();
        for (jakarta.json.JsonValue v : in) {
            if (!(v instanceof JsonObject t) || !(t.get("todo") instanceof jakarta.json.JsonString text)) {
                throw new IllegalArgumentException(
                        "each item of todos needs a \"todo\" text, e.g. {\"todo\": \"...\", \"status\": \"pending\"}");
            }
            if (t.containsKey("done")) {
                throw new IllegalArgumentException("\"done\" is no longer supported: use \"status\" (pending, done or cancelled)");
            }
            out.add(todoItem(text.getString(), t.getString("status", "pending")));
        }
        return out.build();
    }

    private static long countStatus(JsonObject state, String status) {
        return state.getJsonArray("todos").stream()
                .filter(v -> status.equals(v.asJsonObject().getString("status", "pending"))).count();
    }

    /**
     * A task is done when no TODO is pending and at least one is done (derived, never stored).
     * A task whose TODOs are all cancelled is not done.
     */
    static boolean isDone(JsonObject state) {
        return countStatus(state, "pending") == 0 && countStatus(state, "done") > 0;
    }

    /** "done/total"; cancelled TODOs are left out of the total. */
    static String progress(JsonObject state) {
        long cancelled = countStatus(state, "cancelled");
        return countStatus(state, "done") + "/" + (state.getJsonArray("todos").size() - cancelled);
    }

    /**
     * The state of an existing task, i.e. one that was published at least once (memory or disk).
     * Unlike getOrCreateState it never creates one, and a task that was only viewed does not exist yet.
     */
    static Optional<JsonObject> findState(String task) {
        JsonObject cached = taskStates.get(task);
        Optional<JsonObject> found = cached != null ? Optional.of(cached)
                : store.load(task).map(loaded -> {
                    JsonObject raced = taskStates.putIfAbsent(task, loaded);
                    return raced != null ? raced : loaded;
                });
        return found.filter(s -> s.containsKey("updatedAt"));
    }

    /** Full state plus the derived fields {@code done} and {@code progress}. */
    static JsonObject withDerived(JsonObject state) {
        return Json.createObjectBuilder(state).add("done", isDone(state)).add("progress", progress(state)).build();
    }

    /** Existing tasks (see findState), newest first. */
    static JsonArray listTasks(String prefix, boolean includeDone) {
        Set<String> ids = new HashSet<>(taskStates.keySet());
        ids.addAll(store.listTaskIds());
        List<JsonObject> rows = ids.stream()
                .filter(id -> prefix == null || prefix.isEmpty() || id.startsWith(prefix))
                .map(CPane::findState)
                .flatMap(Optional::stream)
                .filter(s -> includeDone || !isDone(s))
                .sorted(Comparator.comparing((JsonObject s) -> s.getString("updatedAt")).reversed())
                .toList();
        JsonArrayBuilder out = Json.createArrayBuilder();
        for (JsonObject s : rows) {
            out.add(Json.createObjectBuilder()
                    .add("task", s.getString("task"))
                    .add("title", s.getString("title", ""))
                    .add("done", isDone(s))
                    .add("progress", progress(s))
                    .add("updatedAt", s.getString("updatedAt"))
                    .add("purpose", s.getString("purpose", ""))
                    .add("summary", s.getString("summary")));
        }
        return out.build();
    }

    /**
     * Store (memory and disk) the new state and hand it to every SSE client of the task.
     * Each client's queue keeps only the latest snapshot; the client's own handler thread does the emit.
     */
    static synchronized void publish(String task, JsonObject state) {
        JsonObject updated = Json.createObjectBuilder(state).add("updatedAt", Instant.now().toString()).build();
        taskStates.put(task, updated);
        store.save(task, updated);
        String jsonStr = updated.toString();
        for (BlockingQueue<String> queue : taskClients.getOrDefault(task, List.of())) {
            while (!queue.offer(jsonStr)) {
                queue.poll(); // drop the stale snapshot
            }
        }
        if (!listClients.isEmpty()) {
            offerLatest(listClients, listTasks(null, true).toString());
        }
    }

    /**
     * Renames a task: the state moves to the new id (memory and disk), SSE clients of the old id are closed
     * and the task list is refreshed. Fails if the task does not exist or the new id is already taken.
     */
    static synchronized JsonObject renameTask(String from, String to) {
        if (to.isBlank()) {
            throw new IllegalArgumentException("new_task is required");
        }
        JsonObject cur = findState(from)
                .orElseThrow(() -> new IllegalArgumentException("task not found: " + from));
        if (from.equals(to)) {
            return cur;
        }
        if (findState(to).isPresent()) {
            throw new IllegalArgumentException("task already exists: " + to);
        }
        JsonObject moved = Json.createObjectBuilder(cur).add("task", to).build();
        publish(to, moved); // saves the new file first, so a crash never loses the task
        taskStates.remove(from);
        store.delete(from);
        List<BlockingQueue<String>> old = taskClients.remove(from);
        if (old != null) {
            offerLatest(old, CLOSE);
        }
        if (!listClients.isEmpty()) {
            offerLatest(listClients, listTasks(null, true).toString());
        }
        return taskStates.get(to);
    }

    private static void offerLatest(List<BlockingQueue<String>> queues, String json) {
        for (BlockingQueue<String> queue : queues) {
            while (!queue.offer(json)) {
                queue.poll();
            }
        }
    }

    /** The task id from the path parameter {@code {id}} (already percent-decoded). */
    private static String pathTask(ServerRequest req) {
        return req.path().pathParameters().get("id");
    }

    /**
     * Streams values to one SSE client: first the initial value, then every value handed over the queue.
     * Stays open until the client disconnects; only this thread emits to the sink.
     */
    private static void stream(ServerResponse res, List<BlockingQueue<String>> clients, String initial) {
        BlockingQueue<String> queue = new ArrayBlockingQueue<>(1);
        clients.add(queue); // register before reading the state so no update is missed
        try (SseSink sink = res.sink(SseSink.TYPE)) {
            sink.emit(SseEvent.create(initial));
            while (!Thread.currentThread().isInterrupted()) {
                String json = queue.poll(SSE_HEARTBEAT_SECONDS, TimeUnit.SECONDS);
                if (CLOSE.equals(json)) {
                    return;
                }
                // On timeout send a named event (ignored by EventSource.onmessage): a write failure
                // reveals a closed connection. A comment-only event fails in Helidon 4.1.6.
                sink.emit(json != null
                        ? SseEvent.create(json)
                        : SseEvent.builder().name("heartbeat").data("").build());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            // client disconnected
        } finally {
            clients.remove(queue);
        }
    }

    private static String errorJson(String message) {
        return Json.createObjectBuilder().add("error", String.valueOf(message)).build().toString();
    }

    private static void routing(HttpRules rules) {
        McpEndpoint.register(rules);
        rules.get("/", (req, res) -> res.status(302).header("Location", "/tasks").send());
        rules.get("/tasks", (req, res) -> {
            res.headers().contentType(MediaTypes.TEXT_HTML);
            res.send(getListHtml());
        });
        rules.get("/tasks/{id}", (req, res) -> {
            res.headers().contentType(MediaTypes.TEXT_HTML);
            res.send(getHtmlTemplate());
        });

        rules.get("/templates", (req, res) -> {
            res.headers().contentType(MediaTypes.TEXT_HTML);
            res.send(getTemplatesHtml());
        });
        rules.get("/api/templates", (req, res) -> {
            JsonArrayBuilder out = Json.createArrayBuilder();
            templates.list().forEach(out::add);
            res.headers().contentType(MediaTypes.APPLICATION_JSON);
            res.send(out.build().toString());
        });
        rules.get("/api/templates/{id}", (req, res) -> {
            Optional<JsonObject> found = templates.get(pathTask(req));
            if (found.isEmpty()) {
                res.status(404).send(errorJson("template not found: " + pathTask(req)));
                return;
            }
            res.headers().contentType(MediaTypes.APPLICATION_JSON);
            res.send(found.get().toString());
        });
        rules.put("/api/templates/{id}", (req, res) -> {
            try (JsonReader reader = Json.createReader(new StringReader(req.content().as(String.class)))) {
                JsonObject payload = reader.readObject();
                JsonObject template = TemplateStore.build(pathTask(req), payload.getString("description", ""),
                        payload.containsKey("todos") ? payload.getJsonArray("todos") : null);
                templates.save(template);
                res.headers().contentType(MediaTypes.APPLICATION_JSON);
                res.send(template.toString());
            } catch (Exception e) {
                res.status(400).send(errorJson(e.getMessage()));
            }
        });
        rules.delete("/api/templates/{id}", (req, res) -> {
            if (!templates.delete(pathTask(req))) {
                res.status(404).send(errorJson("template not found: " + pathTask(req)));
                return;
            }
            res.headers().contentType(MediaTypes.APPLICATION_JSON);
            res.send(Json.createObjectBuilder().add("status", "ok").build().toString());
        });

        rules.get("/api/tasks", (req, res) -> {
            res.headers().contentType(MediaTypes.APPLICATION_JSON);
            res.send(listTasks(null, true).toString());
        });
        rules.get("/api/tasks/events", (req, res) -> stream(res, listClients, listTasks(null, true).toString()));
        rules.get("/api/tasks/{id}/events", (req, res) -> {
            String task = pathTask(req);
            List<BlockingQueue<String>> clients =
                    taskClients.computeIfAbsent(task, k -> new CopyOnWriteArrayList<>());
            stream(res, clients, getOrCreateState(task).toString());
        });

        rules.post("/api/tasks/{id}", (req, res) -> {
            String task = pathTask(req);
            String bodyStr = req.content().as(String.class);

            try (JsonReader reader = Json.createReader(new StringReader(bodyStr))) {
                JsonObject payload = reader.readObject();
                JsonObject current = getOrCreateState(task);

                JsonObjectBuilder builder = Json.createObjectBuilder()
                        .add("task", task)
                        .add("title", payload.containsKey("title")
                                ? payload.getString("title")
                                : current.getString("title", ""))
                        .add("purpose", payload.containsKey("purpose")
                                ? payload.getString("purpose")
                                : current.getString("purpose", ""))
                        .add("summary", payload.containsKey("summary")
                                ? payload.getString("summary")
                                : current.getString("summary"))
                        .add("todos", payload.containsKey("todos")
                                ? normalizeTodos(payload.getJsonArray("todos"))
                                : current.getJsonArray("todos"))
                        .add("memories", payload.containsKey("memories")
                                ? payload.getJsonArray("memories")
                                : current.getJsonArray("memories"));

                JsonObject next = builder.build();
                requireTitle(next);
                publish(task, next);

                res.headers().contentType(MediaTypes.APPLICATION_JSON);
                res.send(Json.createObjectBuilder().add("status", "ok").add("task", task).build().toString());
            } catch (Exception e) {
                res.status(400).send(errorJson(e.getMessage()));
            }
        });
    }

    private static String getTemplatesHtml() {
        return """
        <!DOCTYPE html>
        <html lang="ja" class="dark">
        <head>
            <meta charset="UTF-8">
            <meta name="viewport" content="width=device-width, initial-scale=1.0">
            <title>CPane Templates</title>
            <script src="https://cdn.tailwindcss.com"></script>
            <style>body { background-color: #0d1117; color: #c9d1d9; }</style>
        </head>
        <body class="p-4 font-sans text-sm">
            <div class="space-y-5">
                <div class="border-b border-gray-800 pb-3">
                    <a href="/tasks" class="text-[11px] text-blue-400 hover:text-blue-300 font-mono">← Tasks</a>
                    <h1 class="text-sm font-bold text-white flex items-center gap-1.5 mt-1"><span>📑</span> TEMPLATES</h1>
                </div>
                <ul id="template-list" class="space-y-3"></ul>
                <p id="empty" class="text-xs text-gray-600 hidden">No templates yet. Ask Claude Code to register one with save_template.</p>
            </div>

            <script>
                function card(t) {
                    const li = document.createElement('li');
                    li.className = 'bg-[#161b22] border border-gray-800 rounded-lg p-3 shadow-sm';
                    const name = document.createElement('div');
                    name.className = 'text-xs font-bold text-white break-all';
                    name.textContent = t.name;
                    const desc = document.createElement('div');
                    desc.className = 'text-xs text-gray-400 mt-1 whitespace-pre-wrap';
                    desc.textContent = t.description || '';
                    const ul = document.createElement('ul');
                    ul.className = 'mt-2 space-y-1 text-xs text-gray-200 list-disc list-inside';
                    (t.todos || []).forEach(text => {
                        const item = document.createElement('li');
                        item.textContent = text;
                        ul.appendChild(item);
                    });
                    li.append(name);
                    if (t.description) li.append(desc);
                    li.append(ul);
                    return li;
                }

                async function load() {
                    try {
                        const res = await fetch('/api/templates');
                        const list = await res.json();
                        document.body.classList.remove('opacity-40');
                        document.getElementById('template-list').replaceChildren(...list.map(card));
                        document.getElementById('empty').classList.toggle('hidden', list.length > 0);
                    } catch (e) {
                        document.body.classList.add('opacity-40');
                    }
                }
                load();
                setInterval(load, 30000);
            </script>
        </body>
        </html>
        """;
    }

    private static String getListHtml() {
        return """
        <!DOCTYPE html>
        <html lang="ja" class="dark">
        <head>
            <meta charset="UTF-8">
            <meta name="viewport" content="width=device-width, initial-scale=1.0">
            <title>CPane Tasks</title>
            <script src="https://cdn.tailwindcss.com"></script>
            <style>body { background-color: #0d1117; color: #c9d1d9; }</style>
        </head>
        <body class="p-4 font-sans text-sm transition-opacity duration-300">
            <div class="space-y-5">
                <div class="flex items-center justify-between border-b border-gray-800 pb-3">
                    <h1 class="text-sm font-bold text-white flex items-center gap-1.5"><span>🗂️</span> TASKS</h1>
                    <a href="/templates" class="text-[11px] text-blue-400 hover:text-blue-300 font-mono">Templates</a>
                    <span class="text-xs text-green-500 font-mono" id="status-badge">● LIVE</span>
                </div>
                <section>
                    <h2 class="text-[11px] font-semibold text-gray-400 uppercase tracking-wider mb-2">🔥 Active <span id="active-count" class="font-mono"></span></h2>
                    <ul id="active-list" class="space-y-2"></ul>
                    <p id="active-empty" class="text-xs text-gray-600 hidden">No active tasks</p>
                </section>
                <details id="done-section">
                    <summary class="cursor-pointer text-[11px] font-semibold text-gray-400 uppercase tracking-wider mb-2">✅ Done <span id="done-count" class="font-mono"></span></summary>
                    <ul id="done-list" class="space-y-2 mt-2"></ul>
                </details>
            </div>

            <script>
                let tasks = [];

                function ago(iso) {
                    const sec = Math.max(0, Math.floor((Date.now() - new Date(iso).getTime()) / 1000));
                    if (sec < 60) return 'just now';
                    if (sec < 3600) return Math.floor(sec / 60) + ' min ago';
                    if (sec < 86400) return Math.floor(sec / 3600) + ' h ago';
                    return Math.floor(sec / 86400) + ' d ago';
                }

                function row(t) {
                    const [d, n] = t.progress.split('/').map(Number);
                    const pct = n > 0 ? Math.round(d / n * 100) : 0;
                    const li = document.createElement('li');
                    const a = document.createElement('a');
                    a.href = '/tasks/' + encodeURIComponent(t.task);
                    a.className = 'block bg-[#161b22] border border-gray-800 hover:border-blue-500 rounded-lg p-3 shadow-sm';
                    const head = document.createElement('div');
                    head.className = 'flex items-baseline gap-2 min-w-0';
                    const title = document.createElement('span');
                    title.className = 'text-xs font-bold text-white truncate';
                    title.textContent = t.title || t.task;
                    const id = document.createElement('span');
                    id.className = 'font-mono text-[10px] text-gray-500 truncate';
                    id.textContent = t.task;
                    head.append(title);
                    if (t.title) head.append(id);
                    const purpose = document.createElement('div');
                    purpose.className = 'text-xs text-gray-400 mt-1 truncate';
                    purpose.textContent = (t.purpose || '').split('\\n')[0];
                    const meta = document.createElement('div');
                    meta.className = 'flex items-center gap-2 mt-2 text-[11px] font-mono';
                    const bar = document.createElement('div');
                    bar.className = 'flex-1 bg-gray-800 rounded-full h-1.5';
                    const fill = document.createElement('div');
                    fill.className = (t.done ? 'bg-green-500' : 'bg-blue-500') + ' h-1.5 rounded-full';
                    fill.style.width = pct + '%';
                    bar.appendChild(fill);
                    const prog = document.createElement('span');
                    prog.className = 'text-blue-400';
                    prog.textContent = t.progress;
                    const time = document.createElement('span');
                    time.className = 'text-gray-500';
                    time.textContent = ago(t.updatedAt);
                    meta.append(bar, prog, time);
                    a.append(head, purpose, meta);
                    li.appendChild(a);
                    return li;
                }

                function render() {
                    const active = tasks.filter(t => !t.done);
                    const done = tasks.filter(t => t.done);
                    document.getElementById('active-list').replaceChildren(...active.map(row));
                    document.getElementById('done-list').replaceChildren(...done.map(row));
                    document.getElementById('active-count').textContent = '(' + active.length + ')';
                    document.getElementById('done-count').textContent = '(' + done.length + ')';
                    document.getElementById('active-empty').classList.toggle('hidden', active.length > 0);
                }

                const es = new EventSource('/api/tasks/events');
                es.onmessage = (event) => {
                    tasks = JSON.parse(event.data);
                    document.body.classList.remove('opacity-40');
                    const badge = document.getElementById('status-badge');
                    badge.innerText = '● LIVE';
                    badge.className = 'text-xs text-green-500 font-mono';
                    render();
                };
                es.onerror = () => {
                    const badge = document.getElementById('status-badge');
                    badge.innerText = '○ OFFLINE';
                    badge.className = 'text-xs text-red-500 font-mono';
                    document.body.classList.add('opacity-40');
                };
                setInterval(render, 30000); // refresh the relative times
            </script>
        </body>
        </html>
        """;
    }

    private static String getHtmlTemplate() {
        return """
        <!DOCTYPE html>
        <html lang="ja" class="dark">
        <head>
            <meta charset="UTF-8">
            <meta name="viewport" content="width=device-width, initial-scale=1.0">
            <title>CPane Work Context</title>
            <script src="https://cdn.tailwindcss.com"></script>
            <style>body { background-color: #0d1117; color: #c9d1d9; }</style>
        </head>
        <body class="p-4 font-sans text-sm transition-opacity duration-300">
            <div class="space-y-5">
                <div class="flex items-center justify-between border-b border-gray-800 pb-3">
                    <div>
                        <a href="/tasks" class="text-[11px] text-blue-400 hover:text-blue-300 font-mono">← Tasks</a>
                        <h1 class="text-sm font-bold text-white flex items-center gap-1.5 mt-1">
                            <span id="title-text">...</span>
                        </h1>
                        <p id="task-label" class="text-[11px] text-gray-500 font-mono mt-0.5">-</p>
                        <p id="updated-label" class="text-[11px] text-gray-600 font-mono"></p>
                    </div>
                    <span class="text-xs text-green-500 font-mono" id="status-badge">● LIVE</span>
                </div>

                <div id="purpose-card" class="bg-[#161b22] border border-gray-800 rounded-lg p-3.5 shadow-sm hidden">
                    <h2 class="text-[11px] font-semibold text-gray-400 uppercase tracking-wider mb-1.5">🎯 Purpose</h2>
                    <p id="purpose-text" class="text-gray-100 leading-relaxed text-xs whitespace-pre-wrap"></p>
                </div>

                <div class="bg-[#161b22] border border-gray-800 rounded-lg p-3.5 shadow-sm">
                    <h2 class="text-[11px] font-semibold text-gray-400 uppercase tracking-wider mb-1.5">📋 Mission Summary</h2>
                    <p id="summary-text" class="text-gray-100 leading-relaxed text-xs">Loading...</p>
                </div>

                <div class="bg-[#161b22] border border-gray-800 rounded-lg p-3.5 shadow-sm">
                    <div class="flex justify-between items-center mb-2">
                        <h2 class="text-[11px] font-semibold text-gray-400 uppercase tracking-wider">🏁 Mission Status</h2>
                        <span id="progress-text" class="text-[11px] font-mono text-blue-400">0%</span>
                    </div>
                    <div class="w-full bg-gray-800 rounded-full h-1.5 mb-3.5">
                        <div id="progress-bar" class="bg-blue-500 h-1.5 rounded-full transition-all duration-500" style="width: 0%"></div>
                    </div>
                    <ul id="todo-list" class="space-y-2 text-xs"></ul>
                </div>

                <div class="bg-[#161b22] border border-gray-800 rounded-lg p-3.5 shadow-sm">
                    <h2 class="text-[11px] font-semibold text-gray-400 uppercase tracking-wider mb-2.5">💡 Active Workspace Memory</h2>
                    <ul id="memory-list" class="space-y-2 text-xs text-amber-400/90 leading-relaxed"></ul>
                </div>
            </div>

            <script>
                const task = decodeURIComponent(location.pathname.split('/')[2] || '');
                document.getElementById('task-label').innerText = task;
                document.getElementById('title-text').innerText = task;

                let updatedAt = null;
                function ago(iso) {
                    const sec = Math.max(0, Math.floor((Date.now() - new Date(iso).getTime()) / 1000));
                    if (sec < 60) return 'just now';
                    if (sec < 3600) return Math.floor(sec / 60) + ' min ago';
                    if (sec < 86400) return Math.floor(sec / 3600) + ' h ago';
                    return Math.floor(sec / 86400) + ' d ago';
                }
                function renderUpdated() {
                    document.getElementById('updated-label').innerText = updatedAt
                        ? 'Updated ' + new Date(updatedAt).toLocaleTimeString() + ' (' + ago(updatedAt) + ')'
                        : '';
                }
                setInterval(renderUpdated, 30000);

                const es = new EventSource('/api/tasks/' + encodeURIComponent(task) + '/events');
                es.onmessage = (event) => {
                    const data = JSON.parse(event.data);
                    const badge = document.getElementById('status-badge');
                    badge.innerText = '● LIVE';
                    badge.className = 'text-xs text-green-500 font-mono';
                    document.body.classList.remove('opacity-40');
                    updatedAt = data.updatedAt || null;
                    renderUpdated();
                    document.getElementById('title-text').innerText = data.title || task;
                    document.title = (data.title || task) + ' - CPane';
                    document.getElementById('purpose-text').innerText = data.purpose || '';
                    document.getElementById('purpose-card').classList.toggle('hidden', !data.purpose);
                    document.getElementById('summary-text').innerText = data.summary || '';

                    const todoList = document.getElementById('todo-list');
                    todoList.innerHTML = '';
                    let completed = 0;
                    let cancelled = 0;
                    const todos = data.todos || [];
                    todos.forEach(t => {
                        const status = t.status || 'pending';
                        const isDone = status === 'done';
                        const isCancelled = status === 'cancelled';
                        if (isDone) completed++;
                        if (isCancelled) cancelled++;

                        const li = document.createElement('li');
                        li.className = 'flex items-start gap-2';
                        const mark = document.createElement('span');
                        mark.className = isDone ? 'text-green-500' : 'text-gray-500';
                        mark.textContent = isDone ? '✔️' : isCancelled ? '✖' : '⏳';
                        const text = document.createElement('span');
                        text.className = isDone || isCancelled ? 'line-through text-gray-500' : 'text-gray-200';
                        text.textContent = t.todo;
                        li.append(mark, text);
                        todoList.appendChild(li);
                    });

                    const total = todos.length - cancelled;
                    const pct = total > 0 ? Math.round((completed / total) * 100) : 0;
                    document.getElementById('progress-bar').style.width = pct + '%';
                    document.getElementById('progress-text').innerText = pct + '%';

                    const memList = document.getElementById('memory-list');
                    memList.innerHTML = '';
                    (data.memories || []).forEach(m => {
                        const li = document.createElement('li');
                        li.className = 'bg-[#21262d] p-2 rounded border border-amber-900/40';
                        li.innerText = m;
                        memList.appendChild(li);
                    });
                };
                es.onerror = () => {
                    const badge = document.getElementById('status-badge');
                    badge.innerText = '○ OFFLINE';
                    badge.className = 'text-xs text-red-500 font-mono';
                    document.body.classList.add('opacity-40');
                };
            </script>
        </body>
        </html>
        """;
    }
}
