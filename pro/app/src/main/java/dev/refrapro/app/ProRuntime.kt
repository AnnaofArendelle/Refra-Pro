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
    private var refreshJob: Job? = null
    private var generation = 0L
    private val observer = object : ContentObserver(main) {
        override fun onChange(selfChange: Boolean) = refreshNow()
        override fun onChange(selfChange: Boolean, uri: Uri?) = refreshNow()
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
            else app.contentResolver.registerContentObserver(MediaStore.Files.getContentUri("external"), true, observer)
            observing = settings.badgeActive
            if (observing) {
                app.contentResolver.registerContentObserver(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true, observer)
                app.contentResolver.registerContentObserver(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, observer)
            }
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
        val ticket = ++generation
        refreshJob?.cancel()
        val tag = config.languageTag.takeIf { config.enabled }.orEmpty()
        // Invalidate synchronously; cancelled reads must never republish stale badges.
        ProBridge.publishRuntime(config.enabled, config.badgeActive, emptySet(), tag)
        if (!config.badgeActive) return
        refreshJob = scope.launch {
            delay(100)
            try {
                val ids = mutableSetOf<Long>()
                for (item in ProMediaStore.queryAll(app, Int.MAX_VALUE)) {
                    ensureActive()
                    if (config.enabledAlbums.isNotEmpty() && item.relativePath.orEmpty() !in config.enabledAlbums) continue
                    if (gate.isEligibleForBadge(item, config)) ids.add(item.id)
                }
                withContext(Dispatchers.Main) {
                    if (ticket == generation) ProBridge.publishRuntime(true, true, ids, tag)
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { Log.w("RefraPro", "Badge verification unavailable", e) }
        }
    }
}
