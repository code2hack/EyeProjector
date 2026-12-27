package com.code2hack.eyeprojector.directhost

/** Local Binder boundary for the focused activation host runner. */
interface IPhoneInputSession {
    fun asBinder(): android.os.IBinder?
    fun active(): Boolean
    fun acceptsPresentation(incarnationId: String, incarnationSequence: Long, hasAttempt: Boolean, attachmentAttempt: Long): Boolean = false
    fun wake(directive: ByteArray)
    fun wakeWithResult(directive: ByteArray, incarnationId: String, incarnationSequence: Long,
        result: IPhoneWakeResult) = result.unavailable()
    fun edge(routeId: Long,typedEdge: ByteArray,regionId: String,word: Long)
}
interface IPhoneWakeResult {
    fun unavailable()
    fun interactive()
    abstract class Stub : IPhoneWakeResult
}
