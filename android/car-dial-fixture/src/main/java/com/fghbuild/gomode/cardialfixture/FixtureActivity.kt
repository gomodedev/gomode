// Gives the independent fixture its own foreground app slot before reclaiming Go Mode's cached process, or
// covers Go Mode's call screen in place of the dialer.
package com.fghbuild.gomode.cardialfixture

import android.app.Activity
import android.os.Bundle
import android.widget.TextView

class FixtureActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(intent.getBooleanExtra(EXTRA_SHOW_WHEN_LOCKED, false))
        setContentView(
            TextView(this).apply {
                id = android.R.id.text1
                setText(R.string.fixture_title)
            },
        )
    }

    companion object {
        const val EXTRA_SHOW_WHEN_LOCKED = "show_when_locked"
    }
}
