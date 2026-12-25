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
import android.os.IBinder
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.gs.payment.plugin.GeekPalette
import com.gs.payment.plugin.R
import com.gs.payment.plugin.receiver.StartPayReceiver
import com.gs.payment.plugin.utils.LanguageManager

object PayContract {
    const val EXTRA_ORDER_MONEY = "ORDER_MONEY"
    const val EXTRA_PRODUCT_NAME = "PRODUCT_NAME"
    const val EXTRA_SCAN_CODE = "SCAN_CODE"
}

/**
 * 常驻前台服务：收到支付请求后以 TYPE_APPLICATION_OVERLAY 显示确认弹窗，
 * 由操作员确认是否支付并开始制作。
 */
class PayKeepAliveService : Service() {

    private var windowManager: WindowManager? = null
    private var overlayView: View? = null
    private var countdownTimer: CountDownTimer? = null
    private var countdownText: TextView? = null

    private val showReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == SHOW_INPUT_ACTION) {
                showOverlay(
                    orderId = intent.getStringExtra("ORDER_ID") ?: "",
                    orderMoney = intent.getStringExtra(PayContract.EXTRA_ORDER_MONEY) ?: ""
                )
            }
        }
    }

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(LanguageManager.applyLocale(base))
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
        if (intent?.hasExtra("ORDER_ID") == true) {
            showOverlay(
                orderId = intent.getStringExtra("ORDER_ID") ?: "",
                orderMoney = intent.getStringExtra(PayContract.EXTRA_ORDER_MONEY) ?: ""
            )
        }
        return START_STICKY
    }

    private fun showOverlay(
        orderId: String,
        orderMoney: String
    ) {
        // 默认已同意悬浮窗权限，直接添加视图；失败由下方 try/catch 兜底
        removeOverlay()
        val root = buildOverlayView(localizedContext(), orderId, orderMoney)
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

    /** 服务长期存活，attachBaseContext 只在创建时生效；每次取文案时按最新语言重新应用 Locale。 */
    private fun localizedContext(): Context = LanguageManager.applyLocale(this)

    private fun buildOverlayView(
        ctx: Context,
        orderId: String,
        orderMoney: String
    ): View {
        val dp = { n: Int -> (ctx.resources.displayMetrics.density * n).toInt() }

        val root = FrameLayout(ctx).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            // 卡片以外的区域保持透明，不遮挡屏幕内容
            setBackgroundColor(android.graphics.Color.TRANSPARENT)
        }

        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_dialog_main)
            setPadding(dp(22), dp(32), dp(22), dp(32))
            elevation = dp(12).toFloat()
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                // 底部显示
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                val margin = dp(24)
                setMargins(margin, margin, margin, dp(120))
            }
        }

        val countdownView = TextView(ctx).apply {
            text = "${COUNTDOWN_SECONDS}s"
            textSize = 20f
            letterSpacing = 0.15f
            setTextColor(GeekPalette.NEON)
            setPadding(dp(8), 0, 0, 0)
            gravity = Gravity.END
        }
        countdownText = countdownView
        card.addView(
            LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, 0, 0, dp(18))
                addView(
                    TextView(ctx).apply {
                        text = ctx.getString(R.string.confirm_title)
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
                addView(countdownView)
            }
        )
        card.addView(
            View(ctx).apply {
                setBackgroundColor(GeekPalette.NEON)
                layoutParams = LinearLayout.LayoutParams(dp(42), dp(3)).apply {
                    bottomMargin = dp(36)
                }
            }
        )
        card.addView(
            TextView(ctx).apply {
                text = "${ctx.getString(R.string.price_label)}: $orderMoney"
                textSize = 40f
                letterSpacing = 0.15f
                setTextColor(GeekPalette.NEON)
                setPadding(0, dp(6), 0, dp(24))
            }
        )

        val buttonRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(28) }
        }

        buttonRow.addView(
            Button(ctx).apply {
                text = ctx.getString(R.string.btn_cancel)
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
                    0,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    1f
                ).apply { marginEnd = dp(12) }
                setOnClickListener {
                    sendResult(false, "user cancel", orderMoney, "", "", orderId)
                    removeOverlay()
                }
            }
        )

        buttonRow.addView(
            Button(ctx).apply {
                text = ctx.getString(R.string.btn_confirm)
                textSize = 22f
                letterSpacing = 0.12f
                isAllCaps = false
                setTextColor(GeekPalette.NEON)
                background = GradientDrawable().apply {
                    setColor(GeekPalette.FIELD)
                    cornerRadius = dp(10).toFloat()
                    setStroke(dp(1), GeekPalette.NEON)
                }
                setPadding(dp(16), dp(16), dp(16), dp(16))
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    1f
                )
                setOnClickListener {
                    Log.i(TAG, "Payment confirmed, start making. order=$orderId")
                    removeOverlay()
                    sendResult(true, localizedContext().getString(R.string.msg_pay_success_making), orderMoney, "", "", orderId)
                }
            }
        )
        card.addView(buttonRow)

        root.addView(card)
        return root
    }

    /** 右上角倒计时：超时未确认则自动取消支付。 */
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
                Log.i(TAG, "Countdown finished. order=$orderId")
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
        val ctx = localizedContext()
        val channelId = "pay_keepalive_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                channelId,
                ctx.getString(R.string.keepalive_channel_name),
                NotificationManager.IMPORTANCE_LOW
            )
            ctx.getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
        return NotificationCompat.Builder(ctx, channelId)
            .setContentTitle(ctx.getString(R.string.keepalive_title))
            .setContentText(ctx.getString(R.string.keepalive_text))
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    override fun onDestroy() {
        removeOverlay()
        unregisterReceiver(showReceiver)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "PaymentPlugin.Overlay"

        /** 开机/后台拉起常驻服务。 */
        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, PayKeepAliveService::class.java))
        }

        /**
         * 直接通过显式 Intent 传递订单信息并显示确认弹窗，避免开机后第一次广播丢失。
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
        private const val NOTIFICATION_ID = 1003
        private const val COUNTDOWN_SECONDS = 60
        private const val COUNTDOWN_MS = COUNTDOWN_SECONDS * 1_000L
    }
}
