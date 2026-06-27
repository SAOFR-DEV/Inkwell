# Cross-server fact placeholder Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Expose a persisted Typewriter fact's value on any server — including servers without the defining page — as a PlaceholderAPI placeholder `%inkwell_fact_<name>%`, with no page duplication.

**Architecture:** A small Mongo-synced catalog maps each fact entry's generated `id` to its human `name` (upsert-only, never pruned). Servers that have the entries publish the catalog; any server resolves `name → id` from it, then reads the value from Typewriter's already-loaded in-memory fact cache (Inkwell loads every connecting player's facts there regardless of whether the entry is defined locally). No Mongo I/O at render time.

**Tech Stack:** Kotlin 2.3.20, JDK 21, Gradle, MongoDB Kotlin Coroutine driver 5.2, Typewriter engine-paper/engine-core 0.9.0, PlaceholderAPI 2.11.6 (compileOnly), JUnit 5 + MockK + Testcontainers.

## Global Constraints

- Package root: `fr.perrier.inkwell`. Match existing file style (KDoc on classes, `runCatching { … }.onFailure { logger.warning(...) }`).
- **Upsert-only rule:** any Mongo write that a content-less server may perform MUST NOT delete documents it doesn't know about (a hub must never prune another server's catalog/fact data). Mirrors `MongoFactStorage.storeFacts`.
- PlaceholderAPI is a runtime-provided plugin: `compileOnly` dependency, `softdepend` in `plugin.yml`, never shaded.
- Do NOT shade the Kotlin runtime / coroutines-core / serialization (already excluded in `build.gradle.kts`). Mongo + bson stay shaded & relocated.
- Mongo I/O is `suspend` + `withContext(IO)`; main-thread Bukkit tasks must offload Mongo to async tasks.
- The placeholder consuming server must run with `storage.facts: true` (its value source is the fact cache populated by fact persistence).
- New `DatabaseConfig` fields MUST have Kotlin default values so the existing `DbFactStorageTest` constructor call keeps compiling.

---

### Task 1: Foundation — dependency, config fields, manifest

**Files:**
- Modify: `build.gradle.kts` (repositories + dependencies)
- Modify: `src/main/kotlin/fr/perrier/inkwell/config/DatabaseConfig.kt`
- Modify: `src/main/resources/config.yml`
- Modify: `src/main/resources/plugin.yml`

**Interfaces:**
- Produces: `DatabaseConfig.catalogCollection: String`, `DatabaseConfig.persistFactCatalog: Boolean`, `DatabaseConfig.catalogRefreshSeconds: Long`, `DatabaseConfig.factPlaceholderDefault: String`.

- [ ] **Step 1: Add the PlaceholderAPI repo + dependency**

In `build.gradle.kts`, add the repository inside the `repositories { … }` block:

```kotlin
    maven("https://repo.extendedclip.com/releases/") { name = "placeholderapi" }
```

And in `dependencies { … }`, next to the other `compileOnly` Paper/Typewriter lines:

```kotlin
    compileOnly("me.clip:placeholderapi:2.11.6")
```

- [ ] **Step 2: Add the config fields**

In `DatabaseConfig.kt`, add four fields to the data class (after `authSource`, all with defaults):

```kotlin
    val authSource: String? = null,
    // Cross-server fact display. The catalog maps each fact entry's generated id to its name so a
    // server without the defining page can resolve a fact by name. Upsert-only, network-shared.
    val catalogCollection: String = "fact_catalog",
    val persistFactCatalog: Boolean = true,
    val catalogRefreshSeconds: Long = 300,
    val factPlaceholderDefault: String = "0",
) {
```

In the `from()` builder, add the parsing lines (after `authSource = …`):

```kotlin
                catalogCollection = section.getString("catalog_collection") ?: "fact_catalog",
                persistFactCatalog = storage?.getBoolean("fact_catalog", true) ?: true,
                catalogRefreshSeconds = storage?.getLong("catalog_refresh_seconds", 300L) ?: 300L,
                factPlaceholderDefault = storage?.getString("fact_placeholder_default") ?: "0",
```

- [ ] **Step 3: Document the keys in `config.yml`**

In `src/main/resources/config.yml`, under `database:` add (after `files_collection`):

```yaml
  # Collection mapping each fact entry's id to its name, so a server without a page can still resolve a
  # fact by name for display (PlaceholderAPI). Upsert-only and shared across the network.
  catalog_collection: "fact_catalog"
```

Under `storage:` add (after `snippets: true`):

```yaml
  # Publish this server's fact-entry names to the catalog AND register the %inkwell_fact_<name>%
  # placeholder. The consuming server must also have facts: true (the value comes from the fact cache).
  fact_catalog: true
  # How often (seconds) each server republishes its catalog and reloads the name->id map.
  catalog_refresh_seconds: 300
  # Value returned by %inkwell_fact_<name>% when the fact is unknown on the network or unset for the player.
  fact_placeholder_default: "0"
```

