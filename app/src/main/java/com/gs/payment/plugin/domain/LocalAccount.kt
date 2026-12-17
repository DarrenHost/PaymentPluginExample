package com.gs.payment.plugin.domain

import android.content.Context
import com.gs.payment.plugin.PaymentApplication
import com.gs.payment.plugin.utils.Logger
import com.gs.payment.plugin.utils.toYuanText

private const val TAG = "LocalAccount"

/**
 * 本地账户余额，单位：分。
 * 找零/退款失败时未能退回的金额沉淀到此账户，下次支付可抵扣商品金额。
 */
object LocalAccount {

    private const val PREF_NAME = "payment_local_account"
    private const val KEY_BALANCE_YUAN = "balance_yuan"

    private val preferences
        get() = PaymentApplication.appContext.getSharedPreferences(
            PREF_NAME,
            Context.MODE_PRIVATE
        )

    fun getBalanceFen(): Long =
        preferences.getLong(KEY_BALANCE_YUAN, 0L).coerceAtLeast(0L)

    fun setBalanceFen(amountFen: Long) {
        preferences.edit()
            .putLong(KEY_BALANCE_YUAN, amountFen.coerceAtLeast(0L))
            .apply()
        Logger.i(TAG, "本地账户余额更新为 ${amountFen.coerceAtLeast(0L).toYuanText()}元")
    }

    /** 沉淀金额并返回沉淀后的余额。 */
    fun deposit(amountFen: Long): Long {
        if (amountFen <= 0L) return getBalanceFen()
        val next = getBalanceFen() + amountFen
        setBalanceFen(next)
        return next
    }

    //attachCode
    var getAttachCode = ""
}
