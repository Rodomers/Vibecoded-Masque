package com.example.util

import android.app.LocaleManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import java.util.Locale

enum class AppLanguage(
    val code: String,
    val nativeLabel: String
) {
    SYSTEM("system", "System"),
    RU("ru", "Русский"),
    EN("en", "English"),
    UK("uk", "Українська"),
    DE("de", "Deutsch"),
    ZH("zh", "中文");

    companion object {
        fun fromCode(code: String?): AppLanguage =
            entries.firstOrNull { it.code.equals(code?.trim(), ignoreCase = true) } ?: SYSTEM
    }
}

object AppLocaleManager {
    private const val PREFS_NAME = "vbpn_locale_prefs"
    private const val KEY_LANGUAGE = "app_language"

    fun getSavedLanguage(context: Context): AppLanguage {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return AppLanguage.fromCode(prefs.getString(KEY_LANGUAGE, AppLanguage.SYSTEM.code))
    }

    fun applyLanguage(context: Context, language: AppLanguage) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LANGUAGE, language.code)
            .apply()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching {
                val lm = context.getSystemService(LocaleManager::class.java)
                lm?.applicationLocales = if (language == AppLanguage.SYSTEM) {
                    LocaleList.getEmptyLocaleList()
                } else {
                    LocaleList.forLanguageTags(language.code)
                }
            }
        }
    }

    fun wrapContext(base: Context): Context {
        return runCatching {
            val saved = getSavedLanguage(base)
            if (saved == AppLanguage.SYSTEM) return base

            val locale = Locale.forLanguageTag(saved.code)
            Locale.setDefault(locale)
            val config = Configuration(base.resources.configuration)
            config.setLocale(locale)
            config.setLocales(LocaleList(locale))
            base.createConfigurationContext(config)
        }.getOrDefault(base)
    }
}