- [ ] **Step 4: Add the soft dependency**

In `src/main/resources/plugin.yml`, after the `depend:` block add:

```yaml
softdepend:
  - PlaceholderAPI
```

- [ ] **Step 5: Verify it compiles**

Run: `./gradlew compileKotlin compileTestKotlin`
Expected: `BUILD SUCCESSFUL` (the new fields have defaults, so existing code/tests compile unchanged).

- [ ] **Step 6: Commit**

```bash
git add build.gradle.kts src/main/kotlin/fr/perrier/inkwell/config/DatabaseConfig.kt src/main/resources/config.yml src/main/resources/plugin.yml
git commit -m "feat: add fact-catalog config + PlaceholderAPI dependency"
```

---

### Task 2: `MongoFactCatalog` storage

**Files:**
- Create: `src/main/kotlin/fr/perrier/inkwell/storage/MongoFactCatalog.kt`
- Test: `src/test/kotlin/fr/perrier/inkwell/storage/MongoFactCatalogTest.kt`

**Interfaces:**
- Consumes: `DatabaseConfig.catalogCollection` (Task 1).
- Produces:
  - `class MongoFactCatalog(database: MongoDatabase, config: DatabaseConfig, logger: Logger)`
  - `suspend fun publish(idToName: Map<String, String>)` — upsert-only, empty = no-op.
  - `suspend fun loadAll(): Map<String, String>` — returns **name → entryId**.
  - `data class CatalogDocument(@BsonId val id: String, val name: String)`

- [ ] **Step 1: Write the failing test**

Create `src/test/kotlin/fr/perrier/inkwell/storage/MongoFactCatalogTest.kt`:

```kotlin
package fr.perrier.inkwell.storage

import com.mongodb.kotlin.client.coroutine.MongoClient
import fr.perrier.inkwell.config.DatabaseConfig
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.testcontainers.containers.MongoDBContainer
import org.testcontainers.utility.DockerImageName
import java.util.logging.Logger

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MongoFactCatalogTest {

    private val mongo = MongoDBContainer(DockerImageName.parse("mongo:7"))
    private lateinit var client: MongoClient
    private lateinit var catalog: MongoFactCatalog

    @BeforeAll
    fun setUp() {
        mongo.start()
        val config = DatabaseConfig(
            uri = mongo.replicaSetUrl,
            databaseName = "test",
            factsCollection = "facts",
            pagesCollection = "pages",
            filesCollection = "files",
            typewriterFolder = "Typewriter",
            timeoutMs = 5000,
            persistFacts = true,
            persistPages = true,
            persistSnippets = true,
            factSyncIntervalSeconds = 3,
            catalogCollection = "fact_catalog",
        )
        client = MongoClient.create(config.uri)
        catalog = MongoFactCatalog(
            client.getDatabase(config.databaseName),
            config,
            Logger.getLogger("MongoFactCatalogTest"),
        )
    }

    @AfterAll
    fun tearDown() {
        client.close()
        mongo.stop()
    }

    @Test
    fun `publish is upsert-only and unions across servers`() = runTest {
        catalog.publish(mapOf("id_a" to "fact_a", "id_b" to "fact_b"))
        // A second server that only knows id_b must NOT prune id_a from the shared catalog.
        catalog.publish(mapOf("id_b" to "fact_b"))

        val all = catalog.loadAll()
        assertEquals("id_a", all["fact_a"])
        assertEquals("id_b", all["fact_b"])
    }

    @Test
    fun `loadAll maps name to id`() = runTest {
        catalog.publish(mapOf("xyz123" to "quest_stage"))
        assertEquals("xyz123", catalog.loadAll()["quest_stage"])
    }

    @Test
    fun `publish of an empty map is a no-op`() = runTest {
        catalog.publish(emptyMap())
        assertNull(catalog.loadAll()["never_published_name"])
    }
}
```

- [ ] **Step 2: Run the test to verify it fails**

Run: `./gradlew test --tests "fr.perrier.inkwell.storage.MongoFactCatalogTest"`
Expected: FAIL — compilation error, `MongoFactCatalog` does not exist.

- [ ] **Step 3: Implement `MongoFactCatalog`**

Create `src/main/kotlin/fr/perrier/inkwell/storage/MongoFactCatalog.kt`:

