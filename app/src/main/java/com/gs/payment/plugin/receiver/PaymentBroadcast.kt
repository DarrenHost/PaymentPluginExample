package com.gs.payment.plugin.receiver

import android.content.Intent
import com.gs.payment.plugin.PaymentApplication
import com.gs.payment.plugin.utils.Logger
import com.gs.payment.plugin.utils.toYuanText

private const val TAG = "PaymentBroadcast"

/**
 * 金额回传广播契约。仅回传纸币金额（单位：元），外部 APP 据此显示。
 */
object PaymentBroadcast {

    const val AMOUNT_ACTION = "com.coffeeji.payment.plugin.PAY_AMOUNT_ACTION"
    const val PAY_AMOUNT = "PAY_AMOUNT"

    /** 收到一张纸币时回传其金额。 */
    fun notifyBillAmount(billFen: Long) {
        val amountYuan = billFen.toYuanText()
        val intent = Intent(AMOUNT_ACTION).apply {
            putExtra(PAY_AMOUNT, amountYuan)
        }
        PaymentApplication.appContext.sendBroadcast(intent)
        Logger.i(TAG, "金额回传: $amountYuan yuan")
    }
}
