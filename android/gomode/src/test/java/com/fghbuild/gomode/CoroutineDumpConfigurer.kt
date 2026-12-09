// Lets a Robolectric test's runTest timeout print every live coroutine and where it suspended.
package com.fghbuild.gomode

import org.robolectric.config.AndroidConfigurer
import org.robolectric.internal.bytecode.InstrumentationConfiguration
import org.robolectric.internal.bytecode.Interceptors
import org.robolectric.internal.bytecode.ShadowProviders

/**
 * The unit-test JVM runs kotlinx-coroutines-core as a Java agent, which installs its debug probes in the
 * JVM's class loader (see build.gradle.kts). Robolectric loads kotlin.* from that loader but gives each
 * sandbox its own kotlinx.coroutines, so the probes record sandbox coroutines in the JVM loader's registry
 * while runTest, on timeout, dumps the sandbox's own registry, which has none. Sharing the debug package
 * makes both use the one registry. Robolectric's injector finds this class through META-INF/services.
 */
class CoroutineDumpConfigurer(
    shadowProviders: ShadowProviders,
) : AndroidConfigurer(shadowProviders) {
    override fun configure(
        builder: InstrumentationConfiguration.Builder,
        interceptors: Interceptors,
    ) {
        super.configure(builder, interceptors)
        builder.doNotAcquirePackage("kotlinx.coroutines.debug.internal.")
    }
}
