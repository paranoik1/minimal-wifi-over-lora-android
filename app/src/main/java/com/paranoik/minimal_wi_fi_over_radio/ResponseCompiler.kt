package com.paranoik.minimal_wi_fi_over_radio

import android.util.Log
import com.github.luben.zstd.ZstdInputStream
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Hashtable


fun decryptPayload(payload: ByteArray) : ByteArray {
    return payload
}

fun decompressChunk(chunk: ByteArray) : ByteArray {
    ZstdInputStream(ByteArrayInputStream(chunk)).use { zstdStream ->
        ByteArrayOutputStream().use { output ->
            zstdStream.copyTo(output)
            return output.toByteArray()
        }
    }
}

data class ResponseState(
    val responseBytes: ByteArray,
    val isFinal: Boolean = false,
    val error: String? = null,
    val countChunks: UInt = 0u,
)

class ResponseCompiler {
    private var _responseState = MutableStateFlow(ResponseState(byteArrayOf()))
    val responseState = _responseState.asStateFlow()
    private var waitResponseFullCompressed: Boolean = false
    private var waitNextPktId: UInt = 0u

    // Id финального пакета текущей сессии, null — финальный пакет еще не получен
    private var finalPktId: UInt? = null

    private val receivedChunks = Hashtable<UInt, ByteArray>()

    fun setWaitResponseFullCompressed(value: Boolean) {
        waitResponseFullCompressed = value
    }

    fun addPacket(pkt: Packet) {
        var payload = decryptPayload(pkt.payload)
        if ((pkt.flags and PacketFlags.FLAG_COMPRESSED) == PacketFlags.FLAG_COMPRESSED
            && !waitResponseFullCompressed)
            payload = decompressChunk(payload)

        val currentResponseState = _responseState.value.copy(
            countChunks = _responseState.value.countChunks + 1u
        )

        if (pkt.msgType == MessageType.ERROR_RESPONSE) {
            _responseState.value = currentResponseState.copy(
                isFinal = true,
                error = "Код ошибки: ${payload.decodeToString()}"
            )
            return
        }

        if (pkt.flags and PacketFlags.FLAG_FINAL_PACKET == PacketFlags.FLAG_FINAL_PACKET)
            finalPktId = pkt.pktId

        if (pkt.pktId != waitNextPktId) {
            receivedChunks[pkt.pktId] = payload
            _responseState.value = currentResponseState.copy()
            return
        }

        var response = currentResponseState.responseBytes + payload
        waitNextPktId++

        while (receivedChunks.isNotEmpty()) {
            if (!receivedChunks.contains(waitNextPktId))
                break

            receivedChunks[waitNextPktId]?.let { response += it }

            receivedChunks.remove(waitNextPktId)
            waitNextPktId++
        }

        val isFinal = finalPktId != null && currentResponseState.countChunks - 1u == finalPktId
        Log.d("RESPONSE_COMPILER", "isFinal = $isFinal, waitNextId=$waitNextPktId, " +
                "finalPktId=$finalPktId, countChunks=${currentResponseState.countChunks}")
        _responseState.value = currentResponseState.copy(
            responseBytes = response,
            isFinal = isFinal
        )
    }
}