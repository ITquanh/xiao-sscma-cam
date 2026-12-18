package com.xiaoai.cam.data

/**
 * Reassembles UDP MJPEG video frames with a 2-slot reorder window and 1-packet XOR-FEC recovery.
 *
 * Wire format (12-byte big-endian header):
 *   [0..1]  Magic "XV"
 *   [2..3]  frameId (uint16)
 *   [4]     chunkIdx (0..totalChunks-1 = data chunk; chunkIdx == totalChunks = XOR-FEC parity)
 *   [5]     totalChunks (1..254)
 *   [6..7]  payloadLen (uint16)
 *   [8..11] frameLen (uint32)
 *   [12..]  payload bytes
 */
class UdpFrameAssembler {

    data class CompletedFrame(
        val frameId: Int,
        val bytes: ByteArray,
        val recoveredByFec: Boolean
    )

    private class FrameSlot {
        var active: Boolean = false
        var frameId: Int = -1
        var totalChunks: Int = 0
        var frameLen: Int = 0
        var chunkStride: Int = 0
        var buf: ByteArray = ByteArray(0)
        var receivedMask: BooleanArray = BooleanArray(0)
        var receivedCount: Int = 0
        var hasParity: Boolean = false
        var parity: ByteArray = ByteArray(0)

        fun reset() {
            active = false
            frameId = -1
            totalChunks = 0
            frameLen = 0
            chunkStride = 0
            buf = ByteArray(0)
            receivedMask = BooleanArray(0)
            receivedCount = 0
            hasParity = false
            parity = ByteArray(0)
        }
    }

    private val slots = arrayOf(FrameSlot(), FrameSlot())
    private var highestEmittedFid: Int = -1

    var completedFrames: Long = 0L
        private set
    var fecRecoveredFrames: Long = 0L
        private set
    var droppedFrames: Long = 0L
        private set

    fun reset() {
        slots.forEach { it.reset() }
        highestEmittedFid = -1
        completedFrames = 0L
        fecRecoveredFrames = 0L
        droppedFrames = 0L
    }

    fun feedPacket(packet: ByteArray, length: Int = packet.size): CompletedFrame? {
        if (length < 12 || length > packet.size) return null
        if (packet[0] != 'X'.code.toByte() || packet[1] != 'V'.code.toByte()) return null

        val fid = ((packet[2].toInt() and 0xFF) shl 8) or (packet[3].toInt() and 0xFF)
        val chunkIdx = packet[4].toInt() and 0xFF
        val totalChunks = packet[5].toInt() and 0xFF
        val payloadLen = ((packet[6].toInt() and 0xFF) shl 8) or (packet[7].toInt() and 0xFF)
        val frameLen = ((packet[8].toInt() and 0xFF) shl 24) or
            ((packet[9].toInt() and 0xFF) shl 16) or
            ((packet[10].toInt() and 0xFF) shl 8) or
            (packet[11].toInt() and 0xFF)

        if (totalChunks !in 1..254) return null
        // chunkIdx == totalChunks denotes the 1-packet XOR-FEC parity block
        val isParity = (chunkIdx == totalChunks)
        if (!isParity && chunkIdx >= totalChunks) return null
        if (isParity && totalChunks < 2) return null
        if (payloadLen <= 0 || 12 + payloadLen > length) return null
        if (frameLen !in 200..350_000) return null

        // Ignore packets belonging to frames already emitted or older than highestEmittedFid
        if (highestEmittedFid != -1 && !isNewerFid(fid, highestEmittedFid)) {
            return null
        }

        val inferredStride = inferStride(chunkIdx, totalChunks, payloadLen, frameLen) ?: return null

        val slot = findOrAllocateSlot(fid, totalChunks, frameLen, inferredStride) ?: return null
        // Validate consistency against existing slot metadata
        if (slot.totalChunks != totalChunks || slot.frameLen != frameLen || slot.chunkStride != inferredStride) {
            return null
        }

        if (isParity) {
            if (!slot.hasParity) {
                slot.parity = packet.copyOfRange(12, 12 + payloadLen)
                slot.hasParity = true
            }
        } else {
            val offset = chunkIdx * slot.chunkStride
            if (offset < 0 || offset + payloadLen > slot.frameLen) return null
            if (!slot.receivedMask[chunkIdx]) {
                System.arraycopy(packet, 12, slot.buf, offset, payloadLen)
                slot.receivedMask[chunkIdx] = true
                slot.receivedCount++
            }
        }

        // Case 1: All data chunks received
        if (slot.receivedCount == slot.totalChunks) {
            return emitSlot(slot, recoveredByFec = false)
        }

        // Case 2: Exactly 1 data chunk missing + XOR-FEC parity received -> zero-RTT recovery!
        if (slot.receivedCount == slot.totalChunks - 1 && slot.hasParity && slot.totalChunks >= 2) {
            val missingIdx = slot.receivedMask.indexOfFirst { !it }
            if (missingIdx >= 0 && reconstructMissingChunk(slot, missingIdx)) {
                return emitSlot(slot, recoveredByFec = true)
            }
        }

        return null
    }

