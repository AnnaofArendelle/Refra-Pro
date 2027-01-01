/*
 * SPDX-FileCopyrightText: 2027 Refra Pro contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package dev.refrapro.api

import androidx.compose.runtime.compositionLocalOf
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Tiny, dependency-free surface that upstream common UI can read. The Android Pro
 * implementation writes these flows; desktop/wasm and builds without Pro keep the
 * defaults, so upstream behaviour is unchanged.
 */
object ProBridge {
    val LocalUploadable = compositionLocalOf { emptySet<Long>() }
    val LocalLanguage = compositionLocalOf { "" }

    /** Master switch. False by default and whenever the user disables Refra Pro. */
    val enabled: StateFlow<Boolean> get() = _enabled
    private val _enabled = MutableStateFlow(false)

    /** Timeline badge switch; only meaningful while [enabled] is true. */
    val badgeEnabled: StateFlow<Boolean> get() = _badgeEnabled
    private val _badgeEnabled = MutableStateFlow(false)

    /** MediaStore ids whose current content is allowed to be uploaded. */
    val uploadableIds: StateFlow<Set<Long>> get() = _uploadableIds
    private val _uploadableIds = MutableStateFlow<Set<Long>>(emptySet())

    /** Selected app language tag, or empty for the platform default. */
    val languageTag: StateFlow<String> get() = _languageTag
    private val _languageTag = MutableStateFlow("")

    /** Installed by the Android app. A no-op on other targets and when Pro is unavailable. */
    var settingsOpener: (() -> Unit)? = null

    fun openSettings() {
        settingsOpener?.invoke()
    }

    /** Called only by the Android Pro implementation. */
    fun publishRuntime(
        enabled: Boolean,
        badgeEnabled: Boolean,
        uploadableIds: Set<Long>,
        languageTag: String,
    ) {
        _enabled.value = enabled
        _badgeEnabled.value = badgeEnabled
        _uploadableIds.value = uploadableIds
        _languageTag.value = languageTag
    }

    /** Test seam for upstream host tests and the default non-Android targets. */
    fun clearRuntime() {
        _enabled.value = false
        _badgeEnabled.value = false
        _uploadableIds.value = emptySet()
        _languageTag.value = ""
        settingsOpener = null
    }
}
