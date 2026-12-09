package com.gs.payment.plugin.mdb

import com.gs.lib.hw.common.callback.Callback
import com.gs.lib.hw.common.communication.OnConnectListener
import com.gs.lib.hw.common.config.ConnectConfig
import com.gs.lib.hw.common.config.TransportMode
import com.gs.lib.hw.common.log.HwLog
import com.gs.lib.hw.payment.client.HardwarePayment
import com.gs.lib.hw.payment.config.HardwarePaymentConfig
import com.gs.lib.hw.payment.mdb.model.BillConfig
import com.gs.lib.hw.payment.mdb.model.MdbDeviceState
import com.gs.lib.hw.payment.params.PayFinishParams
import com.gs.lib.hw.payment.params.PayParams
import com.gs.lib.hw.payment.params.PayType
import com.gs.lib.hw.payment.params.SettlementMoment
import com.gs.lib.hw.payment.protocol.PayVersion
import com.gs.lib.hw.payment.response.PayAmountResponse
import com.gs.lib.hw.payment.response.PayResponse
import com.gs.payment.plugin.PaymentApplication
import com.gs.payment.plugin.domain.DelimiterStickPacketHandle
import com.gs.payment.plugin.domain.LocalAccount
import com.gs.payment.plugin.receiver.BillOrderInfo
import com.gs.payment.plugin.receiver.PaymentBroadcast
import com.gs.payment.plugin.receiver.PaymentHttpNotifier
import com.gs.payment.plugin.utils.Logger
import com.gs.payment.plugin.utils.SerialPortConfig
import com.gs.payment.plugin.utils.toYuanText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private const val TAG = "MdbBillPaymentManager"

/** 支付状态机：空闲 → 待支付 → 资金校验 → 制作 → 找零/退款 → 余额沉淀 → 完成 → 空闲 */
enum class PayFlowState {
    IDLE,
    WAIT_PAY,
    CHECK,
    BREWING,
    PAYOUT,
    REFUND,
    SAVE_BALANCE,
    DONE
}

data class BillUiState(
    val payState: PayFlowState = PayFlowState.IDLE,
    val state: MdbDeviceState = MdbDeviceState.UNKNOWN,
    val config: BillConfig? = null,
    val accumulatedFen: Long = 0L,
    val balanceFen: Long = 0L,
    val priceFen: Long = 0L,
    val changeUnitFen: Long = 0L,
    val hint: String = "",
    val lastEvent: String = ""
)

/**
 * 硬件支付管理：使用 lib-hw-payment 的 [HardwarePayment] 完成 MDB 收钞、找零与退款。
 *
 * P = 商品价，B = 本地账户余额，C = 本次实收现金，T = C + B。
 */
object MdbBillPaymentManager {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()

    private val hwLogger = object : com.gs.lib.hw.common.log.Logger {
        override fun debug(message: String, throwable: Throwable?) = Logger.i(TAG, message)
        override fun info(message: String, throwable: Throwable?) = Logger.i(TAG, message)
        override fun warn(message: String, throwable: Throwable?) = Logger.w(TAG, message)
        override fun error(message: String, throwable: Throwable?) {
            if (throwable != null) Logger.e(TAG, message, throwable) else Logger.e(TAG, message)
        }
    }

    private var hardware: HardwarePayment? = null
    private var observing = false

    private val _uiState = MutableStateFlow(BillUiState())
    val uiState: StateFlow<BillUiState> = _uiState.asStateFlow()

    private var logListener: ((String) -> Unit)? = null

    private var flowState = PayFlowState.IDLE
    private var sessionOpen = false
    private var payType: PayType = PayType.CASH
    private var currentOrderId = ""
    private var currentProductName = ""
    private var priceFen = 0L
    private var dueFen = 0L
    private var startBalanceFen = 0L
    private var cashFen = 0L
    private var totalFen = 0L
    private var changeFen = 0L
    private var hintText = ""
    private var lastEventText = ""
    private var paymentCallback: ((Boolean, String) -> Unit)? = null
    private var resultSent = false
    private var awaitingFinish = false
    private var balanceDeducted = false
    private var settlementDone = false