```kotlin
package fr.perrier.inkwell.storage

import com.mongodb.client.model.Filters
import com.mongodb.client.model.ReplaceOneModel
import com.mongodb.client.model.ReplaceOptions
import com.mongodb.kotlin.client.coroutine.MongoCollection
import com.mongodb.kotlin.client.coroutine.MongoDatabase
import fr.perrier.inkwell.config.DatabaseConfig
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withContext
import org.bson.codecs.pojo.annotations.BsonId
import java.util.logging.Logger

/**
 * A network-shared catalog mapping each fact entry's generated id to its human name, so a server that
 * doesn't define an entry (e.g. a hub) can still resolve a fact by name for display. One document per
 * entry: `{ _id: <entryId>, name: <entryName> }`.
 *
 * [publish] is UPSERT-ONLY and never deletes: a server that lacks an entry must not prune it from the
 * shared catalog — exactly like [MongoFactStorage.storeFacts] never wipes other servers' facts.
 */
class MongoFactCatalog(
    private val database: MongoDatabase,
    private val config: DatabaseConfig,
    private val logger: Logger,
) {
    private val collection: MongoCollection<CatalogDocument> by lazy {
        database.getCollection(config.catalogCollection, CatalogDocument::class.java)
    }

    suspend fun publish(idToName: Map<String, String>) {
        if (idToName.isEmpty()) return
        withContext(IO) {
            runCatching {
                collection.bulkWrite(
                    idToName.map { (id, name) ->
                        ReplaceOneModel(
                            Filters.eq("_id", id),
                            CatalogDocument(id, name),
                            ReplaceOptions().upsert(true),
                        )
                    },
                )
            }.onFailure { logger.warning("Mongo fact-catalog publish failed: ${it.message}") }
        }
    }

    suspend fun loadAll(): Map<String, String> = withContext(IO) {
        runCatching {
            collection.find().toList().associate { it.name to it.id }
        }.getOrElse {
            logger.warning("Mongo fact-catalog loadAll failed: ${it.message}")
            emptyMap()
        }
    }

    data class CatalogDocument(
        @BsonId val id: String,
        val name: String,
    )
}
```

- [ ] **Step 4: Run the test to verify it passes**

Run: `./gradlew test --tests "fr.perrier.inkwell.storage.MongoFactCatalogTest"`
Expected: PASS (3 tests). Requires Docker for Testcontainers.

- [ ] **Step 5: Commit**

```bash
git add src/main/kotlin/fr/perrier/inkwell/storage/MongoFactCatalog.kt src/test/kotlin/fr/perrier/inkwell/storage/MongoFactCatalogTest.kt
git commit -m "feat: add MongoFactCatalog (upsert-only name<->id store)"
```

---

### Task 3: `FactCatalogPublisher`

**Files:**
- Create: `src/main/kotlin/fr/perrier/inkwell/storage/FactCatalogPublisher.kt`
- Test: `src/test/kotlin/fr/perrier/inkwell/storage/FactCatalogPublisherTest.kt`

**Interfaces:**
- Consumes: `MongoFactCatalog.publish` (Task 2).
- Produces:
  - `class FactCatalogPublisher(catalog: MongoFactCatalog, logger: Logger, entriesProvider: () -> Map<String, String> = ::scanPersistableFacts)`
  - `fun publish()` — scans (via `entriesProvider`), publishes only when the map is non-empty and changed since the last publish.
  - Default scan uses `Query.find<PersistableFactEntry>().associate { it.id to it.name }`.

- [ ] **Step 1: Write the failing test**

Create `src/test/kotlin/fr/perrier/inkwell/storage/FactCatalogPublisherTest.kt`:

```kotlin
package fr.perrier.inkwell.storage

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.util.logging.Logger

/** Unit tests for [FactCatalogPublisher] with the Mongo catalog mocked (no Docker needed). */
class FactCatalogPublisherTest {

    private val logger = Logger.getLogger("FactCatalogPublisherTest")

    @Test
    fun `publish sends the scanned entries to the catalog`() {
        val catalog = mockk<MongoFactCatalog>()
        val captured = slot<Map<String, String>>()
        coEvery { catalog.publish(capture(captured)) } returns Unit

        val publisher = FactCatalogPublisher(catalog, logger) { mapOf("id1" to "name1") }
        publisher.publish()

        coVerify(exactly = 1) { catalog.publish(any()) }
        assertEquals("name1", captured.captured["id1"])
    }

    @Test
    fun `publish skips when nothing changed since last time`() {
        val catalog = mockk<MongoFactCatalog>()
        coEvery { catalog.publish(any()) } returns Unit

        val publisher = FactCatalogPublisher(catalog, logger) { mapOf("id1" to "name1") }
        publisher.publish()
        publisher.publish()

        coVerify(exactly = 1) { catalog.publish(any()) }
    }

    @Test
    fun `publish skips an empty scan (content not loaded yet)`() {
        val catalog = mockk<MongoFactCatalog>()
        coEvery { catalog.publish(any()) } returns Unit

        val publisher = FactCatalogPublisher(catalog, logger) { emptyMap() }
        publisher.publish()

        coVerify(exactly = 0) { catalog.publish(any()) }
    }
}
```

