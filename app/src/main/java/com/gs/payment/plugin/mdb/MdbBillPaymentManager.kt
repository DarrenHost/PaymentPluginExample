package com.gs.payment.plugin.mdb

import com.gs.lib.hw.payment.mdb.controller.MdbBillController
import com.gs.lib.hw.payment.mdb.event.MdbEvent
import com.gs.lib.hw.payment.mdb.event.MdbEventDispatcher
import com.gs.lib.hw.payment.mdb.model.BillConfig
import com.gs.lib.hw.payment.mdb.model.MdbDeviceState
import com.gs.payment.plugin.domain.LocalAccount
import com.gs.payment.plugin.receiver.BillOrderInfo
import com.gs.payment.plugin.receiver.PaymentBroadcast
import com.gs.payment.plugin.receiver.PaymentHttpNotifier
import com.gs.payment.plugin.utils.Logger
import com.gs.payment.plugin.utils.toYuanText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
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
 * MDB 纸币器支付管理：直接使用 lib-hw-payment-release.jar 中的纸币器库。
 *
 * P = 商品价，B = 本地账户余额，C = 本次纸币器实收，T = C + B。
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

    private val dispatcher = MdbEventDispatcher(hwLogger)
    private val bill = MdbBillController(HwMdbTransport, hwLogger)

    private val _uiState = MutableStateFlow(BillUiState())
    val uiState: StateFlow<BillUiState> = _uiState.asStateFlow()

    private var logListener: ((String) -> Unit)? = null
    private var observing = false

    private var flowState = PayFlowState.IDLE
    private var sessionOpen = false
    private var currentOrderId = ""
    private var currentProductName = ""
    private var priceFen = 0L
    private var cashFen = 0L
    private var totalFen = 0L
    private var hintText = ""
    private var lastEventText = ""
    private var paymentCallback: ((Boolean, String) -> Unit)? = null
    private var resultSent = false

    fun setLogListener(listener: ((String) -> Unit)?) {
        logListener = listener
    }

    /** 串口连接后注册事件分发并初始化纸币器。 */
    fun prepare() {
        if (observing) return
        observing = true
        HwMdbTransport.registerEventDispatcher(dispatcher)
        dispatcher.events.onEach { event ->
            when (event) {
                is MdbEvent.BillAccepted -> onBillAccepted(event)
                is MdbEvent.BillStatus -> {
                    if (event.statusByte != 0x09) {
                        val description = "纸币器状态字 0x${event.statusByte.toString(16).uppercase()}"
                        emitLog(description)
                        lastEventText = description
                    }
                    updateState()
                }
                else -> Unit
            }
        }.launchIn(scope)

        scope.launch {
            run waitForConnection@ {
                repeat(20) {
                    if (HwMdbTransport.isConnected()) return@waitForConnection
                    delay(100)
                }
            }
            runCatching { bill.initialize() }
                .onSuccess { cfg ->
                    emitLog("纸币器初始化完成: level=${cfg.featureLevel}, scale=${cfg.scalingFactor}, " +
                        "decimal=${cfg.decimalPlaces}, 找零单币=${bill.billUnitFen.toYuanText()}元")
                    updateState(config = cfg)
                }
                .onFailure { emitLog("纸币器初始化失败: ${it.message}") }
        }
    }

    private suspend fun onBillAccepted(event: MdbEvent.BillAccepted) = mutex.withLock {
        val description = "纸币上报 type=${event.typeKey}, path=${event.path}, " +
            "面额=${(bill.config?.billAmountFenMap?.get(event.typeKey) ?: 0L).toYuanText()}元"
        lastEventText = description
        val faceFen = bill.config?.billAmountFenMap?.get(event.typeKey) ?: 0L
        val before = bill.accumFen.get()

        if (!sessionOpen) {
            // 非支付会话内的投币直接沉淀到本地账户，避免资金丢失。
            bill.applyAccepted(event)
            val amount = bill.accumFen.get() - before
            bill.resetAccum()
            if (amount > 0) {
                val balance = LocalAccount.deposit(amount)
                emitLog("$description，非会话投币=${amount.toYuanText()}元已存入本地账户，" +
                    "余额=${balance.toYuanText()}元")
            } else {
                emitLog("$description，非会话投币未入账")
            }
            PaymentBroadcast.notifyBillAmount(faceFen)
            updateState()
            return
        }

        if (flowState != PayFlowState.WAIT_PAY) {
            // 会话仍开启但已停止收钞（BREWING/PAYOUT/SAVE_BALANCE/DONE），
            // 此时上报多为同一张纸币的迟到或重复事件；若再次入账，
            // 会把同一笔现金重复沉淀到本地账户。
            emitLog("$description，会话内非收钞阶段上报，已忽略以避免重复入账")
            updateState()
            return
        }

        bill.applyAccepted(event)
        val creditFen = bill.accumFen.get() - before
        cashFen = bill.accumFen.get()
        totalFen = cashFen + LocalAccount.getBalanceFen()
        emitLog("$description，有效入账=${creditFen.toYuanText()}元，" +
            "本次新投币 C=${cashFen.toYuanText()}元")
        PaymentBroadcast.notifyBillAmount(faceFen)
        updateState()

        if (creditFen > 0L) {
            PaymentHttpNotifier.notifyOrderInfo(
                BillOrderInfo(
                    balanceFen = LocalAccount.getBalanceFen(),
                    inputFen = creditFen,
                    orderId = currentOrderId,
                    productName = currentProductName,
                    priceFen = priceFen
                )
            )
        }

        if (creditFen > 0L && faceFen >= priceFen && !resultSent) {
            emitLog("读取面额 ${faceFen.toYuanText()}元 ≥ 商品价格 ${priceFen.toYuanText()}元，回传支付结果")
            sendResult(true, "支付成功，开始制作")
        }
        checkFunds()
    }

    /** 发起支付：读取本地余额 B，进入待支付并开启收钞通道。 */
    fun startPayment(
        orderId: String,
        productName: String,
        price: Long,
        onResult: (Boolean, String) -> Unit
    ) {
        scope.launch {
            currentOrderId = orderId
            currentProductName = productName
            if (!HwMdbTransport.isConnected()) {
                emitLog("发起支付失败: MDB串口未连接")
                paymentCallback = onResult
                resultSent = false
                sendResult(false, "MDB串口未连接")
                return@launch
            }
            mutex.withLock {
                priceFen = price
                cashFen = 0L
                totalFen = 0L
                paymentCallback = onResult
                resultSent = false
                sessionOpen = true

                val balance = LocalAccount.getBalanceFen()
                totalFen = balance
                hintText = "Balance ${balance.toYuanText()} yuan, remaining " +
                    "${(price - balance).coerceAtLeast(0L).toYuanText()} yuan"
                bill.resetAccum()
                transition(PayFlowState.WAIT_PAY,
                    "订单=$orderId, 商品价 P=${price.toYuanText()}元, " +
                    "本地余额 B=${balance.toYuanText()}元; $hintText")

                if (balance >= price) {
                    // 余额已足够支付商品，无需投钞，直接进入资金校验/制作。
                    checkFunds()
                } else {
                    runCatching {
                        bill.ensureReadyForCollect()
                        bill.startCollect()
                    }.onFailure {
                        sessionOpen = false
                        sendResult(false, "纸币器开启收钞失败: ${it.message}")
                        finishSession()
                    }
                }
            }
        }
    }

    /** 待支付阶段取消：只退本次新投币 C，本地余额 B 保留。 */
    fun cancelPayment() {
        scope.launch {
            mutex.withLock {
                when (flowState) {
                    PayFlowState.WAIT_PAY -> {
                        sessionOpen = false
                        refundCash()
                        sendResult(false, "支付已取消")
                        finishSession()
                    }
                    PayFlowState.BREWING -> {
                        stopCollecting("取消支付")
                        emitLog("制作中，已发送停止收钞指令")
                    }
                    else -> {
                        stopCollecting("取消支付")
                        emitLog("当前状态 $flowState，已发送停止收钞指令")
                    }
                }
            }
        }
    }

    /** 制作反馈：成功→结算找零；失败→全额退款。 */
    fun finishPayment(success: Boolean) {
        scope.launch {
            mutex.withLock {
                when (flowState) {
                    PayFlowState.BREWING -> {
                        if (success) payout() else refundCash()
                        finishSession()
                    }
                    PayFlowState.WAIT_PAY -> {
                        if (!success) {
                            sessionOpen = false
                            refundCash()
                            sendResult(false, "制作失败，已退款")
                            finishSession()
                        } else {
                            emitLog("尚未完成支付，忽略制作成功反馈")
                        }
                    }
                    else -> emitLog("当前状态 $flowState 忽略制作反馈")
                }
            }
        }
    }

    private suspend fun checkFunds() {
        transition(PayFlowState.CHECK, "资金校验: C=$cashFen, B=${LocalAccount.getBalanceFen()}, P=$priceFen")
        totalFen = cashFen + LocalAccount.getBalanceFen()
        if (totalFen < priceFen) {
            val short = priceFen - totalFen
            hintText = "Balance ${LocalAccount.getBalanceFen().toYuanText()} yuan, " +
                "remaining ${short.toYuanText()} yuan"
            transition(PayFlowState.WAIT_PAY, "T=$totalFen < P=$priceFen; $hintText")
            return
        }

        // 资金充足：本地余额进入本次交易，剩余金额在结算阶段以现金或账户形式归还。
        LocalAccount.setBalanceFen(0L)
        runCatching { bill.stopCollect() }
        transition(PayFlowState.BREWING, "T=$totalFen ≥ P=$priceFen，扣除本地余额并开始制作")
        sendResult(true, "支付成功，开始制作")
    }

    private suspend fun payout() {
        val change = (totalFen - priceFen).coerceAtLeast(0L)
        transition(PayFlowState.PAYOUT, "结算找零: R = T - P = ${change.toYuanText()}元")
        settle(change)
    }

    private suspend fun refundCash() {
        stopCollecting("退款前停止收钞")
        transition(PayFlowState.REFUND, "全额退款: 应退本次新投币 C=${cashFen.toYuanText()}元")
        settle(cashFen)
    }

    private suspend fun stopCollecting(reason: String) {
        runCatching { bill.stopCollect() }
            .onSuccess { emitLog("已发送停止收钞指令: $reason") }
            .onFailure { emitLog("停止收钞指令失败($reason): ${it.message}") }
    }

    /** 找零/退款失败的剩余金额写入本地账户，并记录异常。 */
    private suspend fun settle(amountFen: Long) {
        val dispensed = if (amountFen > 0L) {
            runCatching { bill.executeChange(amountFen) }.getOrDefault(0L)
        } else {
            0L
        }
        val remainder = amountFen - dispensed
        if (remainder > 0L) {
            transition(PayFlowState.SAVE_BALANCE,
                "找零/退款失败，剩余 ${remainder.toYuanText()}元（应退=${amountFen.toYuanText()}元，" +
                "实退=${dispensed.toYuanText()}元）写入本地账户")
            val balance = LocalAccount.deposit(remainder)
            emitLog("异常记录: 交易未结清金额=${remainder.toYuanText()}元，已沉淀到本地账户，" +
                "当前余额=${balance.toYuanText()}元")
        } else {
            emitLog("资金结清: 应退=${amountFen.toYuanText()}元，实退=${dispensed.toYuanText()}元")
        }
        transition(PayFlowState.DONE, "交易结束")
    }

    private fun finishSession() {
        sessionOpen = false
        currentOrderId = ""
        currentProductName = ""
        priceFen = 0L
        cashFen = 0L
        totalFen = 0L
        hintText = ""
        lastEventText = ""
        bill.resetAccum()
        transition(PayFlowState.IDLE, "回到空闲，等待下一笔支付")
    }

    fun close() {
        scope.launch {
            mutex.withLock {
                runCatching { bill.stopCollect() }
            }
        }
        HwMdbTransport.unregisterEventDispatcher()
        observing = false
        sessionOpen = false
        paymentCallback = null
        hintText = ""
        transition(PayFlowState.IDLE, "会话关闭")
    }

    private fun transition(next: PayFlowState, reason: String) {
        flowState = next
        emitLog("[$next] $reason")
        updateState()
    }

    /** 回传支付结果，一次会话只发送一次。StartPayReceiver 内部调用 sendResult 发送广播。 */
    private fun sendResult(success: Boolean, message: String) {
        if (resultSent) return
        val callback = paymentCallback ?: return
        resultSent = true
        paymentCallback = null
        callback(success, message)
        emitLog("回传支付结果: success=$success, message=$message")
    }

    private fun emitLog(message: String) {
        Logger.i(TAG, message)
        logListener?.invoke(message)
    }

    private fun updateState(
        state: MdbDeviceState = bill.state,
        config: BillConfig? = bill.config,
        amount: Long = cashFen,
        changeUnitFen: Long = bill.billUnitFen,
        hint: String = hintText,
        lastEvent: String = lastEventText
    ) {
        _uiState.value = BillUiState(
            payState = flowState,
            state = state,
            config = config,
            accumulatedFen = amount,
            balanceFen = LocalAccount.getBalanceFen(),
            priceFen = priceFen,
            changeUnitFen = changeUnitFen,
            hint = hint,
            lastEvent = lastEvent
        )
    }
}
