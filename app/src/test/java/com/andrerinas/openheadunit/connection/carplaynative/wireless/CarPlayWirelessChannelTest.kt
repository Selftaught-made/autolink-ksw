package com.andrerinas.openheadunit.connection.carplaynative.wireless

import org.junit.Assert.assertEquals
import org.junit.Test

class CarPlayWirelessChannelTest {

    @Test
    fun `below API 21 the frequency is never read and the channel is 0`() {
        assertEquals(0, CarPlayWirelessManager.channelOf(20) { throw NoSuchMethodError("WifiInfo.getFrequency") })
        assertEquals(0, CarPlayWirelessManager.channelOf(16) { throw NoSuchMethodError("WifiInfo.getFrequency") })
    }

    @Test
    fun `from API 21 the frequency gives the channel, and an unknown one stays 36 as before`() {
        assertEquals(6, CarPlayWirelessManager.channelOf(21) { 2437 })
        assertEquals(149, CarPlayWirelessManager.channelOf(35) { 5745 })
        assertEquals(36, CarPlayWirelessManager.channelOf(35) { null })
    }

    @Test
    fun `the iPhone is told the channel the WiFi Direct group is on, and 36 where Android does not say`() {
        assertEquals(48, CarPlayWirelessManager.p2pChannelOf(5240))
        assertEquals(36, CarPlayWirelessManager.p2pChannelOf(0))
    }

    @Test
    fun `the group is left to Android Auto while it makes one, for a limited time`() {
        assertEquals(true, CarPlayWirelessManager.leavesGroupToAndroidAuto(hosts = true, waitedMs = 0, maxWaitMs = 8_000))
        assertEquals(false, CarPlayWirelessManager.leavesGroupToAndroidAuto(hosts = true, waitedMs = 8_000, maxWaitMs = 8_000))
        assertEquals(false, CarPlayWirelessManager.leavesGroupToAndroidAuto(hosts = false, waitedMs = 0, maxWaitMs = 8_000))
    }

    @Test
    fun `over the KSW module only the unit's own group with its password is offered, elsewhere all as before`() {
        assertEquals(true, CarPlayWirelessManager.mayOffer(groupOnly = true, onGroup = true, passphrase = "x"))
        assertEquals(false, CarPlayWirelessManager.mayOffer(groupOnly = true, onGroup = true, passphrase = null))
        assertEquals(false, CarPlayWirelessManager.mayOffer(groupOnly = true, onGroup = false, passphrase = "x"))
        assertEquals(true, CarPlayWirelessManager.mayOffer(groupOnly = false, onGroup = false, passphrase = null))
    }
}
