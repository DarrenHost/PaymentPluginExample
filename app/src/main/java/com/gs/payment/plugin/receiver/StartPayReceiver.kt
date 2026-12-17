package com.gs.payment.plugin.receiver

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import com.gs.payment.plugin.domain.LocalAccount
import com.gs.payment.plugin.service.PayContract
import com.gs.payment.plugin.service.PayKeepAliveService
import com.gs.payment.plugin.service.PaymentService
import com.gs.payment.plugin.utils.Logger

class StartPayReceiver : BaseBroadReceiver() {

    companion object {
        private const val TAG = "PaymentPlugin.StartPayReceiver"

        const val ACTION = "com.coffeeji.payment.plugin.PAY_ACTION"

        const val RESULT_ACTION = "com.coffeeji.payment.plugin.PAY_STATE_ACTION"
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        Logger.i(TAG, "Received intent action: ${intent.action}")
        log("Received intent action: ${intent.action}")
        if (intent.action != ACTION) return

        val orderId = intent.getStringExtra("ORDER_ID")
        val orderMoney = intent.getStringExtra("ORDER_MONEY")
        val productName = intent.getStringExtra("PRODUCT_NAME")
        val scanCode = intent.getStringExtra("SCAN_CODE")
        val attachCode = intent.getStringExtra("ATTACH_CODE")
        Logger.i(TAG, "PAY_ACTION received. ORDER_ID=$orderId")
        Logger.i(TAG, "PAY_ACTION received. ORDER_MONEY=$orderMoney")
        Logger.i(TAG, "PAY_ACTION received. PRODUCT_NAME=$productName")
        Logger.i(TAG, "PAY_ACTION received. SCAN_CODE=$scanCode")
        Logger.i(TAG, "PAY_ACTION received. ATTACH_CODE=$attachCode")
        LocalAccount.getAttachCode = attachCode.toString()
        log("PAY_ACTION received. ORDER_ID=$orderId")
        log("PAY_ACTION received. ORDER_MONEY=$orderMoney")
        log("PAY_ACTION received. PRODUCT_NAME=$productName")
        log("PAY_ACTION received. SCAN_CODE=$scanCode")
        log("PAY_ACTION received. ATTACH_CODE=$attachCode")

        if (orderId.isNullOrBlank()) {
            sendResult(context, false, "invalid orderId", "")
            return
        }
        if (orderMoney.isNullOrBlank()) {
            sendResult(context, false, "invalid orderMoney", "")
            return
        }

        // 在后台收到支付广播后，启动常驻服务并用 TYPE_APPLICATION_OVERLAY 展示支付方式选择
        try {
            // 用户退出应用后串口已关闭，这里重新拉起支付服务以恢复串口连接
            PaymentService.start(context)
            ContextCompat.startForegroundService(
                context,
                Intent(context, PayKeepAliveService::class.java)
            )
            val showIntent = Intent(PayKeepAliveService.SHOW_INPUT_ACTION).apply {
                putExtra("ORDER_ID", orderId)
                putExtra(PayContract.EXTRA_ORDER_MONEY, orderMoney)
                putExtra(PayContract.EXTRA_PRODUCT_NAME, productName)
                putExtra(PayContract.EXTRA_SCAN_CODE, scanCode)
            }
            context.sendBroadcast(showIntent)
            log("Forwarded SHOW_INPUT_ACTION to PayKeepAliveService (overlay)")
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to forward SHOW_INPUT_ACTION", t)
            log("Failed to forward SHOW_INPUT_ACTION: ${t.message}")
            sendResult(context, false, "forward failed", orderMoney.orEmpty())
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
        Logger.i(
            TAG,
            "Sending PAY_STATE_ACTION: status=${if (success) "success" else "fail"}, message=$message, money=$money"
        )
        ctx.sendBroadcast(out)
    }
}