    fun setLogListener(listener: ((String) -> Unit)?) {
        logListener = listener
    }

    /** 创建 HardwarePayment 并连接串口，连接成功后初始化硬件支付设备。 */
    fun prepare() {
        if (observing) return
        observing = true
        HwLog.setFactory { hwLogger }

        val path = SerialPortConfig.getDevicePath(PaymentApplication.appContext)
        val config = HardwarePaymentConfig(
            TransportMode.EMBEDDED,
            ConnectConfig(path, 9600, DelimiterStickPacketHandle()),
            PayVersion.MDB
        )
        val payment = HardwarePayment.create(config)
        hardware = payment

        emitLog("硬件支付初始化: 串口=$path, 协议=${PayVersion.MDB}")
        payment.connect(object : OnConnectListener {
            override fun onConnected(path: String) {
                emitLog("硬件支付连接成功: $path")
                payment.initializePaymentDevices(object : Callback<Boolean> {
                    override fun onCall(data: Boolean) {
                        emitLog("硬件支付设备初始化: $data")
                        updateState()
                    }

                    override fun onFailure(exception: Exception) {
                        emitLog("硬件支付设备初始化失败: ${exception.message}")
                    }
                })
                updateState()
            }

            override fun onDisconnected(exception: Exception) {
                emitLog("硬件支付连接断开: ${exception.message ?: "未知原因"}")
                updateState()
            }
        })
    }

    /** 发起支付。CASH 可使用本地余额；CARD 走 MDB 非现金支付。 */
    fun startPayment(
        orderId: String,
        productName: String,
        price: Long,
        onResult: (Boolean, String) -> Unit,
        method: PayType = PayType.CASH
    ) {
        scope.launch {
            val payment = hardware
            if (payment == null || !payment.isConnected()) {
                paymentCallback = onResult
                resultSent = false
                sendResult(false, "硬件支付未连接")
                return@launch
            }

            mutex.withLock {
                currentOrderId = orderId
                currentProductName = productName
                payType = method
                priceFen = price
                cashFen = 0L
                totalFen = 0L
                changeFen = 0L
                paymentCallback = onResult
                resultSent = false
                sessionOpen = true
                awaitingFinish = false
                balanceDeducted = false
                settlementDone = false
                startBalanceFen = if (method == PayType.CASH) LocalAccount.getBalanceFen() else 0L
                totalFen = startBalanceFen

                hintText = "Balance ${startBalanceFen.toYuanText()} yuan, remaining " +
                        "${(price - startBalanceFen).coerceAtLeast(0L).toYuanText()} yuan"
                transition(
                    PayFlowState.WAIT_PAY,
                    "订单=$orderId, 支付方式=$method, 商品价 P=${price.toYuanText()}元, " +
                            "本地余额 B=${startBalanceFen.toYuanText()}元; $hintText"
                )

                if (payType == PayType.CASH && startBalanceFen >= price) {
                    LocalAccount.setBalanceFen(0L)
                    balanceDeducted = true
                    awaitingFinish = true
                    transition(PayFlowState.BREWING, "余额已足够支付，无需投钞")
                    sendResult(true, "支付成功，开始制作")
                    return@withLock
                }

                dueFen = price - startBalanceFen
                val params = PayParams(payType, orderId, dueFen / 100.0, 1L)
                emitLog("发起硬件支付: 方式=$payType, 应收=${dueFen.toYuanText()}元")
                payment.pay(params, paidCallback(orderId), amountCallback())
            }
        }
    }