- [ ] **Step 2: Run the test to verify it fails**

Run: `./gradlew test --tests "fr.perrier.inkwell.storage.FactCatalogPublisherTest"`
Expected: FAIL — `FactCatalogPublisher` does not exist.

- [ ] **Step 3: Implement `FactCatalogPublisher`**

Create `src/main/kotlin/fr/perrier/inkwell/storage/FactCatalogPublisher.kt`:

```kotlin
package fr.perrier.inkwell.storage

import com.typewritermc.core.entries.Query
import com.typewritermc.engine.paper.entry.entries.PersistableFactEntry
import kotlinx.coroutines.runBlocking
import java.util.logging.Logger

/**
 * Publishes this server's persistable fact entries (`id -> name`) to the shared [MongoFactCatalog] so
 * other servers can resolve those facts by name for display. Only **persistable** facts are published —
 * they are the only ones whose values travel via Inkwell and land in another server's fact cache.
 *
 * [entriesProvider] is injectable for testing; by default it scans Typewriter's loaded content. Publishes
 * only when the scanned set is non-empty (skips the startup race where content isn't loaded yet) and has
 * changed since the last publish (idle cycles are free).
 */
class FactCatalogPublisher(
    private val catalog: MongoFactCatalog,
    private val logger: Logger,
    private val entriesProvider: () -> Map<String, String> = ::scanPersistableFacts,
) {
    @Volatile
    private var lastPublished: Map<String, String> = emptyMap()

    fun publish() {
        val current = runCatching(entriesProvider).getOrElse {
            logger.warning("Fact-catalog scan failed: ${it.message}")
            return
        }
        if (current.isEmpty() || current == lastPublished) return
        lastPublished = current
        runCatching { runBlocking { catalog.publish(current) } }
            .onFailure { logger.warning("Fact-catalog publish failed: ${it.message}") }
    }

    companion object {
        private fun scanPersistableFacts(): Map<String, String> =
            Query.find<PersistableFactEntry>().associate { it.id to it.name }
    }
}
```

- [ ] **Step 4: Run the test to verify it passes**

Run: `./gradlew test --tests "fr.perrier.inkwell.storage.FactCatalogPublisherTest"`
Expected: PASS (3 tests).

- [ ] **Step 5: Commit**

```bash
git add src/main/kotlin/fr/perrier/inkwell/storage/FactCatalogPublisher.kt src/test/kotlin/fr/perrier/inkwell/storage/FactCatalogPublisherTest.kt
git commit -m "feat: add FactCatalogPublisher (scan persistable facts -> catalog)"
```

---

### Task 4: `FactCacheAccess` (extract reflection + keyed read)

**Files:**
- Create: `src/main/kotlin/fr/perrier/inkwell/storage/FactCacheAccess.kt`
- Modify: `src/main/kotlin/fr/perrier/inkwell/storage/FactSessionSync.kt` (use the shared helper)
- Test: `src/test/kotlin/fr/perrier/inkwell/storage/FactCacheAccessTest.kt`

**Interfaces:**
- Produces:
  - `object FactCacheAccess`
  - `fun reflect(logger: Logger): MutableMap<FactId, FactData>?`
  - `fun read(cache: Map<FactId, FactData>, entryId: String, uuid: UUID): Int?` — O(1) keyed lookup.
- Consumes: nothing new (moves existing reflection out of `FactSessionSync`).

- [ ] **Step 1: Write the failing test**

Create `src/test/kotlin/fr/perrier/inkwell/storage/FactCacheAccessTest.kt`:

```kotlin
package fr.perrier.inkwell.storage

import com.typewritermc.engine.paper.entry.entries.GroupId
import com.typewritermc.engine.paper.facts.FactData
import com.typewritermc.engine.paper.facts.FactId
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.time.LocalDateTime
import java.util.UUID

/** Pure tests for the keyed cache read — no Typewriter runtime / reflection involved. */
class FactCacheAccessTest {

    private val now: LocalDateTime = LocalDateTime.parse("2026-05-23T10:30:00")

    @Test
    fun `read returns the value for a matching entry id and player`() {
        val uuid = UUID.randomUUID()
        val cache = hashMapOf<FactId, FactData>(
            FactId("entry1", GroupId(uuid)) to FactData(5, now),
        )
        assertEquals(5, FactCacheAccess.read(cache, "entry1", uuid))
    }

    @Test
    fun `read returns null when the fact is absent`() {
        val uuid = UUID.randomUUID()
        val cache = hashMapOf<FactId, FactData>()
        assertNull(FactCacheAccess.read(cache, "missing", uuid))
    }

    @Test
    fun `read returns null for a different player`() {
        val mine = UUID.randomUUID()
        val other = UUID.randomUUID()
        val cache = hashMapOf<FactId, FactData>(
            FactId("entry1", GroupId(other)) to FactData(9, now),
        )
        assertNull(FactCacheAccess.read(cache, "entry1", mine))
    }
}
```

