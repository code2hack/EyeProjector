package com.code2hack.eyeprojector.directhost.adb

import java.io.IOException
import java.util.UUID

internal enum class AdbWakeResult(val message: String, val granted: Boolean = false) {
    GRANTED("Rokid Nearby devices access granted.", true),
    ALREADY_GRANTED("Rokid Nearby devices access already granted.", true),
    DENIED("Rokid denied Nearby devices access. Check Android permissions and retry ADB."),
    UNAVAILABLE("Couldn’t confirm Nearby devices access. Reopen ADB to retry."),
}

/** Only the verified connection paths run setup. The helper uses the identity check alone. */
internal class RokidAdbWake(private val shell: (String) -> String) {
    private val identity = "am broadcast --user current -a com.code2hack.eyeprojector.directrg.ADB_SETUP_IDENTITY " +
        "-n com.code2hack.eyeprojector.directrg/.AdbSetupIdentityReceiver"

    fun verify(request: UUID) {
        if (!shell(identity).contains("data=\"$request\""))
            throw IOException("This ADB connection could not be verified against the paired EyeProjector.")
    }

    // The receiver refreshes its listener when it confirms access for this request.
    private fun permitted(request: UUID): Boolean? {
        val result = shell("$identity --es wakeRequest $request")
        return when {
            result.contains("data=\"$request:granted\"") -> true
            result.contains("data=\"$request:missing\"") -> false
            else -> null
        }
    }

    fun setup(request: UUID): AdbWakeResult = try {
        when (permitted(request)) {
            true -> AdbWakeResult.ALREADY_GRANTED
            false -> {
                shell("pm grant --user current com.code2hack.eyeprojector.directrg android.permission.BLUETOOTH_CONNECT")
                when (permitted(request)) {
                    true -> AdbWakeResult.GRANTED
                    false -> AdbWakeResult.DENIED
                    null -> AdbWakeResult.UNAVAILABLE
                }
            }
            null -> AdbWakeResult.UNAVAILABLE
        }
    } catch (_: Exception) {
        AdbWakeResult.UNAVAILABLE
    }
}
