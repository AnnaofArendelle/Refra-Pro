/*
 * SPDX-FileCopyrightText: 2027 Refra Pro contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package dev.refrapro.api

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File

/** A new decision is required for every stage; a previous permit never opens a stream. */
data class ProUploadRequest(val mediaId: Long, val uri: String, val configId: Long)

data class ProUploadDenial(
    val configId: Long,
    val mediaId: Long,
    val stage: String,
    val reason: String,
    val createdAtMillis: Long,
) {
    fun label(chinese: Boolean): String {
        if (!chinese) return "#$mediaId · $stage: $reason"
        val step = when (stage) {
            "queue" -> "入队"
            "execute" -> "执行"
            "copy" -> "复制到相册"
            "open" -> "开流"
            "put" -> "发送前复核"
            else -> "远端校验"
        }
        val why = when (reason) {
            "Gate unavailable" -> "门禁未就绪"
            "Media changed during verification" -> "校验期间文件发生变化"
            "Publication incomplete" -> "副本尚未发布完成"
            "Not compressed by Refra Pro" -> "超过阈值且未手动压缩"
            "Media identity mismatch" -> "文件身份不匹配"
            "Fingerprint mismatch (size)" -> "大小与记录不符"
            "Fingerprint mismatch (content)" -> "内容与记录不符"
            else -> "无法验证媒体或读取设置"
        }
        return "#$mediaId · $step：$why"
    }
}

class ProUploadBlocked(reason: String) : IllegalStateException(reason)

sealed interface ProGateDecision {
    data object Disabled : ProGateDecision
    data class Verified(val sha1: String) : ProGateDecision
    data class Deny(val reason: String) : ProGateDecision
}

interface ProUploadGate {
    val denials: StateFlow<List<ProUploadDenial>>
    suspend fun inspect(
        request: ProUploadRequest,
        stage: String,
        destination: File? = null,
        snapshot: File? = null,
        expectedSha1: String? = null,
    ): ProGateDecision
}

/** WebDAV hooks are fail-closed even if initialization fails before the settings store opens. */
object ProAndroidGate {
    @Volatile var gate: ProUploadGate? = null
    private val unavailable = MutableStateFlow<List<ProUploadDenial>>(emptyList())
    val denials: StateFlow<List<ProUploadDenial>> get() = gate?.denials ?: unavailable

    private suspend fun decide(
        request: ProUploadRequest, stage: String, destination: File? = null,
        snapshot: File? = null, expectedSha1: String? = null,
    ): ProGateDecision {
        try {
            gate?.let { return it.inspect(request, stage, destination, snapshot, expectedSha1) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Never substitute an unrestricted stream after an implementation failure.
        }
        val reason = "Gate unavailable"
        unavailable.value = listOf(ProUploadDenial(request.configId, request.mediaId, stage, reason, System.currentTimeMillis()))
        return ProGateDecision.Deny(reason)
    }

    suspend fun check(
        provider: String, request: ProUploadRequest, stage: String, expectedSha1: String? = null,
    ): Boolean = when (provider) {
        "WEBDAV", "NEXTCLOUD", "OWNCLOUD" -> decide(request, stage, expectedSha1 = expectedSha1) !is ProGateDecision.Deny
        else -> true
    }

    /** The provider owns and unlinks its unique private file in finally, including on cancellation. */
    suspend fun stage(context: Context, request: ProUploadRequest, destination: File) {
        when (val result = decide(request, "open", destination = destination)) {
            ProGateDecision.Disabled -> context.contentResolver.openInputStream(Uri.parse(request.uri))?.use { input ->
                destination.outputStream().use { input.copyTo(it) }
            } ?: error("Cannot open media file")
            is ProGateDecision.Deny -> throw ProUploadBlocked(result.reason)
            is ProGateDecision.Verified -> Unit
        }
    }

    /** Re-read policy after remote directory preparation, including off → on transitions. */
    suspend fun beforePut(request: ProUploadRequest, snapshot: File, expectedSha1: String? = null): String? =
        when (val result = decide(request, "put", snapshot = snapshot, expectedSha1 = expectedSha1)) {
            is ProGateDecision.Deny -> throw ProUploadBlocked(result.reason)
            is ProGateDecision.Verified -> result.sha1
            ProGateDecision.Disabled -> null
        }
}
