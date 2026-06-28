package fr.perrier.inkwell

import me.clip.placeholderapi.expansion.PlaceholderExpansion
import org.bukkit.OfflinePlayer

/**
 * Thin PlaceholderAPI adapter exposing `%inkwell_fact_<name>%`. All logic lives in
 * [FactPlaceholderResolver]; this class only bridges PlaceholderAPI's contract. `persist() = true` keeps
 * it registered across `/papi reload` (it holds live references to Inkwell's in-memory state).
 */
class InkwellPlaceholderExpansion(
    private val resolver: FactPlaceholderResolver,
    private val version: String,
) : PlaceholderExpansion() {

    override fun getIdentifier(): String = "inkwell"
    override fun getAuthor(): String = "PerrierBottle"
    override fun getVersion(): String = version
    override fun persist(): Boolean = true

    override fun onRequest(player: OfflinePlayer?, params: String): String? =
        resolver.resolve(params, player?.uniqueId)
}
