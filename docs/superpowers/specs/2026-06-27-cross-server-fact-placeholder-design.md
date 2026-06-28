# Cross-server fact placeholder — design

**Date:** 2026-06-27
**Status:** Implemented, then simplified — see update note below.

> **Update (2026-06-28):** the name→id catalog described below was dropped at the user's request. The
> placeholder now takes the entry **id** directly (`%inkwell_fact_<entryId>%`) and reads the value from the
> already-loaded fact cache, so `MongoFactCatalog`, `FactCatalogPublisher`, the consumer-side catalog
> refresh, and the `catalog_collection` / `catalog_refresh_seconds` config were removed. The `fact_catalog`
> toggle became `fact_placeholder`. Everything below about the catalog is historical context.

## Problem

On a Typewriter network, a fact's **value** already follows the player across servers (Inkwell loads it
into Typewriter's fact cache on pre-login, on every server). But a fact can only be *read/displayed*
through a `ReadableFactEntry` defined in that server's loaded content (pages). A hub/lobby that does not
run the floor's quest content has no such entry, so `/tw facts query <name>` answers
`Could not find entry`, even though the value is sitting in the hub's cache.

The user wants a floor fact (e.g. `p1_p01_kill_objective_statut`) to be **displayable on the hub** for
players (scoreboard / hologram / TAB) **without copying or merging Typewriter pages between servers**.

### Confirmed constraints (verified against Typewriter `engine-paper:0.9.0` bytecode)

- `FactEntry.identifier(player)` builds `FactId(entry.id, GroupId(player.uuid))`. The storage key is the
  entry's generated **id**, never its name. Inkwell stores facts as `<entryId>|<groupId>`.
- `/tw facts query <name>` resolves the entry by **name** via `Query.findWhere(ReadableFactEntry::class)`,
  then `readForPlayersGroup(player)`. With no matching entry in loaded content → "Could not find entry".
- Therefore a server that lacks the entry knows neither the entry's **id** (so it cannot index the cache)
  nor the **name→id** mapping. That mapping must be supplied out-of-band.

## Goal / non-goals

**Goal:** Expose a persisted fact's value on any server — including servers without the defining entry —
as a PlaceholderAPI placeholder, for the **online player being rendered**, with no page duplication.

**Non-goals (explicitly out of scope for this work):**

- Reading values for **offline players** or **other players** (leaderboards). Requires a Mongo read per
  lookup; not included. The placeholder serves the rendered (online) player only.
- Making Typewriter itself "know" the fact on the hub (conditions, dialogue, audiences). No synthetic
  entry injection into Typewriter's entry registry.
- A chat command. Placeholder only.
- Shading PlaceholderAPI (it is a runtime-provided plugin).

## Key insight

For the **online player being rendered**, the value is already in the local Typewriter fact cache
(Inkwell's `FactSessionSync.loadInto` puts *all* of the player's persisted facts into the cache on
pre-login, regardless of whether the entry is defined on this server). So the value source at render time
is the in-memory cache — **no Mongo I/O per placeholder render**. The only missing piece on a
content-less server is the **name → entryId** mapping, which we sync through Mongo as a small catalog.

## Architecture

Two independent concerns, mirroring Inkwell's existing modular storage helpers
(`MongoPageSync`, `MongoFileSync`, `FactSessionSync`):

```
Floor server (has entries)                 Hub server (no entries)
──────────────────────────                 ───────────────────────
FactCatalogPublisher                        catalog cache (name→id), refreshed periodically
  scan Query.find<PersistableFactEntry>       from fact_catalog collection
  → {entryId → name}                        InkwellPlaceholderExpansion
  → MongoFactCatalog.publish (UPSERT-ONLY)    %inkwell_fact_<name>%
        │                                       name → entryId (catalog cache)
        ▼                                        → value from Typewriter fact cache (reflection)
   Mongo `fact_catalog`  ───────────────────►    → render
   { _id: entryId, name }
```

