package ru.sadok.app

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets

class RelayManagerTest {

    private class FakeTransport : RelayTransport {
        override var connected: Boolean = false
        var transportListener: RelayTransportListener? = null
        val published = ArrayList<Pair<String, ByteArray>>()
        val subscribed = ArrayList<String>()
        var publishResult = true
        var subscribeResult = true
        var startCount = 0
        var stopCount = 0

        override fun setListener(listener: RelayTransportListener?) {
            this.transportListener = listener
        }

        override fun start() {
            startCount++
        }

        override fun stop() {
            stopCount++
            connected = false
        }

        override fun publish(topic: String, payload: ByteArray): Boolean {
            if (!connected || !publishResult) return false
            published.add(topic to payload)
            return true
        }

        override fun subscribe(topic: String): Boolean {
            if (!connected || !subscribeResult) return false
            subscribed.add(topic)
            return true
        }
    }

    private class Collect : RelayEvents {
        val telemetry = ArrayList<Pair<String, JsonObject>>()
        val status = ArrayList<Pair<String, JsonObject>>()
        val ack = ArrayList<Pair<String, JsonObject>>()
        var throwOnTelemetry = false

        override fun onTelemetry(hash16: String, payload: JsonObject) {
            if (throwOnTelemetry) throw RuntimeException("boom")
            telemetry.add(hash16 to payload)
        }

        override fun onStatus(hash16: String, payload: JsonObject) {
            status.add(hash16 to payload)
        }

        override fun onAck(hash16: String, payload: JsonObject) {
            ack.add(hash16 to payload)
        }
    }

    private class Env(startNow: Long = 1_700_000_000_000L) {
        var now: Long = startNow
        val transport = FakeTransport()
        val events = Collect()
        val manager = RelayManager(transport, events, clock = { now })
        val listener: RelayTransportListener get() = transport.transportListener!!
    }

    // 64-символьный hex-хэш, у которого первые 16 символов уникальны для каждого n
    private fun h(n: Long): String = String.format("%016x", n)
    private fun token(n: Long): String = h(n) + "0".repeat(48)
    private fun topic(n: Long, kind: String): String = "sadok/v1/${h(n)}/$kind"
    private fun json(s: String): JsonObject = JsonParser.parseString(s).asJsonObject
    private fun bytes(s: String): ByteArray = s.toByteArray(StandardCharsets.UTF_8)

    /** Менеджер с двумя устройствами в состоянии "connected". */
    private fun connectedEnv(): Env {
        val env = Env()
        env.manager.updateDevices(listOf(RelayDevice(1, token(1)), RelayDevice(2, token(2))))
        env.transport.connected = true
        env.manager.start()
        env.listener.onConnected()
        return env
    }

    // ---------- подписки ----------

    @Test
    fun subscribesToThreeTopicsPerDeviceOnConnect() {
        val env = Env()
        env.manager.updateDevices(listOf(RelayDevice(1, token(1)), RelayDevice(2, token(2))))
        assertTrue("до подключения подписок нет", env.transport.subscribed.isEmpty())

        val initial = env.manager.status(120)
        assertEquals("connecting", initial.state)
        assertEquals(0, initial.subscriptions)

        env.transport.connected = true
        env.manager.start()
        assertEquals(1, env.transport.startCount)
        env.listener.onConnected()

        assertEquals(6, env.transport.subscribed.size)
        for (kind in listOf("telemetry", "status", "ack")) {
            assertTrue(env.transport.subscribed.contains(topic(1, kind)))
            assertTrue(env.transport.subscribed.contains(topic(2, kind)))
        }
        assertFalse(env.transport.subscribed.contains(topic(1, "cmd")))
        assertFalse(env.transport.subscribed.contains(topic(2, "cmd")))

        val st = env.manager.status(120)
        assertEquals("connected", st.state)
        assertNull(st.lastError)
        assertEquals(env.now, st.lastConnectedAt)
        assertEquals(6, st.subscriptions)
        assertEquals(0, st.devicesOnline)
        assertEquals(0L, st.errors)
    }

    @Test
    fun skipsInvalidAndDuplicateTokenHashes() {
        val env = Env()
        val shared = h(4)
        val dupToken = shared + "f".repeat(48)
        env.manager.updateDevices(
            listOf(
                RelayDevice(1, ""),
                RelayDevice(2, "not-a-hash"),
                RelayDevice(3, "ab".repeat(31)), // 62 символа — невалиден
                RelayDevice(4, token(4)),
                RelayDevice(5, dupToken),        // тот же hash16, что у устройства 4 → пропущен
            )
        )
        val snap = env.manager.targetsSnapshot()
        assertEquals(listOf(4), snap.values.toList())
        assertEquals(shared, snap.keys.single())
        assertEquals(4, env.manager.deviceIdFor(shared))
        assertNull(env.manager.deviceIdFor(h(1)))
        assertNull(env.manager.deviceIdFor(h(3)))

        env.transport.connected = true
        env.manager.start()
        env.listener.onConnected()
        assertEquals(3, env.transport.subscribed.size)
        assertEquals(3, env.manager.status(120).subscriptions)
    }

