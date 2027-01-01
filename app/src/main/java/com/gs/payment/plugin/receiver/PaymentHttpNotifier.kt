package com.gs.payment.plugin.receiver

import com.gs.payment.plugin.BuildConfig
import com.gs.payment.plugin.PaymentApplication
import com.gs.payment.plugin.domain.LocalAccount
import com.gs.payment.plugin.utils.HttpAmountConfig
import com.gs.payment.plugin.utils.Logger
import com.gs.payment.plugin.utils.toYuanText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI

private const val TAG = "PaymentHttpNotifier"
private const val CONNECT_TIMEOUT_MS = 5_000
private const val READ_TIMEOUT_MS = 5_000
private const val MAX_ERROR_BODY_CHARS = 4_096
private const val MAX_ATTEMPTS = 3
private val RETRY_DELAYS_MS = longArrayOf(1_000L, 2_000L)

/** 纸币器交易订单信息通知参数，内部金额单位均为分，通知 JSON 统一转为元。 */
data class BillOrderInfo(
    val balanceFen: Long,
    val inputFen: Long,
    val orderId: String,
    val productName: String,
    val priceFen: Long,
    val payType: String,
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
                var lastError: Throwable? = null
                for (attempt in 1..MAX_ATTEMPTS) {
                    val result = runCatching { postJson(url, info) }
                    if (result.isSuccess) return@withLock
                    val error = result.exceptionOrNull() ?: continue
                    lastError = error
                    Logger.e(
                        TAG,
                        "HTTP订单信息通知失败: attempt=$attempt/$MAX_ATTEMPTS, " +
                                "orderId=${info.orderId}, url=$url",
                        error
                    )
                    if (attempt < MAX_ATTEMPTS) {
                        delay(RETRY_DELAYS_MS[attempt - 1])
                    }
                }
                val finalError = lastError
                if (finalError != null) {
                    Logger.e(
                        TAG,
                        "HTTP订单信息通知最终失败: orderId=${info.orderId}, url=$url",
                        finalError
                    )
                }
            }
        }
    }

    private fun postJson(url: String, info: BillOrderInfo) {
        // 通知内容（金额单位：元），作为 FreeDB 记录的 content 字段（JSON 字符串）
        val orderContent = JSONObject()
            .put("pay_type", info.payType)
            .put("balance", info.balanceFen.toYuanText())
            .put("amount", info.inputFen.toYuanText())
            .put("orderId", info.orderId)
            .put("productName", info.productName)
            .put("price", info.priceFen.toYuanText())
            .put("attachCode", LocalAccount.getAttachCode)
            .toString()
        // FreeDB POST /api/json-data 要求 name 等记录字段，订单信息放入 content
        val payload = JSONObject()
            .put("name", "Pay Order-${info.orderId}")
            .put("parent_name", "Pay Order")
            .put("parent_code", "payment-orders")
            .put("content", orderContent)
            .put("status", 1)
            .put("create_user", "payment-plugin")
            .put("app_version",  BuildConfig.VERSION_CODE)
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
            Logger.i(TAG, "HTTP订单信息通知请求: url=$url, payload=$payload")
            connection.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }

            val code = connection.responseCode
            if (code in 200..299) {
                Logger.i(TAG, "HTTP订单信息通知成功: code=$code, orderId=${info.orderId}")
            } else {
                val errorBody = readResponseBody(connection.errorStream)
                // 非 2xx 视为失败并抛出，供上层按同一路径重试
                throw IOException("code=$code, response=$errorBody")
            }
        } finally {
            connection?.disconnect()
        }
    }

    private fun readResponseBody(stream: java.io.InputStream?): String = try {
        stream?.bufferedReader(Charsets.UTF_8)?.use { reader ->
            buildString {
                val buffer = CharArray(1024)
                var total = 0
                while (total < MAX_ERROR_BODY_CHARS) {
                    val read = reader.read(buffer)
                    if (read <= 0) break
                    val take = minOf(read, MAX_ERROR_BODY_CHARS - total)
                    append(buffer, 0, take)
                    total += take
                }
            }
        }.orEmpty()
    } catch (_: Throwable) {
        ""
    }
}
