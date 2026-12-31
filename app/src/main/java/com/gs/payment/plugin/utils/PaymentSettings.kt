package com.gs.payment.plugin.utils

import android.content.Context
import com.gs.payment.plugin.PaymentApplication

/**
 * 支付相关本地配置。
 */
object PaymentSettings {
    private const val PREF_NAME = "payment_settings"
    private const val KEY_CASH_BALANCE_OFFSET = "cash_balance_offset"
    private const val KEY_CARD_BALANCE_OFFSET = "card_balance_offset"
    private const val KEY_SERVICE_DISABLED = "service_disabled_by_user"
    private const val KEY_BALANCE_OVERLAY_ENABLED = "balance_overlay_enabled"

    private fun prefs() =
        PaymentApplication.appContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    /** 现金支付是否允许用本地余额抵扣，默认开启（保持原有行为）。 */
    fun isCashBalanceOffsetEnabled(): Boolean =
        prefs().getBoolean(KEY_CASH_BALANCE_OFFSET, true)

    fun setCashBalanceOffsetEnabled(enabled: Boolean) {
        prefs().edit().putBoolean(KEY_CASH_BALANCE_OFFSET, enabled).apply()
    }

    /** 刷卡支付是否允许用本地余额抵扣，默认开启（保持原有行为）。 */
    fun isCardBalanceOffsetEnabled(): Boolean =
        prefs().getBoolean(KEY_CARD_BALANCE_OFFSET, false)

    fun setCardBalanceOffsetEnabled(enabled: Boolean) {
        prefs().edit().putBoolean(KEY_CARD_BALANCE_OFFSET, enabled).apply()
    }

    /**
     * 用户主动退出应用后置为 true，保活任务不再拉起服务，串口保持关闭。
     * 再次启动服务（进入应用或收到支付广播）时清除。
     */
    fun isServiceDisabledByUser(): Boolean =
        prefs().getBoolean(KEY_SERVICE_DISABLED, false)

    fun setServiceDisabledByUser(disabled: Boolean) {
        prefs().edit().putBoolean(KEY_SERVICE_DISABLED, disabled).apply()
    }

    /** 是否显示底部本地余额悬浮框，默认开启。 */
    fun isBalanceOverlayEnabled(): Boolean =
        prefs().getBoolean(KEY_BALANCE_OVERLAY_ENABLED, true)

    fun setBalanceOverlayEnabled(enabled: Boolean) {
        prefs().edit().putBoolean(KEY_BALANCE_OVERLAY_ENABLED, enabled).apply()
    }
}
