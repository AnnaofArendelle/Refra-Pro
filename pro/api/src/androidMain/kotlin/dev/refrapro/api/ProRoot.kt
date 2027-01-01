// SPDX-License-Identifier: Apache-2.0
package dev.refrapro.api

import android.content.res.Configuration
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import java.util.Locale

/** Resolve Android resources in non-AppCompat Compose hosts too. Only provide the badge lookup handle. */
@Composable
fun ProRoot(content: @Composable () -> Unit) {
    val language by ProBridge.languageTag.collectAsState()
    val badges by ProBridge.badges.collectAsState()
    val current = LocalConfiguration.current
    val base = LocalContext.current
    val config = remember(current, language) {
        if (language.isEmpty() || current.locales[0].toLanguageTag() == language) current
        else Configuration(current).apply { setLocale(Locale.forLanguageTag(language)) }
    }
    val localized = remember(base, config) {
        if (config === current) base else base.createConfigurationContext(config)
    }
    CompositionLocalProvider(
        ProBridge.LocalLanguage provides language,
        ProBridge.LocalBadges provides badges,
        LocalConfiguration provides config,
        LocalContext provides localized,
        content = content,
    )
}
