package com.gs.payment.plugin.receiver

import android.content.Context
import android.content.Intent
import com.gs.payment.plugin.mdb.MdbBillPaymentManager
import com.gs.payment.plugin.utils.Logger

class CancelPayReceiver : BaseBroadReceiver() {

    companion object {
        private const val TAG = "PaymentPlugin.CancelPayReceiver"
        const val ACTION = "com.coffeeji.payment.plugin.PAY_CANCEL_ACTION"
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        Logger.i(TAG, "Received intent action: ${intent.action}")
        log("Received intent action: ${intent.action}")
        if (intent.action != ACTION) return

        val orderId = intent.getStringExtra("ORDER_ID")
        val orderMoney = intent.getStringExtra("ORDER_MONEY")
        Logger.i(TAG, "PAY_CANCEL_ACTION received. ORDER_ID=$orderId")
        Logger.i(TAG, "PAY_CANCEL_ACTION received. ORDER_MONEY=$orderMoney")
        log("PAY_CANCEL_ACTION received. ORDER_ID=$orderId")
        log("PAY_CANCEL_ACTION received. ORDER_MONEY=$orderMoney")

        // MDB 纸币器：发送停止收钞指令并退回收到的纸币。
        MdbBillPaymentManager.cancelPayment()
        log("已发送停止收钞指令并请求取消MDB纸币器支付")
    }
}
