package com.gs.payment.plugin.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.CountDownTimer
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.gs.lib.hw.payment.params.PayType
import com.gs.payment.plugin.GeekPalette
import com.gs.payment.plugin.R
import com.gs.payment.plugin.domain.LocalAccount
import com.gs.payment.plugin.mdb.MdbBillPaymentManager
import com.gs.payment.plugin.receiver.StartPayReceiver
import com.gs.payment.plugin.utils.PaymentSettings
import com.gs.payment.plugin.utils.toYuanText
import java.math.BigDecimal
import java.math.RoundingMode

object PayContract {
    const val EXTRA_ORDER_MONEY = "ORDER_MONEY"
    const val EXTRA_PRODUCT_NAME = "PRODUCT_NAME"
    const val EXTRA_SCAN_CODE = "SCAN_CODE"
}

/**
 * Functional verification helper: persistent foreground service.
 * Android 12+ blocks starting activities or foreground services from the background, so this uses
 * TYPE_APPLICATION_OVERLAY to show the payment method list when a payment request arrives.
 */
class PayKeepAliveService : Service() {

    private var windowManager: WindowManager? = null
    private var overlayView: View? = null
    private var countdownTimer: CountDownTimer? = null
    private var countdownText: TextView? = null
    private var balanceOverlayView: View? = null
    private var balanceText: TextView? = null
    private var balanceClickCount = 0
    private var lastBalanceClickTime = 0L
    private val balanceRefreshHandler = Handler(Looper.getMainLooper())
    private val balanceRefreshRunnable = object : Runnable {
        override fun run() {
            updateBalanceText()
            balanceRefreshHandler.postDelayed(this, BALANCE_REFRESH_INTERVAL_MS)
        }
    }

