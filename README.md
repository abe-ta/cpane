# cpane

English | [日本語](README.ja.md)

A small local web dashboard that shows what Claude Code is working on in real time: the purpose, a progress summary, a TODO list, and working notes. Keep it in a tall pane next to your terminal (for example the right pane of iTerm2) and follow the AI's progress at a glance. It stays resident at a tiny footprint.

Developer documentation (build, structure, design notes) is in [DEVELOPMENT.md](DEVELOPMENT.md) (Japanese).

## Getting started

### 1. Run it

```bash
docker run -d --name cpane --restart unless-stopped \
  -p 127.0.0.1:8765:8765 -e CPANE_DATA_DIR=/data -v cpane-data:/data \
  ghcr.io/abe-ta/cpane:latest
```

Open <http://localhost:8765/tasks> to see the task list.

- Task data is kept in the volume `cpane-data`, so it survives re-creating the container.
- To change the port, use `-p 127.0.0.1:<port>:8765`.
- Stop: `docker stop cpane` / Remove: `docker rm -f cpane`
- To build from source instead, see [DEVELOPMENT.md](DEVELOPMENT.md).

### 2. Connect Claude Code

Register cpane as an MCP server. It goes into your user settings, so it works from any directory.

```bash
claude mcp add --scope user --transport http cpane http://localhost:8765/mcp
```

Or add it to your settings file directly:

```json
{"mcpServers": {"cpane": {"type": "http", "url": "http://localhost:8765/mcp"}}}
```

Once connected, Claude Code can update the dashboard with these tools:

| Tool | Description |
|---|---|
| `update_dashboard` | Update `title` / `purpose` / `summary` / `todos` / `memories` (omitted fields are left as they are). The result includes the `url` of the task page |
| `add_todo` | Add a TODO |
| `set_todo_status` | Change a TODO's status (`pending` / `done` / `cancelled`). Select it by `index` (1-based) or `match` (part of its text) |
| `add_memory` | Add a working note |
| `save_template` | Create or update a task template (`name`, `description`, `todos`). An existing template with the same name is replaced |
| `list_templates` / `get_template` | List templates / read one |
| `delete_template` | Delete a template (tasks that used it are unchanged) |
| `apply_template` | Append all of a template's TODOs to a task as `pending`. The task needs a `title` first |
| `rename_task` | Change a task ID (`task`, `new_task`). Fails if the new ID already exists. The result includes the new `url` |
| `list_tasks` | List tasks, newest first. Only unfinished tasks by default; filter with `include_done` and `prefix` |
| `get_task` | Read a task's full state (to resume work). The result includes the `url` |

All tools except `list_tasks` require `task` (the task ID).

### 3. Tell Claude Code how to use it (recommended)

Add rules to your `CLAUDE.md`, such as "set `title` and `purpose` first for a new task" and "update the TODOs every time a step is finished", and Claude Code will keep the dashboard up to date on its own.

### 4. (Optional) Install the `/cpane` skill

A skill that syncs the dashboard with the current conversation and work, fixing anything that was not reflected. Call it with `/cpane`. You can read it at [.agents/skills/cpane/SKILL.md](.agents/skills/cpane/SKILL.md) (Japanese).

```bash
mkdir -p ~/.claude/skills/cpane && curl -fsSL \
  https://raw.githubusercontent.com/abe-ta/cpane/main/.agents/skills/cpane/SKILL.md \
  -o ~/.claude/skills/cpane/SKILL.md
```

## Screens

| URL | Content |
|---|---|
| `/tasks` | Task list, split into an active section and a done section (collapsed), newest update first. Each row shows the title (dark) and task ID (light), the first line of the purpose, the TODO progress, and the relative time of the last update. Click a row to open the task |
| `/templates` | Task templates and their contents (read-only). Also reachable from the header of the task list |
| `/tasks/{id}` | Task detail. The header shows the title, task ID, time of the last update, and a link back to the task list. Below are four cards: Purpose (hidden if not set) / Mission Summary / Mission Status (TODOs and a progress bar) / Active Workspace Memory |

Both screens update automatically. If the connection to the server is lost, the screen dims; it returns to normal when the connection is restored.

## Tasks and TODOs

- Work is managed per "task". Use `<working directory name>-<task name>` as the task ID.
- A task has these fields:
  - `title`: the task title (required; a task without a title cannot be updated)
  - `purpose`: purpose, background, and goal (rarely changes)
  - `summary`: progress summary (how far along the work is)
  - `todos`: the TODO list (text `todo` and state `status`)
  - `memories`: notes on assumptions and things to watch out for
- A TODO's `status` is `pending`, `done`, or `cancelled`. It defaults to `pending`.
- Progress is `done / (all - cancelled)`. Cancelled TODOs are not counted.
- A task is done when it has no `pending` TODOs and at least one `done` TODO (a task where everything is cancelled is not done). Adding a TODO makes it unfinished again.
- Only tasks that have been updated at least once appear in the list. Opening a page does not create a task.

## Task templates

TODOs common to every task (self-review, opening a PR, verification, and so on) can be saved as templates.

- A template is a name, a description, and a list of TODO texts. Save as many as you like, one per kind of task.
- Ask Claude Code to create, update, or delete them (`save_template` / `delete_template`). Example: "Save a template for ticket work with: self-review, open a PR, review the PR, ..."
- Use `apply_template` to add a template's TODOs to the end of a task. Mark items that do not apply as `cancelled` so they are not counted in progress.
- `/templates` shows the saved templates (read-only).

## Data storage

- Each task is saved as one JSON file, on every update. Each template is saved as one file too, in the same volume. Data survives stopping and re-creating the container (Docker volume `cpane-data`).
- Delete files you no longer need from the volume by hand. Nothing is removed automatically.

## HTTP API (for scripts)

| Method and path | Description |
|---|---|
| `GET /api/tasks` | List tasks (JSON) |
| `POST /api/tasks/{id}` | Update with `title` / `purpose` / `summary` / `todos` / `memories` as JSON (omitted fields are left as they are; the resulting state needs a `title`) |
| `GET /api/tasks/events` | SSE stream of the task list |
| `GET /api/templates` / `GET /api/templates/{name}` | List templates / read one |
| `PUT /api/templates/{name}` | Create or update a template (`{"description": "...", "todos": ["..."]}`) |
| `DELETE /api/templates/{name}` | Delete a template |
| `GET /api/tasks/{id}/events` | SSE stream of one task |

A `todos` item looks like `{"todo": "text", "status": "pending"}`.

## iTerm2 tab (optional)

Create a new tab with Claude Code on the left, the dashboard (a browser pane) on the top right, and a terminal on the bottom right. It uses the "Browser" profile of iTerm2 3.7 or later.

1. Copy `iterm2/cpane-browser.dynamic-profile.json` to `~/Library/Application Support/iTerm2/DynamicProfiles/`. This creates the profile `CPane Browser`, which always opens `http://localhost:8765/tasks`.
2. Run `iterm2/cpane-tab.sh [directory]`. It starts `claude` in the left pane in that directory and opens the bottom-right terminal there too. If you omit the directory, it asks for one (press Enter without typing to use the current directory).
3. To call it from anywhere, put a symlink in a directory on your PATH. Example: `ln -s "$(pwd)/iterm2/cpane-tab.sh" ~/.local/bin/cpane-tab`

Adjust the pane widths by dragging after the tab is created.

## Notes

- This server is meant to be used only from your own Mac. MCP requests whose `Origin` is not localhost are rejected.

## License

MIT. See [LICENSE](LICENSE).