    private fun paidCallback(orderId: String) = object : Callback<PayResponse> {
        override fun onCall(data: PayResponse) {
            scope.launch {
                mutex.withLock {
                    if (!sessionOpen || awaitingFinish) return@withLock
                    val paidAmount = data.realPayQty ?: data.payQty ?: dueFen
                    cashFen = paidAmount.coerceAtLeast(0L)
                    totalFen = cashFen + startBalanceFen
                    changeFen = if (payType == PayType.CASH) {
                        (totalFen - priceFen).coerceAtLeast(0L)
                    } else {
                        0L
                    }

                    if (payType == PayType.CASH) {
                        LocalAccount.setBalanceFen(0L)
                        balanceDeducted = true
                    }
                    awaitingFinish = true
                    emitLog("硬件支付完成: 订单=$orderId, 方式=$payType, 实收 C=${cashFen.toYuanText()}元, " +
                            "应找零 R=${changeFen.toYuanText()}元")
                    transition(PayFlowState.BREWING, "T=${totalFen.toYuanText()}元，等待制作反馈")
                    sendResult(true, "支付成功，开始制作")
                }
            }
        }

        override fun onFailure(exception: Exception) {
            scope.launch {
                mutex.withLock {
                    if (!sessionOpen) return@withLock
                    emitLog("硬件支付失败: ${exception.message}")
                    sendResult(false, "硬件支付失败: ${exception.message}")
                    hardware?.cancelPay(object : Callback<Boolean> {
                        override fun onCall(data: Boolean) = Unit
                        override fun onFailure(exception: Exception) = Unit
                    })
                    settle(cashFen, 0L)
                    finishSession()
                }
            }
        }
    }

    private fun amountCallback() = object : Callback<PayAmountResponse> {
        override fun onCall(data: PayAmountResponse) {
            val amount = data.sum().coerceAtLeast(0L)
            scope.launch {
                mutex.withLock {
                    if (!sessionOpen || awaitingFinish) return@withLock
                    val delta = amount - cashFen
                    cashFen = amount
                    totalFen = cashFen + startBalanceFen
                    emitLog("硬件金额上报: C=${cashFen.toYuanText()}元, " +
                            "T=${totalFen.toYuanText()}元, P=${priceFen.toYuanText()}元")
                    if (delta > 0L && payType == PayType.CASH) {
                        PaymentBroadcast.notifyBillAmount(delta)
                        PaymentHttpNotifier.notifyOrderInfo(
                            BillOrderInfo(
                                balanceFen = LocalAccount.getBalanceFen(),
                                inputFen = delta,
                                orderId = currentOrderId,
                                productName = currentProductName,
                                priceFen = priceFen
                            )
                        )
                    }
                    updateState()
                }
            }
        }

        override fun onFailure(exception: Exception) {
            emitLog("硬件金额上报失败: ${exception.message}")
        }
    }

    /** 取消支付：硬件退回本次现金，并恢复已扣除的本地余额。 */
    fun cancelPayment() {
        scope.launch {
            mutex.withLock {
                if (!sessionOpen) return@withLock
                sendResult(false, "支付已取消")

                val payment = hardware
                if (payment == null) {
                    restoreBalanceIfNeeded()
                    settle(cashFen, 0L)
                    finishSession()
                    return@withLock
                }

                payment.cancelPay(object : Callback<Boolean> {
                    override fun onCall(data: Boolean) {
                        scope.launch {
                            mutex.withLock {
                                restoreBalanceIfNeeded()
                                if (data) {
                                    transition(PayFlowState.REFUND, "取消支付，现金已退回")
                                    settle(0L, 0L)
                                } else {
                                    settle(cashFen, 0L)
                                }
                                finishSession()
                            }
                        }
                    }

                    override fun onFailure(exception: Exception) {
                        scope.launch {
                            mutex.withLock {
                                emitLog("取消支付失败: ${exception.message}")
                                restoreBalanceIfNeeded()
                                settle(cashFen, 0L)
                                finishSession()
                            }
                        }
                    }
                })
            }
        }
    }

