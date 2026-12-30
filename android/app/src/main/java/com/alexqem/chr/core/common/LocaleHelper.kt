package com.alexqem.chr.core.common

import android.content.Context
import android.content.res.Configuration
import java.util.Locale

object LocaleHelper {
    private const val PREFS_NAME = "chr_prefs"
    private const val KEY_APP_LANGUAGE = "app_language"

    val SUPPORTED_LANGS: List<String> = listOf("en", "ja", "ru")

    fun normalize(raw: String?, systemLang: String = Locale.getDefault().language): String {
        val candidate = (raw ?: systemLang).trim().lowercase(Locale.US)
        return when {
            candidate.startsWith("en") -> "en"
            candidate.startsWith("ja") || candidate.startsWith("jp") -> "ja"
            candidate.startsWith("ru") -> "ru"
            else -> "ru"
        }
    }

    fun badgeLabel(langCode: String): String = when (normalize(langCode)) {
        "en" -> "EN"
        "ja" -> "JP"
        else -> "RU"
    }

    fun readSavedLang(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return normalize(prefs.getString(KEY_APP_LANGUAGE, null))
    }

    fun saveLang(context: Context, langCode: String): String {
        val normalized = normalize(langCode)
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_APP_LANGUAGE, normalized)
            .apply()
        return normalized
    }

    fun wrapContext(base: Context, langCode: String): Context {
        val normalized = normalize(langCode)
        val locale = Locale.forLanguageTag(normalized)
        val config = Configuration(base.resources.configuration)
        config.setLocale(locale)
        return base.createConfigurationContext(config)
    }
}
