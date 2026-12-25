// Tests the call-audio hold that phone chimes wait on: release and ownership.
package com.fghbuild.gomode.voice

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CallAudioRouteTest {
    @Test
    fun aWaitEndsWhenItsCallReleasesTheRouteAndAnOlderCallCannotReleaseANewerHold() =
        runTest {
            val route = CallAudioRoute()
            val older = Any()
            val newer = Any()
            route.hold(older)
            route.hold(newer)
            var settled = false
            launch {
                route.awaitSettled()
                settled = true
            }
            runCurrent()
            route.release(older)
            runCurrent()
            assertFalse(settled)
            route.release(newer)
            runCurrent()
            assertTrue(settled)
            assertEquals(0L, currentTime)
        }
}
