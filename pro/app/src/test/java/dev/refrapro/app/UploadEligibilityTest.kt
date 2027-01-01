/* SPDX-License-Identifier: Apache-2.0 */
package dev.refrapro.app

import dev.refrapro.api.ProAndroidGate
import dev.refrapro.api.ProGateDecision
import dev.refrapro.api.ProUploadBlocked
import dev.refrapro.api.ProUploadDenial
import dev.refrapro.api.ProUploadGate
import dev.refrapro.api.ProUploadRequest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UploadEligibilityTest {
    private val original = UploadRow(4, "content://media/external_primary/images/media/4", "image/jpeg", 1024, 1000)
    private val digest = "ab".repeat(32)
    private val artifact = UploadFingerprint(original, digest)

    private fun decision(
        row: UploadRow = original, after: UploadRow = row, limit: Long = 16,
        measured: Long = row.size, hash: String = digest, proof: UploadFingerprint? = artifact,
        publishing: Boolean = false,
    ) = uploadBlock(row, after, limit, measured, hash, proof, publishing)

    @Test fun thresholdIsInclusiveButNeverAuthorizesEmptyOrUnknownSizes() {
        assertNull(decision(limit = original.size, proof = null))
        assertEquals(UploadBlock.ORIGINAL, decision(limit = original.size - 1, proof = null))
        assertEquals(UploadBlock.UNREADABLE, decision(original.copy(size = 0)))
        assertEquals(UploadBlock.UNREADABLE, decision(original.copy(size = -1)))
        assertEquals(UploadBlock.UNREADABLE, decision(limit = -1))
    }

    @Test fun compressedArtifactRequiresMatchingBytesEvenWithinOneTimestampTick() {
        assertNull(decision())
        assertEquals(UploadBlock.CONTENT, decision(hash = "cd".repeat(32)))
        assertEquals(UploadBlock.SIZE, decision(original.copy(size = 1025)))
        assertEquals(UploadBlock.UNREADABLE, decision(hash = ""))
        assertNull(decision(original.copy(mtime = 5000))) // time changed but SHA-256 reverified
    }

    @Test fun matchingIdOrDigestOnAnotherVolumeDoesNotTransferEligibility() {
        assertEquals(UploadBlock.IDENTITY, decision(original.copy(uri = "content://media/other/images/media/4")))
        assertEquals(UploadBlock.IDENTITY, decision(original.copy(id = 5)))
        assertEquals(UploadBlock.IDENTITY, decision(original.copy(mime = "video/mp4")))
    }

    @Test fun interruptedReadsAndUnfinishedPublicationFailEvenBelowThreshold() {
        assertEquals(UploadBlock.UNSTABLE, decision(limit = 4096, measured = 12))
        assertEquals(UploadBlock.UNSTABLE, decision(limit = 4096, after = original.copy(mtime = 2000)))
        assertEquals(UploadBlock.UNSTABLE, decision(after = original.copy(size = 17)))
        assertEquals(UploadBlock.PUBLISHING, decision(limit = 4096, publishing = true))
    }

    @Test fun missingOrBrokenGateFailsClosedAndEveryStageChecksAgain() = runBlocking {
        val saved = ProAndroidGate.gate
        val request = ProUploadRequest(4, original.uri, 1)
        try {
            ProAndroidGate.gate = null
            for (provider in listOf("NEXTCLOUD", "OWNCLOUD", "WEBDAV")) {
                assertEquals(false, ProAndroidGate.check(provider, request, "queue"))
            }
            assertEquals(true, ProAndroidGate.check("SMB", request, "queue"))
            val calls = mutableListOf<String>()
            ProAndroidGate.gate = object : ProUploadGate {
                override val denials = MutableStateFlow(emptyList<ProUploadDenial>())
                override suspend fun inspect(
                    request: ProUploadRequest, stage: String, destination: File?, snapshot: File?, expectedSha1: String?,
                ): ProGateDecision {
                    calls += "$stage:${request.configId}"
                    return when (stage) {
                        "queue" -> ProGateDecision.Disabled
                        "execute" -> error("unreadable policy")
                        else -> ProGateDecision.Deny("edited")
                    }
                }
            }
            assertEquals(true, ProAndroidGate.check("WEBDAV", request, "queue"))
            assertEquals(false, ProAndroidGate.check("WEBDAV", request.copy(configId = 2), "execute"))
            try {
                ProAndroidGate.beforePut(request, File("unused"))
                throw AssertionError("unexpected PUT permit")
            } catch (_: ProUploadBlocked) { /* expected */ }
            assertEquals(listOf("queue:1", "execute:2", "put:1"), calls)
        } finally {
            ProAndroidGate.gate = saved
        }
    }

    @Test fun retryMustUseFreshThresholdAndProofNotPreviousDecision() {
        assertNull(decision(limit = 4096, proof = null))
        assertEquals(UploadBlock.ORIGINAL, decision(limit = 256, proof = null))
        assertNull(decision(limit = 256))
        assertEquals(UploadBlock.CONTENT, decision(hash = "01".repeat(32)))
    }
}
