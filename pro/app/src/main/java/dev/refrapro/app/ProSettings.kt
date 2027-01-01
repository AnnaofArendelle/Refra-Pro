/*
 * SPDX-FileCopyrightText: 2027 Refra Pro contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package dev.refrapro.app

import android.content.Context
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking

data class ProSettings(
    val enabled: Boolean = false,
    val compressionEnabled: Boolean = false,
    val gateEnabled: Boolean = false,
    val badgeEnabled: Boolean = false,
    val overwriteEnabled: Boolean = false,
    val defaultOverwrite: Boolean = false,
    val imageThresholdBytes: Long = 2L * 1024 * 1024,
    val videoThresholdBytes: Long = 20L * 1024 * 1024,
    val imagePreset: String = "SMART",
    val imageFormat: String = "ORIGINAL",
    val preserveMetadata: Boolean = true,
    val videoPreset: String = "BALANCED",
    val languageTag: String = "",
    /** Exact MediaStore RELATIVE_PATH values; empty means unrestricted. Never limits the gate. */
    val enabledAlbums: Set<String> = emptySet(),
) {
    val anyCompressionEntry: Boolean get() = enabled && compressionEnabled
    val gateActive: Boolean get() = enabled && gateEnabled
    val badgeActive: Boolean get() = enabled && badgeEnabled
}

private val Context.proPreferences by preferencesDataStore(name = "refra_pro")

/**
 * One process-wide DataStore. Keep the synchronous worker API: only the first read and writes
 * wait for disk; a completed write is visible to the next gate check. Never turn read errors
 * into a default (disabled) policy. No URI grants, staged paths or secrets belong here.
 */
class ProSettingsStore(context: Context) {
    private val store = context.applicationContext.proPreferences

    fun load(): ProSettings = synchronized(store) {
        snapshot ?: runBlocking(Dispatchers.IO) { decode(store.data.first()) }.also { snapshot = it }
    }

    fun save(value: ProSettings) { update { value } }

    fun update(transform: (ProSettings) -> ProSettings): ProSettings = synchronized(store) {
        val next = transform(load())
        require(!next.enabled || next.languageTag in setOf("en", "zh-CN"))
        require(next.imageThresholdBytes >= 0 && next.videoThresholdBytes >= 0)
        val committed = runBlocking(Dispatchers.IO) {
            store.edit { p ->
                p[enabled] = next.enabled
                p[compression] = next.compressionEnabled
                p[gate] = next.gateEnabled
                p[badge] = next.badgeEnabled
                p[overwrite] = next.overwriteEnabled
                p[defaultOverwriteKey] = next.overwriteEnabled && next.defaultOverwrite
                p[imageThreshold] = next.imageThresholdBytes
                p[videoThreshold] = next.videoThresholdBytes
                p[imagePreset] = next.imagePreset
                p[imageFormat] = next.imageFormat
                p[preserve] = next.preserveMetadata
                p[videoPreset] = next.videoPreset
                p[language] = next.languageTag
                p[albums] = next.enabledAlbums
            }
        }
        decode(committed).also { snapshot = it }
    }

    private companion object {
        private var snapshot: ProSettings? = null
        private val enabled = booleanPreferencesKey("enabled")
        private val compression = booleanPreferencesKey("compression_enabled")
        private val gate = booleanPreferencesKey("gate_enabled")
        private val badge = booleanPreferencesKey("badge_enabled")
        private val overwrite = booleanPreferencesKey("overwrite_enabled")
        private val defaultOverwriteKey = booleanPreferencesKey("overwrite_default")
        private val imageThreshold = longPreferencesKey("image_threshold_bytes")
        private val videoThreshold = longPreferencesKey("video_threshold_bytes")
        private val imagePreset = stringPreferencesKey("image_preset")
        private val imageFormat = stringPreferencesKey("image_format")
        private val preserve = booleanPreferencesKey("preserve_metadata")
        private val videoPreset = stringPreferencesKey("video_preset")
        private val language = stringPreferencesKey("language_tag")
        private val albums = stringSetPreferencesKey("enabled_albums")

        private fun decode(p: Preferences): ProSettings {
            val defaults = ProSettings()
            return defaults.copy(
                enabled = p[enabled] ?: defaults.enabled,
                compressionEnabled = p[compression] ?: defaults.compressionEnabled,
                gateEnabled = p[gate] ?: defaults.gateEnabled,
                badgeEnabled = p[badge] ?: defaults.badgeEnabled,
                overwriteEnabled = p[overwrite] == true,
                defaultOverwrite = p[overwrite] == true && p[defaultOverwriteKey] == true,
                imageThresholdBytes = p[imageThreshold] ?: defaults.imageThresholdBytes,
                videoThresholdBytes = p[videoThreshold] ?: defaults.videoThresholdBytes,
                imagePreset = p[imagePreset] ?: defaults.imagePreset,
                imageFormat = p[imageFormat] ?: defaults.imageFormat,
                preserveMetadata = p[preserve] ?: defaults.preserveMetadata,
                videoPreset = p[videoPreset] ?: defaults.videoPreset,
                languageTag = p[language] ?: defaults.languageTag,
                enabledAlbums = p[albums].orEmpty(),
            )
        }
    }
}
