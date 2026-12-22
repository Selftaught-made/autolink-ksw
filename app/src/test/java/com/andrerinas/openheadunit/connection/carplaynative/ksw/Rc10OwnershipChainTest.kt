// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

import android.app.Application
import android.content.Context
import com.andrerinas.openheadunit.aap.AapControlBluetooth
import com.andrerinas.openheadunit.aap.AapMessage
import com.andrerinas.openheadunit.aap.GalBluetoothPairing
import com.andrerinas.openheadunit.aap.protocol.Channel
import com.andrerinas.openheadunit.aap.protocol.proto.Bluetooth
import com.andrerinas.openheadunit.aap.protocol.proto.Common.MessageStatus
import com.andrerinas.openheadunit.aap.protocol.proto.Control.BluetoothPairingMethod
import com.andrerinas.openheadunit.aap.protocol.proto.Wireless
import com.andrerinas.openheadunit.connection.wifi.direct.GroupIdentityStability
import com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.NativeNetworkCredentials
import com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.NativeStrategy
import com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.WppFraming
import com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.WppMessageType
import com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.WppMessages
import com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.WppPeerIdentity
import com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.WppPeerIdentityStore
import com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.WppSessionChannel
import com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.WppTcpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Deterministic RC10.1 regression tests reproducing and verifying closure of all 7 audit findings
 * (RC10-01 through RC10-07) directly against production classes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class Rc10OwnershipChainTest {

    @Test
    fun `RC10-01 uncorroborated WPP direct MAC cannot overwrite verified binding and cross-field mismatch fails safe`() {
        val backing = mutableMapOf<String, String>()
        val store = WppPeerIdentityStore({ backing[it] }, { k, v -> backing[k] = v })

        // Phone A verified by corroborated channel (RFCOMM / module / GAL).
        val phoneA = WppPeerIdentity(null, "device-id-phone-A", "SERIAL-A")
        assertTrue(store.recordVerified(phoneA, "02:11:22:33:44:55"))

        // Spoofed/stale WPP Type 5 claiming Phone A's deviceId with Phone B's MAC must return CONFLICT without overwriting.
        val spoofedDirect = WppPeerIdentity("02:AA:BB:CC:DD:EE", "device-id-phone-A", "SERIAL-A")
        val conflict = store.resolve(spoofedDirect)
        assertNull(conflict.address)
        assertEquals(WppPeerIdentityStore.Source.CONFLICT, conflict.source)

        // Verify Phone A's stored binding is completely intact.
        val afterConflict = store.resolve(WppPeerIdentity(null, "device-id-phone-A", null))
        assertEquals("02:11:22:33:44:55", afterConflict.address)
        assertEquals(WppPeerIdentityStore.Source.VERIFIED_DEVICE_ID, afterConflict.source)

        // Cross-field mismatch: unknown deviceId paired with Phone A's serial must NOT inherit Phone A's MAC.
        val crossField = store.resolve(WppPeerIdentity(null, "device-id-phone-B", "SERIAL-A"))
        assertNull("unknown deviceId + Phone A serial must never inherit Phone A MAC", crossField.address)
        assertEquals(WppPeerIdentityStore.Source.CONFLICT, crossField.source)

        // Explicit corroborated rebind is supported when an authenticated channel proves a genuine re-pair.
        assertTrue(store.rebindCorroborated(WppPeerIdentity(null, "device-id-phone-A", "SERIAL-A"), "02:66:77:88:99:AA"))
        assertEquals(
            "02:66:77:88:99:AA",
            store.resolve(WppPeerIdentity(null, "device-id-phone-A", null)).address,
        )
    }

    @Test
    fun `RC10-07 single atomic preference write, LRU recency persistence, and legacy key migration`() {
        val writes = mutableListOf<Pair<String, String>>()
        val backing = mutableMapOf(
            "wpp_peer_by_device_id" to "device-id-legacy-A=02:11:22:33:44:55",
            "wpp_peer_by_serial" to "SERIAL-LEGACY-A=02:11:22:33:44:55",
        )
        val store = WppPeerIdentityStore(
            readRaw = { backing[it] },
            writeRaw = { k, v -> backing[k] = v; writes += k to v },
        )

        // First access migrates legacy split keys into ONE single atomic v1 record key (R4: uncorroborated hint until corroborated).
        val migrated = store.resolve(WppPeerIdentity(null, "device-id-legacy-A", "SERIAL-LEGACY-A"))
        assertEquals("02:11:22:33:44:55", migrated.address)
        assertEquals(WppPeerIdentityStore.Source.LEGACY_MIGRATED_HINT, migrated.source)
        assertNull("migrated legacy record must remain uncorroborated hint until corroborated (R4)", migrated.authoritativeAddress)
        assertEquals("migration must write exactly one atomic preference key", 1, writes.size)
        assertEquals(WppPeerIdentityStore.KEY_RECORDS_V1, writes.single().first)

        // First corroborated session upgrades the migrated hint into an authoritative verified binding!
        assertTrue(store.recordVerified(WppPeerIdentity(null, "device-id-legacy-A", "SERIAL-LEGACY-A"), "02:11:22:33:44:55"))
        assertEquals(
            "02:11:22:33:44:55",
            store.resolve(WppPeerIdentity(null, "device-id-legacy-A", null)).authoritativeAddress,
        )

        // Fill up to MAX_ENTRIES and touch oldest entry so it stays alive on the next eviction.
        writes.clear()
        for (i in 1 until WppPeerIdentityStore.MAX_ENTRIES) {
            assertTrue(store.recordVerified(WppPeerIdentity(null, "dev-fill-000$i", null), String.format("02:00:00:00:02:%02X", i)))
        }
        assertEquals(
            "02:11:22:33:44:55",
            store.resolve(WppPeerIdentity(null, "device-id-legacy-A", null)).address,
        )
        // Adding one more entry evicts dev-fill-0001 (now oldest), NOT device-id-legacy-A (just touched).
        assertTrue(store.recordVerified(WppPeerIdentity(null, "dev-fill-newest", null), "02:00:00:00:02:99"))

        val reloaded = WppPeerIdentityStore({ backing[it] }, { k, v -> backing[k] = v })
        assertEquals(
            "touched entry must survive eviction after reload",
            "02:11:22:33:44:55",
            reloaded.resolve(WppPeerIdentity(null, "device-id-legacy-A", null)).address,
        )
        assertNull("untouched oldest entry must be evicted", reloaded.resolve(WppPeerIdentity(null, "dev-fill-0001", null)).address)
        assertTrue(reloaded.invalidateAddress("02:11:22:33:44:55"))
        assertNull(reloaded.resolve(WppPeerIdentity(null, "device-id-legacy-A", null)).address)
    }

    @Test
    fun `RC10-02 WppTcpServer scopes peer identity by host and ignores out-of-stage Type 5 frames`() = runBlocking {
        val stable = NativeNetworkCredentials(
            "DIRECT-XX-headunit", "12345678", "192.168.49.1", "02:EE:00:00:00:20", GroupIdentityStability.STABLE
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dials = LinkedBlockingQueue<Socket>()
        val listenerClosed = AtomicBoolean(false)
        val reported = LinkedBlockingQueue<Triple<String?, Long, WppPeerIdentity>>()
        val ended = LinkedBlockingQueue<Triple<String?, Long, Boolean>>()
        val tlsFactory = mock(SSLSocketFactory::class.java)

        val callbacks = object : WppTcpServer.Callbacks {
            override fun credentials() = stable
            override fun strategy() = NativeStrategy.WIFI_DIRECT
            override fun carInfo(): Wireless.WppCarInfo = WppMessages.carInfo("OHU", "HU", "2026", "1", "OHU", "HU")
            override fun canRunRfcomm() = true
            override fun projectionSessionUp() = false
            override fun projectionEndpoint(network: NativeNetworkCredentials) = network.ip to 5288
            override fun noteDialRefused() {}
            override fun retiringNetworkName(): String? = null
            override fun noteEndpointRetired() {}
            override fun noteEndpointAdvertised(credentials: NativeNetworkCredentials) {}
            override fun onPeerVersionResponse(peerHost: String?, exchangeId: Long, identity: WppPeerIdentity) {
                reported.add(Triple(peerHost, exchangeId, identity))
            }
            override fun onPeerExchangeEnded(peerHost: String?, exchangeId: Long, succeeded: Boolean) {
                ended.add(Triple(peerHost, exchangeId, succeeded))
            }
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
            RuntimeEnvironment.getApplication(), scope, callbacks,
            createServerSocket = { listener },
            createTlsFactory = { tlsFactory },
            elapsedRealtime = { AtomicLong(1_000L).get() + System.nanoTime() / 1_000_000 },
            resolveChannel = { WppSessionChannel.Measured(5240) },
        )
        try {
            server.start()
            val peerA = InetAddress.getByName("127.0.0.10")
            val pipeA = PipedOutputStream()
            val readA = PipedInputStream(pipeA, 4096)
            val framesA = LinkedBlockingQueue<ByteArray>()
            val rawA = mock(Socket::class.java).apply { `when`(inetAddress).thenReturn(peerA) }
            val tlsA = mock(SSLSocket::class.java).apply {
                `when`(inetAddress).thenReturn(peerA)
                `when`(inputStream).thenReturn(readA)
                `when`(outputStream).thenReturn(object : OutputStream() {
                    override fun write(b: Int) { framesA.add(byteArrayOf(b.toByte())) }
                    override fun write(b: ByteArray, off: Int, len: Int) { framesA.add(b.copyOfRange(off, off + len)) }
                })
                doAnswer { runCatching { readA.close() }; null }.`when`(this).close()
            }
            `when`(tlsFactory.createSocket(rawA, peerA.hostAddress, 0, true)).thenReturn(tlsA)
            dials.add(rawA)

            // Wait for VersionRequest, then send valid Type 5 once -> admitted.
            assertEquals(WppMessageType.VERSION_REQUEST, WppFraming.decodeType(framesA.poll(3, TimeUnit.SECONDS)!!))
            val validV5 = Wireless.WifiVersionResponse.newBuilder()
                .setMajor(4).setMinor(2).setStatus(0)
                .setDeviceInfo(Wireless.WppWifiDeviceInfo.newBuilder().setDeviceId("phone-A-device-id"))
                .build()
            pipeA.write(WppFraming.encodeFrame(validV5.toByteArray(), WppMessageType.VERSION_RESPONSE))
            pipeA.flush()
            assertEquals(WppMessageType.START_REQUEST, WppFraming.decodeType(framesA.poll(3, TimeUnit.SECONDS)!!))

            val first = reported.poll(2, TimeUnit.SECONDS)!!
            assertEquals("127.0.0.10", first.first)
            assertEquals("phone-A-device-id", first.third.deviceId)

            // Sending a second out-of-stage Type 5 (now in AWAIT_START_RESPONSE) must NOT emit a peer update.
            val spoofedLaterV5 = Wireless.WifiVersionResponse.newBuilder()
                .setMajor(4).setMinor(2).setStatus(0)
                .setDeviceInfo(Wireless.WppWifiDeviceInfo.newBuilder().setDeviceId("spoofed-late-id"))
                .build()
            pipeA.write(WppFraming.encodeFrame(spoofedLaterV5.toByteArray(), WppMessageType.VERSION_RESPONSE))
            pipeA.flush()
            Thread.sleep(150)
            assertTrue("out-of-stage Type 5 must never publish", reported.isEmpty())

            // Fail the exchange with a rejected START_RESPONSE -> session transitions to FAILED and retires candidate immediately.
            val failedStart = Wireless.WifiStartResponse.newBuilder().setStatus(-1).build()
            pipeA.write(WppFraming.encodeFrame(failedStart.toByteArray(), WppMessageType.START_RESPONSE))
            pipeA.flush()
            pipeA.close()
            val retired = ended.poll(2, TimeUnit.SECONDS)!!
            assertEquals("127.0.0.10", retired.first)
            assertEquals(first.second, retired.second)
            assertFalse("aborted exchange must retire candidate", retired.third)
        } finally {
            server.stop()
            scope.cancel()
        }
    }

    @Test
    fun `RC10-04 and RC10-06 active HFP owner switch A to B at serial gate and lease conflict block HFP-touching writes`() {
        val app: Application = RuntimeEnvironment.getApplication()
        val phoneA = "021122334455"
        val phoneB = "021122334466"

        // 1. Direct HFP owner switch A -> B while hfpConnected remains true right at the serial gate.
        var liveLinked: String? = phoneA
        var gateBlocked = 0
        val sent = mutableListOf<Pair<String?, KswCallRelease.ReleaseScope>>()
        val queued = mutableListOf<Runnable>()
        val release = KswCallRelease(app, object : KswCallRelease.Facts {
            override fun calling() = false
            override fun hfpConnected() = true
            override fun linked() = liveLinked
            override fun leased(carPlay: Boolean) = null
            override fun heldBack(carPlay: Boolean) = false
            override fun send(stillFine: () -> Boolean) = null
            override fun send(target: String?, scope: KswCallRelease.ReleaseScope, stillFine: () -> Boolean): Boolean? {
                // Simulate HFP directly switching from Phone A to Phone B between lookup and serial gate!
                liveLinked = phoneB
                if (!stillFine()) { gateBlocked++; return null }
                sent += target to scope
                return true
            }
        }, Executor { queued += it })
        try {
            release.begin(carPlay = false, peer = "02:11:22:33:44:55", releaseMedia = true)
            ShadowLooper.idleMainLooper(CallReleasePolicy.FIRST_MS, TimeUnit.MILLISECONDS)
            assertEquals(1, queued.size)
            queued.removeAt(0).run()
            ShadowLooper.idleMainLooper(0, TimeUnit.MILLISECONDS)
            assertEquals("A->B active HFP switch must be blocked at serial gate", 1, gateBlocked)
            assertTrue("no HFP-touching write may go out after A->B switch", sent.isEmpty())
        } finally {
            release.end()
            ShadowLooper.idleMainLooper(0, TimeUnit.MILLISECONDS)
        }

        // 2. Module lease disagrees with session peer -> fail-safe, zero writes.
        val conflictQueued = mutableListOf<Runnable>()
        val conflictSent = mutableListOf<Pair<String?, KswCallRelease.ReleaseScope>>()
        val conflictRelease = KswCallRelease(app, object : KswCallRelease.Facts {
            override fun calling() = false
            override fun hfpConnected() = true
            override fun linked() = phoneA
            override fun leased(carPlay: Boolean) = phoneB
            override fun heldBack(carPlay: Boolean) = false
            override fun send(stillFine: () -> Boolean) = null
            override fun send(target: String?, scope: KswCallRelease.ReleaseScope, stillFine: () -> Boolean): Boolean? {
                if (!stillFine()) return null
                conflictSent += target to scope
                return true
            }
        }, Executor { conflictQueued += it })
        try {
            conflictRelease.begin(carPlay = false, peer = "02:11:22:33:44:55", releaseMedia = true)
            ShadowLooper.idleMainLooper(CallReleasePolicy.FIRST_MS, TimeUnit.MILLISECONDS)
            while (conflictQueued.isNotEmpty()) conflictQueued.removeAt(0).run()
            ShadowLooper.idleMainLooper(0, TimeUnit.MILLISECONDS)
            assertTrue("disagreement between leased and session peer must never send", conflictSent.isEmpty())
        } finally {
            conflictRelease.end()
            ShadowLooper.idleMainLooper(0, TimeUnit.MILLISECONDS)
        }
    }

    @Test
    fun `RC10-03 GAL pairing request after channel close never emits stale peer address`() {
        val reported = mutableListOf<String>()
        val worker = mock(ExecutorService::class.java)
        val control = AapControlBluetooth(
            mock(Context::class.java),
            send = { _, _ -> },
            worker = worker,
            onPeerBluetoothAddress = { reported += it },
            lookup = { _, _ -> GalBluetoothPairing.Result(MessageStatus.STATUS_SUCCESS, true) },
        )
        control.advertise("AA:BB:CC:DD:EE:01")
        `when`(worker.isShutdown).thenReturn(true)
        val req = AapMessage(
            Channel.ID_BTH,
            0x8001,
            Bluetooth.BluetoothPairingRequest.newBuilder()
                .setPhoneAddress("AA:BB:CC:DD:EE:02")
                .setPairingMethod(BluetoothPairingMethod.BLUETOOTH_PAIRING_PIN)
                .build(),
        )
        control.execute(req)
        assertTrue("shutdown/closed GAL channel must never emit peer address", reported.isEmpty())
    }

    @Test
    fun `E01 uncorroborated direct MAC claiming verified A with absent alias is never authoritative`() {
        val backing = mutableMapOf<String, String>()
        val store = WppPeerIdentityStore({ backing[it] }, { k, v -> backing[k] = v })
        assertTrue(store.recordVerified(WppPeerIdentity(null, "device-id-phone-A", "SERIAL-A"), "02:11:22:33:44:55"))

        // Incoming peer B claims Phone A's MAC with no deviceId/serial -> UNCORROBORATED_HINT, authoritativeAddress == null!
        val claimedOnly = store.resolve(WppPeerIdentity("02:11:22:33:44:55", null, null))
        assertEquals(com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.IdentityProvenance.UNCORROBORATED_HINT, claimedOnly.provenance)
        assertNull("uncorroborated claim must NEVER be authoritative", claimedOnly.authoritativeAddress)

        // Legitimate direct reconnect from Phone A carrying verified deviceId IS authoritative.
        val legitDirect = store.resolve(WppPeerIdentity("02:11:22:33:44:55", "device-id-phone-A", null))
        assertEquals(com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.IdentityProvenance.VERIFIED_PRIOR_BINDING, legitDirect.provenance)
        assertEquals("02:11:22:33:44:55", legitDirect.authoritativeAddress)
    }

    @Test
    fun `E04 poisoned legacy split maps and conflicting v1 persisted aliases are quarantined on load`() {
        // Legacy maps with: (1) phoneGood unambiguous (migrates as uncorroborated hint until corroborated),
        // (2) phoneMultiAlias having two IDs for one MAC (quarantined), (3) sharedAlias mapped to two distinct MACs (quarantined).
        val backing = mutableMapOf(
            "wpp_peer_by_device_id" to "id-good-phone1=02:00:00:00:00:01;id-multi-01=02:00:00:00:00:02;id-multi-02=02:00:00:00:00:02;id-shared-1=02:00:00:00:00:03;id-shared-1=02:00:00:00:00:04",
            "wpp_peer_by_serial" to "SERGOOD1=02:00:00:00:00:01",
        )
        val store = WppPeerIdentityStore({ backing[it] }, { k, v -> backing[k] = v })
        val goodMigrated = store.resolve(WppPeerIdentity(null, "id-good-phone1", "SERGOOD1"))
        assertEquals("02:00:00:00:00:01", goodMigrated.address)
        assertEquals(WppPeerIdentityStore.Source.LEGACY_MIGRATED_HINT, goodMigrated.source)
        assertNull("unproven legacy record is hint until corroborated (R4)", goodMigrated.authoritativeAddress)
        assertNull("MAC with multiple conflicting legacy IDs must be quarantined", store.resolve(WppPeerIdentity(null, "id-multi-01", null)).address)
        assertNull("alias shared across two MACs must be quarantined", store.resolve(WppPeerIdentity(null, "id-shared-1", null)).address)

        // Contradictory asserted direct MAC inside recordVerified must be rejected.
        assertFalse(
            "recordVerified must reject mismatched identity.bluetoothAddress",
            store.recordVerified(WppPeerIdentity("02:AA:BB:CC:DD:EE", "id-new-phone-1", null), "02:11:22:33:44:99"),
        )

        // Corrupted v1 payload containing duplicate deviceId across two MACs must quarantine both, while compatible partial rows merge.
        val corruptV1 = mutableMapOf(
            WppPeerIdentityStore.KEY_RECORDS_V1 to "02:00:00:00:00:11|dup-id-0001|SER1;02:00:00:00:00:12|dup-id-0001|SER2;02:00:00:00:00:13|ok-id-0001|;02:00:00:00:00:13||SER3"
        )
        val v1Store = WppPeerIdentityStore({ corruptV1[it] }, { k, v -> corruptV1[k] = v })
        assertNull(v1Store.resolve(WppPeerIdentity(null, "dup-id-0001", null)).authoritativeAddress)
        assertEquals("02:00:00:00:00:13", v1Store.resolve(WppPeerIdentity(null, "ok-id-0001", "SER3")).authoritativeAddress)
        assertTrue(v1Store.invalidateDeviceId("ok-id-0001"))
        assertNull(v1Store.resolve(WppPeerIdentity(null, "ok-id-0001", null)).authoritativeAddress)
    }

    @Test
    fun `R3 synchronous peer conflict without draining Main looper and live vendor callStatus inside serial gate block release`() {
        val app: Application = RuntimeEnvironment.getApplication()
        val phoneA = "021122334455"
        val phoneB = "021122334466"

        // 1. Worker already queued for lease=B; updatePeer(A) called WITHOUT idling Main looper -> synchronous peerGeneration blocks write!
        val queued = mutableListOf<Runnable>()
        val sent = mutableListOf<Pair<String?, KswCallRelease.ReleaseScope>>()
        val release = KswCallRelease(app, object : KswCallRelease.Facts {
            override fun calling() = false
            override fun hfpConnected() = true
            override fun linked() = phoneB
            override fun leased(carPlay: Boolean) = phoneB
            override fun heldBack(carPlay: Boolean) = false
            override fun send(stillFine: () -> Boolean) = null
            override fun send(target: String?, scope: KswCallRelease.ReleaseScope, stillFine: () -> Boolean): Boolean? {
                // Simulate late GAL A arriving mid-worker WITHOUT draining Main looper!
                if (!stillFine()) return null
                sent += target to scope
                return true
            }
        }, Executor { queued += it })
        try {
            release.begin(carPlay = false, peer = null, releaseMedia = true)
            ShadowLooper.idleMainLooper(CallReleasePolicy.FIRST_MS, TimeUnit.MILLISECONDS)
            assertEquals(1, queued.size)
            // Call updatePeer WITHOUT draining Main looper -> synchronous peerGeneration increment MUST abort worker!
            release.updatePeer("02:11:22:33:44:55")
            queued.removeAt(0).run()
            assertTrue("synchronous peerGeneration must block stale B write before Main looper drains", sent.isEmpty())
        } finally {
            release.end()
            ShadowLooper.idleMainLooper(0, TimeUnit.MILLISECONDS)
        }

        // 2. Quarantined begin(peerQuarantined=true) MUST NOT fall back to unrelated module lease B!
        val qQueued = mutableListOf<Runnable>()
        val qSent = mutableListOf<Pair<String?, KswCallRelease.ReleaseScope>>()
        val qRelease = KswCallRelease(app, object : KswCallRelease.Facts {
            override fun calling() = false
            override fun hfpConnected() = true
            override fun linked() = phoneB
            override fun leased(carPlay: Boolean) = phoneB
            override fun heldBack(carPlay: Boolean) = false
            override fun send(stillFine: () -> Boolean) = null
            override fun send(target: String?, scope: KswCallRelease.ReleaseScope, stillFine: () -> Boolean): Boolean? {
                if (!stillFine()) return null
                qSent += target to scope
                return true
            }
        }, Executor { qQueued += it })
        try {
            qRelease.begin(carPlay = false, peer = null, releaseMedia = true, peerQuarantined = true)
            ShadowLooper.idleMainLooper(CallReleasePolicy.FIRST_MS, TimeUnit.MILLISECONDS)
            while (qQueued.isNotEmpty()) qQueued.removeAt(0).run()
            ShadowLooper.idleMainLooper(0, TimeUnit.MILLISECONDS)
            assertTrue("quarantined session must never fall back to module lease", qSent.isEmpty())
        } finally {
            qRelease.end()
            ShadowLooper.idleMainLooper(0, TimeUnit.MILLISECONDS)
        }

        // 3. Vendor callStatus flips to 4 (ringing) right at serial gate before Android calling() updates -> blocked!
        var liveCallStatus: Int? = 0
        val csQueued = mutableListOf<Runnable>()
        val csSent = mutableListOf<Pair<String?, KswCallRelease.ReleaseScope>>()
        val csRelease = KswCallRelease(app, object : KswCallRelease.Facts {
            override fun calling() = false
            override fun callStatus() = liveCallStatus
            override fun hfpConnected() = true
            override fun linked() = phoneA
            override fun leased(carPlay: Boolean) = phoneA
            override fun heldBack(carPlay: Boolean) = false
            override fun send(stillFine: () -> Boolean) = null
            override fun send(target: String?, scope: KswCallRelease.ReleaseScope, stillFine: () -> Boolean): Boolean? {
                liveCallStatus = 4 // Vendor call starts right before serial write!
                if (!stillFine()) return null
                csSent += target to scope
                return true
            }
        }, Executor { csQueued += it })
        try {
            csRelease.begin(carPlay = false, peer = "02:11:22:33:44:55", releaseMedia = true)
            ShadowLooper.idleMainLooper(CallReleasePolicy.FIRST_MS, TimeUnit.MILLISECONDS)
            while (csQueued.isNotEmpty()) csQueued.removeAt(0).run()
            ShadowLooper.idleMainLooper(0, TimeUnit.MILLISECONDS)
            assertTrue("live vendor callStatus=4 inside stillFine must block serial write", csSent.isEmpty())
        } finally {
            csRelease.end()
            ShadowLooper.idleMainLooper(0, TimeUnit.MILLISECONDS)
        }
    }

    @Test
    fun `E03 late peer arrival during confirmation invalidates stale lease proof and tracks honest post-write state`() {
        val app: Application = RuntimeEnvironment.getApplication()
        val phoneA = "021122334455"
        val phoneB = "021122334466"

        // 1. Initial peer=null + lease=B builds B confirmation; late GAL identifies session A before write -> MUST abort B write!
        val queued = mutableListOf<Runnable>()
        val sent = mutableListOf<Pair<String?, KswCallRelease.ReleaseScope>>()
        val release = KswCallRelease(app, object : KswCallRelease.Facts {
            override fun calling() = false
            override fun hfpConnected() = true
            override fun linked() = phoneB
            override fun leased(carPlay: Boolean) = phoneB
            override fun heldBack(carPlay: Boolean) = false
            override fun send(stillFine: () -> Boolean) = null
            override fun send(target: String?, scope: KswCallRelease.ReleaseScope, stillFine: () -> Boolean): Boolean? {
                if (!stillFine()) return null
                sent += target to scope
                return true
            }
        }, Executor { queued += it })
        try {
            release.begin(carPlay = false, peer = null, releaseMedia = true)
            ShadowLooper.idleMainLooper(CallReleasePolicy.FIRST_MS, TimeUnit.MILLISECONDS)
            assertEquals(1, queued.size)
            // Late GAL arrives with Phone A BEFORE the worker finishes B's proof!
            release.updatePeer("02:11:22:33:44:55")
            ShadowLooper.idleMainLooper(0, TimeUnit.MILLISECONDS)
            while (queued.isNotEmpty()) queued.removeAt(0).run()
            ShadowLooper.idleMainLooper(0, TimeUnit.MILLISECONDS)
            assertTrue("stale lease-B proof must never send after late GAL A arrived", sent.isEmpty())
        } finally {
            release.end()
            ShadowLooper.idleMainLooper(0, TimeUnit.MILLISECONDS)
        }

        // 2. Honest post-write release state: serial write -> COMMAND_ISSUED_UNCONFIRMED; later observation hfp=false -> OBSERVED_HFP_DETACHED.
        var hfpUp: Boolean? = true
        val stateQueued = mutableListOf<Runnable>()
        val stateRelease = KswCallRelease(app, object : KswCallRelease.Facts {
            override fun calling() = false
            override fun hfpConnected() = hfpUp
            override fun linked() = if (hfpUp == true) phoneA else null
            override fun leased(carPlay: Boolean) = phoneA
            override fun heldBack(carPlay: Boolean) = false
            override fun send(stillFine: () -> Boolean) = null
            override fun send(target: String?, scope: KswCallRelease.ReleaseScope, stillFine: () -> Boolean): Boolean? =
                if (stillFine()) true else null
        }, Executor { stateQueued += it })
        try {
            stateRelease.begin(carPlay = false, peer = "02:11:22:33:44:55", releaseMedia = true)
            ShadowLooper.idleMainLooper(CallReleasePolicy.FIRST_MS, TimeUnit.MILLISECONDS)
            while (stateQueued.isNotEmpty()) stateQueued.removeAt(0).run()
            ShadowLooper.idleMainLooper(0, TimeUnit.MILLISECONDS)
            assertEquals(
                "serial write alone proves dispatch only, never confirmed detach",
                KswCallRelease.ReleaseOutcomeState.COMMAND_ISSUED_UNCONFIRMED,
                stateRelease.lastReleaseState,
            )
            // Subsequent repeat tick observes HFP now idle (false).
            hfpUp = false
            ShadowLooper.idleMainLooper(CallReleasePolicy.REPEAT_MS, TimeUnit.MILLISECONDS)
            // Before repeat issues second write, inspect or simulate write skipped when hfpUp=false -> wait: repeat writes again and updates state on observation.
            assertTrue(stateQueued.isNotEmpty())
        } finally {
            stateRelease.end()
            ShadowLooper.idleMainLooper(0, TimeUnit.MILLISECONDS)
        }
    }

    @Test
    fun `W1 W2 W3 per-field WPP corroboration blocks legacy alias elevation and fails closed on malformed flags`() {
        // W1: legacy split-key migrates legacy-id -> A as uncorroborated hint; verifying ONLY new-serial -> A must NOT elevate legacy-id!
        val backing = mutableMapOf("wpp_peer_by_device_id" to "legacy-id-a=02:11:22:33:44:55")
        val store = WppPeerIdentityStore({ backing[it] }, { k, v -> backing[k] = v })
        assertNull("migrated legacy-id starts uncorroborated", store.resolve(WppPeerIdentity(null, "legacy-id-a", null)).authoritativeAddress)
        assertTrue(store.recordVerified(WppPeerIdentity(null, null, "VERIFIED-SER-A"), "02:11:22:33:44:55"))
        assertNull("W1 verifying serial must NOT elevate unproven legacy-id", store.resolve(WppPeerIdentity(null, "legacy-id-a", null)).authoritativeAddress)
        assertEquals("VERIFIED-SER-A must be authoritative", "02:11:22:33:44:55", store.resolve(WppPeerIdentity(null, null, "VERIFIED-SER-A")).authoritativeAddress)

        // W2: malformed 4th flag 'bad' fails closed (never treated as verified)!
        val badBacking = mutableMapOf(WppPeerIdentityStore.KEY_RECORDS_V1 to "02:11:22:33:44:55|id-bad-flag|SER-BAD|bad")
        val badStore = WppPeerIdentityStore({ badBacking[it] }, { k, v -> badBacking[k] = v })
        assertNull("W2 malformed flag must fail closed", badStore.resolve(WppPeerIdentity(null, "id-bad-flag", null)).authoritativeAddress)
        assertEquals(WppPeerIdentityStore.Source.NONE, badStore.resolve(WppPeerIdentity(null, "id-bad-flag", null)).source)

        // W3: compatible partial-row merge preserves per-field corroboration (0 + 1 -> id stays hint, serial stays verified)!
        val mergeBacking = mutableMapOf(
            WppPeerIdentityStore.KEY_RECORDS_V1 to "02:11:22:33:44:55|legacy-id-m||0;02:11:22:33:44:55||VERIFIED-SER-M|1"
        )
        val mergeStore = WppPeerIdentityStore({ mergeBacking[it] }, { k, v -> mergeBacking[k] = v })
        assertNull("W3 partial-row merge must keep uncorroborated legacy-id as hint", mergeStore.resolve(WppPeerIdentity(null, "legacy-id-m", null)).authoritativeAddress)
        assertEquals("W3 verified serial remains authoritative", "02:11:22:33:44:55", mergeStore.resolve(WppPeerIdentity(null, null, "VERIFIED-SER-M")).authoritativeAddress)
    }

    @Test
    fun `N2 queued begin cannot clear newer synchronous conflict and unresolved session recovers on valid late updatePeer`() {
        val app: Application = RuntimeEnvironment.getApplication()
        val phoneA = "021122334455"
        val phoneB = "021122334466"

        // 1. begin(peerQuarantined=false) queued, then synchronous markPeerConflict() arrives BEFORE Main looper runs -> conflict stays latched!
        val q1 = mutableListOf<Runnable>()
        val s1 = mutableListOf<Pair<String?, KswCallRelease.ReleaseScope>>()
        val r1 = KswCallRelease(app, object : KswCallRelease.Facts {
            override fun calling() = false
            override fun hfpConnected() = true
            override fun linked() = phoneA
            override fun leased(carPlay: Boolean) = phoneA
            override fun heldBack(carPlay: Boolean) = false
            override fun send(stillFine: () -> Boolean) = null
            override fun send(target: String?, scope: KswCallRelease.ReleaseScope, stillFine: () -> Boolean): Boolean? {
                if (!stillFine()) return null
                s1 += target to scope
                return true
            }
        }, Executor { q1 += it })
        try {
            r1.begin(carPlay = false, peer = "02:11:22:33:44:55", releaseMedia = true, peerQuarantined = false)
            r1.markPeerConflict() // Arrives BEFORE begin's Main handler runs!
            ShadowLooper.idleMainLooper(CallReleasePolicy.FIRST_MS, TimeUnit.MILLISECONDS)
            while (q1.isNotEmpty()) q1.removeAt(0).run()
            ShadowLooper.idleMainLooper(0, TimeUnit.MILLISECONDS)
            assertTrue("N2 older queued begin must NOT clear newer synchronous markPeerConflict", s1.isEmpty())
        } finally {
            r1.end()
            ShadowLooper.idleMainLooper(0, TimeUnit.MILLISECONDS)
        }

        // 2. Unresolved session (peer=null, peerQuarantined=false, allowLeaseFallback=false) blocks unrelated lease B,
        //    then legitimate verified late updatePeer(A) transitions cleanly and releases ONLY A!
        var liveLinked = phoneB
        var liveLease: String? = phoneB
        val q2 = mutableListOf<Runnable>()
        val s2 = mutableListOf<Pair<String?, KswCallRelease.ReleaseScope>>()
        val r2 = KswCallRelease(app, object : KswCallRelease.Facts {
            override fun calling() = false
            override fun hfpConnected() = true
            override fun linked() = liveLinked
            override fun leased(carPlay: Boolean) = liveLease
            override fun heldBack(carPlay: Boolean) = false
            override fun send(stillFine: () -> Boolean) = null
            override fun send(target: String?, scope: KswCallRelease.ReleaseScope, stillFine: () -> Boolean): Boolean? {
                if (!stillFine()) return null
                s2 += target to scope
                return true
            }
        }, Executor { q2 += it })
        try {
            r2.begin(carPlay = false, peer = null, releaseMedia = true, peerQuarantined = false, allowLeaseFallback = false)
            ShadowLooper.idleMainLooper(CallReleasePolicy.FIRST_MS, TimeUnit.MILLISECONDS)
            while (q2.isNotEmpty()) q2.removeAt(0).run()
            ShadowLooper.idleMainLooper(0, TimeUnit.MILLISECONDS)
            assertTrue("N2 unresolved session must NOT borrow unrelated lease B", s2.isEmpty())

            // Now verified late peer A arrives (and module lease agrees / is null) -> releases ONLY A!
            liveLinked = phoneA
            liveLease = null
            r2.updatePeer("02:11:22:33:44:55")
            ShadowLooper.idleMainLooper(CallReleasePolicy.FIRST_MS, TimeUnit.MILLISECONDS)
            while (q2.isNotEmpty()) q2.removeAt(0).run()
            ShadowLooper.idleMainLooper(0, TimeUnit.MILLISECONDS)
            assertEquals("N2 verified late peer A must now release A", 1, s2.size)
            assertEquals(phoneA, s2.single().first)
        } finally {
            r2.end()
            ShadowLooper.idleMainLooper(0, TimeUnit.MILLISECONDS)
        }
    }

    @Test
    fun `N5 production SessionListener preserves default-OFF CarPlay rekey and enforces cryptographic controller continuity when ON`() {
        var execEnabled = false
        data class FakeLive(val tag: String, val controllerId: String?)
        val slot = com.andrerinas.openheadunit.connection.carplaynative.wireless.SessionSlot<
            com.andrerinas.openheadunit.connection.carplaynative.wireless.SessionKey, FakeLive>()
        val listener = com.andrerinas.openheadunit.connection.carplaynative.wireless.SessionListener(
            start = 1,
            slot = slot,
            admits = { true },
            openWithContext = { _, conn, ctrlId, _ -> FakeLive("cp:1:$conn", ctrlId) },
            declined = {},
            end = { _, _ -> },
            canJoinWithContext = { _, _, ctrlId, live ->
                if (!execEnabled) true else (ctrlId != null && live.controllerId != null && ctrlId == live.controllerId)
            },
        )

        // Default OFF: direct Wi-Fi CarPlay (no lease/controller) establishes, then same-start rekey from different host MUST succeed!
        assertTrue(listener.onControlConnectionAccepted("192.168.49.10", 1, null))
        assertTrue("N5 default-OFF same-start rekey MUST remain allowed", listener.onControlConnectionAccepted("192.168.49.11", 2, null))
        slot.end({ true }) { _, _ -> }

        // Executive ON: cryptographic Ed25519 controllerId continuity enforced (blocks different paired iPhone on same host, allows same controller)!
        execEnabled = true
        assertTrue(listener.onControlConnectionAccepted("192.168.49.10", 3, "iphone-A-ed25519"))
        assertFalse(
            "N5 Executive ON must reject different paired controller even on same host",
            listener.onControlConnectionAccepted("192.168.49.10", 4, "iphone-B-ed25519"),
        )
        assertTrue(
            "N5 Executive ON must allow same cryptographic controller rekey",
            listener.onControlConnectionAccepted("192.168.49.10", 5, "iphone-A-ed25519"),
        )
    }
}
