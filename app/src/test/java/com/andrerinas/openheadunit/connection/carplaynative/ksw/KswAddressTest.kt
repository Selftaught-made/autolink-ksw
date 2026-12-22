// SPDX-License-Identifier: AGPL-3.0-or-later
package com.andrerinas.openheadunit.connection.carplaynative.ksw

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 0.26: the car's Bluetooth address that CarPlay announces. Made-up addresses only: the real ones are never committed.
 * On the AVIN `persist.sys.zj.bt` holds the unit's own address, colon-separated, and `persist.zj.BTmac` the last iPhone's,
 * bare; through 0.25 the second was announced as the car's.
 */
class KswAddressTest {
    private val unit = "02:11:22:33:44:55"
    private val iphone = "021122334466"

    @Test
    fun `the unit's own property is the address, in the form the unit writes it`() {
        assertEquals(unit, KswCarPlay.moduleAddressOf(unit, phone = "02:11:22:33:44:66"))
        assertEquals("the property read from 0.26 on", "persist.sys.zj.bt", KswCarPlay.MODULE_ADDRESS_PROPERTY)
    }

    @Test
    fun `never the phone's address, and nothing when the unit's own is missing`() {
        assertNull(KswCarPlay.moduleAddressOf("02:11:22:33:44:66", phone = "02:11:22:33:44:66"))
        assertNull(KswCarPlay.moduleAddressOf("", phone = null))
        assertNull(KswCarPlay.moduleAddressOf(null, phone = null))
        assertNull("a bare property is accepted, but this one is the iPhone's", KswCarPlay.moduleAddressOf(iphone, phone = "02:11:22:33:44:66"))
    }
}
