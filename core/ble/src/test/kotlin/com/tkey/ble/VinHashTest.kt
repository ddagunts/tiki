package com.tkey.ble

import org.junit.Assert.assertEquals
import org.junit.Test

class VinHashTest {

    // Expected values: "S" + hex(SHA1(VIN)[:8]) + "C", computed independently with Python's hashlib.
    @Test
    fun localNameMatchesReferenceFormat() {
        assertEquals("Sade9a822faa374f8C", VinHash.localName("5YJ30123456789ABC"))
        assertEquals("S3acc31774a738ea0C", VinHash.localName("5YJ3E1EA7KF000001"))
    }

    @Test
    fun localNameNormalizesCaseAndWhitespace() {
        assertEquals(VinHash.localName("5YJ30123456789ABC"), VinHash.localName("  5yj30123456789abc "))
    }
}
