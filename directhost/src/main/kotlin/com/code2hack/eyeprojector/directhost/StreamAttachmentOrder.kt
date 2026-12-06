package com.code2hack.eyeprojector.directhost

import com.code2hack.eyeprojector.protocol.StreamAttachmentRequest

/** Used on the Bridge's admission lock. A detached workspace still remembers its last request. */
internal class StreamAttachmentOrder(private val ownerEpoch: String) {
    private var latest: StreamAttachmentRequest? = null

    fun admit(request: StreamAttachmentRequest): Boolean {
        if (request.ownerEpoch != ownerEpoch) return false
        val previous = latest
        if (previous != null) {
            val old = previous.incarnation
            val next = request.incarnation
            if (next.sequence < old.sequence ||
                next.sequence == old.sequence && (next != old || request.attempt <= previous.attempt)) return false
        }
        latest = request
        return true
    }
}
