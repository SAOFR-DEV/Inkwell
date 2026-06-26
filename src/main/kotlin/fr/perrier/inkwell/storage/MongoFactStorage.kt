package fr.perrier.inkwell.storage

import com.mongodb.client.model.Filters
import com.mongodb.client.model.ReplaceOneModel
import com.mongodb.client.model.ReplaceOptions
import com.mongodb.kotlin.client.coroutine.MongoCollection
import com.mongodb.kotlin.client.coroutine.MongoDatabase
import com.typewritermc.engine.paper.entry.entries.GroupId
import com.typewritermc.engine.paper.facts.FactData
import com.typewritermc.engine.paper.facts.FactId
import com.typewritermc.engine.paper.facts.FactStorage
import fr.perrier.inkwell.config.DatabaseConfig
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.bson.codecs.pojo.annotations.BsonId
import java.time.LocalDateTime
import java.util.logging.Logger

class MongoFactStorage(
    private val database: MongoDatabase,
    private val config: DatabaseConfig,
    private val logger: Logger,
) : FactStorage {

    private val collection: MongoCollection<FactDocument> by lazy {
        database.getCollection(config.factsCollection, FactDocument::class.java)
    }

    override fun init() {
        logger.info("MongoFactStorage initialised (db=${config.databaseName}, collection=${config.factsCollection})")
        runBlocking { warmUp() }
    }

    override fun shutdown() {
        logger.info("MongoFactStorage shutting down")
    }

    /**
     * Loads the store-path classes at startup while our jar is still open. Typewriter calls
     * [storeFacts] from its shutdown — after Paper has closed this plugin's jar — so a class not yet
     * loaded would fail with "zip file closed". Running the write path once here prevents that.
     */
    private suspend fun warmUp() {
        runCatching {
            // Touch the write-path classes against a throwaway collection (real data untouched)...
            withContext(IO) {
                val warm = database.getCollection("__inkwell_warmup", FactDocument::class.java)
                warm.bulkWrite(
                    listOf(
                        ReplaceOneModel(
                            Filters.eq("_id", "warmup"),
                            FactDocument("warmup", "e", "g", 0, "t"),
                            ReplaceOptions().upsert(true),
                        ),
                    ),
                )
                warm.deleteMany(Filters.nin("_id", listOf("warmup")))
                warm.drop()
            }
            // ...and storeFacts()'s own synthetic classes by invoking it (no-op on empty input).
            storeFacts(emptyList())
        }.onFailure { logger.warning("Fact storage warm-up failed: ${it.message}") }
    }

    /** No bulk load: facts are loaded per-player on pre-login (see [loadFactsForGroup]). */
    override suspend fun loadFacts(): Map<FactId, FactData> = emptyMap()

    /**
     * Periodic/shutdown flush from Typewriter. Upsert-only: it must not delete facts outside [facts],
     * or every offline player's facts would be wiped (Typewriter only passes online players' facts).
     * Per-player deletions are handled by [reconcileGroup].
     */
    override suspend fun storeFacts(facts: Collection<Pair<FactId, FactData>>) {
        if (facts.isEmpty()) return
        withContext(IO) {
            runCatching {
                collection.bulkWrite(facts.map { (id, data) -> upsertOf(id, data) })
            }.onFailure { logger.warning("Mongo storeFacts failed: ${it.message}") }
        }
    }

    /** Loads all facts belonging to one group (e.g. a player's UUID) — used on player pre-login. */
    suspend fun loadFactsForGroup(groupId: String): Map<FactId, FactData> = withContext(IO) {
        runCatching {
            collection.find(Filters.eq("groupId", groupId)).toList().associate { doc -> doc.toFactPair() }
        }.getOrElse {
            logger.warning("Mongo loadFactsForGroup($groupId) failed: ${it.message}")
            emptyMap()
        }
    }

    /**
     * Reconciles one group's facts in the DB without touching other groups.
     *
     * [upserts] are the facts to write (the changed/persistable ones). [present] is the FULL set of
     * facts this server currently holds in cache for the group — **including** ones it cannot persist
     * right now (e.g. their entry isn't defined or isn't loaded on this server). Deletion is keyed on
     * [present]: only facts ABSENT from it are removed. That means a fact the player genuinely no longer
     * has (e.g. `/tw facts reset`), never a fact that merely failed this server's persistability check.
     *
     * Keying deletion on the *persistable* subset instead would wipe another server's facts from the
     * shared store on every sync (load 10 → "synced 2" → 8 silently deleted) — the bug this guards.
     */
    suspend fun reconcileGroup(
        groupId: String,
        upserts: Collection<Pair<FactId, FactData>>,
        present: Collection<FactId>,
    ) {
        withContext(IO) {
            runCatching {
                val keepKeys = present.map { compositeKey(it) }
                val groupFilter = Filters.eq("groupId", groupId)
                if (keepKeys.isEmpty()) {
                    collection.deleteMany(groupFilter)
                } else {
                    collection.deleteMany(Filters.and(groupFilter, Filters.nin("_id", keepKeys)))
                }
                if (upserts.isNotEmpty()) {
                    collection.bulkWrite(upserts.map { (id, data) -> upsertOf(id, data) })
                }
            }.onFailure { logger.warning("Mongo reconcileGroup($groupId) failed: ${it.message}") }
        }
    }

    /** Persist a single fact immediately (write-through on change). */
    suspend fun upsertFact(id: FactId, data: FactData) {
        withContext(IO) {
            runCatching {
                collection.replaceOne(
                    Filters.eq("_id", compositeKey(id)),
                    FactDocument.from(id, data),
                    ReplaceOptions().upsert(true),
                )
            }.onFailure { logger.warning("Mongo upsertFact($id) failed: ${it.message}") }
        }
    }

    /** Delete a single fact immediately (write-through when a fact is reset to 0 / removed). */
    suspend fun deleteFact(id: FactId) {
        withContext(IO) {
            runCatching {
                collection.deleteOne(Filters.eq("_id", compositeKey(id)))
            }.onFailure { logger.warning("Mongo deleteFact($id) failed: ${it.message}") }
        }
    }

    private fun upsertOf(id: FactId, data: FactData) = ReplaceOneModel(
        Filters.eq("_id", compositeKey(id)),
        FactDocument.from(id, data),
        ReplaceOptions().upsert(true),
    )

    data class FactDocument(
        @BsonId val id: String,
        val entryId: String,
        val groupId: String,
        val value: Int,
        val lastUpdate: String,
    ) {
        fun toFactPair(): Pair<FactId, FactData> =
            FactId(entryId, GroupId(groupId)) to FactData(value, LocalDateTime.parse(lastUpdate))

        companion object {
            fun from(id: FactId, data: FactData) = FactDocument(
                id = compositeKey(id),
                entryId = id.entryId,
                groupId = id.groupId.id,
                value = data.value,
                lastUpdate = data.lastUpdate.toString(),
            )
        }
    }

    companion object {
        private fun compositeKey(id: FactId): String = "${id.entryId}|${id.groupId.id}"
    }
}
