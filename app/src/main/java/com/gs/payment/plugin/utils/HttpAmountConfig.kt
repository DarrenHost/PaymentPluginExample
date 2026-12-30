package com.gs.payment.plugin.utils

import android.content.Context

private const val TAG = "HttpAmountConfig"
private const val PREF_NAME = "http_amount_config"
private const val KEY_URL = "url"

/** HTTP 金额通知地址配置，地址原始字符串保持不变，读取时统一 trim。 */
object HttpAmountConfig {

    fun saveUrl(context: Context, url: String) {
        val normalized = url.trim()
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_URL, normalized)
            .apply()
        Logger.i(TAG, "HTTP金额通知地址已${if (normalized.isEmpty()) "清空" else "更新"}")
    }

    fun getUrl(context: Context): String =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_URL, "https://vendipoint.odyx.uz/payment/balance")
            ?.trim()
            .orEmpty()
}
