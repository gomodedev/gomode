// Tests that the Android decoder reads every checked-in voice eval scenario and rejects what Go rejects.
package com.fghbuild.gomode.voice

import kotlinx.serialization.SerializationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class VoiceScenarioTest {
    @Test
    fun `decodes every checked-in scenario`() {
        val scenarios = checkedInVoiceScenarios()
        assertEquals(setOf("garden_to_library"), scenarios.keys)
        assertEquals(listOf("garden", "library"), scenarios.getValue("garden_to_library").services.map { it.id })
    }

    @Test
    fun `rejects an unknown member`() {
        assertThrows(SerializationException::class.java) {
            decodeVoiceScenario(
                """{"version":1,"services":[{"id":"a","label":"A","instructions":"","tools":[],"url":"x"}]}""",
            )
        }
    }

    @Test
    fun `rejects another version`() {
        assertThrows(IllegalArgumentException::class.java) {
            decodeVoiceScenario("""{"version":2,"services":[]}""")
        }
    }
}
