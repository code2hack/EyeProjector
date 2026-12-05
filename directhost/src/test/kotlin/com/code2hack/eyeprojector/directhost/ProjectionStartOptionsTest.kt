package com.code2hack.eyeprojector.directhost

import java.util.Properties
import org.junit.Assert.assertEquals
import org.junit.Test

class ProjectionStartOptionsTest {
    @Test
    fun cameraAndProjectionChoicesRoundTripIndependently() {
        for (managed in listOf(false, true)) {
            for (glasses in listOf(false, true)) {
                val options = ProjectionStartOptions(managed, glasses)
                val endpoint = Properties().apply { setProperty("existing-setting", "retained") }

                options.writeTo(endpoint)

                assertEquals(options, ProjectionStartOptions.fromEndpoint(endpoint, apiLevel = 37))
                assertEquals("retained", endpoint.getProperty("existing-setting"))
            }
        }
    }

    @Test
    fun oldCameraPreferenceDoesNotSelectTheDisplayMode() {
        for (camera in listOf("phone", "glasses")) {
            val endpoint = Properties().apply { setProperty("camera.source", camera) }
            val glasses = camera == "glasses"

            assertEquals(ProjectionStartOptions(managed = true, glassesCamera = glasses),
                ProjectionStartOptions.fromEndpoint(endpoint, apiLevel = 35))
            assertEquals(ProjectionStartOptions(managed = false, glassesCamera = glasses),
                ProjectionStartOptions.fromEndpoint(endpoint, apiLevel = 34))
        }
    }
}
