package ru.sadok.app

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.nio.charset.StandardCharsets

class MqttCodecTest {

    private fun hex(bytes: ByteArray): String = bytes.joinToString(" ") { String.format("%02X", it.toInt() and 0xFF) }

    private fun bytes(vararg v: Int): ByteArray = ByteArray(v.size) { v[it].toByte() }

    // ---------- CONNECT ----------

    @Test
    fun connectWithCredentialsExactBytes() {
        val pkt = MqttCodec.encodeConnect(clientId = "cid", username = "u", password = "p", keepAliveSec = 60)
        val expected = bytes(
            0x10, 0x15,
            0x00, 0x04, 'M'.code, 'Q'.code, 'T'.code, 'T'.code,
            0x04,
            0xC2,             // username + password + clean session
            0x00, 0x3C,       // keepalive 60
            0x00, 0x03, 'c'.code, 'i'.code, 'd'.code,
            0x00, 0x01, 'u'.code,
            0x00, 0x01, 'p'.code,
        )
        assertEquals(hex(expected), hex(pkt))
    }

    @Test
    fun connectWithoutCredentials() {
        val pkt = MqttCodec.encodeConnect(clientId = "sadok-0123456789abcdef", keepAliveSec = 30)
        // protocol name+level (7) + flags (1) + keepalive (2) + clientId (2+22) = 34
        assertEquals(0x10, pkt[0].toInt() and 0xFF)
        assertEquals(34, pkt[1].toInt() and 0xFF)
        assertEquals(0x02, pkt[9].toInt() and 0xFF) // только clean session
        assertEquals(0x00, pkt[10].toInt() and 0xFF)
        assertEquals(30, pkt[11].toInt() and 0xFF)
        assertEquals("MQTT", String(pkt, 4, 4, StandardCharsets.UTF_8))
        assertEquals(4, pkt[8].toInt() and 0xFF)
    }

    @Test
    fun connectUsernameOnlyAndPasswordOnly() {
        val userOnly = MqttCodec.encodeConnect(clientId = "c", username = "user", password = null, keepAliveSec = 60)
        assertEquals(0x82, userOnly[9].toInt() and 0xFF)

        val passOnly = MqttCodec.encodeConnect(clientId = "c", username = "", password = "secret", keepAliveSec = 60)
        assertEquals(0xC2, passOnly[9].toInt() and 0xFF)
        // логин передаётся пустой строкой (флаг пароля без флага логина запрещён)
        val tail = String(passOnly, StandardCharsets.UTF_8)
        assertTrue(tail.contains("\u0000\u0006secret"))
        assertTrue(tail.endsWith("\u0000\u0000\u0000\u0006secret"))
    }

    @Test
    fun connectEmptyPasswordTreatedAsAbsent() {
        val pkt = MqttCodec.encodeConnect(clientId = "c", username = "u", password = "", keepAliveSec = 60)
        assertEquals(0x82, pkt[9].toInt() and 0xFF)
    }

    // ---------- remaining length ----------

    @Test
    fun remainingLengthVarint() {
        assertArrayEquals(bytes(0x00), MqttCodec.encodeRemainingLength(0))
        assertArrayEquals(bytes(0x7F), MqttCodec.encodeRemainingLength(127))
        assertArrayEquals(bytes(0x80, 0x01), MqttCodec.encodeRemainingLength(128))
        assertArrayEquals(bytes(0xFF, 0x7F), MqttCodec.encodeRemainingLength(16383))
        assertArrayEquals(bytes(0x80, 0x80, 0x01), MqttCodec.encodeRemainingLength(16384))
        assertArrayEquals(bytes(0xFF, 0xFF, 0x7F), MqttCodec.encodeRemainingLength(2_097_151))
        assertArrayEquals(bytes(0x80, 0x80, 0x80, 0x01), MqttCodec.encodeRemainingLength(2_097_152))
        assertArrayEquals(bytes(0xFF, 0xFF, 0xFF, 0x7F), MqttCodec.encodeRemainingLength(268_435_455))
    }

    // ---------- SUBSCRIBE / PUBLISH / служебные ----------

    @Test
    fun subscribeEncoding() {
        val pkt = MqttCodec.encodeSubscribe(1, listOf("a/b"), 0)
        assertArrayEquals(bytes(0x82, 0x08, 0x00, 0x01, 0x00, 0x03, 'a'.code, '/'.code, 'b'.code, 0x00), pkt)
    }

