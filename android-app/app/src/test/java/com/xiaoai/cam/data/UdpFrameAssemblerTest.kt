package com.xiaoai.cam.data

import org.junit.Assert.*
import org.junit.Test

class UdpFrameAssemblerTest {

    private fun buildPackets(frameId: Int, frame: ByteArray, stride: Int = 1200, withFec: Boolean = true): List<ByteArray> {
        val totalChunks = (frame.size + stride - 1) / stride
        val parity = ByteArray(stride)
        val out = mutableListOf<ByteArray>()

        fun makeHeader(pkt: ByteArray, ci: Int, payloadLen: Int) {
            pkt[0] = 'X'.code.toByte()
            pkt[1] = 'V'.code.toByte()
            pkt[2] = ((frameId ushr 8) and 0xFF).toByte()
            pkt[3] = (frameId and 0xFF).toByte()
            pkt[4] = (ci and 0xFF).toByte()
            pkt[5] = (totalChunks and 0xFF).toByte()
            pkt[6] = ((payloadLen ushr 8) and 0xFF).toByte()
            pkt[7] = (payloadLen and 0xFF).toByte()
            pkt[8] = ((frame.size ushr 24) and 0xFF).toByte()
            pkt[9] = ((frame.size ushr 16) and 0xFF).toByte()
            pkt[10] = ((frame.size ushr 8) and 0xFF).toByte()
            pkt[11] = (frame.size and 0xFF).toByte()
        }

        for (ci in 0 until totalChunks) {
            val off = ci * stride
            val clen = minOf(stride, frame.size - off)
            val pkt = ByteArray(12 + clen)
            makeHeader(pkt, ci, clen)
            System.arraycopy(frame, off, pkt, 12, clen)
            for (i in 0 until clen) {
                parity[i] = (parity[i].toInt() xor frame[off + i].toInt()).toByte()
            }
            out.add(pkt)
        }

        if (withFec && totalChunks >= 2) {
            val fpkt = ByteArray(12 + stride)
            makeHeader(fpkt, totalChunks, stride)
            System.arraycopy(parity, 0, fpkt, 12, stride)
            out.add(fpkt)
        }
        return out
    }

    @Test
    fun recoversAnySingleDroppedChunkViaXorFec() {
        val frame = ByteArray(1200 * 3 + 417) { ((it * 37 + 19) and 0xFF).toByte() }
        val packets = buildPackets(frameId = 42, frame = frame, stride = 1200, withFec = true)
        assertEquals(5, packets.size) // 4 data + 1 parity

        // Drop each of the 4 data chunks in turn (first, middle, truncated last)
        for (dropIdx in 0 until 4) {
            val asm = UdpFrameAssembler()
            var result: UdpFrameAssembler.CompletedFrame? = null
            for (i in packets.indices) {
                if (i == dropIdx) continue
                val r = asm.feedPacket(packets[i])
                if (r != null) result = r
            }
            assertNotNull("Failed to recover when dropping chunk $dropIdx", result)
            assertTrue(result!!.recoveredByFec)
            assertEquals(42, result.frameId)
            assertArrayEquals("Mismatch when dropping chunk $dropIdx", frame, result.bytes)
            assertEquals(1L, asm.completedFrames)
            assertEquals(1L, asm.fecRecoveredFrames)
            assertEquals(0L, asm.droppedFrames)
        }
    }

    @Test
    fun handlesReorderingAcrossTwoFramesAndLegacyStride() {
        val f1 = ByteArray(1380 * 2 + 300) { ((it + 5) and 0xFF).toByte() }
        val f2 = ByteArray(1200 * 2 + 123) { ((it * 3 + 11) and 0xFF).toByte() }
        val p1 = buildPackets(frameId = 65535, frame = f1, stride = 1380, withFec = false)
        val p2 = buildPackets(frameId = 0, frame = f2, stride = 1200, withFec = true)

        val asm = UdpFrameAssembler()
        // Interleave last chunk of f1 first, then start of f2, then remaining chunks of f1
        assertNull(asm.feedPacket(p1[2])) // last chunk first tests stride inference!
        assertNull(asm.feedPacket(p2[0]))
        assertNull(asm.feedPacket(p1[0]))
        val r1 = asm.feedPacket(p1[1])
        assertNotNull(r1)
        assertEquals(65535, r1!!.frameId)
        assertFalse(r1.recoveredByFec)
        assertArrayEquals(f1, r1.bytes)

        // Now complete f2 (wraparound fid=0 after 65535) with chunk 1 dropped and FEC parity present
        assertNull(asm.feedPacket(p2[2]))
        val r2 = asm.feedPacket(p2[3]) // parity packet
        assertNotNull(r2)
        assertEquals(0, r2!!.frameId)
        assertTrue(r2.recoveredByFec)
        assertArrayEquals(f2, r2.bytes)
        assertEquals(2L, asm.completedFrames)
        assertEquals(1L, asm.fecRecoveredFrames)
        assertEquals(0L, asm.droppedFrames)
    }

    @Test
    fun newerCompletedFrameDropsOlderIncompleteSlotWithoutBackwardJump() {
        val f1 = ByteArray(3000) { 0x11 }
        val f2 = ByteArray(3000) { 0x22 }
        val p1 = buildPackets(frameId = 10, frame = f1, stride = 1200, withFec = true)
        val p2 = buildPackets(frameId = 11, frame = f2, stride = 1200, withFec = true)

        val asm = UdpFrameAssembler()
        assertNull(asm.feedPacket(p1[0])) // f1 incomplete
        assertNull(asm.feedPacket(p2[0]))
        assertNull(asm.feedPacket(p2[1]))
        val r2 = asm.feedPacket(p2[2])
        assertNotNull(r2)
        assertEquals(11, r2!!.frameId)
        assertEquals(1L, asm.droppedFrames)

        // Late packets from f1 must be ignored
        assertNull(asm.feedPacket(p1[1]))
        assertNull(asm.feedPacket(p1[2]))
        assertEquals(1L, asm.completedFrames)
    }
}
