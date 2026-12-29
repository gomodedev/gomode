// The launcher icon and Go Mode's own intents keep one screen in the task, with a file picker open above it.
package com.fghbuild.gomode

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Intent
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import androidx.test.uiautomator.UiDevice
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap

private const val POLL_MS = 50L

class SingleScreenTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val device = UiDevice.getInstance(instrumentation)
    private val context = instrumentation.targetContext

    // The latest stage of each screen created during the test. Starting the test's task destroys any screen that an
    // earlier test left open, which does not count.
    private val screens = ConcurrentHashMap<MainActivity, Stage>()
    private val tracker =
        ActivityLifecycleCallback { activity, stage ->
            if (activity is MainActivity && (stage == Stage.PRE_ON_CREATE || screens.containsKey(activity))) {
                screens[activity] = stage
            }
        }

    @Before
    fun trackScreens() = ActivityLifecycleMonitorRegistry.getInstance().addLifecycleCallback(tracker)

    @After
    fun closeScreens() {
        ActivityLifecycleMonitorRegistry.getInstance().removeLifecycleCallback(tracker)
        // Finishing the screen, which the test moved off the task's root, would leave the picker for the next test.
        context.getSystemService(ActivityManager::class.java).appTasks.forEach { it.finishAndRemoveTask() }
    }

    @Test
    fun theIconKeepsAnOpenPickerAndAnOwnIntentShowsTheSameScreen() {
        // Not the launcher's intent, so Android does not match the icon to this task.
        context.startActivity(
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
        )
        waitFor("Go Mode shows") { screens.values.toList() == listOf(Stage.RESUMED) }
        val shown = screens.keys.single()
        instrumentation.runOnMainSync {
            shown.startActivity(
                Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"),
            )
        }
        waitFor("the file picker covers Go Mode") {
            screens[shown] == Stage.STOPPED && device.currentPackageName != context.packageName
        }
        val picker = device.currentPackageName

        context.startActivity(
            Intent
                .makeMainActivity(ComponentName(context, MainActivity::class.java))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED),
        )
        waitFor("the icon's second screen closes") {
            screens.size == 2 && screens.filterKeys { it !== shown }.values.single() == Stage.DESTROYED
        }
        device.waitForIdle()
        assertEquals("The icon closed the file picker", picker, device.currentPackageName)
        assertEquals(Stage.STOPPED, screens[shown])

        context.startActivity(MainActivity.showIntent(context))
        waitFor("Go Mode's own intent shows a screen") { screens.containsValue(Stage.RESUMED) }
        assertEquals("Go Mode's own intent opened another screen", 2, screens.size)
        assertEquals(Stage.RESUMED, screens[shown])
    }

    private fun waitFor(
        what: String,
        condition: () -> Boolean,
    ) {
        val deadline = System.currentTimeMillis() + GOMODE_DEFAULT_TIMEOUT_MS
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "Timed out waiting until $what: ${screens.values}" }
            Thread.sleep(POLL_MS)
        }
    }
}