Every server runs **both** roles (symmetric). A server publishes whatever persistable fact entries it has
(none/few on a hub — harmless) and consumes the union for its placeholders. The floor server's own
placeholders work the same way.

## Components

### 1. `MongoFactCatalog` (new — `storage/`)

Collection `fact_catalog`, one document per fact entry: `{ _id: <entryId>, name: <entryName> }`.

- `suspend fun publish(idToName: Map<String, String>)` — bulk **upsert-only**, never deletes. Empty map
  is a no-op. **Rationale:** identical to the facts/pages safety rule — a server that lacks an entry must
  never prune it from the shared catalog, or it would erase other servers' entries (the page-pruning
  hazard, avoided here by design).
- `suspend fun loadAll(): Map<String, String>` — returns **name → entryId**. On a duplicate name (should
  not happen for distinct entries), last wins; log at most once.
- `data class CatalogDocument(@BsonId val id: String, val name: String)`.

### 2. `FactCatalogPublisher` (new)

Builds `{ entry.id → entry.name }` from `Query.find<PersistableFactEntry>()` and calls
`MongoFactCatalog.publish`.

- **Why `PersistableFactEntry` (not all `ReadableFactEntry`)**: only persisted facts travel via Inkwell
  and land in the hub's cache, so only those can ever render a real value. Publishing non-persistable
  (dynamic/computed) facts would advertise names the hub can never resolve to a value.
- **Change detection:** keep the last published map in memory; skip the Mongo write when unchanged
  (entries change rarely — idle cycles are free).
- **Triggers:** (a) a periodic task every `catalog_refresh_seconds` (self-healing — covers the startup
  race where Typewriter has not finished loading content yet, since an empty scan simply no-ops and the
  next tick succeeds); (b) immediately on `StagingChangeEvent` (PUBLISHED) so edits propagate at once.
- Mongo write runs off the main thread (async task → `runBlocking`), like the existing fact sync.

### 3. Consumer-side catalog cache

An in-memory `@Volatile` `Map<String, String>` (name → entryId) on each server.

- Loaded at enable and refreshed every `catalog_refresh_seconds` (async).
- On Mongo failure, the previous map is retained (no flapping).

### 4. `InkwellPlaceholderExpansion` (new — extends PlaceholderAPI `PlaceholderExpansion`)

- Identity: `getIdentifier() = "inkwell"`, version from plugin, `persist() = true` (survives PAPI reload).
- `onPlaceholderRequest(player: Player?, params: String): String?`
  1. `player == null` → return the configured default.
  2. `params` must match `fact_<name>`; otherwise return `null` (not ours). `name` is the full remainder
     after `fact_` (names contain underscores — take everything).
  3. `entryId = catalogCache[name]` — if absent, return the default.
  4. `value = factCache lookup for (entryId, player.uniqueId)` — if absent, return the default.
  5. return `value.toString()`.
- Registered in `onEnable` only when `storage.fact_catalog` is enabled **and** PlaceholderAPI is present.

### 5. Shared fact-cache accessor (small refactor)

`FactSessionSync` already reaches `FactDatabase.cache` by guarded reflection. Extract that into a shared
helper (e.g. `FactCacheAccess`) exposing:

