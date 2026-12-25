package com.blocker.app.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import com.blocker.app.BlockerApp

/**
 * Progressive phone lockout ("pause forcée") has been disabled per user request.
 * Kept as a stub activity so any in-flight/resumed task cleanly clears state and finishes.
 */
class LockoutActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        (application as? BlockerApp)?.preferences?.clearLockoutState()
        finish()
    }

    companion object {
        @Volatile
        var isVisible: Boolean = false
    }
}
