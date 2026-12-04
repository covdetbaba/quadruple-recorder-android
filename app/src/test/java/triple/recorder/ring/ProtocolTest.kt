package triple.recorder.ring

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Packets below were recorded from the user's COLMI Ring 2 (RT12 firmware) on 2026-11-23/25. */
class ProtocolTest {
    private val u = Protocol::unhex

    @Test fun commandsHaveTheRightChecksum() {
        assertEquals("a10400000000000000000000000000a5", Protocol.hex(Protocol.RAW_ON))
        assertEquals("a10200000000000000000000000000a3", Protocol.hex(Protocol.RAW_OFF))
        assertEquals("03000000000000000000000000000003", Protocol.hex(Protocol.BATTERY))
    }

    @Test fun startCommandCarriesTheRate() {
        //Stage B3 firmware reads byte 2 as the accelerometer's CTRL1 code (14-bit high-performance mode)
        assertEquals("a10424000000000000000000000000c9", Protocol.hex(Protocol.rawOn(12.5)))
        assertEquals("a10434000000000000000000000000d9", Protocol.hex(Protocol.rawOn(25.0)))
        assertEquals("a10444000000000000000000000000e9", Protocol.hex(Protocol.rawOn(50.0)))
        assertEquals("a10454000000000000000000000000f9", Protocol.hex(Protocol.rawOn(100.0)))
        assertEquals(Protocol.hex(Protocol.rawOn(100.0)), Protocol.hex(Protocol.rawOn(33.0)))   //unknown rate -> 100 Hz
        assertTrue(Protocol.rateSelectable("RT12CR2_1.00.99_260929"))
        assertTrue(Protocol.rateSelectable("RT12CR2_1.01.01_260929"))   //Stage C
        assertTrue(Protocol.rateSelectable("RT12CR2_1.01.05_260929") && Protocol.readvertises("RT12CR2_1.01.05_260929"))   //Stage D
        assertFalse(Protocol.readvertises("RT12CR2_1.00.99_260929"))
        assertFalse(Protocol.rateSelectable("RT12CR2_1.00.97_260929"))
        assertFalse(Protocol.rateSelectable(null))
        //later patched images (odd 1.01.NN) are known without a list. Recovery images (even) are stock code
        assertTrue(Protocol.rateSelectable("RT12CR2_1.01.15_260929") && Protocol.readvertises("RT12CR2_1.01.15_260929"))
        assertFalse(Protocol.readvertises("RT12CR2_1.01.16_260929"))
        assertFalse(Protocol.readvertises("RT12CR2_1.00.02_260929"))
    }

    @Test fun stageA2PairPacketIsLittleEndian() {
        //A1 14, off/2 = 12 (slot 4), sample a = (64, 7840, -148), sample b = (-4020, -768, -7148), low byte first
        val p = Protocol.packet(0xA1, 0x14, 12, 0x40, 0x00, 0xA0, 0x1E, 0x6C, 0xFF, 0x4C, 0xF0, 0x00, 0xFD, 0x14, 0xE4)
        val r = Protocol.parse(p, Protocol.Layout.INT16) as Protocol.Reply.AccelPair
        assertEquals(4, r.slot)
        assertEquals(Protocol.Reply.Accel(64, 7840, -148), r.a)
        assertEquals(Protocol.Reply.Accel(-4020, -768, -7148), r.b)
        //pairs always start at an even slot (off/2 multiple of 6)
        assertEquals(Protocol.Reply.Bad, Protocol.parse(Protocol.packet(0xA1, 0x14, 15), Protocol.Layout.INT16))
    }

    @Test fun stageBPackets() {
        val body = intArrayOf(0x40, 0x00, 0xA0, 0x1E, 0x6C, 0xFF, 0x4C, 0xF0, 0x00, 0xFD, 0x14, 0xE4)
        val ok = Protocol.parse(Protocol.packet(0xA1, 0x16, 12, *body), Protocol.Layout.INT16) as Protocol.Reply.AccelPair
        assertEquals(100.0, ok.nominalHz, 0.0); assertFalse(ok.foreign)
        assertEquals(Protocol.Reply.Accel(64, 7840, -148), ok.a)
        val bad = Protocol.parse(Protocol.packet(0xA1, 0x17, 12, *body), Protocol.Layout.INT16) as Protocol.Reply.AccelPair
        assertTrue(bad.foreign)
        val a2 = Protocol.parse(Protocol.packet(0xA1, 0x14, 12, *body), Protocol.Layout.INT16) as Protocol.Reply.AccelPair
        assertEquals(25.0, a2.nominalHz, 0.0)
    }

    @Test fun batteryReply() {
        assertEquals(Protocol.Reply.Battery(100, true), Protocol.parse(u("03640100000000000000000000000068"), Protocol.Layout.INT16))
        assertEquals(Protocol.Reply.Battery(100, false), Protocol.parse(u("03640000000000000000000000000067"), Protocol.Layout.INT16))
    }

