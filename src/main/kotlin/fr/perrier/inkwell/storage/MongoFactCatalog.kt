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
