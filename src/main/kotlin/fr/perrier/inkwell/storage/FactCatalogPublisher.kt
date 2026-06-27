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
