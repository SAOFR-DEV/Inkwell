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

    private fun resolver(
        catalog: Map<String, String>,
        cache: Map<FactId, FactData>?,
    ) = FactPlaceholderResolver(
        catalogProvider = { catalog },
        cacheProvider = { cache },
        default = "0",
    )

    @Test
    fun `resolves a known fact to its value`() {
        val r = resolver(
            catalog = mapOf("p1_kill" to "entry1"),
            cache = mapOf(FactId("entry1", GroupId(uuid)) to FactData(3, now)),
        )
        assertEquals("3", r.resolve("fact_p1_kill", uuid))
    }

    @Test
    fun `unknown name returns the default`() {
        val r = resolver(catalog = emptyMap(), cache = emptyMap())
        assertEquals("0", r.resolve("fact_unknown", uuid))
    }

    @Test
    fun `name in catalog but value unset returns the default`() {
        val r = resolver(catalog = mapOf("p1_kill" to "entry1"), cache = emptyMap())
        assertEquals("0", r.resolve("fact_p1_kill", uuid))
    }

    @Test
    fun `null player returns the default`() {
        val r = resolver(catalog = mapOf("p1_kill" to "entry1"), cache = emptyMap())
        assertEquals("0", r.resolve("fact_p1_kill", null))
    }

    @Test
    fun `params not starting with fact_ returns null`() {
        val r = resolver(catalog = emptyMap(), cache = emptyMap())
        assertNull(r.resolve("something_else", uuid))
    }

    @Test
    fun `null cache returns the default`() {
        val r = resolver(catalog = mapOf("p1_kill" to "entry1"), cache = null)
        assertEquals("0", r.resolve("fact_p1_kill", uuid))
    }
}