    @Test
    fun subscribeMultipleTopicsEncoding() {
        val pkt = MqttCodec.encodeSubscribe(0x0102, listOf("x", "yz"), 0)
        assertArrayEquals(
            bytes(0x82, 0x0B, 0x01, 0x02, 0x00, 0x01, 'x'.code, 0x00, 0x00, 0x02, 'y'.code, 'z'.code, 0x00),
            pkt,
        )
    }

    @Test
    fun publishQos0Encoding() {
        val pkt = MqttCodec.encodePublish("t/x", "{}", qos = 0)
        assertArrayEquals(bytes(0x30, 0x07, 0x00, 0x03, 't'.code, '/'.code, 'x'.code, '{'.code, '}'.code), pkt)
    }

    @Test
    fun publishQos1EncodingHasPacketId() {
        val pkt = MqttCodec.encodePublish("t", "hi", qos = 1, packetId = 0x1234)
        assertArrayEquals(
            bytes(0x32, 0x07, 0x00, 0x01, 't'.code, 0x12, 0x34, 'h'.code, 'i'.code),
            pkt,
        )
    }

    @Test
    fun publishRetainAndDupFlags() {
        val pkt = MqttCodec.encodePublish("t", ByteArray(0), qos = 0, retain = true)
        assertEquals(0x31, pkt[0].toInt() and 0xFF)
        val keep = MqttCodec.encodePublish("t", ByteArray(0), qos = 0, retain = false)
        assertEquals(0x30, keep[0].toInt() and 0xFF)
    }

    @Test
    fun pingDisconnectPubackEncoding() {
        assertArrayEquals(bytes(0xC0, 0x00), MqttCodec.encodePingreq())
        assertArrayEquals(bytes(0xE0, 0x00), MqttCodec.encodeDisconnect())
        assertArrayEquals(bytes(0x40, 0x02, 0x12, 0x34), MqttCodec.encodePuback(0x1234))
        assertArrayEquals(bytes(0x40, 0x02, 0x00, 0x01), MqttCodec.encodePuback(1))
    }

    // ---------- CONNACK ----------

    @Test
    fun connAckCodes() {
        assertNull(MqttCodec.connAckError(0))
        assertTrue(MqttCodec.connAckError(1)!!.contains("версия"))
        assertTrue(MqttCodec.connAckError(2)!!.contains("идентификатор"))
        assertTrue(MqttCodec.connAckError(3)!!.contains("недоступен"))
        assertTrue(MqttCodec.connAckError(4)!!.contains("логин или пароль"))
        assertTrue(MqttCodec.connAckError(5)!!.contains("авторизации"))
        assertTrue(MqttCodec.connAckError(42)!!.contains("42"))
        // пароль в текст ошибки не попадает
        for (code in 0..10) {
            val msg = MqttCodec.connAckError(code) ?: ""
            assertFalse(msg.contains("secret"))
        }
    }

    @Test
    fun parseConnAck() {
        val parser = MqttStreamParser()
        val packets = parser.feed(bytes(0x20, 0x02, 0x00, 0x00))
        assertEquals(1, packets.size)
        val ack = packets[0] as MqttCodec.Packet.ConnAck
        assertFalse(ack.sessionPresent)
        assertEquals(0, ack.returnCode)

        val bad = MqttStreamParser().feed(bytes(0x20, 0x02, 0x01, 0x05))[0] as MqttCodec.Packet.ConnAck
        assertTrue(bad.sessionPresent)
        assertEquals(5, bad.returnCode)
    }

    @Test
    fun malformedConnAckRejected() {
        try {
            MqttStreamParser().feed(bytes(0x20, 0x01, 0x00))
            fail("ожидалась ошибка протокола")
        } catch (e: MqttProtocolException) {
            // ok
        }
        try {
            MqttStreamParser().feed(bytes(0x20, 0x02, 0x02, 0x00))
            fail("ожидалась ошибка протокола")
        } catch (e: MqttProtocolException) {
            // ok
        }
    }

    // ---------- PUBLISH decoding ----------

