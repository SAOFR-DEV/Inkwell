package fr.perrier.inkwell.storage

import com.typewritermc.engine.paper.entry.entries.GroupId
import com.typewritermc.engine.paper.facts.FactData
import com.typewritermc.engine.paper.facts.FactId
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.time.LocalDateTime
import java.util.UUID

/** Pure tests for the keyed cache read — no Typewriter runtime / reflection involved. */
class FactCacheAccessTest {

    private val now: LocalDateTime = LocalDateTime.parse("2026-05-23T10:30:00")

    @Test
    fun `read returns the value for a matching entry id and player`() {
        val uuid = UUID.randomUUID()
        val cache = hashMapOf<FactId, FactData>(
            FactId("entry1", GroupId(uuid)) to FactData(5, now),
        )
        assertEquals(5, FactCacheAccess.read(cache, "entry1", uuid))
    }

    @Test
    fun `read returns null when the fact is absent`() {
        val uuid = UUID.randomUUID()
        val cache = hashMapOf<FactId, FactData>()
        assertNull(FactCacheAccess.read(cache, "missing", uuid))
    }

    @Test
    fun `read returns null for a different player`() {
        val mine = UUID.randomUUID()
        val other = UUID.randomUUID()
        val cache = hashMapOf<FactId, FactData>(
            FactId("entry1", GroupId(other)) to FactData(9, now),
        )
        assertNull(FactCacheAccess.read(cache, "entry1", mine))
    }
}