    private val showReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == SHOW_INPUT_ACTION) {
                showOverlay(
                    orderId = intent.getStringExtra("ORDER_ID") ?: "",
                    orderMoney = intent.getStringExtra(PayContract.EXTRA_ORDER_MONEY) ?: "",
                    productName = intent.getStringExtra(PayContract.EXTRA_PRODUCT_NAME) ?: "",
                    scanCode = intent.getStringExtra(PayContract.EXTRA_SCAN_CODE) ?: ""
                )
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WindowManager::class.java)
        ContextCompat.registerReceiver(
            this,
            showReceiver,
            IntentFilter(SHOW_INPUT_ACTION),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIFICATION_ID, buildNotification())
        if (intent?.action == ACTION_SET_BALANCE_OVERLAY) {
            val enabled = intent.getBooleanExtra(EXTRA_BALANCE_OVERLAY_ENABLED, true)
            if (enabled) showBalanceOverlay() else removeBalanceOverlay()
            return START_STICKY
        }
        if (PaymentSettings.isBalanceOverlayEnabled()) showBalanceOverlay() else removeBalanceOverlay()
        if (intent?.hasExtra("ORDER_ID") == true) {
            showOverlay(
                orderId = intent.getStringExtra("ORDER_ID") ?: "",
                orderMoney = intent.getStringExtra(PayContract.EXTRA_ORDER_MONEY) ?: "",
                productName = intent.getStringExtra(PayContract.EXTRA_PRODUCT_NAME) ?: "",
                scanCode = intent.getStringExtra(PayContract.EXTRA_SCAN_CODE) ?: ""
            )
        }
        return START_STICKY
    }

    private fun showOverlay(
        orderId: String,
        orderMoney: String,
        productName: String,
        scanCode: String
    ) {
        if (!Settings.canDrawOverlays(this)) {
            sendResult(false, "no overlay permission", orderMoney, "", "", orderId)
            return
        }
        removeOverlay()
        val root = buildOverlayView(orderId, orderMoney, productName, scanCode)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else
                WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            android.graphics.PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.CENTER }
        overlayView = root
        try {
            windowManager?.addView(root, params)
            startCountdown(orderId, orderMoney)
        } catch (t: Throwable) {
            stopCountdown()
            sendResult(false, "add overlay failed: ${t.message}", orderMoney, "", "", orderId)
        }
    }

    /** 底部居中的本地余额悬浮框，连续点击 5 次关闭；再次启动服务时重新显示。 */
    private fun showBalanceOverlay() {
        if (!Settings.canDrawOverlays(this)) return
        if (balanceOverlayView != null) {
            updateBalanceText()
            return
        }
        val dp = { n: Int -> (resources.displayMetrics.density * n).toInt() }
        val textView = TextView(this).apply {
            textSize = 18f
            setTextColor(GeekPalette.NEON)
            maxLines = 1
            setPadding(dp(14), dp(7), dp(14), dp(7))
        }
        balanceText = textView
        updateBalanceText()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                setColor(GeekPalette.PANEL)
                cornerRadius = dp(16).toFloat()
            }
            addView(textView)
            setOnClickListener {
                val now = SystemClock.uptimeMillis()
                if (now - lastBalanceClickTime > BALANCE_CLICK_RESET_MS) {
                    balanceClickCount = 0
                }
                lastBalanceClickTime = now
                balanceClickCount++
                updateBalanceText()
                if (balanceClickCount >= BALANCE_CLOSE_CLICKS) {
                    Log.i(TAG, "Balance overlay closed after $balanceClickCount clicks")
                    removeBalanceOverlay()
                }
            }
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else
                WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            android.graphics.PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dp(28)
        }
        balanceOverlayView = root
        try {
            windowManager?.addView(root, params)
            balanceRefreshHandler.removeCallbacks(balanceRefreshRunnable)
            balanceRefreshHandler.postDelayed(balanceRefreshRunnable, BALANCE_REFRESH_INTERVAL_MS)
        } catch (t: Throwable) {
            Log.w(TAG, "add balance overlay failed: ${t.message}")
            balanceOverlayView = null
        }
    }

    private fun updateBalanceText() {
        balanceText?.text = "Депозит:${LocalAccount.getBalanceFen().toYuanText()}сум"
    }

    private fun removeBalanceOverlay() {
        balanceRefreshHandler.removeCallbacks(balanceRefreshRunnable)
        balanceOverlayView?.let {
            try {
                windowManager?.removeView(it)
            } catch (_: Throwable) {
            }
            balanceOverlayView = null
        }
        balanceText = null
        balanceClickCount = 0
        lastBalanceClickTime = 0L
    }

    private fun buildOverlayView(
        orderId: String,
        orderMoney: String,
        productName: String,
        scanCode: String
    ): View {
        val dp = { n: Int -> (resources.displayMetrics.density * n).toInt() }

        val root = FrameLayout(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            // 卡片以外的区域保持透明，不遮挡屏幕内容
            setBackgroundColor(android.graphics.Color.TRANSPARENT)
        }

        // 卡片高度自适应内容，区块间距使用固定值
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(GeekPalette.PANEL)
                cornerRadius = dp(20).toFloat()
                setStroke(dp(1), GeekPalette.NEON_DIM)
            }
            setPadding(dp(22), dp(32), dp(22), dp(32))
            elevation = dp(12).toFloat()
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                // 底部显示，位于余额悬浮框（y=28dp）上方
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                val margin = dp(24)
                // 与底部余额悬浮框拉开距离
                setMargins(margin, margin, margin, dp(120))
            }
        }

        val countdownView = TextView(this).apply {
            text = "${COUNTDOWN_SECONDS}s"
            textSize = 20f
            letterSpacing = 0.15f
            setTextColor(GeekPalette.NEON)
            setPadding(dp(8), 0, 0, 0)
            gravity = Gravity.END
        }
        countdownText = countdownView
        val balanceView = TextView(this).apply {
            text = "Депозит:${LocalAccount.getBalanceFen().toYuanText()}сум"
            textSize = 26f
            letterSpacing = 0.15f
            setTextColor(GeekPalette.TEXT_SECONDARY)
            maxLines = 1
            setPadding(0, 0, dp(25), 0)
        }
        card.addView(
            LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, 0, 0, dp(18))
                addView(
                    TextView(this@PayKeepAliveService).apply {
                        text = "Select Payment Method"
                        textSize = 28f
                        letterSpacing = 0.15f
                        setTextColor(GeekPalette.TEXT_PRIMARY)
                        layoutParams = LinearLayout.LayoutParams(
                            0,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            1f
                        )
                    }
                )
                // 倒计时左侧显示当前本地账户余额
                addView(balanceView)
                addView(countdownView)
            }
        )
        card.addView(
            View(this).apply {
                setBackgroundColor(GeekPalette.NEON)
                layoutParams = LinearLayout.LayoutParams(dp(42), dp(3)).apply {
                    bottomMargin = dp(36)
                }
            }
        )

        fun addInfo(label: String) {
            card.addView(
                TextView(this).apply {
                    text = label
                    textSize = 20f
                    letterSpacing = 0.15f
                    setTextColor(GeekPalette.TEXT_SECONDARY)
                    setPadding(0, 0, 0, dp(16))
                }
            )
        }

        card.addView(
            TextView(this).apply {
                text = "CyM$orderMoney"
                textSize = 40f
                letterSpacing = 0.15f
                setTextColor(GeekPalette.NEON)
                setPadding(0, dp(6), 0, dp(24))
            }
        )
        if (productName.isNotBlank()) addInfo("Product: $productName")
        if (scanCode.isNotBlank()) addInfo("Scan: $scanCode")

        fun addPaymentOption(title: String, method: String, iconRes: Int) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(20), dp(26), dp(20), dp(26))
                background = GradientDrawable().apply {
                    setColor(GeekPalette.FIELD)
                    cornerRadius = dp(12).toFloat()
                    setStroke(dp(1), GeekPalette.NEON_DIM)
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(28) }
                setOnClickListener {
                    Log.i(TAG, "Payment method selected: $method")
                    removeOverlay()
                    startMdbPayment(method, orderId, orderMoney, productName)
                }
            }

            row.addView(
                ImageView(this).apply {
                    setImageResource(iconRes)
                    setColorFilter(GeekPalette.NEON)
                    layoutParams = LinearLayout.LayoutParams(dp(36), dp(36)).apply {
                        marginEnd = dp(18)
                    }
                    contentDescription = title
                }
            )

            val texts = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            texts.addView(
                TextView(this).apply {
                    text = title
                    textSize = 24f
                    letterSpacing = 0.15f
                    setTextColor(GeekPalette.TEXT_PRIMARY)
                }
            )
            row.addView(texts)
            row.addView(
                TextView(this).apply {
                    text = "›"
                    textSize = 36f
                    setTextColor(GeekPalette.NEON)
                    setPadding(dp(8), 0, 0, 0)
                }
            )
            card.addView(row)
        }

        addPaymentOption("Оплата наличными", METHOD_CASH, R.mipmap.ic_pay_cash)
        addPaymentOption("Оплата картой", METHOD_CARD, R.mipmap.ic_pay_card)

        card.addView(
            Button(this).apply {
                text = "Cancel"
                textSize = 22f
                letterSpacing = 0.12f
                isAllCaps = false
                setTextColor(GeekPalette.DANGER)
                background = GradientDrawable().apply {
                    setColor(GeekPalette.FIELD)
                    cornerRadius = dp(10).toFloat()
                    setStroke(dp(1), GeekPalette.DANGER)
                }
                setPadding(dp(16), dp(16), dp(16), dp(16))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(32) }
                setOnClickListener {
                    MdbBillPaymentManager.cancelPayment()
                    sendResult(false, "user cancel", orderMoney, "", "", orderId)
                    removeOverlay()
                }
            }
        )

        root.addView(card)
        return root
    }

    private fun startMdbPayment(
        method: String,
        orderId: String,
        orderMoney: String,
        productName: String
    ) {
        val amountFen = parseAmountFen(orderMoney)
        if (amountFen <= 0L) {
            sendResult(false, "invalid orderMoney", orderMoney, "", "", orderId)
            return
        }
        val payType = if (method == METHOD_CARD) PayType.CARD else PayType.CASH
        Log.i(TAG, "Start MDB payment. type=$payType, order=$orderId, amountFen=$amountFen")
        MdbBillPaymentManager.startPayment(
            orderId = orderId,
            productName = productName,
            price = amountFen,
            onResult = { success, message ->
                sendResult(success, message, orderMoney, "", "", orderId)
            },
            method = payType
        )
    }

    private fun parseAmountFen(value: String): Long = try {
        BigDecimal(value)
            .movePointRight(2)
            .setScale(0, RoundingMode.HALF_UP)
            .toLong()
    } catch (e: Exception) {
        Log.w(TAG, "Invalid amount: $value", e)
        0L
    }

    /** 右上角倒计时：超时未选择支付方式则自动取消支付。 */
    private fun startCountdown(orderId: String, orderMoney: String) {
        stopCountdown()
        val timerText = countdownText ?: return
        timerText.text = "${COUNTDOWN_SECONDS}s"
        countdownTimer = object : CountDownTimer(COUNTDOWN_MS, 1_000L) {
            override fun onTick(millisUntilFinished: Long) {
                timerText.text = "${(millisUntilFinished + 999L) / 1_000L}s"
            }

            override fun onFinish() {
                timerText.text = "0s"
                Log.i(TAG, "Countdown finished, cancel payment. order=$orderId")
                MdbBillPaymentManager.cancelPayment()
                sendResult(false, "payment timeout", orderMoney, "", "", orderId)
                removeOverlay()
            }
        }.start()
    }

    private fun stopCountdown() {
        countdownTimer?.cancel()
        countdownTimer = null
    }

    private fun removeOverlay() {
        stopCountdown()
        overlayView?.let {
            try {
                windowManager?.removeView(it)
            } catch (_: Throwable) {
            }
            overlayView = null
        }
    }

    private fun sendResult(
        success: Boolean,
        message: String,
        money: String,
        account: String,
        password: String,
        orderId: String
    ) {
        val out = Intent(StartPayReceiver.RESULT_ACTION)
            .putExtra("STATE", if (success) "success" else "fail")
            .putExtra("MESSAGE", message)
            .putExtra("MONEY", money)
            .putExtra("ACCOUNT", account)
            .putExtra("PASSWORD", password)
            .putExtra("ORDER_ID", orderId)
        sendBroadcast(out)
    }

    private fun buildNotification(): Notification {
        val channelId = "pay_keepalive_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                channelId,
                "Payment Keep-Alive Service",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
        return NotificationCompat.Builder(this, channelId)
            .setContentTitle("Payment Keep-Alive Enabled")
            .setContentText("Choose a payment method when a payment request arrives in the background")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    override fun onDestroy() {
        removeOverlay()
        removeBalanceOverlay()
        unregisterReceiver(showReceiver)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "PaymentPlugin.Overlay"

        /** 开机/后台拉起常驻服务，确保余额悬浮框先恢复显示。 */
        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, PayKeepAliveService::class.java))
        }

        /**
         * 直接通过显式 Intent 传递订单信息并显示支付悬浮框。
         * 不再依赖广播：服务首次创建时 onStartCommand 一定会收到该 Intent，避免开机后第一次丢失。
         */
        fun showPayment(
            context: Context,
            orderId: String,
            orderMoney: String,
            productName: String,
            scanCode: String
        ) {
            val intent = Intent(context, PayKeepAliveService::class.java)
                .putExtra("ORDER_ID", orderId)
                .putExtra(PayContract.EXTRA_ORDER_MONEY, orderMoney)
                .putExtra(PayContract.EXTRA_PRODUCT_NAME, productName)
                .putExtra(PayContract.EXTRA_SCAN_CODE, scanCode)
            ContextCompat.startForegroundService(context, intent)
        }

        const val SHOW_INPUT_ACTION = "com.coffeeji.payment.plugin.SHOW_INPUT_ACTION"
        const val ACTION_SET_BALANCE_OVERLAY = "com.gs.payment.plugin.ACTION_SET_BALANCE_OVERLAY"
        const val EXTRA_BALANCE_OVERLAY_ENABLED = "BALANCE_OVERLAY_ENABLED"
        const val LOG_ACTION = "com.gs.payment.plugin.LOG_ACTION"
        const val LOG_MESSAGE_KEY = "LOG_MESSAGE_KEY"
        const val METHOD_CASH = "CASH"
        const val METHOD_CARD = "CARD"
        private const val NOTIFICATION_ID = 1003
        private const val COUNTDOWN_SECONDS = 60
        private const val COUNTDOWN_MS = COUNTDOWN_SECONDS * 1_000L
        private const val BALANCE_CLOSE_CLICKS = 5
        private const val BALANCE_CLICK_RESET_MS = 1_500L
        private const val BALANCE_REFRESH_INTERVAL_MS = 1_000L
    }
}