    @Test
    fun parsePublishQos0() {
        val topic = "sadok/v1/0123456789abcdef/telemetry"
        val payload = """{"fw":"1.0","seq":7}"""
        val raw = MqttCodec.encodePublish(topic, payload, qos = 0)
        val packets = MqttStreamParser().feed(raw)
        assertEquals(1, packets.size)
        val p = packets[0] as MqttCodec.Packet.Publish
        assertEquals(topic, p.topic)
        assertEquals(payload, String(p.payload, StandardCharsets.UTF_8))
        assertEquals(0, p.qos)
        assertNull(p.packetId)
        assertFalse(p.retain)
        assertFalse(p.dup)
    }

    @Test
    fun parsePublishQos1WithPacketId() {
        val raw = MqttCodec.encodePublish("a/b", "hello", qos = 1, packetId = 0x2A)
        val p = MqttStreamParser().feed(raw)[0] as MqttCodec.Packet.Publish
        assertEquals("a/b", p.topic)
        assertEquals("hello", String(p.payload, StandardCharsets.UTF_8))
        assertEquals(1, p.qos)
        assertEquals(0x2A, p.packetId)
    }

    @Test
    fun parsePublishQos1MissingPacketIdRejected() {
        // flags QoS1, тело: топик "a" и один байт payload (packet id обрезан)
        try {
            MqttStreamParser().feed(bytes(0x32, 0x04, 0x00, 0x01, 'a'.code, 'x'.code))
            fail("ожидалась ошибка протокола")
        } catch (e: MqttProtocolException) {
            // ok
        }
    }

    @Test
    fun parsePublishQos3Rejected() {
        try {
            MqttStreamParser().feed(bytes(0x36, 0x03, 0x00, 0x01, 'a'.code))
            fail("ожидалась ошибка протокола")
        } catch (e: MqttProtocolException) {
            // ok
        }
    }

    @Test
    fun parsePublishEmptyOrTruncatedTopicRejected() {
        try {
            MqttStreamParser().feed(bytes(0x30, 0x02, 0x00, 0x00))
            fail("ожидалась ошибка протокола")
        } catch (e: MqttProtocolException) {
            // ok
        }
        try {
            MqttStreamParser().feed(bytes(0x30, 0x05, 0x00, 0x10, 'a'.code, 'b'.code, 'c'.code))
            fail("ожидалась ошибка протокола")
        } catch (e: MqttProtocolException) {
            // ok
        }
    }

    @Test
    fun parsePublishWildcardTopicRejected() {
        try {
            MqttStreamParser().feed(MqttCodec.encodePublish("a/+/b", "x"))
            fail("ожидалась ошибка протокола")
        } catch (e: MqttProtocolException) {
            // ok
        }
    }

    @Test
    fun parsePubackSubAckPingResp() {
        val puback = MqttStreamParser().feed(bytes(0x40, 0x02, 0x00, 0x05))[0] as MqttCodec.Packet.PubAck
        assertEquals(5, puback.packetId)

        val suback = MqttStreamParser().feed(bytes(0x90, 0x04, 0x00, 0x07, 0x00, 0x01))[0] as MqttCodec.Packet.SubAck
        assertEquals(7, suback.packetId)
        assertEquals(listOf(0, 1), suback.returnCodes)

        val ping = MqttStreamParser().feed(bytes(0xD0, 0x00))[0]
        assertTrue(ping is MqttCodec.Packet.PingResp)
    }

    @Test
    fun malformedPubackSubAckRejected() {
        try {
            MqttStreamParser().feed(bytes(0x40, 0x02, 0x00, 0x00))
            fail("ожидалась ошибка протокола (packet id 0)")
        } catch (e: MqttProtocolException) {
            // ok
        }
        try {
            MqttStreamParser().feed(bytes(0x90, 0x02, 0x00, 0x01))
            fail("ожидалась ошибка протокола")
        } catch (e: MqttProtocolException) {
            // ok
        }
    }

    // ---------- инкрементальный разбор ----------

    @Test
    fun parserByteByByteFragmentation() {
        val topic = "sadok/v1/0123456789abcdef/status"
        val payload = """{"online":true,"fw":"esp32-1.2.3"}"""
        val raw = MqttCodec.encodePublish(topic, payload, qos = 0)
        val parser = MqttStreamParser()
        val out = ArrayList<MqttCodec.Packet>()
        for (i in raw.indices) {
            out.addAll(parser.feed(raw, i, 1))
            if (i < raw.size - 1) assertEquals(0, out.size)
        }
        assertEquals(1, out.size)
        assertEquals(0, parser.bufferedBytes)
        val p = out[0] as MqttCodec.Packet.Publish
        assertEquals(topic, p.topic)
        assertEquals(payload, String(p.payload, StandardCharsets.UTF_8))
    }

