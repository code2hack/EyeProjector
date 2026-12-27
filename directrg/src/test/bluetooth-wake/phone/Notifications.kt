package com.code2hack.eyeprojector.directhost.notifications

import com.code2hack.eyeprojector.directhost.activation.*

internal class NotificationSelection {
    val permit = LaunchCommitPermit()
    var handle: ActivationHandle? = null
}
internal class NotificationPolicy {
    class Snapshot
    val gate = Any()
    fun publish() = Unit
    fun retireLocked() = Unit
    fun explicitChoice() = Unit
    fun installLocked(selection: NotificationSelection, snapshot: Snapshot) = true
    companion object { val process = NotificationPolicy() }
}
class NotificationLaunchCarrier
class NotificationDispatchOutcome
class NotificationLaunchSettlement
