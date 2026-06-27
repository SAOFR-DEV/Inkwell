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
