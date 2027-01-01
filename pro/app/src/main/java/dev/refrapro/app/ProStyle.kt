/* SPDX-License-Identifier: Apache-2.0 */
package dev.refrapro.app

import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import com.dot.gallery.core.SettingsEntity
import com.dot.gallery.core.activeDataStore
import com.dot.gallery.core.presentation.components.GalleryPageTopBar
import com.dot.gallery.core.presentation.components.GalleryPageTopBarAction
import com.dot.gallery.core.ui.components.SettingsItem
import com.dot.gallery.core.ui.settings.LocalSettingsStore
import com.dot.gallery.core.ui.settings.rememberPreference
import com.dot.gallery.domain.settings.DataStoreSettingsStore
import com.dot.gallery.domain.settings.SettingsKeys
import com.dot.gallery.ui.theme.GalleryTheme
import com.dot.gallery.ui.theme.LocalThemePreferences
import com.dot.gallery.ui.theme.ThemePreferences
import com.dot.gallery.ui.theme.isDarkTheme

/** Mirror the host's theme preferences without taking a dependency on its navigation graph. */
@Composable
internal fun ProTheme(activity: AppCompatActivity, content: @Composable () -> Unit) {
    val store = remember(activity) { DataStoreSettingsStore(activity.applicationContext.activeDataStore) }
    CompositionLocalProvider(LocalSettingsStore provides store) {
        val prefs = ThemePreferences(
            forceTheme = rememberPreference(SettingsKeys.forceTheme).value,
            isDarkMode = rememberPreference(SettingsKeys.darkMode).value,
            amoledMode = rememberPreference(SettingsKeys.amoledMode).value,
            themeColorSeed = rememberPreference(SettingsKeys.themeColorSeed).value,
            useSystemFont = rememberPreference(SettingsKeys.useSystemFont).value,
        )
        CompositionLocalProvider(LocalThemePreferences provides prefs) {
            GalleryTheme {
                val dark = isDarkTheme()
                SideEffect {
                    WindowCompat.getInsetsController(activity.window, activity.window.decorView).apply {
                        isAppearanceLightStatusBars = !dark
                        isAppearanceLightNavigationBars = !dark
                    }
                }
                content()
            }
        }
    }
}

@Composable
internal fun ProBar(title: String, t: Translate, onBack: () -> Unit, enabled: Boolean = true, refresh: (() -> Unit)? = null) {
    GalleryPageTopBar(
        title = title,
        statusBarInsets = WindowInsets(0, 0, 0, 0), // Outer activity already applies safe drawing insets.
        onBack = { if (enabled) onBack() },
        navigationContentDescription = t("Back", "返回"),
        actions = if (refresh == null) null else {
            { GalleryPageTopBarAction(Icons.Outlined.Refresh, t("Refresh", "刷新"), refresh, enabled = enabled) }
        },
    )
}

@Composable
internal fun ProGroup(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().padding(bottom = 16.dp)) {
        SettingsItem(SettingsEntity.Header(title), applyPaddings = false)
        Column(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)),
            verticalArrangement = Arrangement.spacedBy(2.dp),
            content = content,
        )
    }
}

@Composable
internal fun ProPanel(content: @Composable ColumnScope.() -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(8.dp),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp), content = content)
    }
}

/** Keep switches controlled: cancelling the language prompt must leave the master switch off. */
@Composable
internal fun SettingSwitch(title: String, checked: Boolean, enabled: Boolean, change: (Boolean) -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(8.dp)) {
        Row(
            Modifier.fillMaxWidth().toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = change)
                .heightIn(min = 64.dp).padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(title, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
            Switch(checked, onCheckedChange = null, enabled = enabled)
        }
    }
}

@Composable
internal fun ProHint(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}