    /** 制作反馈：成功→找零；失败→全额退款。 */
    fun finishPayment(success: Boolean) {
        scope.launch {
            mutex.withLock {
                if (flowState != PayFlowState.BREWING || !awaitingFinish) {
                    emitLog("当前状态 $flowState 忽略制作反馈")
                    return@withLock
                }

                val payment = hardware
                if (payment == null) {
                    if (!success) restoreBalanceIfNeeded()
                    settle(if (success) changeFen else cashFen, 0L)
                    finishSession()
                    return@withLock
                }

                val expected = if (success) changeFen else cashFen
                val params = PayFinishParams(
                    success,
                    null,
                    0L,
                    payType,
                    SettlementMoment.ON_COMPLETE,
                    1
                )
                emitLog("提交硬件结算: 方式=$payType, success=$success, 应处理=${expected.toYuanText()}元")
                payment.finishTransaction(params, object : Callback<Boolean> {
                    override fun onCall(data: Boolean) {
                        scope.launch {
                            mutex.withLock {
                                if (!success) restoreBalanceIfNeeded()
                                settle(expected, if (data) expected else 0L)
                                finishSession()
                            }
                        }
                    }

                    override fun onFailure(exception: Exception) {
                        scope.launch {
                            mutex.withLock {
                                emitLog("硬件结算失败: ${exception.message}")
                                if (!success) restoreBalanceIfNeeded()
                                settle(expected, 0L)
                                finishSession()
                            }
                        }
                    }
                })
            }
        }
    }

    /** 交易取消或失败时，把已扣除的本地余额还回账户。 */
    private fun restoreBalanceIfNeeded() {
        if (!balanceDeducted) return
        balanceDeducted = false
        if (startBalanceFen > 0L) {
            val balance = LocalAccount.deposit(startBalanceFen)
            emitLog("恢复本地余额: B=${startBalanceFen.toYuanText()}元, " +
                    "当前余额=${balance.toYuanText()}元")
        }
    }

    private fun settle(amountFen: Long, dispensedFen: Long) {
        if (settlementDone) return
        settlementDone = true
        val remainder = (amountFen - dispensedFen).coerceAtLeast(0L)
        transition(
            if (remainder > 0L) PayFlowState.SAVE_BALANCE else PayFlowState.PAYOUT,
            "结算: 应处理=${amountFen.toYuanText()}元, 已处理=${dispensedFen.toYuanText()}元"
        )
        if (remainder > 0L && payType == PayType.CASH) {
            val balance = LocalAccount.deposit(remainder)
            emitLog("异常记录: 交易未结清金额=${remainder.toYuanText()}元，已沉淀到本地账户，" +
                    "当前余额=${balance.toYuanText()}元")
        } else if (remainder > 0L) {
            emitLog("刷卡交易未结清金额=${remainder.toYuanText()}元，未写入本地账户")
        } else {
            emitLog("资金结清: 应处理=${amountFen.toYuanText()}元，已处理=${dispensedFen.toYuanText()}元")
        }
        transition(PayFlowState.DONE, "交易结束")
    }

    private fun finishSession() {
        sessionOpen = false
        awaitingFinish = false
        balanceDeducted = false
        settlementDone = false
        payType = PayType.CASH
        currentOrderId = ""
        currentProductName = ""
        priceFen = 0L
        dueFen = 0L
        startBalanceFen = 0L
        cashFen = 0L
        totalFen = 0L
        changeFen = 0L
        hintText = ""
        lastEventText = ""
        paymentCallback = null
        updateState()
        transition(PayFlowState.IDLE, "回到空闲，等待下一笔支付")
    }

    fun close() {
        scope.launch {
            mutex.withLock {
                hardware?.disconnect()
                hardware = null
            }
        }
        observing = false
        sessionOpen = false
        paymentCallback = null
        transition(PayFlowState.IDLE, "会话关闭")
    }

    private fun transition(next: PayFlowState, reason: String) {
        flowState = next
        emitLog("[$next] $reason")
        updateState()
    }

    /** 回传支付结果，一次会话只发送一次。 */
    private fun sendResult(success: Boolean, message: String) {
        if (resultSent) return
        val callback = paymentCallback ?: return
        resultSent = true
        callback(success, message)
        emitLog("回传支付结果: success=$success, message=$message")
    }

    private fun emitLog(message: String) {
        Logger.i(TAG, message)
        logListener?.invoke(message)
    }

    private fun updateState() {
        _uiState.value = BillUiState(
            payState = flowState,
            state = MdbDeviceState.UNKNOWN,
            config = null,
            accumulatedFen = cashFen,
            balanceFen = LocalAccount.getBalanceFen(),
            priceFen = priceFen,
            changeUnitFen = 0L,
            hint = hintText,
            lastEvent = lastEventText
        )
    }
}
