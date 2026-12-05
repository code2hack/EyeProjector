package com.code2hack.eyeprojector.directhost

import android.content.Context
import android.os.Build
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Properties

/** Settings captured together for a projection START. */
internal data class ProjectionStartOptions(val managed: Boolean, val glassesCamera: Boolean) {
    companion object {
        fun fromEndpoint(endpoint: Properties, apiLevel: Int = Build.VERSION.SDK_INT) = ProjectionStartOptions(
            managed = when (endpoint.getProperty("projection.mode")) {
                "managed" -> true
                "legacy" -> false
                else -> apiLevel >= 35
            },
            glassesCamera = endpoint.getProperty("camera.source") == "glasses",
        )
    }

    fun writeTo(endpoint: Properties) {
        endpoint.setProperty("projection.mode", if (managed) "managed" else "legacy")
        endpoint.setProperty("camera.source", if (glassesCamera) "glasses" else "phone")
    }
}

internal object ProjectionSettings {
    private fun preferences(context: Context) =
        context.applicationContext.getSharedPreferences("camera-source", Context.MODE_PRIVATE)

    fun useGlasses(context: Context): Boolean = preferences(context).getBoolean("use-glasses-camera", false)

    fun setUseGlasses(context: Context, enabled: Boolean) {
        preferences(context).edit().putBoolean("use-glasses-camera", enabled).apply()
    }

    fun useManaged(context: Context): Boolean =
        preferences(context).getBoolean("use-managed-display", Build.VERSION.SDK_INT >= 35)

    fun setUseManaged(context: Context, enabled: Boolean) {
        preferences(context).edit().putBoolean("use-managed-display", enabled).apply()
    }

    /** Transform only the START copy. Preserve every existing endpoint property and private payload. */
    fun endpointForStart(context: Context, original: ByteArray): ByteArray {
        val endpoint = Properties().apply { load(ByteArrayInputStream(original.copyOf())) }
        ProjectionStartOptions(useManaged(context), useGlasses(context)).writeTo(endpoint)
        return ByteArrayOutputStream().also { endpoint.store(it, null) }.toByteArray()
    }
}