    @Test
    fun parserMultiByteRemainingLengthFragmented() {
        // payload > 127 байт → remaining length занимает 2 байта
        val payload = "x".repeat(300)
        val raw = MqttCodec.encodePublish("sadok/v1/0123456789abcdef/telemetry", payload)
        assertEquals(0x80, raw[1].toInt() and 0x80)
        val parser = MqttStreamParser()
        val out = ArrayList<MqttCodec.Packet>()
        for (i in raw.indices) out.addAll(parser.feed(raw, i, 1))
        assertEquals(1, out.size)
        val p = out[0] as MqttCodec.Packet.Publish
        assertEquals(payload, String(p.payload, StandardCharsets.UTF_8))
    }

    @Test
    fun parserMultiplePacketsInOneChunk() {
        val a = MqttCodec.encodePublish("a/1", "one", qos = 0)
        val b = MqttCodec.encodePublish("a/2", "two", qos = 1, packetId = 9)
        val c = MqttCodec.encodePingreq()
        val d = MqttCodec.encodePublish("a/3", "three", qos = 0)
        val chunk = a + b + c + d
        val packets = MqttStreamParser().feed(chunk)
        assertEquals(4, packets.size)
        assertEquals("a/1", (packets[0] as MqttCodec.Packet.Publish).topic)
        assertEquals("two", String((packets[1] as MqttCodec.Packet.Publish).payload, StandardCharsets.UTF_8))
        // PINGREQ (тип 12) от брокера не ожидается, но разбирается как прочий пакет и не ломает поток
        assertEquals(MqttCodec.TYPE_PINGREQ, (packets[2] as MqttCodec.Packet.Other).type)
        assertEquals("three", String((packets[3] as MqttCodec.Packet.Publish).payload, StandardCharsets.UTF_8))
    }

    @Test
    fun parserPacketSplitAcrossChunksAndTailKept() {
        val a = MqttCodec.encodePublish("a/1", "one")
        val b = MqttCodec.encodePublish("a/2", "two")
        val parser = MqttStreamParser()
        assertTrue(parser.feed(a).size == 1)
        val firstHalf = b.copyOfRange(0, 4)
        val secondHalf = b.copyOfRange(4, b.size)
        assertTrue(parser.feed(firstHalf).isEmpty())
        assertTrue(parser.bufferedBytes == 4)
        val out = parser.feed(secondHalf)
        assertEquals(1, out.size)
        assertEquals("a/2", (out[0] as MqttCodec.Packet.Publish).topic)
        assertEquals(0, parser.bufferedBytes)
    }

    @Test
    fun parserResetClearsPartialPacket() {
        val raw = MqttCodec.encodePublish("a/1", "one")
        val parser = MqttStreamParser()
        parser.feed(raw, 0, 3)
        assertEquals(3, parser.bufferedBytes)
        parser.reset()
        assertEquals(0, parser.bufferedBytes)
        val fresh = MqttCodec.encodePublish("a/2", "two")
        assertEquals(1, parser.feed(fresh).size)
    }

    // ---------- лимиты и некорректные длины ----------

    @Test
    fun parserRejectsOversizedPacketByDefault() {
        val header = byteArrayOf(0x30) + MqttCodec.encodeRemainingLength(300_000)
        try {
            MqttStreamParser().feed(header)
            fail("ожидалась ошибка размера")
        } catch (e: MqttProtocolException) {
            assertTrue(e.message!!.contains("размер"))
        }
    }

    @Test
    fun parserRejectsOversizedPacketWithCustomLimit() {
        val raw = MqttCodec.encodePublish("t", "012345678901234567890123456789")
        try {
            MqttStreamParser(maxPacketBytes = 16).feed(raw)
            fail("ожидалась ошибка размера")
        } catch (e: MqttProtocolException) {
            // ok
        }
        // тот же пакет в пределах лимита разбирается
        assertEquals(1, MqttStreamParser(maxPacketBytes = 64).feed(raw).size)
    }

    @Test
    fun parserRejectsInvalidRemainingLength() {
        try {
            MqttStreamParser().feed(bytes(0x30, 0x80, 0x80, 0x80, 0x80, 0x01))
            fail("ожидалась ошибка протокола")
        } catch (e: MqttProtocolException) {
            // ok
        }
    }

