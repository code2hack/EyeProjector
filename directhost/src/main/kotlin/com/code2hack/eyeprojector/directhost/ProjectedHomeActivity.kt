package com.code2hack.eyeprojector.directhost

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.WindowInsets
import android.view.WindowInsetsController
import com.code2hack.eyeprojector.directhost.apps.ChosenApp

/** Explicitly opened by the existing shell-owned session on its actual virtual display. */
class ProjectedHomeActivity : Activity() {
    private lateinit var home: ProjectedHomeView
    private lateinit var sessions: PhoneSessionController
    private var launchFeedbackIntent = 0L
    private var homeContext = ProjectionContext()
    private var stopped = false

    @Suppress("DEPRECATION") // Edge-to-edge is automatic on API 35, but optional on API 32–34.
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setDecorFitsSystemWindows(false)
        sessions = PhoneSessionController.get(this)
        home = ProjectedHomeView(this)
        savedInstanceState?.let { home.refresh(it.getString(SELECTION)) }
        bindIntent(intent)
        setContentView(home)
        // PhoneWindow needs the decor installed by setContentView before it can look up the controller.
        window.insetsController?.apply {
            systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsets.Type.systemBars())
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(SELECTION, home.selectedPackage)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        bindIntent(intent)
        home.refresh(null)
    }

    private fun bindIntent(intent: Intent) {
        var boundFeedbackIntent = ++launchFeedbackIntent
        val expected = ProjectionContext(intent.getStringExtra(ProjectionContext.OWNER_EXTRA).orEmpty(),
            intent.getStringExtra(ProjectionContext.TOKEN_EXTRA).orEmpty())
        homeContext = expected
        home.onAppSelected = selected@{ app ->
            if (homeContext != expected || launchFeedbackIntent != boundFeedbackIntent) return@selected
            // The retained Home task keeps its workspace intent. Each new tap captures the
            // current media attachment so an already queued launch cannot move to its successor.
            val status = sessions.bootstrap.status()
            val current = status.projectionContext
            val belongsToWorkspace = expected.ownerEpoch == current.ownerEpoch &&
                expected.projectionToken == status.workspaceToken
            val feedbackIntent = ++launchFeedbackIntent
            boundFeedbackIntent = feedbackIntent
            if (!expected.available || !current.available || (expected != current && !belongsToWorkspace) ||
                !sessions.userControl(current)) {
                home.showError(app.packageName, getString(R.string.projected_home_unavailable))
                return@selected
            }
            sessions.launchApp(app.packageName, current) { result ->
                if (homeContext == expected && launchFeedbackIntent == feedbackIntent &&
                    sessions.bootstrap.status().projectionContext == current &&
                    result?.confirmsLaunch(app.packageName, current) != true) {
                    home.showError(app.packageName, launchError(app, result))
                }
            }
        }
    }

    override fun onStop() {
        super.onStop()
        stopped = true
    }

    override fun onResume() {
        super.onResume()
        // Back from an app can resume the existing task without delivering a new Home intent.
        if (stopped) home.refresh(null) else home.refresh()
        stopped = false
    }

    private fun launchError(app: ChosenApp, result: ProjectionDisplayState?): String = getString(when {
        result?.status == ProjectionLaunchStatus.TIMED_OUT -> R.string.projected_home_timeout
        result?.status == ProjectionLaunchStatus.STARTED -> R.string.projected_home_unconfirmed
        else -> R.string.projected_home_unavailable
    }, app.label)

    private companion object {
        const val SELECTION = "projected_home_selection"
    }
}
