// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.wifi.modes.nativeaa

import android.content.Context
import com.andrerinas.openheadunit.aap.protocol.proto.Wireless
import com.andrerinas.openheadunit.connection.wifi.direct.GroupIdentityStability
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

class WppPeerIdentityTest {

    @Test
    fun `extracts canonical Bluetooth address, device_id, and serial while rejecting placeholders`() {
        val valid = Wireless.WifiVersionResponse.newBuilder()
            .setMajor(4)
            .setMinor(2)
            .setStatus(0)
            .setDeviceSerial("OP13SERIAL99")
            .setDeviceInfo(
                Wireless.WppWifiDeviceInfo.newBuilder()
                    .setDeviceId("11111111-2222-3333-4444-555555555555")
                    .setBluetoothAddress("02aa00000001")
            )
            .build()
        val parsed = WppPeerIdentity.fromVersionResponse(valid)
        assertEquals("02:AA:00:00:00:01", parsed.bluetoothAddress)
        assertEquals("11111111-2222-3333-4444-555555555555", parsed.deviceId)
        assertEquals("OP13SERIAL99", parsed.deviceSerial)
        assertFalse("raw MAC must never appear in toString", parsed.toString().contains("7C:F0"))
        assertFalse("raw serial must never appear in toString", parsed.toString().contains("OP13SERIAL99"))
        assertFalse("raw deviceId must never appear in toString", parsed.toString().contains("11111111"))

        val placeholder = Wireless.WifiVersionResponse.newBuilder()
            .setDeviceSerial("unknown")
            .setDeviceInfo(
                Wireless.WppWifiDeviceInfo.newBuilder()
                    .setDeviceId("short")
                    .setBluetoothAddress("02:00:00:00:00:00")
            )
            .build()
        val parsedPlaceholder = WppPeerIdentity.fromVersionResponse(placeholder)
        assertNull(parsedPlaceholder.bluetoothAddress)
        assertNull(parsedPlaceholder.deviceId)
        assertNull(parsedPlaceholder.deviceSerial)
        assertFalse(parsedPlaceholder.hasAny)
    }

    @Test
    fun `store resolves verified device_id across reconnects without btAddr and rejects ambiguity or conflict`() {
        val backing = mutableMapOf<String, String>()
        val store = WppPeerIdentityStore({ backing[it] }, { k, v -> backing[k] = v })

        // First session: uncorroborated WPP direct hint returns DIRECT_WPP but does NOT mutate verified store (RC10-01).
        val initial = WppPeerIdentity(
            bluetoothAddress = "02:AA:00:00:00:01",
            deviceId = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee",
            deviceSerial = "SERIAL-PHONE-A",
        )
        val firstHint = store.resolve(initial)
        assertEquals("02:AA:00:00:00:01", firstHint.address)
        assertEquals(WppPeerIdentityStore.Source.DIRECT_WPP, firstHint.source)
        assertTrue("uncorroborated resolve() must never persist", backing.isEmpty())

        // Corroborated recording (RFCOMM / KswModule / GAL 0x8001) persists atomically into a single key (RC10-07).
        assertTrue(store.recordVerified(initial, "02:AA:00:00:00:01"))
        assertEquals(setOf(WppPeerIdentityStore.KEY_RECORDS_V1), backing.keys)

        // Fresh store instance (simulates process restart / reboot): reconnect omits btAddr.
        val reloaded = WppPeerIdentityStore({ backing[it] }, { k, v -> backing[k] = v })
        val reconnectById = reloaded.resolve(
            WppPeerIdentity(null, "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee", null)
        )
        assertEquals("02:AA:00:00:00:01", reconnectById.address)
        assertEquals(WppPeerIdentityStore.Source.VERIFIED_DEVICE_ID, reconnectById.source)

        // Record a second phone with its own serial.
        assertTrue(
            reloaded.recordVerified(
                WppPeerIdentity(null, "99999999-8888-7777-6666-555555555555", "SERIAL-PHONE-B"),
                "AA:BB:CC:DD:EE:FF",
            )
        )

        // Contradictory deviceId (Phone A) + serial (Phone B) must fail safe as AMBIGUOUS.
        val ambiguous = reloaded.resolve(
            WppPeerIdentity(null, "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee", "SERIAL-PHONE-B")
        )
        assertNull(ambiguous.address)
        assertEquals(WppPeerIdentityStore.Source.AMBIGUOUS, ambiguous.source)

        // Unknown phone returns NONE (never guesses).
        val unknown = reloaded.resolve(WppPeerIdentity(null, "ffffffff-ffff-ffff-ffff-ffffffffffff", "UNKNOWN-SER"))
        assertNull(unknown.address)
        assertEquals(WppPeerIdentityStore.Source.NONE, unknown.source)
    }

