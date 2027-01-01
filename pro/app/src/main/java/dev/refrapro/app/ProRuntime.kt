// SPDX-FileCopyrightText: 2027 Refra Pro contributors
// SPDX-License-Identifier: Apache-2.0
package dev.refrapro.app

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import dev.refrapro.api.ProAndroidGate
import dev.refrapro.api.ProBridge
import kotlinx.coroutines.*

/** Installed before the upload scheduler. Only opt-in settings activate observers and work. */
object ProRuntime {
    const val ACTION_OPEN_SETTINGS = "dev.refrapro.OPEN_SETTINGS"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val main = Handler(Looper.getMainLooper())
    private lateinit var app: Context
    lateinit var settingsStore: ProSettingsStore
        private set
    lateinit var db: ProDatabase
        private set
    lateinit var gate: ProGate
        private set
    private var ready = false
    private var observing = false
    private var scheduler = false
    private data class BadgeKey(
        val request: ProBridge.BadgeRequest,
        val row: LocalMediaRecord,
        val generationModified: Long?,
        val policy: ProSettings,
        val artifact: ProArtifact?,
    )

    private val badges = ProBadgeCache<BadgeKey>()
    private val badgeSource = ProBridge.BadgeSource { request ->
        badges.observe(request.mediaId, read = { badgeKey(request) }) { key ->
            gate.isEligibleForBadge(key.row, key.policy)
        }
    }

    private fun badgeKey(request: ProBridge.BadgeRequest): BadgeKey? {
        val policy = settingsStore.load()
        if (!policy.badgeActive) return null
        val (item, generation) = ProMediaStore.badgeRow(app, request.mediaId, Uri.parse(request.uri)) ?: return null
        if (policy.enabledAlbums.isNotEmpty() && item.relativePath.orEmpty() !in policy.enabledAlbums) return null
        val uri = item.uri.toString()
        if (db.isPublishing(uri) || OverwriteEngine.isPending(app, uri)) return null
        return BadgeKey(request, item, generation, policy, db.artifact(item.id))
    }

    fun invalidateBadge(mediaId: Long? = null) = badges.invalidate(mediaId)

    private val observer = object : ContentObserver(main) {
        override fun onChange(selfChange: Boolean) = badges.invalidate(debounce = true)
        override fun onChange(selfChange: Boolean, uri: Uri?) =
            badges.invalidate(ProMediaStore.badgeId(uri), debounce = true)
    }

    @Synchronized fun init(context: Context) {
        if (ready) return
        app = context.applicationContext
        settingsStore = ProSettingsStore(app)
        db = ProDatabase(app)
        gate = ProGate(app, settingsStore, db)
        ProAndroidGate.gate = gate
        ProBridge.settingsOpener = {
            app.startActivity(Intent(app, ProActivity::class.java).setAction(ACTION_OPEN_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        ready = true
        onSettingsChanged()
    }

    fun schedulerReady() {
        scheduler = true
        if (ready) ProMaintenanceWorker.schedule(app)
        if (ready) recoverIfEnabled()
    }

    private fun recoverIfEnabled() {
        scope.launch {
            try {
                // Recovery may be needed even when the user disables every Pro feature.
                OverwriteEngine.recover(app)
                if (settingsStore.load().anyCompressionEntry) CompressionService.recover(app)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { Log.e("RefraPro", "Batch recovery unavailable", e) }
        }
    }

    fun onSettingsChanged() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { onSettingsChanged() }
            return
        }
        val settings = settingsStore.load()
        val tag = settings.languageTag.takeIf { settings.enabled }.orEmpty()
        val locales = LocaleListCompat.forLanguageTags(tag)
        if (AppCompatDelegate.getApplicationLocales() != locales) AppCompatDelegate.setApplicationLocales(locales)
        val alias = ComponentName(app, "dev.refrapro.app.ShareAlias")
        val pm = app.packageManager
        val active = pm.getComponentEnabledSetting(alias) == PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        if (active != settings.anyCompressionEntry) {
            pm.setComponentEnabledSetting(alias, if (settings.anyCompressionEntry) PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                else PackageManager.COMPONENT_ENABLED_STATE_DEFAULT, PackageManager.DONT_KILL_APP)
        }
        if (observing != settings.badgeActive) {
            if (observing) app.contentResolver.unregisterContentObserver(observer)
            // Watch both synthetic external and concrete (including removable) volumes.
            else app.contentResolver.registerContentObserver(Uri.parse("content://${MediaStore.AUTHORITY}"), true, observer)
            observing = settings.badgeActive
        }
        gate.refreshDenials()
        refreshNow()
        if (scheduler && settings.anyCompressionEntry) recoverIfEnabled()
    }

    fun refreshNow() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { refreshNow() }
            return
        }
        val config = settingsStore.load()
        badges.invalidate()
        val tag = config.languageTag.takeIf { config.enabled }.orEmpty()
        ProBridge.publishRuntime(config.enabled, config.badgeActive, badgeSource, tag)
    }
}
