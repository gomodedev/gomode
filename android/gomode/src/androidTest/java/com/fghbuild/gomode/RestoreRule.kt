// Undoes a test's changes to the device and the application after the test passes, fails, or times out.
package com.fghbuild.gomode

import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runners.model.MultipleFailureException
import org.junit.runners.model.Statement

/**
 * A finally in the test body does not replace this rule: at a timeout, JUnit abandons the body's thread, which
 * can stay blocked in a shell command, and runs rules on another. Order it after the rule that owns the
 * Activity, so that the undos run while that Activity still exists.
 */
class RestoreRule : TestRule {
    private val undos = mutableListOf<() -> Unit>()
    private var ended = false

    /** Registers [undo]; call it before the change, which can itself hang. Undos run newest first. */
    @Synchronized
    fun undoLater(undo: () -> Unit) {
        check(!ended) { "The test ended; an abandoned thread must not change the device" }
        undos += undo
    }

    override fun apply(
        base: Statement,
        description: Description,
    ): Statement =
        object : Statement() {
            override fun evaluate() {
                val failures = listOfNotNull(runCatching { base.evaluate() }.exceptionOrNull())
                MultipleFailureException.assertEmpty(
                    failures + end().mapNotNull { runCatching(it).exceptionOrNull() },
                )
            }
        }

    @Synchronized
    private fun end(): List<() -> Unit> {
        ended = true
        return undos.reversed()
    }
}
