/* SPDX-License-Identifier: Apache-2.0 */
package dev.refrapro.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KeepPolicyTest {
    @Test fun noGainIsNotProofOfCompression() {
        assertEquals("FAILED", KeepPolicy.skipped(0, 100, true))
        assertEquals("FAILED", KeepPolicy.skipped(80, 100, false))
        assertEquals("ALREADY_SMALL", KeepPolicy.skipped(100, 100, true))
        assertEquals("NO_GAIN", KeepPolicy.skipped(101, 100, true))
        assertFalse("SAVING" in KeepPolicy.terminal)
        assertTrue("NO_GAIN" in KeepPolicy.terminal)
    }

    @Test fun crashRecoveryNeverDuplicatesOrAdoptsChangedBytes() {
        val uri = "content://media/external_primary/images/media/10"
        assertEquals(KeepPolicy.Recovery.INSERT, KeepPolicy.recovery(null, null, false, false, false))
        assertEquals(KeepPolicy.Recovery.COMPLETE_PENDING, KeepPolicy.recovery(null, uri, true, true, true))
        assertEquals(KeepPolicy.Recovery.ADOPT_VERIFIED, KeepPolicy.recovery(uri, uri, true, false, true))
        assertEquals(KeepPolicy.Recovery.ABORT, KeepPolicy.recovery(uri, null, false, false, false))
        assertEquals(KeepPolicy.Recovery.ABORT, KeepPolicy.recovery(uri, uri + "1", true, false, true))
        assertEquals(KeepPolicy.Recovery.ABORT, KeepPolicy.recovery(null, uri, false, true, true))
        assertEquals(KeepPolicy.Recovery.ABORT, KeepPolicy.recovery(uri, uri, true, false, false))
        assertEquals(KeepPolicy.Recovery.ABORT, KeepPolicy.recovery(uri, uri, true, true, false))
    }

    @Test fun exactContentRequiredBeforePublishing() {
        val p = Publication("out.jpg", "image/jpeg", 100, "digest", null, "source")
        assertTrue(p.matches("digest" to 100L))
        assertFalse(p.matches("digest" to 99L))
        assertFalse(p.matches("other" to 100L))
        assertFalse(p.copy(size = 0).matches("digest" to 0L))
    }

    @Test fun imageOrientationIsEitherRetainedOrBaked() {
        assertTrue(KeepPolicy.imageGeometry(300, 400, 6, 6, true, 400, 300))
        assertFalse(KeepPolicy.imageGeometry(300, 400, 8, 6, true, 400, 300))
        assertTrue(KeepPolicy.imageGeometry(400, 300, 1, 6, false, 400, 300))
        assertFalse(KeepPolicy.imageGeometry(300, 400, 1, 6, false, 400, 300))
    }

    @Test fun rejectTruncatedAndRotatedVideo() {
        assertTrue(KeepPolicy.videoGeometry(1080, 1920, 720, 1280, 60000, 59999))
        assertFalse(KeepPolicy.videoGeometry(1080, 1920, 1280, 720, 60000, 59999))
        assertFalse(KeepPolicy.videoGeometry(1080, 1920, 720, 1280, 60000, 43000))
        assertFalse(KeepPolicy.videoGeometry(0, 0, 0, 0, 0, 0))
    }

    @Test fun privateCleanupRejectsForeignPaths() {
        val root = File("refrapro-share").absoluteFile
        val name = "d172f02f-0154-4520-8337-2d9b94d68f41.jpg"
        assertTrue(KeepPolicy.privateShare(root, File(root, name)))
        assertFalse(KeepPolicy.privateShare(root, File(root, "../$name")))
        assertFalse(KeepPolicy.privateShare(root, File(root, "photo.jpg")))
        assertFalse(KeepPolicy.privateShare(root, File(root.parentFile, name)))
    }
}