- [ ] **Step 2: Run the test to verify it fails**

Run: `./gradlew test --tests "fr.perrier.inkwell.storage.FactCacheAccessTest"`
Expected: FAIL — `FactCacheAccess` does not exist.

- [ ] **Step 3: Implement `FactCacheAccess`**

Create `src/main/kotlin/fr/perrier/inkwell/storage/FactCacheAccess.kt`:

```kotlin
package fr.perrier.inkwell.storage

import com.typewritermc.engine.paper.entry.entries.GroupId
import com.typewritermc.engine.paper.facts.FactData
import com.typewritermc.engine.paper.facts.FactDatabase
import com.typewritermc.engine.paper.facts.FactId
import org.koin.core.context.GlobalContext
import java.util.UUID
import java.util.logging.Logger

/**
 * Shared access to Typewriter's private [FactDatabase] fact cache. Typewriter exposes no per-player hook,
 * so we reach the cache by guarded reflection — used both by [FactSessionSync] (cross-server sync) and by
 * the `%inkwell_fact_<name>%` placeholder (read-only display).
 */
object FactCacheAccess {

    @Suppress("UNCHECKED_CAST")
    fun reflect(logger: Logger): MutableMap<FactId, FactData>? =
        runCatching {
            val factDatabase = GlobalContext.get().get<FactDatabase>()
            val field = FactDatabase::class.java.getDeclaredField("cache").apply { isAccessible = true }
            field.get(factDatabase) as MutableMap<FactId, FactData>
        }.onFailure {
            logger.severe("Could not access FactDatabase cache via reflection — cross-server facts disabled: ${it.message}")
        }.getOrNull()

    /** Read one player's value for [entryId] from the loaded cache, or null if absent. O(1) keyed lookup. */
    fun read(cache: Map<FactId, FactData>, entryId: String, uuid: UUID): Int? =
        cache[FactId(entryId, GroupId(uuid))]?.value
}
```

- [ ] **Step 4: Point `FactSessionSync` at the shared helper**

In `FactSessionSync.kt`, change the constructor default (line ~33) from:

```kotlin
    cacheProvider: () -> MutableMap<FactId, FactData>? = { reflectFactCache(logger) },
```

to:

```kotlin
    cacheProvider: () -> MutableMap<FactId, FactData>? = { FactCacheAccess.reflect(logger) },
```

Then delete the now-unused `companion object { … reflectFactCache … }` block at the bottom of the file (the whole `companion object` and its `reflectFactCache` function), and remove the now-unused imports it required: `com.typewritermc.engine.paper.facts.FactDatabase` and `org.koin.core.context.GlobalContext`.

- [ ] **Step 5: Run the affected tests to verify nothing regressed**

