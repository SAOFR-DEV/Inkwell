package fr.perrier.inkwell.storage

import com.typewritermc.core.interaction.Interaction
import com.typewritermc.engine.paper.entry.entries.Event
import com.typewritermc.engine.paper.entry.entries.ExpirableFactEntry
import com.typewritermc.engine.paper.entry.entries.PersistableFactEntry
import com.typewritermc.engine.paper.facts.RefreshFactTrigger
import com.typewritermc.engine.paper.interaction.TriggerContinuation
import com.typewritermc.engine.paper.interaction.TriggerHandler
import java.util.logging.Logger

/**
 * Persists a fact the instant it changes, so its value reaches the DB before a server switch reads it
 * on pre-login (quit-only flushing loses the proxy race: the target server reads before the source's
 * quit fires).
 *
 * Reacts to [RefreshFactTrigger], which Typewriter fires on gameplay fact changes (actions, dialogue).
 * Command writes (`/tw facts set`) bypass it and are covered by the periodic/quit flushes.
 */
class FactWriteThroughHandler(
    private val storage: MongoFactStorage,
    private val logger: Logger,
) : TriggerHandler {

    override suspend fun trigger(event: Event, currentInteraction: Interaction?): TriggerContinuation {
        val refreshes = event.triggers.filterIsInstance<RefreshFactTrigger>()
        if (refreshes.isEmpty()) return TriggerContinuation.Nothing

        val player = event.player
        for (refresh in refreshes) {
            val entry = refresh.fact.get() as? PersistableFactEntry ?: continue
            val factId = entry.identifier(player) ?: continue
            val data = entry.readForPlayersGroup(player)

            val shouldDelete = data.value == 0 ||
                !entry.canPersist(factId, data) ||
                (entry is ExpirableFactEntry && entry.hasExpired(factId, data))

            runCatching {
                if (shouldDelete) storage.deleteFact(factId) else storage.upsertFact(factId, data)
            }.onFailure { logger.warning("Fact write-through failed for $factId: ${it.message}") }
        }
        return TriggerContinuation.Nothing
    }
}
