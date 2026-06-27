package fr.perrier.inkwell

import com.typewritermc.engine.paper.facts.FactData
import com.typewritermc.engine.paper.facts.FactId
import fr.perrier.inkwell.storage.FactCacheAccess
import java.util.UUID

/**
 * Pure resolution logic behind `%inkwell_fact_<name>%`: name -> entryId (via the synced catalog) ->
 * value (from Typewriter's already-loaded fact cache). Returns [default] for an unknown name, an unset
 * value, or no player; returns `null` when [params] isn't a `fact_` placeholder, so PlaceholderAPI keeps
 * looking. No Mongo I/O here — both inputs are provided by the caller.
 */
class FactPlaceholderResolver(
    private val catalogProvider: () -> Map<String, String>,
    private val cacheProvider: () -> Map<FactId, FactData>?,
    private val default: String,
) {
    fun resolve(params: String, uuid: UUID?): String? {
        if (!params.startsWith(PREFIX)) return null
        if (uuid == null) return default
        val name = params.removePrefix(PREFIX)
        val entryId = catalogProvider()[name] ?: return default
        val cache = cacheProvider() ?: return default
        return (FactCacheAccess.read(cache, entryId, uuid) ?: return default).toString()
    }

    companion object {
        const val PREFIX = "fact_"
    }
}
