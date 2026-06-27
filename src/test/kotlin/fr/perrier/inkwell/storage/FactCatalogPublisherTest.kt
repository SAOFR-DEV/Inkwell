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
