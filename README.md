# Inkwell

> MongoDB persistence layer for [Typewriter](https://github.com/gabber235/Typewriter) — facts, pages, and snippets.

Inkwell stores Typewriter's state in **MongoDB** instead of local files, so it survives on ephemeral
or networked Minecraft servers (e.g. CloudNet) where the local disk is wiped between restarts. Player
**facts are shared per-player across the whole network**: change a fact on one server and it follows
the player to the next.

## Features

- **Facts** → MongoDB, per-player, network-shared. Loaded when a player connects, written instantly on
  gameplay changes, and saved on quit / shutdown.
- **Pages** → MongoDB. The published Typewriter content is restored to disk before Typewriter reads it
  and pushed back whenever you publish.
- **Snippets** → `snippets.yml` synced to MongoDB.
- **Fact placeholders** → read any persisted fact on *any* server (even one without the defining page)
  via PlaceholderAPI: `%inkwell_fact_<name>%`. A small `fact_catalog` collection syncs each fact's
  name→id; the value comes from the player's already-loaded fact cache (no per-render database hit).
- **Per-feature toggles** — enable only what you need; anything disabled stays on local disk (Typewriter's
  default behaviour).

## Requirements

- Paper **1.21.x**
- Typewriter **0.9.0-beta-171** (engine-paper 0.9.0)
- A reachable **MongoDB** instance (shared by all servers on the network)

## Installation

1. Build the jar:
   ```bash
   ./gradlew shadowJar
   ```
2. Drop `build/libs/inkwell-1.0.0-all.jar` into `plugins/`, alongside Typewriter.
3. Start the server once to generate `plugins/Inkwell/config.yml`.
4. Set your Mongo URI in the config, then restart.

## Configuration

`plugins/Inkwell/config.yml`:

```yaml
database:
  uri: "mongodb://localhost:27017"   # or a full Atlas URI
  name: "inkwell"                    # database name
  facts_collection: "facts"          # player facts
  pages_collection: "pages"          # published pages (one document per page)
  files_collection: "files"          # raw file blobs (e.g. snippets.yml)
  typewriter_folder: "Typewriter"    # Typewriter's data folder, sibling of plugins/Inkwell
  timeout_ms: 5000

# Enable/disable what is persisted to MongoDB. Disabled features stay on local disk.
storage:
  facts: true
  pages: true
  snippets: true
  # How often (seconds) each online player's facts are reconciled to MongoDB. This is what makes
  # command changes (/tw facts set|add|reset) propagate across servers — gameplay changes are already
  # instant. Only actual changes are written, so idle cycles are cheap. 0 disables periodic syncing.
  fact_sync_interval_seconds: 3
```

## How it works

Inkwell loads **after** Typewriter (`depend: [Typewriter]`) and overrides Typewriter's `FactStorage`
Koin binding with a MongoDB-backed implementation. Pages and snippets, which Typewriter reads straight
from disk, are synced around its read/write lifecycle.

### Facts (per-player, network-shared)

Typewriter keeps facts in an in-memory cache and only flushes periodically, which doesn't fit a network.
Inkwell makes facts follow the player:

| Moment | Action |
|--------|--------|
| Player pre-login | Load that player's facts from MongoDB into Typewriter's cache |
| Gameplay change (action/dialogue) | **Write-through**: persisted to MongoDB instantly |
| Command change (`/tw facts set\|add\|reset`) | Reconciled by a periodic per-player sync (`fact_sync_interval_seconds`) |
| Player quit / server stop | Reconcile the player's facts and evict them from the cache |

The split exists because gameplay changes fire a Typewriter trigger (instant), while commands write
directly and don't — so a lightweight periodic reconcile (skipping unchanged players) covers them. This
also wins the proxy server-switch race: the value is in the DB before the target server reads it.

### Pages & snippets

Typewriter's runtime reads `pages/*.json` (and `snippets.yml`) directly from disk, so Inkwell restores
them from MongoDB **before** Typewriter loads, and pushes them back when you publish
(`StagingChangeEvent`) and on shutdown. MongoDB is the source of truth; on first run an existing local
copy is seeded into the database.

### Fact placeholders (cross-server display)

`/tw facts query <name>` only works where the fact's **entry** is defined (i.e. its page is present), so a
hub that doesn't run a floor's quest content answers `Could not find entry` even though the value followed
the player. To display such facts without copying pages between servers, enable `storage.fact_catalog` and
use PlaceholderAPI:

```
%inkwell_fact_<name>%      e.g. %inkwell_fact_p1_p01_kill_objective_statut%
```

Servers that define the entries publish a `name → id` catalog to MongoDB (upsert-only — a server never
prunes entries it doesn't have). Any server resolves the name to an id from that catalog and reads the
value straight from the connecting player's loaded fact cache. The consuming server must also run with
`storage.facts: true`. Returns `fact_placeholder_default` (default `"0"`) when the fact is unknown
network-wide or unset for the player. The placeholder serves the **online player being rendered**; offline
players / other-player leaderboards are out of scope.

## Data model

**Facts** — one document per `(entryId, groupId)`:

```json
{
  "_id": "quest_stage|550e8400-e29b-41d4-a716-446655440000",
  "entryId": "quest_stage",
  "groupId": "550e8400-e29b-41d4-a716-446655440000",
  "value": 5,
  "lastUpdate": "2026-05-23T10:30:00"
}
```

`groupId` is the player UUID for per-player facts, or a logical id (`"team_alpha"`, …) for group facts.

**Pages** — one document per page: `{ "_id": "<pageId>", "json": "<raw page json>" }`
**Files** — one document per synced file: `{ "_id": "snippets.yml", "content": "<raw text>" }`

## Verifying it works

On startup the log should show:

```
[Inkwell] Inkwell Koin module loaded (facts=true, pages=true, snippets=true)
[Inkwell] MongoFactStorage initialised (db=inkwell, collection=facts)
[Inkwell] Restored N page(s) from MongoDB into .../Typewriter/pages
[Inkwell] enabled
```

When a player connects/leaves you'll see `Loaded N fact(s) for <uuid>` / `Synced N fact(s) for <uuid>`.

## Build & test

```bash
./gradlew shadowJar   # shaded jar (MongoDB driver embedded & relocated)
./gradlew test        # integration tests (Docker required — uses Testcontainers)
```

Stack: Kotlin 2.3.20, JDK 21, Gradle 9.5, MongoDB Kotlin Coroutine driver 5.2.

## Notes & limitations

- **Named-group facts** (shared groups, not the default per-player scope) are not loaded on join; they
  only ride the periodic sync.
- **Latency**: gameplay fact changes propagate instantly; command changes within
  `fact_sync_interval_seconds` (default 3 s).
- **Reflection**: facts are synced through Typewriter's private `FactDatabase` cache via reflection. It
  is guarded — if a future Typewriter renames the field, per-player sync disables itself with a log
  warning rather than crashing.
- **No retry** on a MongoDB outage: errors are logged and the server keeps running, but data isn't
  persisted while the database is unreachable.
- **Hot reload (PlugMan / `/reload`)**: works and won't lose facts — `onDisable` flushes every online
  player before the plugin unloads. Inkwell deliberately does **not** close the MongoDB connection on a
  runtime disable: Typewriter resolves Inkwell's `FactStorage` once via `by lazy` at *its own* startup
  and caches it (`FactDatabase.storage`), so closing the client would leave that cached binding pointing
  at a dead connection (`Mongo storeFacts failed: state should be: open`). Leaving it open keeps
  Typewriter writing. **Caveat:** because that binding is cached, reloading Inkwell **alone** does not
  re-point Typewriter at freshly-loaded code/config, and each reload leaves the previous load's
  connection around until the JVM stops. For a clean state — and to pick up new code/config in the
  Typewriter hook — **restart the server** (or reload Typewriter alongside Inkwell).

## License

MIT.
