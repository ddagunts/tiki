package com.tkey.ble

import org.junit.Assert.assertEquals
import org.junit.Test

class CarScannerTest {

    @Test
    fun iBeaconPrefixIsTypeLengthThenTeslaUuidBigEndian() {
        val hex = CarScanner.teslaIBeaconPrefix().joinToString("") { "%02x".format(it) }
        assertEquals("0215" + "74278bdab64445208f0c720eaf059935", hex)
    }
}