    @Test
    fun `store bounds persisted entries to MAX_ENTRIES using LRU eviction`() {
        val backing = mutableMapOf<String, String>()
        val store = WppPeerIdentityStore({ backing[it] }, { k, v -> backing[k] = v })
        for (i in 1..(WppPeerIdentityStore.MAX_ENTRIES + 3)) {
            val hex = String.format("02:00:00:00:01:%02X", i)
            store.record(WppPeerIdentity(null, "device-uuid-0000-$i", null), hex)
        }
        val reloaded = WppPeerIdentityStore({ backing[it] }, { k, v -> backing[k] = v })
        assertNull("oldest entry evicted", reloaded.resolve(WppPeerIdentity(null, "device-uuid-0000-1", null)).address)
        assertNotNull("newest entry retained", reloaded.resolve(WppPeerIdentity(null, "device-uuid-0000-${WppPeerIdentityStore.MAX_ENTRIES + 3}", null)).address)
    }

    @Before
    fun initAppStatics() {
        org.mockito.Mockito.mockStatic(android.os.SystemClock::class.java).use {
            Class.forName("com.andrerinas.openheadunit.App")
        }
    }

    @Test
    fun `WppTcpServer surfaces Type 5 peer identity before StartRequest and suppresses while projecting`() = runBlocking {
        val stable = NativeNetworkCredentials(
            "DIRECT-XX-headunit", "12345678", "192.168.49.1", "02:EE:00:00:00:20", GroupIdentityStability.STABLE
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dials = LinkedBlockingQueue<Socket>()
        val listenerClosed = AtomicBoolean(false)
        val projectionUp = AtomicBoolean(false)
        val reported = LinkedBlockingQueue<WppPeerIdentity>()
        val tlsFactory = mock(SSLSocketFactory::class.java)
        val peer: InetAddress = InetAddress.getLoopbackAddress()

        val callbacks = object : WppTcpServer.Callbacks {
            override fun credentials() = stable
            override fun strategy() = NativeStrategy.WIFI_DIRECT
            override fun carInfo(): Wireless.WppCarInfo = WppMessages.carInfo("OHU", "HU", "2026", "1", "OHU", "HU")
            override fun canRunRfcomm() = true
            override fun projectionSessionUp() = projectionUp.get()
            override fun projectionEndpoint(network: NativeNetworkCredentials) = network.ip to 5288
            override fun noteDialRefused() {}
            override fun retiringNetworkName(): String? = null
            override fun noteEndpointRetired() {}
            override fun noteEndpointAdvertised(credentials: NativeNetworkCredentials) {}
            override fun onPeerVersionResponse(identity: WppPeerIdentity) { reported.add(identity) }
        }

        val listener = mock(ServerSocket::class.java).apply {
            `when`(localPort).thenReturn(WppTcpServer.PORT)
            `when`(accept()).thenAnswer {
                while (!listenerClosed.get()) {
                    dials.poll(50, TimeUnit.MILLISECONDS)?.let { return@thenAnswer it }
                }
                throw SocketException("Socket closed")
            }
            doAnswer { listenerClosed.set(true); null }.`when`(this).close()
        }

        val server = WppTcpServer(
            mock(Context::class.java), scope, callbacks,
            createServerSocket = { listener },
            createTlsFactory = { tlsFactory },
            elapsedRealtime = { AtomicLong(1_000L).get() + System.nanoTime() / 1_000_000 },
            resolveChannel = { WppSessionChannel.Measured(5240) },
        )

        try {
            server.start()
            val phone = dialPeer(dials, tlsFactory, peer)
            phone.expectType(WppMessageType.VERSION_REQUEST)
            val v5 = Wireless.WifiVersionResponse.newBuilder()
                .setMajor(4)
                .setMinor(2)
                .setStatus(0)
                .setDeviceSerial("OP13-SN-01")
                .setDeviceInfo(
                    Wireless.WppWifiDeviceInfo.newBuilder()
                        .setDeviceId("12345678-1234-1234-1234-1234567890ab")
                        .setBluetoothAddress("02:AA:00:00:00:01")
                )
                .build()
            phone.send(WppMessageType.VERSION_RESPONSE, v5.toByteArray())
            phone.expectType(WppMessageType.START_REQUEST)

            val identity = withTimeout(2_000) { reported.poll(2, TimeUnit.SECONDS) }
            assertNotNull("WppTcpServer must report Type 5 peer identity", identity)
            assertEquals("02:AA:00:00:00:01", identity!!.bluetoothAddress)
            assertEquals("12345678-1234-1234-1234-1234567890ab", identity.deviceId)
            assertEquals("OP13-SN-01", identity.deviceSerial)

            // Mark projection up and verify a re-dial while projecting does not emit another peer identity.
            projectionUp.set(true)
            phone.close()
            val redial = dialPeer(dials, tlsFactory, InetAddress.getByName("127.0.0.2"))
            redial.send(WppMessageType.VERSION_RESPONSE, v5.toByteArray())
            Thread.sleep(150)
            assertTrue("re-dial during active projection must not overwrite peer identity", reported.isEmpty())
            redial.close()
        } finally {
            server.stop()
            scope.cancel()
        }
    }

    private class FakeWppPeer(
        val inbound: java.io.PipedOutputStream,
        val frames: LinkedBlockingQueue<ByteArray>,
    ) {
        fun send(type: Int, payload: ByteArray) {
            inbound.write(WppFraming.encodeFrame(payload, type))
            inbound.flush()
        }

        fun expectType(expected: Int) {
            val frame = frames.poll(3, TimeUnit.SECONDS)
            assertNotNull("timed out waiting for Type $expected", frame)
            assertEquals(expected, WppFraming.decodeType(frame!!))
        }

        fun close() {
            runCatching { inbound.close() }
        }
    }

    private fun dialPeer(
        dials: LinkedBlockingQueue<Socket>,
        tlsFactory: SSLSocketFactory,
        peer: InetAddress,
    ): FakeWppPeer {
        val inboundPipe = java.io.PipedOutputStream()
        val serverRead = java.io.PipedInputStream(inboundPipe, 4096)
        val frames = LinkedBlockingQueue<ByteArray>()
        val raw = mock(Socket::class.java).apply { `when`(inetAddress).thenReturn(peer) }
        val tls = mock(SSLSocket::class.java).apply {
            `when`(inetAddress).thenReturn(peer)
            `when`(inputStream).thenReturn(serverRead)
            `when`(outputStream).thenReturn(object : OutputStream() {
                override fun write(b: Int) { frames.add(byteArrayOf(b.toByte())) }
                override fun write(b: ByteArray, off: Int, len: Int) { frames.add(b.copyOfRange(off, off + len)) }
            })
            doAnswer { runCatching { serverRead.close() }; null }.`when`(this).close()
        }
        `when`(tlsFactory.createSocket(raw, peer.hostAddress, 0, true)).thenReturn(tls)
        dials.add(raw)
        return FakeWppPeer(inboundPipe, frames)
    }
}
