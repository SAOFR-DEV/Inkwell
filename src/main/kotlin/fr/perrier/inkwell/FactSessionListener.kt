package fr.perrier.inkwell

import fr.perrier.inkwell.storage.FactSessionSync
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.player.AsyncPlayerPreLoginEvent
import org.bukkit.event.player.PlayerQuitEvent

/**
 * Drives per-player fact sync across the network: load a player's facts from MongoDB before they
 * join, write them back when they leave.
 */
class FactSessionListener(private val sync: FactSessionSync) : Listener {

    // Pre-login runs off the main thread and before the player is added to the world, so facts are
    // in the cache by the time anything reads them — without blocking the server tick.
    @EventHandler(priority = EventPriority.MONITOR)
    fun onPreLogin(event: AsyncPlayerPreLoginEvent) {
        if (event.loginResult != AsyncPlayerPreLoginEvent.Result.ALLOWED) return
        sync.loadInto(event.uniqueId)
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onQuit(event: PlayerQuitEvent) {
        sync.flushAndEvict(event.player.uniqueId)
    }
}
