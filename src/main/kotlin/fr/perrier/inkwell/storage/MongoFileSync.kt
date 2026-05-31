package fr.perrier.inkwell.storage

import com.mongodb.client.model.Filters
import com.mongodb.client.model.ReplaceOptions
import com.mongodb.kotlin.client.coroutine.MongoDatabase
import fr.perrier.inkwell.config.DatabaseConfig
import kotlinx.coroutines.flow.firstOrNull
import org.bson.Document
import java.io.File
import java.util.logging.Logger

/**
 * Syncs individual text files (e.g. Typewriter's `snippets.yml`) between disk and MongoDB.
 *
 * Each file is stored as one document: `{ _id: <relativePath>, content: <raw text> }`.
 * MongoDB is treated as the source of truth on [restore]; if Mongo has no copy yet but the
 * file exists on disk, it is seeded from disk (first-run migration).
 */
class MongoFileSync(
    private val database: MongoDatabase,
    private val config: DatabaseConfig,
    private val logger: Logger,
) {
    private val collection
        get() = database.getCollection(config.filesCollection, Document::class.java)

    suspend fun restore(relativePath: String, target: File) {
        val doc = collection.find(Filters.eq("_id", relativePath)).firstOrNull()
        if (doc == null) {
            if (target.exists()) {
                backup(relativePath, target)
                logger.info("Seeded MongoDB with on-disk $relativePath")
            }
            return
        }
        val content = doc.getString("content") ?: return
        target.parentFile?.mkdirs()
        target.writeText(content)
        logger.info("Restored $relativePath from MongoDB")
    }

    suspend fun backup(relativePath: String, source: File) {
        if (!source.exists()) return
        collection.replaceOne(
            Filters.eq("_id", relativePath),
            Document("_id", relativePath).append("content", source.readText()),
            ReplaceOptions().upsert(true),
        )
        logger.info("Backed up $relativePath to MongoDB")
    }
}
