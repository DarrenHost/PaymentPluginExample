package com.gs.payment.plugin.mdb

import com.gs.lib.hw.common.callback.Callback
import com.gs.lib.hw.common.communication.OnConnectListener
import com.gs.lib.hw.common.communication.embedded.DelimiterStickPacketHandle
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
import com.gs.payment.plugin.domain.LocalAccount
import com.gs.payment.plugin.receiver.BillOrderInfo
import com.gs.payment.plugin.receiver.PaymentBroadcast
import com.gs.payment.plugin.receiver.PaymentHttpNotifier
import com.gs.payment.plugin.utils.Logger
import com.gs.payment.plugin.utils.PaymentSettings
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

/** 当前设备只有纸币器和刷卡器，不启用硬币器。 */
private const val COIN_DEVICE_SUPPORTED = false

/** 支付状态机：空闲、等待支付、冲泡中、支付中、退款中、保存余额、完成。 */
enum class PayFlowState {
    IDLE,
    WAIT_PAY,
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

    private val hwLogger = Logger.hw(TAG)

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
    private var balanceChargedFen = 0L
    private var balancePaymentNotified = false
    private var hardwarePaymentStarted = false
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
            ConnectConfig(path, 9600, DelimiterStickPacketHandle(), 500L, 20L),
            PayVersion.MDB,
            changeEnabled = false
        )
        val payment = HardwarePayment.create(config)
        hardware = payment

        emitLog("硬件支付初始化: 串口=$path, 协议=${PayVersion.MDB}, 投币器=${if (COIN_DEVICE_SUPPORTED) "启用" else "不启用"}")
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
                balanceChargedFen = 0L
                balancePaymentNotified = false
                hardwarePaymentStarted = false
                settlementDone = false
                // 本地余额抵扣：现金与刷卡各自独立开关，关闭时该支付方式不使用余额
                val balanceOffsetEnabled = if (method == PayType.CASH) {
                    PaymentSettings.isCashBalanceOffsetEnabled()
                } else {
                    PaymentSettings.isCardBalanceOffsetEnabled()
                }
                startBalanceFen = if (balanceOffsetEnabled) LocalAccount.getBalanceFen() else 0L
                totalFen = startBalanceFen

                hintText = "Balance ${startBalanceFen.toYuanText()} yuan, remaining " +
                        "${(price - startBalanceFen).coerceAtLeast(0L).toYuanText()} yuan"
                transition(
                    PayFlowState.WAIT_PAY,
                    "订单=$orderId, 支付方式=$method, 商品价 P=${price.toYuanText()}元, " +
                            "本地余额 B=${startBalanceFen.toYuanText()}元; $hintText"
                )

                if (startBalanceFen >= price) {
                    // 余额足够：现金/刷卡都直接制作，不进入 MDB 硬件流程。
                    val remaining = startBalanceFen - price
                    LocalAccount.setBalanceFen(remaining)
                    balanceChargedFen = price
                    notifyBalancePayment(price)
                    awaitingFinish = true
                    changeFen = 0L
                    transition(
                        PayFlowState.BREWING,
                        "余额支付（方式=$payType）P=${price.toYuanText()}元，" +
                                "剩余余额=${remaining.toYuanText()}元"
                    )
                    sendResult(true, "支付成功，开始制作")
                    return@withLock
                }

                dueFen = price - startBalanceFen
                hardwarePaymentStarted = true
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
                    val paidAmount = if (COIN_DEVICE_SUPPORTED) {
                        data.realPayQty ?: data.payQty ?: dueFen
                    } else {
                        (data.billQty ?: 0L) + (data.cardQty ?: 0L)
                    }
                    cashFen = paidAmount.coerceAtLeast(0L)
                    totalFen = cashFen + startBalanceFen
                    changeFen = if (payType == PayType.CASH) {
                        (totalFen - priceFen).coerceAtLeast(0L)
                    } else {
                        0L
                    }

                    if (payType == PayType.CASH) {
                        LocalAccount.setBalanceFen(0L)
                        balanceChargedFen = startBalanceFen
                        notifyBalancePayment(startBalanceFen)
                    }
                    awaitingFinish = true
                    emitLog("硬件支付完成: 订单=$orderId, 方式=$payType, 实收 C=${cashFen.toYuanText()}元, " +
                            "应找零 R=${changeFen.toYuanText()}元")
                    transition(PayFlowState.BREWING, "累计到账=${totalFen.toYuanText()}元（现金+余额抵扣），等待制作反馈")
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
                    settle(cashFen, 0L, "退款")
                    finishSession()
                }
            }
        }
    }

    /** 纸币支付时把本次余额抵扣金额也记录到 PaymentHttpNotifier，每笔订单只记录一次。 */
    private fun notifyBalancePayment(amountFen: Long) {
        if (payType != PayType.CASH || amountFen <= 0L || balancePaymentNotified) return
        balancePaymentNotified = true
        emitLog("HTTP订单信息通知（余额支付）: ${amountFen.toYuanText()}元")
        PaymentHttpNotifier.notifyOrderInfo(
            BillOrderInfo(
                balanceFen = LocalAccount.getBalanceFen(),
                inputFen = amountFen,
                orderId = currentOrderId,
                productName = currentProductName,
                priceFen = priceFen,
                payType = payType.name
            )
        )
    }

    private fun amountCallback() = object : Callback<PayAmountResponse> {
        override fun onCall(data: PayAmountResponse) {
            val amount = if (COIN_DEVICE_SUPPORTED) {
                data.sum()
            } else {
                data.billQty + data.cardQty
            }.coerceAtLeast(0L)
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
                                priceFen = priceFen,
                                payType = payType.name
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

                if (!hardwarePaymentStarted) {
                    finishLocalPayment(false)
                    return@withLock
                }

                val payment = hardware
                if (payment == null) {
                    restoreBalanceIfNeeded()
                    settle(cashFen, 0L, "退款")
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
                                    transition(PayFlowState.DONE, "交易结束")
                                } else {
                                    settle(cashFen, 0L, "退款")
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
                                settle(cashFen, 0L, "退款")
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

                if (!hardwarePaymentStarted) {
                    // 纯余额支付没有硬件会话，不需要调用 finishTransaction。
                    finishLocalPayment(success)
                    return@withLock
                }

                val payment = hardware
                if (payment == null) {
                    if (!success) restoreBalanceIfNeeded()
                    settle(
                        if (success) changeFen else cashFen,
                        0L,
                        if (success) "找零" else "退款"
                    )
                    finishSession()
                    return@withLock
                }

                val expected = if (success) changeFen else cashFen
                val action = if (success) "找零" else "退款"
                val params = PayFinishParams(
                    success,
                    null,
                    0L,
                    payType,
                    SettlementMoment.ON_COMPLETE,
                    1
                )
                emitLog("提交硬件结算: 方式=$payType, success=$success, 应$action=${expected.toYuanText()}元")
                payment.finishTransaction(params, object : Callback<Boolean> {
                    override fun onCall(data: Boolean) {
                        scope.launch {
                            mutex.withLock {
                                if (!success) restoreBalanceIfNeeded()
                                settle(expected, if (data) expected else 0L, action)
                                finishSession()
                            }
                        }
                    }

                    override fun onFailure(exception: Exception) {
                        scope.launch {
                            mutex.withLock {
                                if (!COIN_DEVICE_SUPPORTED && success && expected > 0L) {
                                    emitLog("未配置投币器，找零未完成: ${exception.message}；" +
                                            if (payType == PayType.CASH) "未退金额转入本地账户"
                                            else "刷卡金额未写入本地账户")
                                } else {
                                    emitLog("硬件结算失败: ${exception.message}")
                                }
                                if (!success) restoreBalanceIfNeeded()
                                settle(expected, 0L, action)
                                finishSession()
                            }
                        }
                    }
                })
            }
        }
    }

    /** 交易取消或失败时，把本次实际扣除的本地余额还回账户。 */
    private fun restoreBalanceIfNeeded() {
        if (balanceChargedFen <= 0L) return
        val charged = balanceChargedFen
        balanceChargedFen = 0L
        val balance = LocalAccount.deposit(charged)
        emitLog("本地余额: 恢复=${charged.toYuanText()}元, " +
                "当前余额=${balance.toYuanText()}元")
    }

    /** 纯余额支付：没有硬件找零/退款，直接结束本地会话。 */
    private fun finishLocalPayment(success: Boolean) {
        if (success) {
            emitLog("余额支付完成，当前余额=${LocalAccount.getBalanceFen().toYuanText()}元")
        } else {
            restoreBalanceIfNeeded()
            transition(PayFlowState.REFUND, "余额支付取消/失败，余额已恢复")
        }
        transition(PayFlowState.DONE, "交易结束")
        finishSession()
    }

    private fun settle(amountFen: Long, dispensedFen: Long, action: String) {
        if (settlementDone) return
        settlementDone = true

        if (amountFen <= 0L && dispensedFen <= 0L) {
            transition(PayFlowState.DONE, "无需$action，交易结清")
            return
        }

        val remainder = (amountFen - dispensedFen).coerceAtLeast(0L)
        val nextState = when {
            remainder > 0L -> PayFlowState.SAVE_BALANCE
            action == "退款" -> PayFlowState.REFUND
            else -> PayFlowState.PAYOUT
        }

        when {
            remainder > 0L && payType == PayType.CASH -> {
                val balance = LocalAccount.deposit(remainder)
                transition(
                    nextState,
                    "未结清: 应=${amountFen.toYuanText()}元, 实=${dispensedFen.toYuanText()}元, " +
                            "未退=${remainder.toYuanText()}元已转入本地账户, 当前余额=${balance.toYuanText()}元"
                )
            }
            remainder > 0L -> {
                transition(
                    nextState,
                    "未结清: 应=${amountFen.toYuanText()}元, 实=${dispensedFen.toYuanText()}元, " +
                            "刷卡金额未写入本地账户"
                )
            }
            else -> {
                transition(
                    nextState,
                    "$action: 应=${amountFen.toYuanText()}元, 实=${dispensedFen.toYuanText()}元"
                )
            }
        }
        transition(PayFlowState.DONE, "交易结束")
    }

    private fun finishSession() {
        sessionOpen = false
        awaitingFinish = false
        balanceChargedFen = 0L
        hardwarePaymentStarted = false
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
