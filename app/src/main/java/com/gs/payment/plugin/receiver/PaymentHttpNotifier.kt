package com.gs.payment.plugin.receiver

import com.gs.payment.plugin.PaymentApplication
import com.gs.payment.plugin.utils.HttpAmountConfig
import com.gs.payment.plugin.utils.Logger
import com.gs.payment.plugin.utils.toYuanText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URI

private const val TAG = "PaymentHttpNotifier"
private const val CONNECT_TIMEOUT_MS = 5_000
private const val READ_TIMEOUT_MS = 5_000

/** 纸币器交易订单信息通知参数，内部金额单位均为分，通知 JSON 统一转为元。 */
data class BillOrderInfo(
    val balanceFen: Long,
    val inputFen: Long,
    val orderId: String,
    val productName: String,
    val priceFen: Long
)

/** 交易订单信息 HTTP 通知器：fire-and-forget，通知失败不影响支付流程。 */
object PaymentHttpNotifier {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sendMutex = Mutex()

    fun isValidUrl(url: String): Boolean = runCatching {
        val uri = URI(url)
        val scheme = uri.scheme ?: return@runCatching false
        (scheme.equals("http", ignoreCase = true) || scheme.equals("https", ignoreCase = true)) &&
                !uri.host.isNullOrEmpty()
    }.getOrDefault(false)

    fun notifyOrderInfo(info: BillOrderInfo) {
        if (info.inputFen <= 0L) return

        val url = HttpAmountConfig.getUrl(PaymentApplication.appContext)
        if (url.isEmpty()) return
        if (!isValidUrl(url)) {
            Logger.w(TAG, "HTTP订单信息通知地址非法，已跳过")
            return
        }

        scope.launch {
            sendMutex.withLock {
                runCatching { postJson(url, info) }
                    .onFailure { Logger.e(TAG, "HTTP订单信息通知失败", it) }
            }
        }
    }

    private fun postJson(url: String, info: BillOrderInfo) {
        val payload = JSONObject()
            .put("balanceYuan", info.balanceFen.toYuanText())
            .put("amountYuan", info.inputFen.toYuanText())
            .put("orderId", info.orderId)
            .put("productName", info.productName)
            .put("priceYuan", info.priceFen.toYuanText())
            .toString()

        var connection: HttpURLConnection? = null
        try {
            connection = (URI(url).toURL().openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Accept", "application/json")
            }
            connection.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }

            val code = connection.responseCode
            if (code in 200..299) {
                Logger.i(TAG, "HTTP订单信息通知成功: code=$code, orderId=${info.orderId}")
            } else {
                Logger.e(TAG, "HTTP订单信息通知失败: code=$code, orderId=${info.orderId}")
            }
        } finally {
            connection?.disconnect()
        }
    }
}