    @Test
    fun updateDevicesWhileConnectedSubscribesNewDevicesOnly() {
        val env = Env()
        env.transport.connected = true
        env.manager.start()
        env.listener.onConnected()
        assertTrue(env.transport.subscribed.isEmpty())

        env.manager.updateDevices(listOf(RelayDevice(1, token(1))))
        assertEquals(3, env.transport.subscribed.size)
        assertEquals(3, env.manager.status(120).subscriptions)

        env.manager.updateDevices(listOf(RelayDevice(1, token(1)), RelayDevice(2, token(2))))
        assertEquals(6, env.transport.subscribed.size)
        assertEquals(6, env.manager.status(120).subscriptions)

        // Повторное обновление с тем же списком не плодит подписки
        env.manager.updateDevices(listOf(RelayDevice(1, token(1)), RelayDevice(2, token(2))))
        assertEquals(6, env.transport.subscribed.size)

        // Удаление устройства: подписки в статусе и «свежесть» сбрасываются
        env.listener.onPublish(topic(2, "telemetry"), bytes("""{"fw":"1.0"}"""))
        assertEquals(env.now, env.manager.lastSeenAt(h(2)))
        env.manager.updateDevices(listOf(RelayDevice(1, token(1))))
        assertEquals(3, env.manager.status(120).subscriptions)
        assertNull(env.manager.lastSeenAt(h(2)))
        assertNull(env.manager.deviceIdFor(h(2)))
    }

    @Test
    fun subscribeFailureIsCountedAndReported() {
        val env = Env()
        env.transport.subscribeResult = false
        env.manager.updateDevices(listOf(RelayDevice(1, token(1)), RelayDevice(2, token(2))))
        env.transport.connected = true
        env.manager.start()
        env.listener.onConnected()

        val st = env.manager.status(120)
        assertEquals(0, st.subscriptions)
        assertEquals(1L, st.errors)
        assertNotNull(st.lastError)
        assertTrue(st.lastError!!.contains("подписаться"))
        assertEquals("connected", st.state)
    }

    // ---------- входящие сообщения ----------

    @Test
    fun routesInboundMessagesByTopicHash() {
        val env = connectedEnv()
        env.now = 2_000_000L

        env.listener.onPublish(
            topic(1, "telemetry"),
            bytes("""{"fw":"1.0","seq":1,"readings":[],"relays":{}}"""),
        )
        assertEquals(1, env.events.telemetry.size)
        assertEquals(h(1), env.events.telemetry[0].first)
        assertEquals("1.0", env.events.telemetry[0].second.str("fw"))
        assertEquals(2_000_000L, env.manager.lastSeenAt(h(1)))

        env.listener.onPublish(topic(2, "status"), bytes("""{"online":true,"fw":"2.0"}"""))
        assertEquals(1, env.events.status.size)
        assertEquals(h(2), env.events.status[0].first)
        assertEquals("2.0", env.events.status[0].second.str("fw"))
        assertEquals(2_000_000L, env.manager.lastSeenAt(h(2)))

        env.listener.onPublish(topic(1, "ack"), bytes("""{"id":"cmd1","status":"done","result":{"ok":true}}"""))
        assertEquals(1, env.events.ack.size)
        assertEquals(h(1), env.events.ack[0].first)
        assertEquals("cmd1", env.events.ack[0].second.str("id"))
        assertEquals(2_000_000L, env.manager.lastSeenAt(h(1)))

        val st = env.manager.status(120)
        assertEquals(0L, st.errors)
        assertEquals(2, st.devicesOnline)
        assertTrue(env.events.telemetry.isEmpty() || env.events.telemetry.size == 1)
        // чужие callbacks не вызывались
        assertTrue(env.events.status.none { it.first == h(1) })
    }

    @Test
    fun statusOnlineFalseDoesNotRefreshFreshnessButIsDelivered() {
        val env = connectedEnv()
        env.now = 1_000L
        env.listener.onPublish(topic(1, "telemetry"), bytes("{}"))
        assertEquals(1_000L, env.manager.lastSeenAt(h(1)))

        env.now = 5_000L
        env.listener.onPublish(topic(1, "status"), bytes("""{"online":false,"fw":"1.0"}"""))
        assertEquals(1, env.events.status.size)
        // will online:false сразу снимает устройство с онлайна (чтобы не слать water_on в мёртвый канал)
        assertNull(env.manager.lastSeenAt(h(1)))
        assertFalse(env.manager.isRecentlySeen(h(1), 1_000L))

        // отсутствие поля online трактуется как «на связи»
        env.listener.onPublish(topic(1, "status"), bytes("""{"fw":"2.0"}"""))
        assertEquals(2, env.events.status.size)
        assertEquals(5_000L, env.manager.lastSeenAt(h(1)))
        assertTrue(env.manager.isRecentlySeen(h(1), 0L))
    }

