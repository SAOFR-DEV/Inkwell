package fr.perrier.inkwell

import com.typewritermc.engine.paper.entry.entries.GroupId
import com.typewritermc.engine.paper.facts.FactData
import com.typewritermc.engine.paper.facts.FactId
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.time.LocalDateTime
import java.util.UUID

class FactPlaceholderResolverTest {

    private val now: LocalDateTime = LocalDateTime.parse("2026-05-23T10:30:00")
    private val uuid: UUID = UUID.randomUUID()

    private fun resolver(cache: Map<FactId, FactData>?) =
        FactPlaceholderResolver(cacheProvider = { cache }, default = "0")

    @Test
    fun `resolves a known entry id to its value`() {
        val r = resolver(mapOf(FactId("entry1", GroupId(uuid)) to FactData(3, now)))
        assertEquals("3", r.resolve("fact_entry1", uuid))
    }

    @Test
    fun `unset value returns the default`() {
        val r = resolver(emptyMap())
        assertEquals("0", r.resolve("fact_entry1", uuid))
    }

    @Test
    fun `null player returns the default`() {
        val r = resolver(emptyMap())
        assertEquals("0", r.resolve("fact_entry1", null))
    }

    @Test
    fun `params not starting with fact_ returns null`() {
        val r = resolver(emptyMap())
        assertNull(r.resolve("something_else", uuid))
    }

    @Test
    fun `null cache returns the default`() {
        val r = resolver(null)
        assertEquals("0", r.resolve("fact_entry1", uuid))
    }
}