    @Test
    fun parserRejectsInvalidUtf8Topic() {
        // PUBLISH с топиком из двух байт 0xFF 0xFE (некорректный UTF-8)
        try {
            MqttStreamParser().feed(bytes(0x30, 0x04, 0x00, 0x02, 0xFF, 0xFE))
            fail("ожидалась ошибка протокола")
        } catch (e: MqttProtocolException) {
            // ok
        }
    }

    @Test
    fun parserHandlesZeroLengthPayload() {
        val raw = MqttCodec.encodePublish("sadok/v1/0123456789abcdef/status", ByteArray(0))
        val p = MqttStreamParser().feed(raw)[0] as MqttCodec.Packet.Publish
        assertEquals("sadok/v1/0123456789abcdef/status", p.topic)
        assertEquals(0, p.payload.size)
    }

    // ---------- hash16 и топики ----------

    @Test
    fun hash16ValidInvalidAndUppercase() {
        val hex64 = "0123456789ABCDEF".repeat(4)
        assertEquals("0123456789abcdef", RelayTopics.hash16(hex64))
        assertEquals("0123456789abcdef", RelayTopics.hash16("  $hex64  "))
        assertNull(RelayTopics.hash16(null))
        assertNull(RelayTopics.hash16(""))
        assertNull(RelayTopics.hash16("   "))
        assertNull(RelayTopics.hash16("0123456789abcdef")) // слишком короткий
        assertNull(RelayTopics.hash16("0123456789abcdef".repeat(4) + "0")) // 65 символов
        assertNull(RelayTopics.hash16("g".repeat(64))) // не hex
        assertNull(RelayTopics.hash16("0".repeat(63) + " ")) // пробел внутри после trim
    }

    @Test
    fun hash16IsCaseInsensitivePrefix() {
        val lower = "abcdef0123456789" + "0".repeat(48)
        val upper = lower.uppercase()
        assertEquals("abcdef0123456789", RelayTopics.hash16(lower))
        assertEquals(RelayTopics.hash16(lower), RelayTopics.hash16(upper))
    }

    @Test
    fun topicsBuildAndParse() {
        val h = "0123456789abcdef"
        assertEquals("sadok/v1/$h/telemetry", RelayTopics.telemetryTopic(RelayTopics.DEFAULT_PREFIX, h))
        assertEquals("sadok/v1/$h/status", RelayTopics.statusTopic("sadok/v1", h))
        assertEquals("sadok/v1/$h/ack", RelayTopics.ackTopic("sadok/v1/", h))
        assertEquals("sadok/v1/$h/cmd", RelayTopics.cmdTopic("", h))
        assertEquals("custom/p/$h/cmd", RelayTopics.cmdTopic("custom/p", h))

        val t = RelayTopics.parse("sadok/v1", "sadok/v1/$h/telemetry")
        assertNotNull(t)
        assertEquals(h, t!!.hash16)
        assertEquals(RelayTopics.TELEMETRY, t.kind)
        assertEquals(RelayTopics.ACK, RelayTopics.parse("sadok/v1", "sadok/v1/$h/ack")!!.kind)
        assertEquals(RelayTopics.CMD, RelayTopics.parse("sadok/v1", "sadok/v1/$h/cmd")!!.kind)

        assertNull(RelayTopics.parse("sadok/v1", "other/$h/telemetry"))
        assertNull(RelayTopics.parse("sadok/v1", "sadok/v1/$h/unknown"))
        assertNull(RelayTopics.parse("sadok/v1", "sadok/v1/short/telemetry"))
        assertNull(RelayTopics.parse("sadok/v1", "sadok/v1/${h.uppercase()}/telemetry"))
        assertNull(RelayTopics.parse("sadok/v1", "sadok/v1/$h/telemetry/extra"))
        assertNull(RelayTopics.parse("sadok/v1", "sadok/v1/$h/"))
        assertNull(RelayTopics.parse("sadok/v1", ""))
        assertNull(RelayTopics.parse("sadok/v1", "sadok/v10/$h/telemetry"))
    }

    @Test
    fun isValidHash16() {
        assertTrue(RelayTopics.isValidHash16("0123456789abcdef"))
        assertFalse(RelayTopics.isValidHash16("0123456789ABCDEF"))
        assertFalse(RelayTopics.isValidHash16("0123456789abcde"))
        assertFalse(RelayTopics.isValidHash16(null))
    }
}
