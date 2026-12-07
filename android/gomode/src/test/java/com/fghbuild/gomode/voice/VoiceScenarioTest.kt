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
        val scenario = scenarios.getValue("garden_to_library")
        assertEquals(listOf("garden", "library"), scenario.services.map { it.id })
        assertEquals(3, scenario.turns.size)
        assertEquals(
            listOf(ScenarioCallCheck("garden", "search"), ScenarioCallCheck("library", "search")),
            scenario.checks.calls,
        )
    }

    @Test
    fun `decodes a scenario without checks`() {
        val scenario =
            decodeVoiceScenario(
                """{"version":1,"turns":["Hi"],"services":[{"id":"a","label":"A","instructions":"","tools":[]}]}""",
            )
        assertEquals(ScenarioChecks(), scenario.checks)
    }

    @Test
    fun `rejects an unknown checks member`() {
        assertThrows(SerializationException::class.java) {
            decodeVoiceScenario(
                """{"version":1,"turns":["Hi"],"services":[],"checks":{"answer":["x"]}}""",
            )
        }
    }

    @Test
    fun `rejects an unknown member`() {
        assertThrows(SerializationException::class.java) {
            decodeVoiceScenario(
                """{"version":1,"turns":["Hi"],""" +
                    """"services":[{"id":"a","label":"A","instructions":"","tools":[],"url":"x"}]}""",
            )
        }
    }

    @Test
    fun `rejects another version`() {
        assertThrows(IllegalArgumentException::class.java) {
            decodeVoiceScenario("""{"version":2,"turns":["Hi"],"services":[]}""")
        }
    }
}
