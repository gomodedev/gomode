// Robolectric Compose rule whose wall-time waits tolerate a starved host.
package com.fghbuild.gomode

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.espresso.AppNotIdleException
import androidx.test.espresso.IdlingPolicies
import androidx.test.ext.junit.rules.ActivityScenarioRule
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.debug.DebugProbes
import org.junit.runner.Description
import org.junit.runners.model.Statement
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.minutes

/**
 * Compose waits run in wall time: waitUntil and the node waits default to 1 s, and each idle wait to
 * Espresso's 60 s master policy. A shared host that starves the test JVM stretches a progressing test past
 * both; a JVM's first composition has taken over 60 s there. Every wait here lasts at least [WAIT] and every
 * idle wait [IDLE]. Both stay below the 3 min runTest budget that android/build.gradle.kts sets, so a stuck
 * wait reports its own failure first.
 *
 * A wait that still fails reports no pending work, so the rule prints every live coroutine and thread to the
 * test's standard error, kept in build/test-results, while the composition is still live.
 */
class LoadTolerantComposeRule private constructor(
    private val rule: AndroidComposeTestRule<ActivityScenarioRule<ComponentActivity>, ComponentActivity>,
) : ComposeContentTestRule by rule {
    constructor() : this(createAndroidComposeRule<ComponentActivity>())

    val activity: ComponentActivity get() = rule.activity
    val activityRule: ActivityScenarioRule<ComponentActivity> get() = rule.activityRule

    override fun apply(
        base: Statement,
        description: Description,
    ): Statement {
        val diagnosed =
            object : Statement() {
                override fun evaluate() {
                    try {
                        base.evaluate()
                    } catch (e: ComposeTimeoutException) {
                        dumpLiveWork(e)
                        throw e
                    } catch (e: AppNotIdleException) {
                        dumpLiveWork(e)
                        throw e
                    }
                }
            }
        val inner = rule.apply(diagnosed, description)
        return object : Statement() {
            override fun evaluate() {
                IdlingPolicies.setMasterPolicyTimeout(IDLE.inWholeSeconds, TimeUnit.SECONDS)
                inner.evaluate()
            }
        }
    }

    override fun waitUntil(
        timeoutMillis: Long,
        condition: () -> Boolean,
    ) = rule.waitUntil(atLeast(timeoutMillis), condition)

    override fun waitUntil(
        conditionDescription: String,
        timeoutMillis: Long,
        condition: () -> Boolean,
    ) = rule.waitUntil(conditionDescription, atLeast(timeoutMillis), condition)

    override fun waitUntilNodeCount(
        matcher: SemanticsMatcher,
        count: Int,
        timeoutMillis: Long,
        useUnmergedTree: Boolean,
    ) = rule.waitUntilNodeCount(matcher, count, atLeast(timeoutMillis), useUnmergedTree)

    override fun waitUntilAtLeastOneExists(
        matcher: SemanticsMatcher,
        timeoutMillis: Long,
        useUnmergedTree: Boolean,
    ) = rule.waitUntilAtLeastOneExists(matcher, atLeast(timeoutMillis), useUnmergedTree)

    override fun waitUntilExactlyOneExists(
        matcher: SemanticsMatcher,
        timeoutMillis: Long,
        useUnmergedTree: Boolean,
    ) = rule.waitUntilExactlyOneExists(matcher, atLeast(timeoutMillis), useUnmergedTree)

    override fun waitUntilDoesNotExist(
        matcher: SemanticsMatcher,
        timeoutMillis: Long,
        useUnmergedTree: Boolean,
    ) = rule.waitUntilDoesNotExist(matcher, atLeast(timeoutMillis), useUnmergedTree)

    // DebugProbes is experimental; a diagnostic dump tolerates its format changing.
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun dumpLiveWork(failure: Throwable) {
        System.err.println("Live work when ${failure::class.simpleName} was thrown:")
        if (DebugProbes.isInstalled) DebugProbes.dumpCoroutines(System.err)
        for ((thread, stack) in Thread.getAllStackTraces()) {
            System.err.println("\nThread \"${thread.name}\" ${thread.state}")
            stack.forEach { System.err.println("\tat $it") }
        }
    }

    private fun atLeast(timeoutMillis: Long) = maxOf(timeoutMillis, WAIT.inWholeMilliseconds)

    private companion object {
        val WAIT = 1.minutes
        val IDLE = 2.minutes
    }
}
