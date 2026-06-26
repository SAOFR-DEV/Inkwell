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
 *
 * Two invariants keep a sync from ever destroying data:
 *  - **Ownership** ([owned]): a group is only reconciled while this server has it loaded. A flush for a
 *    player who was evicted (server switch / quit) or never loaded would see an empty cache and wipe
 *    every one of their facts. Such flushes are skipped.
 *  - **Presence, not persistability**: deletion is keyed on what's still in the cache, never on the
 *    subset this server can persist — so a fact whose entry isn't defined here is kept, not deleted.
 */
class FactSessionSync(
    private val storage: MongoFactStorage,
    private val logger: Logger,
    cacheProvider: () -> MutableMap<FactId, FactData>? = { reflectFactCache(logger) },
) {
    private val cache: MutableMap<FactId, FactData>? by lazy(cacheProvider)

    // Last raw per-group cache state we observed, to skip periodic writes when nothing changed.
    private val lastRaw = ConcurrentHashMap<String, Map<FactId, FactData>>()

    // Groups this server instance currently has loaded. Only these may be reconciled (see class doc).
    private val owned = ConcurrentHashMap.newKeySet<String>()

    // Per-group lock (striped) so a periodic flush can't observe a half-evicted cache mid-quit, and so
    // load/flush/evict for one player never interleave. Fixed-size: no per-player allocation or leak.
    private val locks = Array(16) { Any() }
    private fun lockFor(gid: String): Any = locks[(gid.hashCode() and 0x7fffffff) % locks.size]

    /** Load a player's persisted facts from Mongo into Typewriter's cache (call on pre-login). */
    fun loadInto(uuid: UUID) {
        val cache = cache ?: return
        val gid = uuid.toString()
        synchronized(lockFor(gid)) {
            runCatching {
                val facts = runBlocking { storage.loadFactsForGroup(gid) }
                // The DB is authoritative for this player: drop any stale local entries, then apply.
                cache.keys.removeAll { it.groupId.id == gid }
                cache.putAll(facts)
                lastRaw[gid] = facts
                owned.add(gid) // we now own this player's facts on this server
                if (facts.isNotEmpty()) logger.info("Loaded ${facts.size} fact(s) for $uuid from MongoDB")
            }.onFailure { logger.warning("Failed to load facts for $uuid: ${it.message}") }
        }
    }

    /**
     * Reconcile a player's facts to Mongo *if they changed* since we last looked (no eviction).
     * Called periodically so command-based changes (/tw facts set|add|reset), which don't fire the
     * write-through trigger, still reach the DB. A cheap in-memory diff skips unchanged players.
     *
     * No-ops for players this server doesn't own: the periodic task captures the online list a tick
     * before running, so a player can quit (and be evicted) in between — reconciling them then would
     * delete their facts from an empty cache.
     */
    fun flush(uuid: UUID) {
        val cache = cache ?: return
        val gid = uuid.toString()
        if (gid !in owned) return // fast path: not ours — never reconcile
        synchronized(lockFor(gid)) {
            if (gid !in owned) return // re-check under lock (a concurrent quit may have evicted)
            flushLocked(gid, uuid, cache)
        }
    }

    /** Flush a player's facts then evict them from the cache (call on quit / shutdown). */
    fun flushAndEvict(uuid: UUID) {
        val cache = cache ?: return
        val gid = uuid.toString()
        synchronized(lockFor(gid)) {
            if (gid in owned) flushLocked(gid, uuid, cache) // final reconcile while still loaded
            owned.remove(gid) // stop owning: any later/concurrent flush now no-ops
            runCatching {
                cache.keys.removeAll { it.groupId.id == gid }
                lastRaw.remove(gid)
            }.onFailure { logger.warning("Failed to evict facts for $uuid: ${it.message}") }
        }
    }

    /** Core reconcile. Caller must hold [lockFor] and have verified ownership. */
    private fun flushLocked(gid: String, uuid: UUID, cache: MutableMap<FactId, FactData>) {
        runCatching {
            val rawCurrent = cache.entries
                .filter { it.key.groupId.id == gid }
                .associate { it.key to it.value }
            if (rawCurrent == lastRaw[gid]) return@runCatching // nothing changed for this player
            lastRaw[gid] = rawCurrent

            // Upsert only what this server can persist, but key deletion on everything still present —
            // so facts whose entry isn't defined here are kept, not wiped (see MongoFactStorage docs).
            val upserts = rawCurrent.filter { (id, data) -> isPersistable(id, data) }
                .map { it.key to it.value }
            runBlocking { storage.reconcileGroup(gid, upserts, rawCurrent.keys) }
            logger.info("Synced ${upserts.size} fact(s) for $uuid to MongoDB")
        }.onFailure { logger.warning("Failed to sync facts for $uuid: ${it.message}") }
    }

    /** Mirrors Typewriter's own persistence filter: only persistable, non-expired facts are stored. */
    private fun isPersistable(id: FactId, data: FactData): Boolean {
        val entry = Query.findById<PersistableFactEntry>(id.entryId) ?: return false
        if (!entry.canPersist(id, data)) return false
        if (entry is ExpirableFactEntry && entry.hasExpired(id, data)) return false
        return true
    }

    companion object {
        @Suppress("UNCHECKED_CAST")
        private fun reflectFactCache(logger: Logger): MutableMap<FactId, FactData>? =
            runCatching {
                val factDatabase = GlobalContext.get().get<FactDatabase>()
                val field = FactDatabase::class.java.getDeclaredField("cache").apply { isAccessible = true }
                field.get(factDatabase) as MutableMap<FactId, FactData>
            }.onFailure {
                logger.severe("Could not access FactDatabase cache via reflection — cross-server facts disabled: ${it.message}")
            }.getOrNull()
    }
}
