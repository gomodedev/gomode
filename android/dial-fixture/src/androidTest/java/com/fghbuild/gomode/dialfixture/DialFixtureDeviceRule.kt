// Refuses physical devices and existing or unknown credentials before the dial fixture lifecycle runs.
package com.fghbuild.gomode.dialfixture

import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runners.model.Statement

internal class DialFixtureDeviceRule(
    private val shell: (String) -> String,
    private val isDeviceSecure: () -> Boolean,
) : TestRule {
    override fun apply(
        base: Statement,
        description: Description,
    ): Statement =
        object : Statement() {
            override fun evaluate() {
                check(shell("getprop ro.kernel.qemu").trim() == "1") {
                    "Dial tests require an emulator; device settings were not changed"
                }
                check(!isDeviceSecure()) {
                    "Dial tests require an emulator without a secure credential; device settings were not changed"
                }
                base.evaluate()
            }
        }
}
