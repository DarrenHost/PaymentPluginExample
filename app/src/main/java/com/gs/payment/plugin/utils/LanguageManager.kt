package com.gs.payment.plugin.utils

import android.content.Context
import android.content.res.Configuration
import com.gs.payment.plugin.PaymentApplication
import java.util.Locale

/**
 * 全局语言管理：默认中文，可在应用内切换中文/英文并持久化。
 * 通过 [applyLocale] 为 Context 应用对应 Locale，界面/悬浮框/通知统一从 strings.xml
 * 读取国际化文本（values/strings.xml 中文默认，values-en/strings.xml 英文）。
 */
object LanguageManager {

    private const val PREFS_NAME = "main_activity_prefs"
    private const val KEY_ENGLISH = "english_enabled"

    private fun prefs(context: Context? = null) =
        (context ?: PaymentApplication.appContext)
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** 默认中文。 */
    fun isEnglish(context: Context? = null): Boolean =
        prefs(context).getBoolean(KEY_ENGLISH, false)

    fun setEnglish(enabled: Boolean, context: Context? = null) {
        prefs(context).edit().putBoolean(KEY_ENGLISH, enabled).apply()
    }

    fun currentLocale(context: Context? = null): Locale =
        if (isEnglish(context)) Locale.ENGLISH else Locale.CHINESE

    /** 返回应用了当前语言的 Context，供 Application/Activity/Service 的 attachBaseContext 使用。 */
    fun applyLocale(context: Context): Context {
        val configuration = Configuration(context.resources.configuration)
        configuration.setLocale(currentLocale(context))
        return context.createConfigurationContext(configuration)
    }
}
