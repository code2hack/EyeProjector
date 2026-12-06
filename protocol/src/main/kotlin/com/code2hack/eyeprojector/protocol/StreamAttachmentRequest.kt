package com.code2hack.eyeprojector.protocol

import java.io.DataInputStream
import java.io.DataOutputStream

/** Sent after ATTACH_STREAM on the paired media socket. Admission is acknowledged by the Wire welcome. */
data class StreamAttachmentRequest(
    val ownerEpoch: String,
    val incarnation: ReceiverIncarnation,
    val attempt: Long,
) {
    fun write(output: DataOutputStream) {
        output.writeUTF(ownerEpoch)
        output.writeUTF(incarnation.id)
        output.writeLong(incarnation.sequence)
        output.writeLong(attempt)
        output.flush()
    }

    companion object {
        fun read(input: DataInputStream): StreamAttachmentRequest {
            val ownerEpoch = input.readUTF()
            val incarnation = ReceiverIncarnation(input.readUTF(), input.readLong())
            return StreamAttachmentRequest(ownerEpoch, incarnation, input.readLong())
        }
    }
}