    @Test
    fun isRecentlySeenBoundaries() {
        val env = connectedEnv()
        env.now = 10_000L
        env.listener.onPublish(topic(1, "telemetry"), bytes("{}"))
        assertTrue(env.manager.isRecentlySeen(h(1), 0L))

        env.now = 15_000L
        assertFalse(env.manager.isRecentlySeen(h(1), 4_999L))
        assertTrue(env.manager.isRecentlySeen(h(1), 5_000L))
        assertFalse(env.manager.isRecentlySeen(h(1), -1L))
        assertFalse(env.manager.isRecentlySeen(h(2), 5_000L))
        assertNull(env.manager.lastSeenAt(h(2)))
    }

    @Test
    fun invalidInboundMessagesAreIgnoredAndCounted() {
        val env = connectedEnv()
        val l = env.listener

        l.onPublish("other/prefix/${h(1)}/telemetry", bytes("{}")) // не наш префикс
        l.onPublish("sadok/v1/zzzz/telemetry", bytes("{}"))        // плохой hash16
        l.onPublish("sadok/v1/${h(9)}/telemetry", bytes("{}"))     // устройство не обслуживается
        l.onPublish(topic(1, "telemetry"), bytes("not json"))
        l.onPublish(topic(1, "telemetry"), bytes("[1,2,3]"))
        l.onPublish(topic(1, "telemetry"), ByteArray(RelayTopics.MAX_INBOUND_PAYLOAD_BYTES + 1) { ' '.code.toByte() })
        l.onPublish(topic(1, "status"), bytes("""{"online":true""")) // оборванный JSON

        val st = env.manager.status(120)
        assertEquals(7L, st.errors)
        assertTrue(env.events.telemetry.isEmpty())
        assertTrue(env.events.status.isEmpty())
        assertTrue(env.events.ack.isEmpty())
        assertNull(env.manager.lastSeenAt(h(1)))
        assertEquals(0, st.devicesOnline)

        // cmd во входящих игнорируется без ошибки и без отметки «на связи»
        l.onPublish(topic(1, "cmd"), bytes("""{"id":"x","type":"water_on"}"""))
        assertEquals(7L, env.manager.status(120).errors)
        assertTrue(env.events.telemetry.isEmpty())
        assertNull(env.manager.lastSeenAt(h(1)))
    }

    @Test
    fun eventHandlerExceptionIsCountedAndDoesNotEscape() {
        val env = connectedEnv()
        env.events.throwOnTelemetry = true
        env.listener.onPublish(topic(1, "telemetry"), bytes("""{"fw":"1.0"}"""))
        val st = env.manager.status(120)
        assertEquals(1L, st.errors)
        assertNotNull(st.lastError)
        assertTrue(st.lastError!!.contains("boom"))
        assertEquals(env.now, env.manager.lastSeenAt(h(1)))
        assertEquals("connected", st.state)
    }

    // ---------- исходящие команды ----------

    @Test
    fun publishCommandRequiresConnectionAndUsesCmdTopic() {
        val env = Env()
        env.manager.updateDevices(listOf(RelayDevice(1, token(1))))
        val cmd = json("""{"id":"c1","type":"water_on","payload":{"channel":1},"expires_at":null}""")

        assertFalse("без соединения не публикуем", env.manager.publishCommand(h(1), cmd))
        assertTrue(env.transport.published.isEmpty())

        env.transport.connected = true
        env.manager.start()
        env.listener.onConnected()
        assertTrue(env.manager.publishCommand(h(1), cmd))

        assertEquals(1, env.transport.published.size)
        assertEquals(topic(1, "cmd"), env.transport.published[0].first)
        val sent = json(String(env.transport.published[0].second, StandardCharsets.UTF_8))
        assertEquals("c1", sent.str("id"))
        assertEquals("water_on", sent.str("type"))
        assertEquals(1, sent.obj("payload")!!.int("channel"))
        assertTrue(sent.has("expires_at"))
        assertEquals(0L, env.manager.status(120).errors)

        // ошибка записи → false и счётчик ошибок
        env.transport.publishResult = false
        assertFalse(env.manager.publishCommand(h(1), cmd))
        assertTrue(env.manager.status(120).errors >= 1L)
        assertNotNull(env.manager.status(120).lastError)

        // некорректный hash16 не публикуется
        env.transport.publishResult = true
        assertFalse(env.manager.publishCommand("bad", cmd))
        assertEquals(1, env.transport.published.size)
    }

