package com.paranoik.minimal_wi_fi_over_radio

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow


fun decryptPayload(payload: ByteArray) : ByteArray {
    return payload
}

fun decompressChunk(chunk: ByteArray) : ByteArray {
    return chunk
}

data class ResponseState(
    val response: String,
    val isFinal: Boolean = false,
    val error: String? = null,
    val countChunks: UInt = 0u,
)

class ResponseCompiler {
    private var _responseState = MutableStateFlow(ResponseState(""))
    val responseState = _responseState.asStateFlow()
    private var waitResponseFullCompressed: Boolean = false

    fun setWaitResponseFullCompressed(value: Boolean) {
        waitResponseFullCompressed = value
    }

    fun addPacket(pkt: Packet) {
        var payload = decryptPayload(pkt.payload)
        if ((pkt.flags and PacketFlags.FLAG_COMPRESSED) == PacketFlags.FLAG_COMPRESSED
            && !waitResponseFullCompressed)
            payload = decompressChunk(payload)

        val currentResponseString = _responseState.value.response
        val countChunks = _responseState.value.countChunks + 1u

        if (pkt.msgType == MessageType.ERROR_RESPONSE) {
            _responseState.value = ResponseState(currentResponseString,
                true, payload.decodeToString(), countChunks)
            return
        }


    }
}