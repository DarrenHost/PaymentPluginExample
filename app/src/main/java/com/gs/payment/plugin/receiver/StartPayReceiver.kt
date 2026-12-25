package com.gs.payment.plugin.receiver

import android.content.Context
import android.content.Intent
import android.util.Log
import com.gs.payment.plugin.service.PayKeepAliveService

class StartPayReceiver : BaseBroadReceiver() {

    companion object {
        private const val TAG = "PaymentPlugin.StartPayReceiver"

        const val ACTION = "com.coffeeji.payment.plugin.PAY_ACTION"

        const val RESULT_ACTION = "com.coffeeji.payment.plugin.PAY_STATE_ACTION"
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        Log.i(TAG, "Received intent action: ${intent.action}")
        log("Received intent action: ${intent.action}")
        if (intent.action != ACTION) return

        val orderId = intent.getStringExtra("ORDER_ID")
        val orderMoney = intent.getStringExtra("ORDER_MONEY")
        val productId = intent.getStringExtra("PRODUCT_ID")
        val productName = intent.getStringExtra("PRODUCT_NAME")
        val scanCode = intent.getStringExtra("SCAN_CODE")
        Log.i(TAG, "PAY_ACTION received. ORDER_ID=${orderId}")
        Log.i(TAG, "PAY_ACTION received. ORDER_MONEY=${orderMoney}")
        Log.i(TAG, "PAY_ACTION received. PRODUCT_ID=${productId}")
        Log.i(TAG, "PAY_ACTION received. PRODUCT_NAME=${productName}")
        Log.i(TAG, "PAY_ACTION received. SCAN_CODE=${scanCode}")

        log("PAY_ACTION received. ORDER_ID=${orderId}")
        log("PAY_ACTION received. ORDER_MONEY=${orderMoney}")
        log("PAY_ACTION received. PRODUCT_ID=${productId}")
        log("PAY_ACTION received. PRODUCT_NAME=${productName}")
        log("PAY_ACTION received. SCAN_CODE=${scanCode}")

        if (orderId.isNullOrBlank()) {
            sendResult(context, false, "invalid orderId", "")
            return
        }
        if (orderMoney.isNullOrBlank()) {
            sendResult(context, false, "invalid orderMoney", "")
            return
        }

        // 拉起常驻服务并直接显示确认弹窗，结果由 PayKeepAliveService 通过 RESULT_ACTION 广播
        try {
            PayKeepAliveService.showPayment(
                context = context,
                orderId = orderId,
                orderMoney = orderMoney,
                productName = productName ?: "",
                scanCode = scanCode ?: ""
            )
            log("Forwarded PAY_ACTION to PayKeepAliveService (confirm overlay)")
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to forward PAY_ACTION", t)
            log("Failed to forward PAY_ACTION: ${t.message}")
            sendResult(context, false, "forward failed", orderMoney)
        }
    }

    private fun sendResult(
        ctx: Context,
        success: Boolean,
        message: String,
        money: String
    ) {
        val out = Intent(RESULT_ACTION)
            .putExtra("STATE", if (success) "success" else "fail")
            .putExtra("MESSAGE", message)
            .putExtra("MONEY", money)
        Log.i(
            TAG,
            "Sending PAY_STATE_ACTION: status=${if (success) "success" else "fail"}, message=$message, money=$money"
        )
        log("Sending PAY_STATE_ACTION: status=${if (success) "success" else "fail"}, message=$message, money=$money")
        ctx.sendBroadcast(out)
    }
}
