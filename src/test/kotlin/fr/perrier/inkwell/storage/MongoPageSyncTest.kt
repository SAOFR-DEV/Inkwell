package fr.perrier.inkwell.storage

import com.mongodb.kotlin.client.coroutine.MongoClient
import fr.perrier.inkwell.config.DatabaseConfig
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import org.testcontainers.containers.MongoDBContainer
import org.testcontainers.utility.DockerImageName
import java.io.File
import java.util.logging.Logger

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MongoPageSyncTest {

    private val mongo = MongoDBContainer(DockerImageName.parse("mongo:7"))

    private lateinit var client: MongoClient

    @BeforeAll
    fun setUp() {
        mongo.start()
        client = MongoClient.create(mongo.replicaSetUrl)
    }

    @AfterAll
    fun tearDown() {
        client.close()
        mongo.stop()
    }

    private fun sync(pagesDir: File, db: String) = MongoPageSync(
        client.getDatabase(db),
        DatabaseConfig(
            uri = mongo.replicaSetUrl,
            databaseName = db,
            factsCollection = "facts",
            pagesCollection = "pages",
            filesCollection = "files",
            typewriterFolder = "Typewriter",
            timeoutMs = 5000,
            persistFacts = true,
            persistPages = true,
            persistSnippets = true,
            factSyncIntervalSeconds = 3,
        ),
        pagesDir,
        Logger.getLogger("MongoPageSyncTest"),
    )

    @Test
    fun `backup seeds mongo and restore writes pages back to an empty dir`(@TempDir tmp: File) = runTest {
        val source = File(tmp, "source").apply { mkdirs() }
        File(source, "intro.json").writeText("""{"id":"intro","name":"Intro"}""")
        File(source, "quest.json").writeText("""{"id":"quest","name":"Quest"}""")

        sync(source, "db1").backup()

        val fresh = File(tmp, "fresh").apply { mkdirs() }
        sync(fresh, "db1").restore()

        val restored = fresh.listFiles { f -> f.extension == "json" }!!.map { it.name }.toSet()
        assertEquals(setOf("intro.json", "quest.json"), restored)
        assertEquals(
            """{"id":"intro","name":"Intro"}""",
            File(fresh, "intro.json").readText(),
        )
    }

    @Test
    fun `restore prunes local pages not present in mongo`(@TempDir tmp: File) = runTest {
        val source = File(tmp, "src").apply { mkdirs() }
        File(source, "kept.json").writeText("""{"id":"kept"}""")
        sync(source, "db2").backup()

        val target = File(tmp, "tgt").apply { mkdirs() }
        File(target, "kept.json").writeText("stale")
        File(target, "orphan.json").writeText("""{"id":"orphan"}""")

        sync(target, "db2").restore()

        assertTrue(File(target, "kept.json").exists())
        assertEquals("""{"id":"kept"}""", File(target, "kept.json").readText())
        assertFalse(File(target, "orphan.json").exists())
    }

    @Test
    fun `restore with empty mongo and empty disk does nothing`(@TempDir tmp: File) = runTest {
        val dir = File(tmp, "empty").apply { mkdirs() }
        sync(dir, "db3").restore()
        assertTrue(dir.listFiles { f -> f.extension == "json" }!!.isEmpty())
    }
}