- `reflect(logger): MutableMap<FactId, FactData>?` (the existing logic, moved).
- `read(cache, entryId, uuid): Int?` — find the value by scanning for
  `key.entryId == entryId && key.groupId.id == uuid.toString()`. Cache is small (online players only); an
  O(n) scan per render is negligible (an O(1) keyed lookup is a possible later optimisation but is awkward
  because `FactId`'s constructor is private). `FactSessionSync` keeps its current behaviour, now calling
  the shared helper, so existing tests stay green.

### 6. Config (`DatabaseConfig` + `config.yml`)

```yaml
database:
  catalog_collection: "fact_catalog"   # name↔id catalog for cross-server fact display
storage:
  fact_catalog: true                   # publish the catalog + register the %inkwell_fact_…% placeholder
  catalog_refresh_seconds: 300         # how often each server reloads the name→id map (and republishes)
  fact_placeholder_default: "0"        # value returned when the fact is unknown/unset
```

New `DatabaseConfig` fields: `catalogCollection`, `persistFactCatalog`, `catalogRefreshSeconds`,
`factPlaceholderDefault`. Defaults preserve current behaviour when the keys are absent.

**Dependency note:** the placeholder reads the fact cache populated by fact persistence, so the consuming
server must also run with `storage.facts: true`. Documented in README/config comments.

### 7. Build & manifest

- `build.gradle.kts`: add repo `https://repo.extendedclip.com/releases/` and
  `compileOnly("me.clip:placeholderapi:2.11.6")`. Not shaded (runtime-provided).
- `plugin.yml`: add `softdepend: [PlaceholderAPI]` (keep `depend: [Typewriter]`).

## Data flow (end to end)

1. **Floor server** periodically / on publish: scans its persistable fact entries → upserts
   `{id, name}` into `fact_catalog` (union grows; nothing pruned). It also writes fact **values**
   (existing behaviour).
2. **Hub** at startup + every `catalog_refresh_seconds`: loads name→id map from `fact_catalog`.
3. **Player joins hub**: `FactSessionSync.loadInto` loads all their persisted facts into the local cache.
4. **Scoreboard/hologram renders** `%inkwell_fact_p1_p01_kill_objective_statut%` for that player:
   name → entryId (memory map) → value (local cache) → `"1"`. No Mongo at render.

## Error handling

- **Mongo unreachable:** publisher logs and skips; consumer keeps its last map; placeholder returns the
  default. Consistent with Inkwell's existing "log and continue, no retry" stance.
- **PlaceholderAPI absent:** expansion not registered; a single info/warning line at enable.
- **Reflection blocked** (future Typewriter renames `FactDatabase.cache`): the shared accessor returns
  `null`; placeholder returns the default; the existing severe-log guard fires once. Cross-server facts
  and the placeholder degrade together, neither crashes.
- **Unknown name / unset value:** the configured default (`"0"`).

## Testing

- `MongoFactCatalog` (Testcontainers): `publish` is upsert-only — two publishes with **disjoint** id sets
  leave the **union** present (proves no cross-server pruning); `loadAll` returns name→id.
- `FactCatalogPublisher`: builds the map from a stubbed entry set; change-detection skips an unchanged
  republish; empty scan is a no-op.
- Placeholder resolution (pure logic over a fake catalog map + fake cache): known name → value;
  unknown name → default; unset value → default; `null` player → default; `params` not starting with
  `fact_` → `null`.
- Existing `FactSessionSyncTest` / `DbFactStorageTest` / `MongoPageSyncTest` stay green after the
  fact-cache accessor extraction.

## Files touched

New:
- `src/main/kotlin/fr/perrier/inkwell/storage/MongoFactCatalog.kt`
- `src/main/kotlin/fr/perrier/inkwell/storage/FactCatalogPublisher.kt`
- `src/main/kotlin/fr/perrier/inkwell/storage/FactCacheAccess.kt` (extracted reflection + read helper)
- `src/main/kotlin/fr/perrier/inkwell/InkwellPlaceholderExpansion.kt`
- tests for the above

Changed:
- `config/DatabaseConfig.kt` (new fields)
- `InkwellModule.kt` (provide `MongoFactCatalog` when enabled)
- `InkwellPlugin.kt` (wire publisher + consumer refresh + register expansion; reuse `StagingPublishListener`
  or add a catalog trigger)
- `FactSessionSync.kt` (use the shared `FactCacheAccess`)
- `src/main/resources/config.yml`, `src/main/resources/plugin.yml`
- `build.gradle.kts`
- `README.md` (document the placeholder + the `facts: true` dependency)
```
