// Resolves UserText in the instrumented app's resources, for assertions on what users read.
package com.fghbuild.gomode

import androidx.test.platform.app.InstrumentationRegistry
import com.fghbuild.gomode.errors.UserText

/** This text as the test device's user reads it; instrumented runs use an English-locale device. */
internal fun UserText.english(): String = resolve(InstrumentationRegistry.getInstrumentation().targetContext.resources)
