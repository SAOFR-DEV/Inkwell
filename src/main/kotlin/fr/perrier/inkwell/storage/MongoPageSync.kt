package fr.perrier.inkwell.storage

import com.mongodb.client.model.Filters
import com.mongodb.client.model.ReplaceOptions
import com.mongodb.kotlin.client.coroutine.MongoDatabase
import fr.perrier.inkwell.config.DatabaseConfig
import kotlinx.coroutines.flow.toList
import org.bson.Document
import java.io.File
import java.util.logging.Logger

/**
 * Syncs Typewriter's published pages between disk and MongoDB, with Mongo as the source of truth.
 *
 * Typewriter's runtime entry database ([com.typewritermc.core.entries.Library]) reads the
 * `<typewriter>/pages/` JSON files straight from disk — there is no storage interface to override —
 * and on an ephemeral host (e.g. a CloudNet service) that folder starts empty. So [restore] pulls
 * pages onto disk before Typewriter reads them, and [backup] pushes them back (pruning deletions).
 *
 * Each page is one document: `{ _id: <pageId>, json: <raw page json> }`.
 */
class MongoPageSync(
    private val database: MongoDatabase,
    private val config: DatabaseConfig,
    private val pagesDir: File,
    private val logger: Logger,
) {
    private val collection
        get() = database.getCollection(config.pagesCollection, Document::class.java)

    private fun pageFiles(): List<File> =
        pagesDir.listFiles { file -> file.isFile && file.extension == "json" }?.toList().orEmpty()

    /**
     * Pull pages from Mongo onto disk. If Mongo has no pages yet but the disk does,
     * seed Mongo from disk instead (first-run migration) so nothing is lost.
     */
    suspend fun restore() {
        val docs = collection.find().toList()
        if (docs.isEmpty()) {
            seedFromDiskIfPresent()
            return
        }

        pagesDir.mkdirs()
        // Mongo is authoritative: drop stale local pages so deletions propagate.
        pageFiles().forEach { it.delete() }

        var count = 0
        for (doc in docs) {
            val id = doc.getString("_id") ?: continue
            val json = doc.getString("json") ?: continue
            File(pagesDir, "$id.json").writeText(json)
            count++
        }
        logger.info("Restored $count page(s) from MongoDB into ${pagesDir.path}")
    }

    private suspend fun seedFromDiskIfPresent() {
        val files = pageFiles()
        if (files.isEmpty()) {
            logger.info("No pages in MongoDB and none on disk — starting fresh")
            return
        }
        backup()
        logger.info("Seeded MongoDB '${config.pagesCollection}' from ${files.size} on-disk page(s)")
    }

    /** Push the on-disk pages to Mongo, pruning any page documents no longer present on disk. */
    suspend fun backup() {
        val files = pageFiles()
        val ids = files.map { it.nameWithoutExtension }.toSet()

        for (file in files) {
            val id = file.nameWithoutExtension
            collection.replaceOne(
                Filters.eq("_id", id),
                Document("_id", id).append("json", file.readText()),
                ReplaceOptions().upsert(true),
            )
        }

        if (ids.isEmpty()) {
            collection.deleteMany(Filters.empty())
        } else {
            collection.deleteMany(Filters.nin("_id", ids))
        }
        logger.info("Backed up ${files.size} page(s) to MongoDB")
    }
}
