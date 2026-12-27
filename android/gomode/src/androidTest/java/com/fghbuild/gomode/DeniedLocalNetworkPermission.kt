// Runs each local network scenario in its own instrumentation process, with access refused before.
package com.fghbuild.gomode

@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
annotation class DeniedLocalNetworkPermission