Run: `./gradlew test --tests "fr.perrier.inkwell.storage.FactCacheAccessTest" --tests "fr.perrier.inkwell.storage.FactSessionSyncTest"`
Expected: PASS — `FactCacheAccessTest` (3 tests) green, and `FactSessionSyncTest` (2 tests) still green (it injects its own `cacheProvider`, so the default change doesn't affect it).

- [ ] **Step 6: Commit**

```bash
git add src/main/kotlin/fr/perrier/inkwell/storage/FactCacheAccess.kt src/main/kotlin/fr/perrier/inkwell/storage/FactSessionSync.kt src/test/kotlin/fr/perrier/inkwell/storage/FactCacheAccessTest.kt
git commit -m "refactor: extract FactCacheAccess (shared reflection + keyed read)"
```

---

### Task 5: `FactPlaceholderResolver` + PlaceholderAPI adapter

**Files:**
- Create: `src/main/kotlin/fr/perrier/inkwell/FactPlaceholderResolver.kt`
- Create: `src/main/kotlin/fr/perrier/inkwell/InkwellPlaceholderExpansion.kt`
- Test: `src/test/kotlin/fr/perrier/inkwell/FactPlaceholderResolverTest.kt`

**Interfaces:**
- Consumes: `FactCacheAccess.read` (Task 4).
- Produces:
  - `class FactPlaceholderResolver(catalogProvider: () -> Map<String, String>, cacheProvider: () -> Map<FactId, FactData>?, default: String)`
  - `fun resolve(params: String, uuid: UUID?): String?` — `null` when `params` isn't a `fact_` placeholder; otherwise the value or `default`.
  - `companion object { const val PREFIX = "fact_" }`
  - `class InkwellPlaceholderExpansion(resolver: FactPlaceholderResolver, version: String) : PlaceholderExpansion` with `getIdentifier() = "inkwell"`.

- [ ] **Step 1: Write the failing test**

Create `src/test/kotlin/fr/perrier/inkwell/FactPlaceholderResolverTest.kt`:

```kotlin
package fr.perrier.inkwell

import com.typewritermc.engine.paper.entry.entries.GroupId
import com.typewritermc.engine.paper.facts.FactData
import com.typewritermc.engine.paper.facts.FactId
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.time.LocalDateTime
import java.util.UUID

class FactPlaceholderResolverTest {

    private val now: LocalDateTime = LocalDateTime.parse("2026-05-23T10:30:00")
    private val uuid: UUID = UUID.randomUUID()

    private fun resolver(
        catalog: Map<String, String>,
        cache: Map<FactId, FactData>?,
    ) = FactPlaceholderResolver(
        catalogProvider = { catalog },
        cacheProvider = { cache },
        default = "0",
    )

    @Test
    fun `resolves a known fact to its value`() {
        val r = resolver(
            catalog = mapOf("p1_kill" to "entry1"),
            cache = mapOf(FactId("entry1", GroupId(uuid)) to FactData(3, now)),
        )
        assertEquals("3", r.resolve("fact_p1_kill", uuid))
    }

    @Test
    fun `unknown name returns the default`() {
        val r = resolver(catalog = emptyMap(), cache = emptyMap())
        assertEquals("0", r.resolve("fact_unknown", uuid))
    }

    @Test
    fun `name in catalog but value unset returns the default`() {
        val r = resolver(catalog = mapOf("p1_kill" to "entry1"), cache = emptyMap())
        assertEquals("0", r.resolve("fact_p1_kill", uuid))
    }

    @Test
    fun `null player returns the default`() {
        val r = resolver(catalog = mapOf("p1_kill" to "entry1"), cache = emptyMap())
        assertEquals("0", r.resolve("fact_p1_kill", null))
    }

    @Test
    fun `params not starting with fact_ returns null`() {
        val r = resolver(catalog = emptyMap(), cache = emptyMap())
        assertNull(r.resolve("something_else", uuid))
    }

    @Test
    fun `null cache returns the default`() {
        val r = resolver(catalog = mapOf("p1_kill" to "entry1"), cache = null)
        assertEquals("0", r.resolve("fact_p1_kill", uuid))
    }
}
```

- [ ] **Step 2: Run the test to verify it fails**

Run: `./gradlew test --tests "fr.perrier.inkwell.FactPlaceholderResolverTest"`
Expected: FAIL — `FactPlaceholderResolver` does not exist.

- [ ] **Step 3: Implement `FactPlaceholderResolver`**

Create `src/main/kotlin/fr/perrier/inkwell/FactPlaceholderResolver.kt`:

```kotlin
package fr.perrier.inkwell

import com.typewritermc.engine.paper.facts.FactData
import com.typewritermc.engine.paper.facts.FactId
import fr.perrier.inkwell.storage.FactCacheAccess
import java.util.UUID

/**
 * Pure resolution logic behind `%inkwell_fact_<name>%`: name -> entryId (via the synced catalog) ->
 * value (from Typewriter's already-loaded fact cache). Returns [default] for an unknown name, an unset
 * value, or no player; returns `null` when [params] isn't a `fact_` placeholder, so PlaceholderAPI keeps
 * looking. No Mongo I/O here — both inputs are provided by the caller.
 */
class FactPlaceholderResolver(
    private val catalogProvider: () -> Map<String, String>,
    private val cacheProvider: () -> Map<FactId, FactData>?,
    private val default: String,
) {
    fun resolve(params: String, uuid: UUID?): String? {
        if (!params.startsWith(PREFIX)) return null
        if (uuid == null) return default
        val name = params.removePrefix(PREFIX)
        val entryId = catalogProvider()[name] ?: return default
        val cache = cacheProvider() ?: return default
        return (FactCacheAccess.read(cache, entryId, uuid) ?: return default).toString()
    }

    companion object {
        const val PREFIX = "fact_"
    }
}
```

- [ ] **Step 4: Run the test to verify it passes**

Run: `./gradlew test --tests "fr.perrier.inkwell.FactPlaceholderResolverTest"`
Expected: PASS (6 tests).

- [ ] **Step 5: Implement the PlaceholderAPI adapter (glue, no unit test)**

Create `src/main/kotlin/fr/perrier/inkwell/InkwellPlaceholderExpansion.kt`:

```kotlin
package fr.perrier.inkwell

import me.clip.placeholderapi.expansion.PlaceholderExpansion
import org.bukkit.OfflinePlayer

/**
 * Thin PlaceholderAPI adapter exposing `%inkwell_fact_<name>%`. All logic lives in
 * [FactPlaceholderResolver]; this class only bridges PlaceholderAPI's contract. `persist() = true` keeps
 * it registered across `/papi reload` (it holds live references to Inkwell's in-memory state).
 */
class InkwellPlaceholderExpansion(
    private val resolver: FactPlaceholderResolver,
    private val version: String,
) : PlaceholderExpansion() {

    override fun getIdentifier(): String = "inkwell"
    override fun getAuthor(): String = "PerrierBottle"
    override fun getVersion(): String = version
    override fun persist(): Boolean = true

    override fun onRequest(player: OfflinePlayer?, params: String): String? =
        resolver.resolve(params, player?.uniqueId)
}
```

- [ ] **Step 6: Verify compilation (adapter has no test)**

Run: `./gradlew compileKotlin`
Expected: `BUILD SUCCESSFUL`.

- [ ] **Step 7: Commit**

```bash
git add src/main/kotlin/fr/perrier/inkwell/FactPlaceholderResolver.kt src/main/kotlin/fr/perrier/inkwell/InkwellPlaceholderExpansion.kt src/test/kotlin/fr/perrier/inkwell/FactPlaceholderResolverTest.kt
git commit -m "feat: add fact placeholder resolver + PlaceholderAPI expansion"
```

---

### Task 6: Wire into `InkwellPlugin` + README

**Files:**
- Modify: `src/main/kotlin/fr/perrier/inkwell/InkwellPlugin.kt`
- Modify: `README.md`

**Interfaces:**
- Consumes: `MongoFactCatalog` (Task 2), `FactCatalogPublisher` (Task 3), `FactCacheAccess.reflect` (Task 4), `FactPlaceholderResolver` + `InkwellPlaceholderExpansion` (Task 5), all `DatabaseConfig` catalog fields (Task 1).

- [ ] **Step 1: Add imports + fields to `InkwellPlugin`**

In `InkwellPlugin.kt`, add these imports (next to the existing ones):

```kotlin
import com.typewritermc.engine.paper.facts.FactData
import com.typewritermc.engine.paper.facts.FactId
import fr.perrier.inkwell.storage.FactCacheAccess
import fr.perrier.inkwell.storage.FactCatalogPublisher
import fr.perrier.inkwell.storage.MongoFactCatalog
```

Add fields next to the existing `private var factSync` etc.:

```kotlin
    private var catalogPublisher: FactCatalogPublisher? = null

    @Volatile
    private var catalogMap: Map<String, String> = emptyMap()

    // Reflected once on first placeholder use; the FactDatabase.cache reference is stable thereafter.
    private val factCache: MutableMap<FactId, FactData>? by lazy { FactCacheAccess.reflect(logger) }
```

- [ ] **Step 2: Start the catalog publisher + consumer + placeholder in `onEnable`**

In `InkwellPlugin.kt`, replace the staging-listener registration at the top of `onEnable()`:

```kotlin
        // Push pages to Mongo whenever Typewriter publishes its staging state.
        if (databaseConfig.persistPages || databaseConfig.persistSnippets) {
            server.pluginManager.registerEvents(StagingPublishListener(::backupAll), this)
        }
```

with a combined trigger that also republishes the catalog on content changes:

```kotlin
        // On a Typewriter publish: back up pages/snippets AND republish the fact catalog (content
        // changes may add/rename fact entries). Each leg is independently gated and no-ops if disabled.
        if (databaseConfig.persistPages || databaseConfig.persistSnippets || databaseConfig.persistFactCatalog) {
            server.pluginManager.registerEvents(
                StagingPublishListener {
                    backupAll()
                    catalogPublisher?.publish()
                },
                this,
            )
        }
```

Then, at the end of `onEnable()` (before `logger.info("Inkwell enabled")`), add:

```kotlin
        if (databaseConfig.persistFactCatalog) startFactCatalog()
```

- [ ] **Step 3: Add the `startFactCatalog` helper**

In `InkwellPlugin.kt`, add this method (next to `schedulePeriodicFactSync`):

```kotlin
    /**
     * Brings up the cross-server fact catalog: publishes this server's persistable fact entries (id->name)
     * to Mongo on a timer + on publish, keeps a local name->id map refreshed, and registers the
     * %inkwell_fact_<name>% placeholder if PlaceholderAPI is installed. The placeholder reads values from
     * Typewriter's already-loaded fact cache, so it needs no Mongo I/O per render.
     */
    private fun startFactCatalog() {
        val db = GlobalContext.get().get<MongoDatabase>()
        val catalog = MongoFactCatalog(db, databaseConfig, logger)
        val publisher = FactCatalogPublisher(catalog, logger)
        catalogPublisher = publisher

        val refreshTicks = (databaseConfig.catalogRefreshSeconds * 20L).coerceAtLeast(1L)
        // Publish our entries (delayed start lets Typewriter finish loading content; an early empty scan
        // simply no-ops and the next tick succeeds), then on the refresh cadence.
        server.scheduler.runTaskTimerAsynchronously(this, Runnable { publisher.publish() }, 100L, refreshTicks)
        // Keep the consumer-side name->id map fresh; on Mongo failure loadAll() returns empty, so guard it.
        server.scheduler.runTaskTimerAsynchronously(this, Runnable {
            runBlocking { catalog.loadAll() }.takeIf { it.isNotEmpty() }?.let { catalogMap = it }
        }, 20L, refreshTicks)

        if (server.pluginManager.getPlugin("PlaceholderAPI") != null) {
            val resolver = FactPlaceholderResolver({ catalogMap }, { factCache }, databaseConfig.factPlaceholderDefault)
            InkwellPlaceholderExpansion(resolver, description.version).register()
            logger.info("Registered PlaceholderAPI expansion 'inkwell' (%inkwell_fact_<name>%)")
        } else {
            logger.info("PlaceholderAPI not found — %inkwell_fact_<name>% placeholder disabled")
        }
    }
```

Note: `MongoDatabase` and `runBlocking` are already imported in `InkwellPlugin.kt`; `GlobalContext` too.

- [ ] **Step 4: Document the feature in `README.md`**

In `README.md`, under the `## Features` list add a bullet after the Snippets one:

```markdown
- **Fact placeholders** → read any persisted fact on *any* server (even one without the defining page)
  via PlaceholderAPI: `%inkwell_fact_<name>%`. A small `fact_catalog` collection syncs each fact's
  name→id; the value comes from the player's already-loaded fact cache (no per-render database hit).
```

And add a subsection after the `### Pages & snippets` section:

```markdown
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
```

- [ ] **Step 5: Full build (compile + all tests + shaded jar)**

Run: `./gradlew build`
Expected: `BUILD SUCCESSFUL` — all tests pass (existing + the new catalog/publisher/cache/resolver tests) and `shadowJar` produces `build/libs/inkwell-1.0.0-all.jar`. Requires Docker for the Testcontainers tests.

- [ ] **Step 6: Commit**

```bash
git add src/main/kotlin/fr/perrier/inkwell/InkwellPlugin.kt README.md
git commit -m "feat: wire fact catalog publisher + %inkwell_fact% placeholder into the plugin"
```

---

## Self-Review

**1. Spec coverage**

| Spec item | Task |
|-----------|------|
| `MongoFactCatalog` (publish upsert-only, loadAll name→id, `CatalogDocument`) | Task 2 |
| `FactCatalogPublisher` (scan `PersistableFactEntry`, change-detection, periodic + StagingChangeEvent) | Task 3 (class) + Task 6 (triggers) |
| Consumer-side name→id cache refreshed every `catalog_refresh_seconds` | Task 6 (`startFactCatalog`, async refresh task) |
| `InkwellPlaceholderExpansion` (`%inkwell_fact_<name>%`, default value) | Task 5 |
| Shared `FactCacheAccess` reflection + keyed read; `FactSessionSync` reuse | Task 4 |
| Config fields (`catalog_collection`, `fact_catalog`, `catalog_refresh_seconds`, `fact_placeholder_default`) | Task 1 |
| Build dep + `softdepend` PlaceholderAPI | Task 1 |
| README (placeholder + `facts: true` dependency) | Task 6 |
| Upsert-only / never-prune safety | Task 2 (`publish`) + Task 2 test |
| Value from cache, no Mongo at render | Task 5 (`resolve`) + Task 6 (`factCache` lazy) |

No gaps.

**2. Placeholder scan:** No "TBD"/"add error handling"/"similar to Task N". Every code step shows complete code; error paths use the codebase's `runCatching { … }.onFailure { logger.warning(...) }` idiom explicitly.

**3. Type consistency:** `MongoFactCatalog.publish(Map<String,String>)` / `loadAll(): Map<String,String>` (name→id) used consistently by `FactCatalogPublisher` (Task 3) and the consumer map in Task 6. `FactCacheAccess.read(cache, entryId, uuid)` signature matches its use in `FactPlaceholderResolver` (Task 5). `FactPlaceholderResolver(catalogProvider, cacheProvider, default)` constructor matches its instantiation in `startFactCatalog` (Task 6). `catalogMap` (name→id) feeds `catalogProvider`; `factCache` (FactId→FactData) feeds `cacheProvider`. Consistent.
