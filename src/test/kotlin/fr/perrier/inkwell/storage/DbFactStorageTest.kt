package fr.perrier.inkwell.storage

import com.mongodb.kotlin.client.coroutine.MongoClient
import com.typewritermc.engine.paper.entry.entries.GroupId
import com.typewritermc.engine.paper.facts.FactData
import com.typewritermc.engine.paper.facts.FactId
import fr.perrier.inkwell.config.DatabaseConfig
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

        // grp1 now only has 'a' (updated); 'b' must be removed. grp2 must be untouched.
        storage.reconcileGroup(grp1.id, listOf(a to FactData(10, now)))

        val loaded1 = storage.loadFactsForGroup(grp1.id)
        assertEquals(1, loaded1.size)
        assertEquals(10, loaded1[a]?.value)
        assertTrue(b !in loaded1)
        assertEquals(3, storage.loadFactsForGroup(grp2.id)[c]?.value)
    }

    @Test
    fun `reconcileGroup with empty set clears the group`() = runTest {
        val now = LocalDateTime.parse("2026-05-23T10:30:00")
        val grp = GroupId(UUID.randomUUID())
        storage.storeFacts(listOf(FactId("x", grp) to FactData(1, now)))

        storage.reconcileGroup(grp.id, emptyList())

        assertTrue(storage.loadFactsForGroup(grp.id).isEmpty())
    }

    @Test
    fun `loadFacts returns empty in the per-player model`() = runTest {
        assertTrue(storage.loadFacts().isEmpty())
    }
}
