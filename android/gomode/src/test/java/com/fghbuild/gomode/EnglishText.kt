// Resolves UserText in the unit tests' default English resources, for assertions on what users read.
package com.fghbuild.gomode

import android.content.Context
import android.content.res.Resources
import androidx.test.core.app.ApplicationProvider
import com.fghbuild.gomode.errors.UserText

/** The application's resources in the unit tests' default English locale; needs a Robolectric test. */
internal val englishResources: Resources
    get() = ApplicationProvider.getApplicationContext<Context>().resources

/** This text as an English-locale user reads it, or empty for null; needs a Robolectric test. */
internal fun UserText?.english(): String = this?.resolve(englishResources).orEmpty()