    private fun inferStride(chunkIdx: Int, totalChunks: Int, payloadLen: Int, frameLen: Int): Int? {
        val stride = when {
            totalChunks == 1 -> if (payloadLen == frameLen) frameLen else return null
            chunkIdx < totalChunks - 1 -> payloadLen
            chunkIdx == totalChunks -> payloadLen // parity packet carries exact chunkStride bytes
            else -> {
                // Last chunk arrived first: (totalChunks - 1) * stride + payloadLen == frameLen
                val prefixBytes = frameLen - payloadLen
                if (prefixBytes <= 0 || prefixBytes % (totalChunks - 1) != 0) return null
                prefixBytes / (totalChunks - 1)
            }
        }
        if (totalChunks > 1) {
            if (stride !in 64..1472) return null
            val minLen = (totalChunks - 1) * stride + 1
            val maxLen = totalChunks * stride
            if (frameLen !in minLen..maxLen) return null
        }
        return stride
    }

    private fun findOrAllocateSlot(fid: Int, totalChunks: Int, frameLen: Int, stride: Int): FrameSlot? {
        for (s in slots) {
            if (s.active && s.frameId == fid) return s
        }

        // Reject packet older than both active slots
        if (slots[0].active && slots[1].active &&
            !isNewerFid(fid, slots[0].frameId) && !isNewerFid(fid, slots[1].frameId)
        ) {
            return null
        }

        val target = when {
            !slots[0].active -> slots[0]
            !slots[1].active -> slots[1]
            else -> {
                // Evict the older incomplete frame slot
                val older = if (isNewerFid(slots[0].frameId, slots[1].frameId)) slots[1] else slots[0]
                droppedFrames++
                older.reset()
                older
            }
        }

        target.active = true
        target.frameId = fid
        target.totalChunks = totalChunks
        target.frameLen = frameLen
        target.chunkStride = stride
        target.buf = ByteArray(frameLen)
        target.receivedMask = BooleanArray(totalChunks)
        target.receivedCount = 0
        target.hasParity = false
        target.parity = ByteArray(0)
        return target
    }

    private fun reconstructMissingChunk(slot: FrameSlot, missingIdx: Int): Boolean {
        val stride = slot.chunkStride
        if (slot.parity.size < stride) return false
        val missOffset = missingIdx * stride
        if (missOffset >= slot.frameLen) return false
        val missLen = minOf(stride, slot.frameLen - missOffset)

        // Start with parity bytes
        System.arraycopy(slot.parity, 0, slot.buf, missOffset, missLen)

        // XOR with every other received chunk (trailing bytes beyond the last chunk are implicit zeros)
        for (ci in 0 until slot.totalChunks) {
            if (ci == missingIdx) continue
            val off = ci * stride
            if (off >= slot.frameLen) continue
            val clen = minOf(stride, slot.frameLen - off)
            val xorLen = minOf(clen, missLen)
            for (i in 0 until xorLen) {
                slot.buf[missOffset + i] = (slot.buf[missOffset + i].toInt() xor slot.buf[off + i].toInt()).toByte()
            }
        }
        return true
    }

    private fun emitSlot(slot: FrameSlot, recoveredByFec: Boolean): CompletedFrame {
        val fid = slot.frameId
        val bytes = slot.buf
        slot.reset()

        highestEmittedFid = fid
        completedFrames++
        if (recoveredByFec) fecRecoveredFrames++

        // Discard any older incomplete slot so we never display an older frame after a newer one
        for (other in slots) {
            if (other.active && !isNewerFid(other.frameId, fid)) {
                droppedFrames++
                other.reset()
            }
        }

        return CompletedFrame(frameId = fid, bytes = bytes, recoveredByFec = recoveredByFec)
    }

    companion object {
        fun isNewerFid(candidate: Int, reference: Int): Boolean {
            if (candidate == reference) return false
            val delta = (candidate - reference) and 0xFFFF
            return delta in 1..32767
        }
    }
}
