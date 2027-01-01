package com.gs.payment.plugin

import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.await
import com.gs.payment.plugin.domain.LocalAccount
import com.gs.payment.plugin.mdb.MdbBillPaymentManager
import com.gs.payment.plugin.receiver.BillOrderInfo
import com.gs.payment.plugin.receiver.PaymentHttpNotifier
import com.gs.payment.plugin.service.PayKeepAliveService
import com.gs.payment.plugin.service.PaymentService
import com.gs.payment.plugin.utils.HttpAmountConfig
import com.gs.payment.plugin.utils.Logger
import com.gs.payment.plugin.utils.PaymentSettings
import com.gs.payment.plugin.utils.SerialPortConfig
import com.gs.payment.plugin.utils.toYuanText
import com.gs.payment.plugin.work.MonitoringWorker
import com.ok.serialport.jni.SerialPortFinder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit


class MainActivity : ComponentActivity() {
    companion object {
        private const val TAG = "MainActivity"
        const val LOG_ACTION = "com.gs.payment.plugin.LOG_ACTION"
        const val LOG_MESSAGE_KEY = "LOG_MESSAGE_KEY"
    }

    private var logState: MutableList<String>? = null
    private val receiver: BroadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            intent?.let {
                if (LOG_ACTION == intent.action) {
                    val logMessage = intent.getStringExtra(LOG_MESSAGE_KEY)
                    logMessage?.let {
                        addLogMessage(logMessage)
                    }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setContent {
            val logList = remember { mutableStateListOf<String>() }
            logState = logList

            ScrollableLogApp(logList)
        }
        MdbBillPaymentManager.setLogListener { message ->
            runOnUiThread { addLogMessage(message) }
        }
        val filter = IntentFilter(LOG_ACTION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(receiver, filter)
        }

        // Start PaymentService (if not running)
        startPaymentServiceIfNeeded()
        
        // Start MonitoringWorker (if not running)
        startMonitoringWorkerIfNeeded()

        // 悬浮窗权限
        requestOverlayPermission()
        // 常驻前台服务
        toggleKeepAliveService()
    }
    /**
     * 启用常驻前台服务。常驻后，插件在后台收到 PAY_ACTION 广播时
     */
    private fun toggleKeepAliveService() {
        val intent = Intent(this, PayKeepAliveService::class.java)
        ContextCompat.startForegroundService(this, intent)
    }

    /**
     * 跳转到系统“在其他应用上层显示”设置页，授予 SYSTEM_ALERT_WINDOW 权限。
     * 悬浮窗弹窗依赖该权限；Android 6+ 需用户手动授予。
     */
    private fun requestOverlayPermission() {
        if (Settings.canDrawOverlays(this)) {
            addLogMessage("悬浮窗权限已授予")
        } else {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        }
    }
    override fun onDestroy() {
        super.onDestroy()
        MdbBillPaymentManager.setLogListener(null)
        unregisterReceiver(receiver)
        // 用户主动退出应用：停止服务并关闭串口，避免硬件被长期占用
        if (isFinishing) {
            PaymentSettings.setServiceDisabledByUser(true)
            stopService(Intent(this, PayKeepAliveService::class.java))
            PaymentService.stop(this)
        }
    }

    fun addLogMessage(message: String) {
        val timestamp = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        val logEntry = "[$timestamp] $message"

        logState?.add(logEntry)
    }

    fun clearLogMessages() {
        logState?.clear()
    }

    /**
     * Start PaymentService (if not already running)
     */
    private fun startPaymentServiceIfNeeded() {
        if (!isPaymentServiceRunning()) {
            Logger.i(TAG, "PaymentService is not running. Starting service")
            PaymentService.start(this)
        } else {
            Logger.i(TAG, "PaymentService is already running")
        }
    }

    /**
     * Check whether PaymentService is running
     */
    private fun isPaymentServiceRunning(): Boolean {
        return try {
            val activityManager = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val runningServices = activityManager.getRunningServices(Integer.MAX_VALUE)
            val serviceClassName = PaymentService::class.java.name
            runningServices.any { serviceInfo ->
                serviceInfo.service.className == serviceClassName
            }
        } catch (e: Exception) {
            Logger.e(TAG, "Failed to check PaymentService running status", e)
            false
        }
    }

    /**
     * Start MonitoringWorker (if not running)
     */
    private fun startMonitoringWorkerIfNeeded() {
        lifecycleScope.launch {
            try {
                val workManager = WorkManager.getInstance(this@MainActivity)
                val workInfos = workManager.getWorkInfosForUniqueWork("payment_service_monitoring").await()
                
                val isRunning = workInfos.any { workInfo ->
                    workInfo.state == WorkInfo.State.RUNNING || 
                    workInfo.state == WorkInfo.State.ENQUEUED
                }
                
                if (!isRunning) {
                    Logger.i(TAG, "MonitoringWorker is not running. Starting monitoring task")
                    startMonitoringWorker()
                } else {
                    Logger.i(TAG, "MonitoringWorker is already running")
                }
            } catch (e: Exception) {
                Logger.e(TAG, "Failed to check MonitoringWorker running status. Attempting to start", e)
                startMonitoringWorker()
            }
        }
    }

    /**
     * Start the MonitoringWorker monitoring task
     */
    private fun startMonitoringWorker() {
        try {
            // Check every 15 minutes whether PaymentService is running
            val request = PeriodicWorkRequestBuilder<MonitoringWorker>(
                15, TimeUnit.MINUTES
            ).setInitialDelay(30, TimeUnit.SECONDS).build()

            WorkManager.getInstance(this).enqueueUniquePeriodicWork(
                "payment_service_monitoring",
                ExistingPeriodicWorkPolicy.KEEP,
                request
            )
            Logger.i(TAG, "Starting MonitoringWorker monitoring task")
        } catch (e: Exception) {
            Logger.e(TAG, "Failed to start MonitoringWorker", e)
        }
    }

    /**
     * Initiate payments
     * This method is limited to test data communication and does not contain business logic, and payment status control needs to be controlled by the business itself
     */
    private fun startPay() {
        val intent = Intent("com.coffeeji.payment.plugin.PAY_ACTION")
        intent.setPackage(packageName)
        intent.putExtra("ORDER_ID", "100001")
        intent.putExtra("ORDER_MONEY", "0.01")
        intent.putExtra("PRODUCT_ID", "1002001")
        intent.putExtra("PRODUCT_NAME", "Test the product name")
        sendBroadcast(intent)
    }

    /**
     * Cancel payment
     * This method is limited to test data communication and does not contain business logic, and payment status control needs to be controlled by the business itself
     */
    private fun cancelPay() {
        val intent = Intent("com.coffeeji.payment.plugin.PAY_CANCEL_ACTION")
        intent.setPackage(packageName)
        intent.putExtra("ORDER_ID", "100001")
        intent.putExtra("ORDER_MONEY", "0.01")
        sendBroadcast(intent)
    }

    /**
     * Feedback payment
     * This method is limited to test data communication and does not contain business logic, and payment status control needs to be controlled by the business itself
     */
    private fun feedbackPay(isSuccess: Boolean) {
        val intent = Intent("com.coffeeji.payment.plugin.MAKE_STATE_ACTION")
        intent.setPackage(packageName)
        intent.putExtra("ORDER_ID", "100001")
        intent.putExtra("ORDER_MONEY", "0.01")
        intent.putExtra("STATE", if (isSuccess) "success" else "fail")
        sendBroadcast(intent)
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    fun ScrollableLogApp(logList: List<String>) {
        val context = this@MainActivity
        val lazyListState = rememberLazyListState()
        val coroutineScope = rememberCoroutineScope()
        
        // Serial port path state
        val currentDevicePath = remember { 
            mutableStateOf(SerialPortConfig.getDevicePath(context)) 
        }
        
        // Dialog visibility state
        val showDialog = remember { mutableStateOf(false) }
        
        // Serial port list state
        val serialPortList = remember { mutableStateListOf<String>() }

        // MDB bill validator state (lib-hw-payment)
        val billState by MdbBillPaymentManager.uiState.collectAsState()

        // Selected serial port path
        val selectedDevicePath = remember { mutableStateOf("") }

        // HTTP notification URL state
        val currentHttpUrl = remember {
            mutableStateOf(HttpAmountConfig.getUrl(context))
        }
        val showHttpDialog = remember { mutableStateOf(false) }
        val httpUrlInput = remember { mutableStateOf(currentHttpUrl.value) }
        val httpUrlError = remember { mutableStateOf("") }

        // 现金/刷卡是否允许用本地余额抵扣
        val cashBalanceOffset = remember {
            mutableStateOf(PaymentSettings.isCashBalanceOffsetEnabled())
        }
        val cardBalanceOffset = remember {
            mutableStateOf(PaymentSettings.isCardBalanceOffsetEnabled())
        }

        // 是否显示底部本地余额悬浮框
        val balanceOverlayEnabled = remember {
            mutableStateOf(PaymentSettings.isBalanceOverlayEnabled())
        }

        // Landscape: four buttons in one row; portrait: two rows and two columns, centered text with automatic wrapping
        val isLandscape = LocalConfiguration.current.orientation ==
                Configuration.ORIENTATION_LANDSCAPE
        val buttonFontSize = if (isLandscape) 12.sp else 13.sp
        val buttonContentPadding = if (isLandscape) {
            PaddingValues(horizontal = 6.dp, vertical = 6.dp)
        } else {
            PaddingValues(horizontal = 4.dp, vertical = 10.dp)
        }

        // Auto-scroll to the bottom
        LaunchedEffect(logList.size) {
            if (logList.isNotEmpty()) {
                lazyListState.animateScrollToItem(logList.size - 1)
            }
        }
        
        // Load the serial port list
        LaunchedEffect(showDialog.value) {
            if (showDialog.value) {
                serialPortList.clear()
                withContext(Dispatchers.IO) {
                    try {
                        val finder = SerialPortFinder()
                        val devices = finder.getDevices()
                        withContext(Dispatchers.Main) {
                            if (devices.isNotEmpty()) {
                                devices.forEach {
                                    serialPortList.add(it.file.absolutePath)
                                }
                            } else {
                                // If no serial ports are found, add the default value
                                serialPortList.add(SerialPortConfig.getDefaultDevicePath())
                            }
                            selectedDevicePath.value = currentDevicePath.value
                        }
                    } catch (e: Exception) {
                        Logger.e(TAG, "Failed to get the serial port list", e)
                        withContext(Dispatchers.Main) {
                            serialPortList.add(SerialPortConfig.getDefaultDevicePath())
                            selectedDevicePath.value = currentDevicePath.value
                        }
                    }
                }
            }
        }
        
        // Handle serial port selection confirmation
        fun onConfirmSerialPortSelection() {
            if (selectedDevicePath.value.isNotEmpty()) {
                // Save configuration
                SerialPortConfig.saveDevicePath(context, selectedDevicePath.value)
                currentDevicePath.value = selectedDevicePath.value
                
                // Dismiss the dialog
                showDialog.value = false
                
                // Restart the service
                coroutineScope.launch {
                    try {
                        // Stop the service
                        PaymentService.stop(context)
                        // Wait for the service to stop
                        kotlinx.coroutines.delay(500)
                        // Start the service
                        PaymentService.start(context)
                        Logger.i(TAG, "Serial port path updated to: ${selectedDevicePath.value}; service restarted")
                    } catch (e: Exception) {
                        Logger.e(TAG, "Failed to restart the service", e)
                    }
                }
            }
        }

        Scaffold(
            topBar = {
                TopAppBar(
                    title = {
                        Column {
                            Text(
                                text = "Plugin payment debug log",
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = "v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
                                fontSize = 12.sp
                            )
                        }
                    },
                    actions = {
                        // Display and edit the serial port path
                        Row(
                            modifier = Modifier.padding(end = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = currentDevicePath.value,
                                modifier = Modifier.padding(end = 4.dp),
                                fontSize = 14.sp,
                                color = Color.Black
                            )
                            IconButton(onClick = { showDialog.value = true }) {
                                Icon(
                                    imageVector = Icons.Default.Edit,
                                    contentDescription = "Edit Serial Port",
                                    tint = Color.Black
                                )
                            }
                        }
                        Text(
                            text = "Count: ${logList.size}",
                            modifier = Modifier.padding(end = 16.dp),
                            fontSize = 14.sp
                        )
                        TextButton(onClick = { clearLogMessages() }) {
                            Icon(
                                imageVector = Icons.Default.Delete,
                                contentDescription = "Clear Log",
                                tint = Color.Black
                            )
                            Text(
                                text = "Clear Log",
                                fontSize = 14.sp,
                                color = Color.Black
                            )
                        }
                    }
                )
            }
        ) { innerPadding ->
            Column(
                modifier = Modifier
                    .padding(innerPadding)
                    .fillMaxSize()
                    .background(Color.White)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (currentHttpUrl.value.isEmpty()) {
                            "HTTP Notify URL: Not set"
                        } else {
                            "HTTP Notify URL: ${currentHttpUrl.value}"
                        },
                        modifier = Modifier.weight(1f),
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    IconButton(onClick = {
                        httpUrlInput.value = currentHttpUrl.value
                        httpUrlError.value = ""
                        showHttpDialog.value = true
                    }) {
                        Icon(
                            imageVector = Icons.Default.Edit,
                            contentDescription = "Edit HTTP URL"
                        )
                    }
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Cash: deduct local balance",
                        modifier = Modifier.weight(1f),
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Switch(
                        checked = cashBalanceOffset.value,
                        onCheckedChange = {
                            cashBalanceOffset.value = it
                            PaymentSettings.setCashBalanceOffsetEnabled(it)
                        }
                    )
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Card: deduct local balance",
                        modifier = Modifier.weight(1f),
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Switch(
                        checked = cardBalanceOffset.value,
                        onCheckedChange = {
                            cardBalanceOffset.value = it
                            PaymentSettings.setCardBalanceOffsetEnabled(it)
                        }
                    )
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Show local balance overlay",
                        modifier = Modifier.weight(1f),
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Switch(
                        checked = balanceOverlayEnabled.value,
                        onCheckedChange = { enabled ->
                            balanceOverlayEnabled.value = enabled
                            PaymentSettings.setBalanceOverlayEnabled(enabled)
                            val intent = Intent(context, PayKeepAliveService::class.java)
                                .setAction(PayKeepAliveService.ACTION_SET_BALANCE_OVERLAY)
                                .putExtra(
                                    PayKeepAliveService.EXTRA_BALANCE_OVERLAY_ENABLED,
                                    enabled
                                )
                            ContextCompat.startForegroundService(context, intent)
                            addLogMessage(if (enabled) "本地余额悬浮框已开启" else "本地余额悬浮框已关闭")
                        }
                    )
                }

                if (logList.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .weight(1f),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "There is no log content at this time",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            fontSize = 16.sp
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxSize()
                            .weight(1f)
                            .padding(8.dp),
                        state = lazyListState,
                        verticalArrangement = Arrangement.Top
                    ) {
                        items(logList) { logItem ->
                            Card(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 4.dp),
                                elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
                            ) {
                                Text(
                                    text = logItem,
                                    modifier = Modifier.padding(12.dp),
                                    fontSize = 14.sp,
                                    lineHeight = 18.sp
                                )
                            }
                        }
                    }
                }

                @Composable
                fun ActionButton(
                    text: String,
                    onClick: () -> Unit,
                    modifier: Modifier = Modifier
                ) {
                    Button(
                        onClick = onClick,
                        modifier = modifier,
                        contentPadding = buttonContentPadding
                    ) {
                        Text(
                            text = text,
                            modifier = Modifier.fillMaxWidth(),
                            fontSize = buttonFontSize,
                            textAlign = TextAlign.Center,
                            softWrap = true
                        )
                    }
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, top = 12.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "${billState.payState} · Price=${billState.priceFen.toYuanText()} yuan · " +
                                "Balance=${billState.balanceFen.toYuanText()} yuan · " +
                                "Cash=${billState.accumulatedFen.toYuanText()} yuan\n" +
                                billState.hint.ifEmpty {
                                    "Validator level ${billState.config?.featureLevel ?: "-"} · " +
                                            "${billState.config?.billAmountFenMap?.size ?: 0} denominations · " +
                                            "Change unit ${billState.changeUnitFen.toYuanText()} yuan"
                                },
                        fontSize = 12.sp
                    )
                }

                if (isLandscape) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        ActionButton(
                            text = "Initiate payments",
                            onClick = { startPay() },
                            modifier = Modifier.weight(1f)
                        )
                        ActionButton(
                            text = "Cancel payment",
                            onClick = { cancelPay() },
                            modifier = Modifier.weight(1f)
                        )
                        ActionButton(
                            text = "Feedback payment-success",
                            onClick = { feedbackPay(true) },
                            modifier = Modifier.weight(1f)
                        )
                        ActionButton(
                            text = "Feedback payment-Fail",
                            onClick = { feedbackPay(false) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                } else {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            ActionButton(
                                text = "Initiate payments",
                                onClick = { startPay() },
                                modifier = Modifier.weight(1f)
                            )
                            ActionButton(
                                text = "Cancel payment",
                                onClick = { cancelPay() },
                                modifier = Modifier.weight(1f)
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            ActionButton(
                                text = "Feedback payment-success",
                                onClick = { feedbackPay(true) },
                                modifier = Modifier.weight(1f)
                            )
                            ActionButton(
                                text = "Feedback payment-Fail",
                                onClick = { feedbackPay(false) },
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                }
            }
        }
        
        // Serial port selection dialog
        if (showDialog.value) {
            AlertDialog(
                onDismissRequest = { showDialog.value = false },
                title = {
                    Text(
                        text = "Select Serial Port Path",
                        fontWeight = FontWeight.Bold
                    )
                },
                text = {
                    if (serialPortList.isEmpty()) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(200.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text("Loading...")
                        }
                    } else {
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(300.dp)
                        ) {
                            items(serialPortList) { devicePath ->
                                Card(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 4.dp)
                                        .clickable {
                                            selectedDevicePath.value = devicePath
                                        },
                                    elevation = CardDefaults.cardElevation(
                                        defaultElevation = if (selectedDevicePath.value == devicePath) 4.dp else 1.dp
                                    )
                                ) {
                                    Text(
                                        text = devicePath,
                                        modifier = Modifier.padding(16.dp),
                                        fontSize = 14.sp,
                                        fontWeight = if (selectedDevicePath.value == devicePath) FontWeight.Bold else FontWeight.Normal,
                                        color = if (selectedDevicePath.value == devicePath) MaterialTheme.colorScheme.primary else Color.Black
                                    )
                                }
                            }
                        }
                    }
                },
                confirmButton = {
                    Button(
                        onClick = { onConfirmSerialPortSelection() },
                        enabled = selectedDevicePath.value.isNotEmpty()
                    ) {
                        Text("OK")
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showDialog.value = false }) {
                        Text("Cancel")
                    }
                }
            )
        }

        // HTTP notification URL settings dialog
        if (showHttpDialog.value) {
            AlertDialog(
                onDismissRequest = { showHttpDialog.value = false },
                title = {
                    Text(
                        text = "Set HTTP Notify URL",
                        fontWeight = FontWeight.Bold
                    )
                },
                text = {
                    Column {
                        OutlinedTextField(
                            value = httpUrlInput.value,
                            onValueChange = {
                                httpUrlInput.value = it
                                httpUrlError.value = ""
                            },
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text("HTTP URL") },
                            singleLine = true
                        )
                        if (httpUrlError.value.isNotEmpty()) {
                            Text(
                                text = httpUrlError.value,
                                color = MaterialTheme.colorScheme.error,
                                fontSize = 12.sp,
                                modifier = Modifier.padding(top = 4.dp)
                            )
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        val url = httpUrlInput.value.trim()
                        if (url.isEmpty() || PaymentHttpNotifier.isValidUrl(url)) {
                            HttpAmountConfig.saveUrl(context, url)
                            currentHttpUrl.value = url
                            httpUrlError.value = ""
                            showHttpDialog.value = false
                        } else {
                            httpUrlError.value = "Please enter a valid http:// or https:// URL"
                        }
                    }) {
                        Text("Save")
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showHttpDialog.value = false }) {
                        Text("Cancel")
                    }
                }
            )
        }
    }
}