    // ---------- переподключение и статус ----------

    @Test
    fun reconnectResubscribesAllDeviceTopics() {
        val env = connectedEnv()
        assertEquals(6, env.transport.subscribed.size)

        env.transport.connected = false
        env.listener.onDisconnected("брокер недоступен", true)
        var st = env.manager.status(120)
        assertEquals("reconnecting", st.state)
        assertEquals("брокер недоступен", st.lastError)
        assertEquals(0, st.subscriptions)
        assertEquals(env.now, st.lastConnectedAt)
        assertFalse(env.manager.publishCommand(h(1), json("{}")))

        env.now += 5_000L
        env.transport.connected = true
        env.listener.onConnected()
        st = env.manager.status(120)
        assertEquals("connected", st.state)
        assertNull(st.lastError)
        assertEquals(6, st.subscriptions)
        assertEquals(env.now, st.lastConnectedAt)
        assertEquals(12, env.transport.subscribed.size)
        // подписки новой сессии — ровно по 3 темы на устройство
        val lastSix = env.transport.subscribed.takeLast(6).toSet()
        assertEquals(6, lastSix.size)
        assertTrue(lastSix.contains(topic(2, "ack")))
    }

    @Test
    fun disconnectedWithoutRetryShowsErrorState() {
        val env = connectedEnv()
        env.listener.onDisconnected("неверный логин или пароль", false)
        val st = env.manager.status(120)
        assertEquals("error", st.state)
        assertEquals("неверный логин или пароль", st.lastError)
        assertEquals(0, st.subscriptions)

        env.listener.onConnected()
        val back = env.manager.status(120)
        assertEquals("connected", back.state)
        assertNull(back.lastError)
    }

    @Test
    fun statusSnapshotJsonFields() {
        val env = connectedEnv()
        val j = env.manager.status(120).toJson()
        assertEquals("connected", j.str("state"))
        assertTrue(j.has("last_error"))
        assertTrue(j.get("last_error").isJsonNull)
        assertEquals("2023-11-14T22:13:20Z", j.str("last_connected_at"))
        assertEquals(0, j.int("devices_online"))
        assertEquals(6, j.int("subscriptions"))
        assertEquals(0, j.int("errors"))
        assertEquals(
            setOf("state", "last_error", "last_connected_at", "devices_online", "subscriptions", "errors"),
            j.keySet(),
        )

        env.listener.onDisconnected("обрыв", true)
        val r = env.manager.status(120).toJson()
        assertEquals("reconnecting", r.str("state"))
        assertEquals("обрыв", r.str("last_error"))
        // last_connected_at сохраняется между переподключениями
        assertEquals("2023-11-14T22:13:20Z", r.str("last_connected_at"))
    }

    @Test
    fun devicesOnlineRespectsTimeoutAndCountsOnlyServedDevices() {
        val env = connectedEnv()
        env.now = 1_000_000L
        env.listener.onPublish(topic(1, "telemetry"), bytes("{}"))
        env.listener.onPublish(topic(2, "ack"), bytes("""{"id":"x","status":"done"}"""))
        env.listener.onPublish("sadok/v1/${h(9)}/telemetry", bytes("{}")) // не обслуживается
        assertEquals(2, env.manager.status(120).devicesOnline)

        env.now += 60_000L
        assertEquals(2, env.manager.status(120).devicesOnline)

        env.now += 61_000L
        assertEquals(0, env.manager.status(120).devicesOnline)
        assertEquals(0, env.manager.status(1).devicesOnline)
    }

    @Test
    fun markDisabledStopsEventsFromChangingState() {
        val env = connectedEnv()
        env.listener.onPublish(topic(1, "telemetry"), bytes("{}"))
        assertNotNull(env.manager.status(120).lastConnectedAt)

        env.manager.stop()
        assertEquals(1, env.transport.stopCount)
        env.manager.markDisabled()
        val st = env.manager.status(120)
        assertEquals("disabled", st.state)
        assertNull(st.lastError)
        assertEquals(0, st.subscriptions)
        assertEquals(0, st.devicesOnline)
        assertEquals(env.now, st.lastConnectedAt)

        env.listener.onDisconnected("обрыв", true)
        env.listener.onConnected()
        assertEquals("disabled", env.manager.status(120).state)
    }

    @Test
    fun transportErrorUpdatesErrorCounterAndMessage() {
        val env = connectedEnv()
        env.listener.onTransportError("не удалось записать пакет")
        val st = env.manager.status(120)
        assertEquals(1L, st.errors)
        assertEquals("не удалось записать пакет", st.lastError)
        assertEquals("connected", st.state)
    }
}
