package fr.perrier.inkwell.storage

import com.typewritermc.engine.paper.entry.entries.GroupId
import com.typewritermc.engine.paper.facts.FactData
import com.typewritermc.engine.paper.facts.FactDatabase
import com.typewritermc.engine.paper.facts.FactId
import org.koin.core.context.GlobalContext
import java.util.UUID
import java.util.logging.Logger

/**
 * Shared access to Typewriter's private [FactDatabase] fact cache. Typewriter exposes no per-player hook,
 * so we reach the cache by guarded reflection — used both by [FactSessionSync] (cross-server sync) and by
 * the `%inkwell_fact_<name>%` placeholder (read-only display).
 */
object FactCacheAccess {

    @Suppress("UNCHECKED_CAST")
    fun reflect(logger: Logger): MutableMap<FactId, FactData>? =
        runCatching {
            val factDatabase = GlobalContext.get().get<FactDatabase>()
            val field = FactDatabase::class.java.getDeclaredField("cache").apply { isAccessible = true }
            field.get(factDatabase) as MutableMap<FactId, FactData>
        }.onFailure {
            logger.severe("Could not access FactDatabase cache via reflection — cross-server facts disabled: ${it.message}")
        }.getOrNull()

    /** Read one player's value for [entryId] from the loaded cache, or null if absent. O(1) keyed lookup. */
    fun read(cache: Map<FactId, FactData>, entryId: String, uuid: UUID): Int? =
        cache[FactId(entryId, GroupId(uuid))]?.value
}
