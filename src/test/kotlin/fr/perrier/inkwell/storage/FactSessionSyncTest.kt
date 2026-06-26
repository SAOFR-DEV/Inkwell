package fr.perrier.inkwell.storage

import com.typewritermc.engine.paper.entry.entries.GroupId
import com.typewritermc.engine.paper.facts.FactData
import com.typewritermc.engine.paper.facts.FactId
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.time.LocalDateTime
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.logging.Logger

/**
 * Unit tests for [FactSessionSync] over an in-memory stand-in for Typewriter's FactDatabase cache.
 * No MongoDB needed — the storage layer is mocked, so these run without Docker.
 */
class FactSessionSyncTest {

    private val logger = Logger.getLogger("FactSessionSyncTest")
    private val now: LocalDateTime = LocalDateTime.parse("2026-05-23T10:30:00")

    @Test
    fun `a late flush after eviction never reconciles an evicted player (server-switch race)`() {
        val uuid = UUID.randomUUID()
        val kills = FactId("kills", GroupId(uuid))

        val storage = mockk<MongoFactStorage>()
        coEvery { storage.loadFactsForGroup(uuid.toString()) } returns mapOf(kills to FactData(7, now))
        coEvery { storage.reconcileGroup(any(), any(), any()) } returns Unit

        val cache = ConcurrentHashMap<FactId, FactData>()
        val sync = FactSessionSync(storage, logger) { cache }

        sync.loadInto(uuid)        // server loads the player on connect
        sync.flushAndEvict(uuid)   // player switches away -> facts flushed and evicted
        sync.flush(uuid)           // a periodic flush captured just before the quit fires late

        // The player is no longer owned by this server: reconciling an empty cache would wipe the DB.
        coVerify(exactly = 0) { storage.reconcileGroup(uuid.toString(), any(), any()) }
    }

    @Test
    fun `flush keeps every cached fact present even when none are persistable here`() {
        val uuid = UUID.randomUUID()
        val grp = GroupId(uuid)

        val storage = mockk<MongoFactStorage>()
        coEvery { storage.loadFactsForGroup(uuid.toString()) } returns emptyMap()
        val present = slot<Collection<FactId>>()
        coEvery { storage.reconcileGroup(uuid.toString(), any(), capture(present)) } returns Unit

        val cache = ConcurrentHashMap<FactId, FactData>()
        val sync = FactSessionSync(storage, logger) { cache }
        sync.loadInto(uuid) // empty load -> player is owned, lastRaw = {}

        // Facts now appear in Typewriter's cache — e.g. loaded for entries this server doesn't define,
        // so isPersistable() rejects them all. They must still be reported as "present" (kept), not deleted.
        val ids = (1..10).map { FactId("fact_$it", grp) }
        ids.forEachIndexed { i, id -> cache[id] = FactData(i + 1, now) }

        sync.flush(uuid)

        coVerify(exactly = 1) { storage.reconcileGroup(uuid.toString(), any(), any()) }
        assertEquals(10, present.captured.size) // deletion keyed on presence, not persistability
    }
}
