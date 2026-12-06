package com.spectrafilm.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CameraLookTagTest {
    @Test fun roundTrips() = assertEquals("portra_400", CameraLookTag.parse(CameraLookTag.describe("portra_400")))

    @Test fun ignoresOtherDescriptions() {
        assertNull(CameraLookTag.parse("OLYMPUS DIGITAL CAMERA"))
        assertNull(CameraLookTag.parse(null))
        assertNull(CameraLookTag.parse("Spektrafilm look: "))
    }
}
