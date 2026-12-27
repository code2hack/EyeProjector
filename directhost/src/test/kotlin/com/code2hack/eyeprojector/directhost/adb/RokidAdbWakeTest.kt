package com.code2hack.eyeprojector.directhost.adb

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.UUID

class RokidAdbWakeTest {
    private val request = UUID.randomUUID()
    private val identity = "am broadcast --user current -a com.code2hack.eyeprojector.directrg.ADB_SETUP_IDENTITY " +
        "-n com.code2hack.eyeprojector.directrg/.AdbSetupIdentityReceiver"
    private val check = "$identity --es wakeRequest $request"
    private val grant = "pm grant --user current com.code2hack.eyeprojector.directrg android.permission.BLUETOOTH_CONNECT"
    private fun reply(data: String) = "Broadcast completed: result=-1, data=\"$data\""

    @Test fun onlyMissingAccessIsGrantedAndRepeatedSetupChecksTheLiveReceiver() {
        val commands = mutableListOf<String>()
        var permitted = false
        val wake = RokidAdbWake { command ->
            commands.add(command)
            when (command) {
                identity -> reply(request.toString())
                check -> reply(if (permitted) "$request:granted" else "$request:missing")
                grant -> { permitted = true; "" }
                else -> error("Unexpected command")
            }
        }
        wake.verify(request)
        assertEquals(AdbWakeResult.GRANTED, wake.setup(request))
        assertEquals(AdbWakeResult.ALREADY_GRANTED, wake.setup(request))
        assertEquals(listOf(identity, check, grant, check, check), commands)
    }

    @Test fun rejectedGrantAndUnavailableShellLeaveTheConnectionUsableForRetry() {
        var permitted = false
        var failGrant = false
        val wake = RokidAdbWake { command ->
            when (command) {
                identity -> reply(request.toString())
                check -> reply(if (permitted) "$request:granted" else "$request:missing")
                grant -> if (failGrant) throw IOException("Shell unavailable") else ""
                else -> error("Unexpected command")
            }
        }
        wake.verify(request)
        assertEquals(AdbWakeResult.DENIED, wake.setup(request))
        failGrant = true
        assertEquals(AdbWakeResult.UNAVAILABLE, wake.setup(request))
        wake.verify(request)
        permitted = true
        assertEquals(AdbWakeResult.ALREADY_GRANTED, wake.setup(request))
    }

    @Test fun missingOrMismatchedIdentityCannotAuthorizeSetup() {
        for (response in listOf("", reply(UUID.randomUUID().toString()))) {
            val wake = RokidAdbWake { command ->
                assertEquals(identity, command)
                response
            }
            assertThrows(IOException::class.java) { wake.verify(request) }
        }
    }

    @Test fun staleOrLegacyReceiverCannotTriggerAGrantOrReportSuccess() {
        for (response in listOf(reply(request.toString()), reply("${UUID.randomUUID()}:missing"), "")) {
            val wake = RokidAdbWake { command ->
                assertEquals(check, command)
                response
            }
            assertEquals(AdbWakeResult.UNAVAILABLE, wake.setup(request))
        }
    }

    @Test fun grantWithoutConfirmationFromTheSameRequestIsUnverified() {
        var granted = false
        val wake = RokidAdbWake { command ->
            when (command) {
                check -> if (granted) reply("${UUID.randomUUID()}:granted") else reply("$request:missing")
                grant -> { granted = true; "" }
                else -> error("Unexpected command")
            }
        }
        assertEquals(AdbWakeResult.UNAVAILABLE, wake.setup(request))
        assertTrue(granted)
    }
}
