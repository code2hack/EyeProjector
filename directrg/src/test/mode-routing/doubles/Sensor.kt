package com.code2hack.eyeprojector.directrg
import android.content.Context
/** Raw sensor acquisition only; actual pointer model, fit and overlay execute. */
class SensorHeadPoseSource(context:Context) {
    val description="host acquisition boundary"
    var registered=false
    var consumer: ((RotationSample)->Unit)?=null
    fun start(consumer:(RotationSample)->Unit) { registered=true;this.consumer=consumer }
    fun stop() { registered=false }
}
typealias HeadPoseSource=SensorHeadPoseSource
