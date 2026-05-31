package fr.perrier.inkwell.storage

import com.typewritermc.core.entries.Query
import com.typewritermc.engine.paper.entry.entries.ExpirableFactEntry
import com.typewritermc.engine.paper.entry.entries.PersistableFactEntry
import com.typewritermc.engine.paper.facts.FactData
import com.typewritermc.engine.paper.facts.FactDatabase
import com.typewritermc.engine.paper.facts.FactId
import kotlinx.coroutines.runBlocking
import org.koin.core.context.GlobalContext
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.logging.Logger

/**
 * Syncs Typewriter's fact cache with MongoDB per player so facts follow players across the network:
 * loaded on connect, written back on quit/periodically.
 *
 * [FactDatabase] keeps all facts in a private `final` cache with no per-player hook, so we reach it by
 * reflection. Facts are scoped by [FactId.groupId] — `== player UUID` for the default per-player case.
 * Named-group facts aren't handled here; they ride the periodic upsert.
 */
class FactSessionSync(
    private val storage: MongoFactStorage,
    private val logger: Logger,
) {
    @Suppress("UNCHECKED_CAST")
    private val cache: MutableMap<FactId, FactData>? by lazy {
        runCatching {
            val factDatabase = GlobalContext.get().get<FactDatabase>()
            val field = FactDatabase::class.java.getDeclaredField("cache").apply { isAccessible = true }
            field.get(factDatabase) as MutableMap<FactId, FactData>
        }.onFailure {
            logger.severe("Could not access FactDatabase cache via reflection — cross-server facts disabled: ${it.message}")
        }.getOrNull()
    }

    // Last raw per-group cache state we observed, to skip periodic writes when nothing changed.
    private val lastRaw = ConcurrentHashMap<String, Map<FactId, FactData>>()

    /** Load a player's persisted facts from Mongo into Typewriter's cache (call on pre-login). */
    fun loadInto(uuid: UUID) {
        val cache = cache ?: return
        runCatching {
            val gid = uuid.toString()
            val facts = runBlocking { storage.loadFactsForGroup(gid) }
            // The DB is authoritative for this player: drop any stale local entries, then apply.
            cache.keys.removeAll { it.groupId.id == gid }
            cache.putAll(facts)
            lastRaw[gid] = facts
            if (facts.isNotEmpty()) logger.info("Loaded ${facts.size} fact(s) for $uuid from MongoDB")
        }.onFailure { logger.warning("Failed to load facts for $uuid: ${it.message}") }
    }

    /**
     * Reconcile a player's facts to Mongo *if they changed* since we last looked (no eviction).
     * Called periodically so command-based changes (/tw facts set|add|reset), which don't fire the
     * write-through trigger, still reach the DB. A cheap in-memory diff skips unchanged players.
     */
    fun flush(uuid: UUID) {
        val cache = cache ?: return
        val gid = uuid.toString()
        runCatching {
            val rawCurrent = cache.entries
                .filter { it.key.groupId.id == gid }
                .associate { it.key to it.value }
            if (rawCurrent == lastRaw[gid]) return@runCatching // nothing changed for this player
            lastRaw[gid] = rawCurrent

            val persistable = rawCurrent.filter { (id, data) -> isPersistable(id, data) }
                .map { it.key to it.value }
            runBlocking { storage.reconcileGroup(gid, persistable) }
            logger.info("Synced ${persistable.size} fact(s) for $uuid to MongoDB")
        }.onFailure { logger.warning("Failed to sync facts for $uuid: ${it.message}") }
    }

    /** Flush a player's facts then evict them from the cache (call on quit / shutdown). */
    fun flushAndEvict(uuid: UUID) {
        val cache = cache ?: return
        flush(uuid)
        runCatching {
            val gid = uuid.toString()
            cache.keys.removeAll { it.groupId.id == gid }
            lastRaw.remove(gid)
        }.onFailure { logger.warning("Failed to evict facts for $uuid: ${it.message}") }
    }

    /** Mirrors Typewriter's own persistence filter: only persistable, non-expired facts are stored. */
    private fun isPersistable(id: FactId, data: FactData): Boolean {
        val entry = Query.findById<PersistableFactEntry>(id.entryId) ?: return false
        if (!entry.canPersist(id, data)) return false
        if (entry is ExpirableFactEntry && entry.hasExpired(id, data)) return false
        return true
    }
}
