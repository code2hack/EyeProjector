package com.code2hack.eyeprojector.directhost.scale

import android.content.Context
import com.code2hack.eyeprojector.directhost.*
import com.code2hack.eyeprojector.directhost.notifications.*
import com.code2hack.eyeprojector.protocol.ScaleState

interface AppScaleBackend {
    fun launch(packageName: String, expected: ProjectionContext, complete: (ProjectionDisplayState?) -> Unit)
    fun launchNotification(carrier: NotificationLaunchCarrier, complete: (NotificationDispatchOutcome) -> Unit)
    fun display(expected: ProjectionContext, complete: (ProjectionDisplayState?) -> Unit)
    fun request(value: Double, expected: ProjectionContext, complete: (ScaleState?) -> Unit)
    fun read(expected: ProjectionContext, complete: (ScaleState?) -> Unit)
}
object AppScalePreferences { fun open(context: Context) = Unit }
class AppScaleTarget(val id: String, val name: String, val context: ProjectionContext)
class AppScaleCoordinator(prefs: Unit, backend: AppScaleBackend, recordUse: (String) -> Unit) {
    fun contextChanged(context: ProjectionContext, active: Boolean) = Unit
    fun launch(name: String, expected: ProjectionContext, complete: (ProjectionDisplayState?) -> Unit): AppScaleTarget = error("Unused")
    fun launchNotification(carrier: NotificationLaunchCarrier, complete: (NotificationLaunchSettlement) -> Unit): Unit = error("Unused")
}
