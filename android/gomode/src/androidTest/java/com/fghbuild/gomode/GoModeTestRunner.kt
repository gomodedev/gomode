// Runs instrumented tests with a local model engine that fails every test not marked @ModelAcceptance.
//
// Ordinary tests must never load a local model: on a device holding real weights, one that selects
// the local language model would load them, and the app's preparation turns any engine failure into
// a voice status that no assertion sees. The guard therefore crashes the app process, which fails
// the running test with the guard's message and ends the run. A test that needs an engine sets a
// controlled one on GoModeApplication.localLlmEngines and restores the guard afterwards.
package com.fghbuild.gomode

import android.app.Application
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.test.espresso.IdlingPolicies
import androidx.test.runner.AndroidJUnitRunner
import org.junit.runner.Description
import org.junit.runner.notification.Failure
import org.junit.runner.notification.RunListener
import java.util.concurrent.TimeUnit

class GoModeTestRunner : AndroidJUnitRunner() {
    override fun onCreate(arguments: Bundle) {
        // runTest's wall-time budget, which android/build.gradle.kts sets for the JVM tests.
        System.setProperty("kotlinx.coroutines.test.default_timeout", "3m")
        // Compose's idle waits use Espresso's master policy, 60 s by default, which a loaded emulator can exceed
        // while still progressing. It stays below runTest's budget, so a stuck idle wait reports its own failure.
        IdlingPolicies.setMasterPolicyTimeout(2, TimeUnit.MINUTES)
        val listeners =
            listOfNotNull(
                arguments.getString("listener"),
                ModelAcceptanceListener::class.java.name,
                FailureDiagnosticsListener::class.java.name,
            )
        arguments.putString("listener", listeners.joinToString(","))
        super.onCreate(arguments)
    }

    override fun callApplicationOnCreate(app: Application) {
        val goMode = app as GoModeApplication
        val real = goMode.localLlmEngines
        goMode.localLlmEngines = { model ->
            if (!ModelAcceptanceListener.running) {
                val failure =
                    IllegalStateException(
                        "An ordinary instrumented test created the real $model engine. Only @ModelAcceptance " +
                            "tests may load a model; set a controlled engine on GoModeApplication.localLlmEngines.",
                    )
                Handler(Looper.getMainLooper()).post { throw failure }
                throw failure
            }
            real(model)
        }
        super.callApplicationOnCreate(app)
    }
}

// Tracks whether the running test is marked @ModelAcceptance; the runner registers it by class name.
class ModelAcceptanceListener : RunListener() {
    override fun testStarted(description: Description) {
        running =
            description.getAnnotation(ModelAcceptance::class.java) != null ||
            description.testClass?.isAnnotationPresent(ModelAcceptance::class.java) == true
    }

    override fun testFinished(description: Description) {
        running = false
    }

    companion object {
        @Volatile
        var running = false
            private set
    }
}

// Captures a screenshot and window hierarchy dump whenever any instrumented test fails,
// unless an inner FailureDiagnosticsRule already captured while the Activity was still open.
class FailureDiagnosticsListener : RunListener() {
    override fun testStarted(description: Description) {
        captured = null
    }

    override fun testFailure(failure: Failure) {
        if (failure.description == captured) return
        captureFailureDiagnostics(failureDiagnosticsLabel(failure.description))
    }

    companion object {
        @Volatile
        private var captured: Description? = null

        internal fun markCaptured(description: Description) {
            captured = description
        }
    }
}
