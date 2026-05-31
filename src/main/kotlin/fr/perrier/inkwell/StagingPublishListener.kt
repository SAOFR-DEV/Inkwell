package fr.perrier.inkwell

import com.typewritermc.engine.paper.entry.StagingState
import com.typewritermc.engine.paper.events.StagingChangeEvent
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener

/**
 * Listens for Typewriter publishing its staging state. When pages reach [StagingState.PUBLISHED]
 * the `pages/` folder on disk is up to date, so we trigger a backup to MongoDB.
 */
class StagingPublishListener(private val onPublished: () -> Unit) : Listener {

    @EventHandler
    fun onStagingChange(event: StagingChangeEvent) {
        if (event.newState == StagingState.PUBLISHED) {
            onPublished()
        }
    }
}
