/*
 * SPDX-FileCopyrightText: 2027 Refra Pro contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package dev.refrapro.api

import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onVisibilityChanged
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Tiny, dependency-free surface that upstream common UI can read. The Android Pro
 * implementation writes these flows; desktop/wasm and builds without Pro keep the
 * defaults, so upstream behaviour is unchanged.
 */
object ProBridge {
    data class BadgeRequest(val mediaId: Long, val uri: String, val fingerprint: String)

    fun interface BadgeSource {
        fun observe(request: BadgeRequest): Flow<Boolean>
    }

    /** Lazy grids may compose and retain offscreen cells. Do not query during prefetch. */
    class BadgeVisibility {
        private val visible = mutableStateOf(false)
        val isVisible get() = visible.value
        val modifier = Modifier.onVisibilityChanged(minFractionVisible = 0.01f) { visible.value = it }
    }

    val LocalBadges = compositionLocalOf<BadgeSource?> { null }
    val LocalLanguage = compositionLocalOf { "" }

    /** Master switch. False by default and whenever the user disables Refra Pro. */
    val enabled: StateFlow<Boolean> get() = _enabled
    private val _enabled = MutableStateFlow(false)

    /** Timeline badge switch; only meaningful while [enabled] is true. */
    val badgeEnabled: StateFlow<Boolean> get() = _badgeEnabled
    private val _badgeEnabled = MutableStateFlow(false)

    /** Stable provider only. Badge results never pass through the root composition. */
    val badges: StateFlow<BadgeSource?> get() = _badges
    private val _badges = MutableStateFlow<BadgeSource?>(null)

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
        badgeSource: BadgeSource?,
        languageTag: String,
    ) {
        _enabled.value = enabled
        _badgeEnabled.value = badgeEnabled
        _badges.value = badgeSource.takeIf { enabled && badgeEnabled }
        _languageTag.value = languageTag
    }

    /** Test seam for upstream host tests and the default non-Android targets. */
    fun clearRuntime() {
        _enabled.value = false
        _badgeEnabled.value = false
        _badges.value = null
        _languageTag.value = ""
        settingsOpener = null
    }
}