    @Test fun refusedWhileCharging() {
        assertEquals(Protocol.Reply.Refused, Protocol.parse(u("a1ff00000000000000000000000000a0"), Protocol.Layout.INT16))
    }

    @Test fun badChecksumIsRejected() {
        assertEquals(Protocol.Reply.Bad, Protocol.parse(u("a103f04cfd00e41400000000000000d6"), Protocol.Layout.INT16))
    }

    @Test fun rt12StillReadingIsOneG() {
        //RT12: bytes 2-3, 4-5, 6-7 are the chip's X, Y, Z (read from the firmware)
        val r = Protocol.parse(u("a103f04cfd00e41400000000000000d5"), Protocol.Layout.INT16) as Protocol.Reply.Accel
        assertEquals(Protocol.Reply.Accel(-4020, -768, -7148), r)
        val m = Protocol.motion(r, Protocol.Layout.INT16)
        assertEquals(-0.49072, m.xg, 1e-4)
        assertEquals(-0.09375, m.yg, 1e-4)
        assertEquals(-0.87256, m.zg, 1e-4)
        assertEquals(1.005, m.mag, 1e-3)
        assertTrue(m.still)
        assertEquals(Math.toDegrees(Math.atan2(-0.09375, -0.87256)), m.rollDeg, 0.05)
        assertEquals(Math.toDegrees(Math.atan2(0.49072, Math.hypot(-0.09375, -0.87256))), m.pitchDeg, 0.05)
    }

    @Test fun rt12OnChargerReading() {
        val r = Protocol.parse(u("a10300401ea0ff6c000000000000000d"), Protocol.Layout.INT16) as Protocol.Reply.Accel
        assertEquals(Protocol.Reply.Accel(64, 7840, -148), r)
    }

    @Test fun stageAPairPacket() {
        //A1 13, off/2 = 15 (slot 5), sample a = (0x0040, 0x1ea0, 0xff6c), sample b = (0xf04c, 0xfd00, 0xe414)
        val p = Protocol.packet(0xA1, 0x13, 15, 0x00, 0x40, 0x1E, 0xA0, 0xFF, 0x6C, 0xF0, 0x4C, 0xFD, 0x00, 0xE4, 0x14)
        val r = Protocol.parse(p, Protocol.Layout.INT16) as Protocol.Reply.AccelPair
        assertEquals(5, r.slot)
        assertEquals(Protocol.Reply.Accel(64, 7840, -148), r.a)
        assertEquals(Protocol.Reply.Accel(-4020, -768, -7148), r.b)
        //off/2 must be a multiple of 3 below 246
        assertEquals(Protocol.Reply.Bad, Protocol.parse(Protocol.packet(0xA1, 0x13, 16), Protocol.Layout.INT16))
        assertEquals(Protocol.Reply.Bad, Protocol.parse(Protocol.packet(0xA1, 0x13, 246), Protocol.Layout.INT16))
    }

    @Test fun movingReadingIsFlagged() {
        val r = Protocol.parse(u("a1032cd40ffcf92400000000000000cc"), Protocol.Layout.INT16) as Protocol.Reply.Accel
        val m = Protocol.motion(r, Protocol.Layout.INT16)
        assertEquals(1.503, m.mag, 1e-3)
        assertFalse(m.still)
    }

    @Test fun r02TwelveBitDecodeHasTheSignFixed() {
        //edgeimpulse sample row: its own decoder printed accZ = -1859, but the true 12-bit value is +189
        val r = Protocol.parse(u("a10312030b0d170400000000000000ec"), Protocol.Layout.R02) as Protocol.Reply.Accel
        assertEquals(Protocol.Reply.Accel(372, 291, 189), r)
        assertEquals(0.99, Protocol.motion(r, Protocol.Layout.R02).mag, 0.01)
        assertEquals(-1, Protocol.Layout.R02.axis(0xFF, 0x0F))
    }

    @Test fun ppgAndSpo2() {
        assertEquals(Protocol.Reply.Ppg(10315, 10410, 9687, 723), Protocol.parse(u("a102284b28aa25d702d30000000000b9"), Protocol.Layout.INT16))
        assertEquals(Protocol.Reply.Spo2(32, 110, 26, 84), Protocol.parse(u("a1010020006e001a005401000000009f"), Protocol.Layout.INT16))
    }

    @Test fun layoutFromFirmware() {
        assertEquals(Protocol.Layout.INT16, Protocol.Layout.forFirmware("RT12CR2_1.00.02_260929", "RT12CR2_V1.0"))
        assertEquals(Protocol.Layout.R02, Protocol.Layout.forFirmware("R02_3.00.06_240523", "R02_V3.0"))
        assertEquals(Protocol.Layout.R02, Protocol.Layout.forFirmware(null, null))
    }

    @Test fun ringNames() {
        assertTrue(Protocol.looksLikeRing("COLMI Ring 2"))
        assertTrue(Protocol.looksLikeRing("R02_A1B2"))
        assertFalse(Protocol.looksLikeRing("YL-TSS-0711"))
        assertFalse(Protocol.looksLikeRing(null))
    }
}
