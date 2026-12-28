// Verifies that every undo runs, newest first, when the test and an undo fail.
package com.fghbuild.gomode

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.Description
import org.junit.runners.model.MultipleFailureException
import org.junit.runners.model.Statement

class RestoreRuleTest {
    @Test
    fun everyUndoRunsNewestFirstWhenTheTestAndAnUndoFail() {
        val rule = RestoreRule()
        val undone = mutableListOf<String>()
        val test =
            object : Statement() {
                override fun evaluate() {
                    rule.undoLater { undone += "first" }
                    rule.undoLater { error("undo failed") }
                    rule.undoLater { undone += "last" }
                    error("test failed")
                }
            }
        val failure =
            assertThrows(MultipleFailureException::class.java) {
                rule.apply(test, Description.createTestDescription(javaClass, "failing")).evaluate()
            }
        assertEquals(listOf("last", "first"), undone)
        assertEquals(listOf("test failed", "undo failed"), failure.failures.map { it.message })
        assertThrows(IllegalStateException::class.java) { rule.undoLater {} }
    }
}
