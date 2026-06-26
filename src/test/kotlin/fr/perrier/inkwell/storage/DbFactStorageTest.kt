package fr.perrier.inkwell.storage

import com.mongodb.kotlin.client.coroutine.MongoClient
import com.typewritermc.engine.paper.entry.entries.GroupId
import com.typewritermc.engine.paper.facts.FactData
import com.typewritermc.engine.paper.facts.FactId
import fr.perrier.inkwell.config.DatabaseConfig
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.testcontainers.containers.MongoDBContainer
import org.testcontainers.utility.DockerImageName
import java.time.LocalDateTime
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.logging.Logger

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DbFactStorageTest {

    private val mongo = MongoDBContainer(DockerImageName.parse("mongo:7"))

    private lateinit var client: MongoClient
    private lateinit var storage: MongoFactStorage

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
        )
        client = MongoClient.create(config.uri)
        storage = MongoFactStorage(
            client.getDatabase(config.databaseName),
            config,
            Logger.getLogger("DbFactStorageTest"),
        )
    }

    @AfterAll
    fun tearDown() {
        client.close()
        mongo.stop()
    }

    @Test
    fun `storeFacts upserts a group and reloads it`() = runTest {
        val playerGroup = GroupId(UUID.randomUUID())
        val now = LocalDateTime.parse("2026-05-23T10:30:00")

        val kills = FactId("kills", playerGroup)
        val deaths = FactId("deaths", playerGroup)

        storage.storeFacts(listOf(kills to FactData(5, now), deaths to FactData(2, now)))

        val loaded = storage.loadFactsForGroup(playerGroup.id)
        assertEquals(2, loaded.size)
        assertEquals(5, loaded[kills]?.value)
        assertEquals(now, loaded[kills]?.lastUpdate)
    }

    @Test
    fun `storeFacts is upsert-only and never wipes other groups`() = runTest {
        val now = LocalDateTime.parse("2026-05-23T10:30:00")
        val groupA = GroupId(UUID.randomUUID())
        val groupB = GroupId(UUID.randomUUID())
        val a = FactId("a", groupA)
        val b = FactId("b", groupB)

        storage.storeFacts(listOf(a to FactData(1, now), b to FactData(2, now)))
        // A later flush that only knows about group A must leave group B untouched.
        storage.storeFacts(listOf(a to FactData(10, now)))

        assertEquals(10, storage.loadFactsForGroup(groupA.id)[a]?.value)
        assertEquals(2, storage.loadFactsForGroup(groupB.id)[b]?.value)
    }

    @Test
    fun `reconcileGroup replaces only the given group`() = runTest {
        val now = LocalDateTime.parse("2026-05-23T10:30:00")
        val grp1 = GroupId(UUID.randomUUID())
        val grp2 = GroupId(UUID.randomUUID())
        val a = FactId("a", grp1)
        val b = FactId("b", grp1)
        val c = FactId("c", grp2)

        storage.storeFacts(listOf(a to FactData(1, now), b to FactData(2, now), c to FactData(3, now)))

        // grp1 now only has 'a' (updated); 'b' is gone from the cache so it must be removed. grp2 untouched.
        storage.reconcileGroup(grp1.id, upserts = listOf(a to FactData(10, now)), present = listOf(a))

        val loaded1 = storage.loadFactsForGroup(grp1.id)
        assertEquals(1, loaded1.size)
        assertEquals(10, loaded1[a]?.value)
        assertTrue(b !in loaded1)
        assertEquals(3, storage.loadFactsForGroup(grp2.id)[c]?.value)
    }

    @Test
    fun `reconcileGroup with empty present set clears the group`() = runTest {
        val now = LocalDateTime.parse("2026-05-23T10:30:00")
        val grp = GroupId(UUID.randomUUID())
        storage.storeFacts(listOf(FactId("x", grp) to FactData(1, now)))

        storage.reconcileGroup(grp.id, upserts = emptyList(), present = emptyList())

        assertTrue(storage.loadFactsForGroup(grp.id).isEmpty())
    }

    @Test
    fun `reconcileGroup keeps present facts it did not upsert (cross-server entries)`() = runTest {
        val now = LocalDateTime.parse("2026-05-23T10:30:00")
        val grp = GroupId(UUID.randomUUID())
        val ids = (1..10).map { FactId("fact_$it", grp) }
        storage.storeFacts(ids.mapIndexed { i, id -> id to FactData(i + 1, now) })

        // This server can only persist 2 of the 10 (the other 8 entries aren't defined here), but all
        // 10 are still present in its cache. The 8 it can't persist must NOT be deleted.
        val upserts = listOf(ids[0] to FactData(100, now), ids[1] to FactData(200, now))
        storage.reconcileGroup(grp.id, upserts = upserts, present = ids)

        val loaded = storage.loadFactsForGroup(grp.id)
        assertEquals(10, loaded.size)             // nothing lost
        assertEquals(100, loaded[ids[0]]?.value)  // the 2 it owned were updated
        assertEquals(200, loaded[ids[1]]?.value)
        assertEquals(3, loaded[ids[2]]?.value)    // an untouched one keeps its original value
    }

    @Test
    fun `loadFacts returns empty in the per-player model`() = runTest {
        assertTrue(storage.loadFacts().isEmpty())
    }

    @Test
    fun `a late flush after eviction never wipes a player's facts (server-switch race)`() {
        val uuid = UUID.randomUUID()
        val grp = GroupId(uuid)
        val now = LocalDateTime.parse("2026-05-23T10:30:00")
        val kills = FactId("kills", grp)
        runBlocking { storage.storeFacts(listOf(kills to FactData(7, now))) }

        // FactSessionSync over an in-memory stand-in for Typewriter's FactDatabase cache.
        val cache = ConcurrentHashMap<FactId, FactData>()
        val sync = FactSessionSync(storage, Logger.getLogger("FactSessionSyncTest")) { cache }

        sync.loadInto(uuid)        // server loads the player on connect
        sync.flushAndEvict(uuid)   // player switches away -> facts flushed and evicted
        sync.flush(uuid)           // a periodic flush captured just before the quit fires late

        // The player is no longer owned by this server, so the late flush must be a no-op.
        val loaded = runBlocking { storage.loadFactsForGroup(uuid.toString()) }
        assertEquals(7, loaded[kills]?.value)
    }
}
