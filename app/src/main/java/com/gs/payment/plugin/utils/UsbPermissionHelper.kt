package com.gs.payment.plugin.utils

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import com.hc.reader.AndroidUSB
import com.hc.reader.Card

/**
 * USB 设备权限申请工具：
 * 动态注册广播接收授权结果，并在未授权时调用 UsbManager.requestPermission 弹出系统授权对话框。
 */
object UsbPermissionHelper {

    private const val TAG = "UsbPermissionHelper"
    private const val ROOT_HELPER_CLASS = "com.gs.payment.plugin.utils.RootUsbGrant"
    const val ACTION_USB_PERMISSION = "com.gs.payment.plugin.USB_DEVICE_PERMISSION"

    private val mainHandler = Handler(Looper.getMainLooper())

    data class PermissionResult(val granted: Boolean, val message: String)

    private var registered = false

    // 是否正在等待用户授权，避免重复弹框
    @Volatile
    private var requestingPermission = false

    // 等待中的最终授权结果回调；授权弹窗是异步的，不能用返回值直接拿到结果
    @Volatile
    private var permissionCallback: ((PermissionResult) -> Unit)? = null

    @Volatile
    private var waitingDeviceKey: String? = null

    private fun UsbDevice.key(): String = "$vendorId:$productId:$deviceName"

    private val permissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (ACTION_USB_PERMISSION != intent.action) return
            requestingPermission = false

            val expectedKey = waitingDeviceKey
            waitingDeviceKey = null

            val systemGranted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
            val deviceFromExtra = getDeviceFromIntent(intent)
            val usbManager = context.getSystemService(Context.USB_SERVICE) as? UsbManager
            // 某些 ROM 的授权回调不带 EXTRA_DEVICE，按请求时记录的设备标识回退查找
            val device = deviceFromExtra
                ?: usbManager?.deviceList?.values?.firstOrNull { it.key() == expectedKey }

            val deviceInfo = device?.let {
                "${it.deviceName} (VID=${it.vendorId}, PID=${it.productId})"
            } ?: "等待设备=$expectedKey，广播设备=null"

            if (expectedKey != null && device != null && device.key() != expectedKey) {
                Logger.w(TAG, "收到其他USB设备授权结果，已忽略: $deviceInfo")
                return
            }

            // 部分 ROM 的授权回调不携带 EXTRA_PERMISSION_GRANTED，以 UsbManager 实际权限为准
            val reallyGranted = device != null && usbManager != null && hasPermission(usbManager, device)
            val message = when {
                reallyGranted -> "USB读卡器权限已授予: $deviceInfo"
                device == null -> "USB授权回调缺少设备信息，且无法回退定位设备，授权视为失败: $deviceInfo"
                !systemGranted -> "USB设备授权被拒绝: $deviceInfo"
                else -> "系统返回授权成功，但 UsbManager 校验失败，请重新插拔后授权: $deviceInfo"
            }

            if (reallyGranted) Logger.i(TAG, message) else Logger.w(TAG, message)
            permissionCallback?.invoke(PermissionResult(reallyGranted, message))
            permissionCallback = null
        }
    }

    private fun getDeviceFromIntent(intent: Intent): UsbDevice? = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.setExtrasClassLoader(UsbDevice::class.java.classLoader)
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }
    } catch (e: Exception) {
        Logger.e(TAG, "解析USB_DEVICE失败", e)
        null
    }

    /**
     * 注册授权结果广播（使用 applicationContext，避免 Receiver 销毁后失效）
     */
    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    private fun register(context: Context) {
        if (registered) return
        try {
            val appContext = context.applicationContext
            val filter = IntentFilter(ACTION_USB_PERMISSION)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appContext.registerReceiver(permissionReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                appContext.registerReceiver(permissionReceiver, filter)
            }
            registered = true
            Logger.i(TAG, "USB授权广播已注册")
        } catch (e: Exception) {
            Logger.e(TAG, "注册USB授权广播失败", e)
        }
    }

    /**
     * 查找 USB 读卡器：优先用读卡库匹配，失败时回退遍历系统设备列表。
     * hcreader 库只认 VID=4292/PID=528，当前读卡器是 VID=4292/PID=5140，
     * 但 OpenReader(device) 本身不校验 VID/PID，因此按 VID 回退即可绕过库匹配限制。
     */
    fun findReaderDevice(context: Context, usbManager: UsbManager): UsbDevice? {
        try {
            val card: Card = AndroidUSB(context, usbManager)
            card.GetUsbReader()?.let {
                Logger.i(
                    TAG,
                    "读卡库找到USB设备: ${it.deviceName} (VID=${it.vendorId}, PID=${it.productId})"
                )
                return it
            }
        } catch (e: Exception) {
            Logger.e(TAG, "读卡库查找USB设备异常", e)
        }

        val devices = usbManager.deviceList.values.toList()
        if (devices.isEmpty()) {
            Logger.w(TAG, "系统USB设备列表为空，请检查设备是否插入")
            return null
        }
        devices.forEach {
            Logger.i(TAG, "枚举到USB设备: ${it.deviceName} (VID=${it.vendorId}, PID=${it.productId})")
        }

        val reader = devices.firstOrNull {
            it.vendorId == SUPPORTED_VID && it.productId == SUPPORTED_PID
        } ?: devices.firstOrNull { it.vendorId == SUPPORTED_VID }
        if (reader != null) {
            Logger.i(
                TAG,
                "选定USB读卡器: ${reader.deviceName} (VID=${reader.vendorId}, PID=${reader.productId})"
            )
        } else {
            Logger.w(TAG, "未找到 VID=$SUPPORTED_VID 的读卡器，退回第一个设备")
        }
        return reader ?: devices.firstOrNull()
    }

    private const val SUPPORTED_VID = 4292   // 0x10C4
    private const val SUPPORTED_PID = 528    // 0x0210 hcreader 库默认支持的 PID

    /**
     * 验证 USB 读卡器权限。
     *
     * 返回值只表示当前同步检查结果：
     * - 已授权：granted=true，可直接读卡；
     * - 未授权：已向系统发起申请，granted=false，最终允许/拒绝结果通过 [onResult] 回调返回。
     *
     * 必须在 Activity 前台调用，才能弹出系统授权对话框。
     */
    fun verifyReaderPermission(
        context: Context,
        onResult: ((PermissionResult) -> Unit)? = null
    ): PermissionResult {
        val usbManager = context.getSystemService(Context.USB_SERVICE) as? UsbManager
            ?: return PermissionResult(false, "获取 UsbManager 失败").also { clearPendingState() }

        // 先注册广播，确保能收到授权结果
        register(context)

        val device: UsbDevice = findReaderDevice(context, usbManager) ?: run {
            clearPendingState()
            return PermissionResult(false, "未找到USB读卡器，请检查设备是否插入")
        }

        if (hasPermission(usbManager, device)) {
            clearPendingState()
            val message = "USB读卡器权限已授予: " +
                    "${device.deviceName} (VID=${device.vendorId}, PID=${device.productId})"
            Logger.i(TAG, message)
            return PermissionResult(true, message)
        }

        // 未授权：先尝试用 root 通过 IUsbManager 静默授予权限（后台线程执行，避免阻塞主线程），
        // 失败后再回退到系统 requestPermission 弹窗流程。
        val appContext = context.applicationContext
        Thread {
            val grantedByRoot = grantWithRoot(appContext, usbManager, device)
            mainHandler.post {
                if (grantedByRoot && hasPermission(usbManager, device)) {
                    val message = "USB读卡器权限已通过ROOT自动授予: " +
                            "${device.deviceName} (VID=${device.vendorId}, PID=${device.productId})"
                    Logger.i(TAG, message)
                    onResult?.invoke(PermissionResult(true, message))
                    return@post
                }
                permissionCallback = onResult
                val requested = requestPermission(context, usbManager, device)
                if (requested) {
                    Logger.i(
                        TAG,
                        "已弹出USB读卡器授权对话框，请在系统弹窗中点击允许: " +
                                "${device.deviceName} (VID=${device.vendorId}, PID=${device.productId})"
                    )
                } else {
                    val failMessage = "申请USB读卡器权限失败，请检查设备是否已插入"
                    Logger.w(TAG, failMessage)
                    permissionCallback?.invoke(PermissionResult(false, failMessage))
                    clearPendingState()
                }
            }
        }.start()
        val message = "正在通过ROOT自动授予USB读卡器权限: " +
                "${device.deviceName} (VID=${device.vendorId}, PID=${device.productId})"
        Logger.i(TAG, message)
        return PermissionResult(false, message)
    }

    /**
     * 通过 root 执行 app_process 运行 [ROOT_HELPER_CLASS]，调用系统 IUsbManager 隐藏接口
     * 直接为当前应用 uid 授予该 USB 设备的权限，不弹系统对话框。
     * 返回是否已在完成后校验到权限；失败时由调用方回退到系统弹窗。
     */
    fun grantWithRoot(context: Context, manager: UsbManager, device: UsbDevice): Boolean {
        if (hasPermission(manager, device)) return true
        val cmd = "CLASSPATH=${context.packageCodePath} ANDROID_ROOT=/system ANDROID_DATA=/data " +
                "/system/bin/app_process /system/bin $ROOT_HELPER_CLASS " +
                "${Process.myUid()} ${device.vendorId} ${device.productId} ${context.packageName}"
        Logger.i(TAG, "执行ROOT自动授权: $cmd")

        // 不同 ROM 的 su 参数差异较大：先试 `su -c`，再试交互式 su（无参写 stdin），最后试 uid/gid 风格
        val attempts = listOf(
            Triple(arrayOf("su", "-c", cmd), false, "su -c"),
            Triple(arrayOf("su"), true, "交互su"),
            Triple(arrayOf("su", "0", "0", "sh", "-c", cmd), false, "su 0 0 sh -c")
        )
        for ((args, writeToStdin, name) in attempts) {
            val (exitCode, output) = runSuProcess(cmd, args, writeToStdin)
            Logger.i(TAG, "ROOT自动授权($name)结束 exit=${exitCode ?: -1} output=$output")
            if (hasPermission(manager, device)) return true
        }
        return hasPermission(manager, device)
    }

    /**
     * 启动一次 su 进程并等待结束；返回退出码与合并后的输出。
     * writeToStdin 为 true 时不传 -c，直接向 su 的 root shell 标准输入写入命令与 exit。
     */
    private fun runSuProcess(
        cmd: String,
        args: Array<String>,
        writeToStdin: Boolean,
        timeoutMs: Long = 2500
    ): Pair<Int?, String> {
        val process = try {
            ProcessBuilder(*args).redirectErrorStream(true).start()
        } catch (e: Exception) {
            Logger.e(TAG, "启动ROOT进程失败 args=${args.joinToString(" ")}", e)
            return Pair(null, "")
        }

        val output = StringBuilder()
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().use { bufferedReader ->
                    var line = bufferedReader.readLine()
                    while (line != null) {
                        output.append(line).append('\n')
                        line = bufferedReader.readLine()
                    }
                }
            } catch (_: Exception) {
            }
        }
        reader.start()

        if (writeToStdin) {
            try {
                process.outputStream.bufferedWriter().use { writer ->
                    writer.write(cmd)
                    writer.newLine()
                    writer.write("exit")
                    writer.newLine()
                    writer.flush()
                }
            } catch (_: Exception) {
            }
        }

        var exitCode: Int? = null
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            try {
                exitCode = process.exitValue()
                break
            } catch (_: IllegalThreadStateException) {
                try {
                    Thread.sleep(50)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }
        if (exitCode == null) {
            process.destroy()
            Logger.w(TAG, "ROOT授权进程超时，已终止")
        }
        try {
            reader.join(300)
        } catch (_: InterruptedException) {
        }
        return Pair(exitCode, output.toString().trim())
    }

    private fun clearPendingState() {
        permissionCallback = null
        waitingDeviceKey = null
    }

    /**
     * 向系统申请 USB 设备权限，结果通过广播回调（见 permissionReceiver）。
     * 返回 true 表示请求已发出，最终是否授予需等待 onResult 回调。
     */
    private fun requestPermission(context: Context, manager: UsbManager, device: UsbDevice): Boolean {
        if (hasPermission(manager, device)) return true
        register(context)
        waitingDeviceKey = device.key()
        requestingPermission = true
        try {
            val intent = Intent(ACTION_USB_PERMISSION).apply { setPackage(context.packageName) }
            var flags = PendingIntent.FLAG_UPDATE_CURRENT
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                // Android 12+ 系统需要向回调 Intent 写入 EXTRA_* 参数，必须使用 FLAG_MUTABLE
                flags = flags or PendingIntent.FLAG_MUTABLE
            }
            val pendingIntent = PendingIntent.getBroadcast(
                context.applicationContext,
                device.deviceName.hashCode(),
                intent,
                flags
            )
            manager.requestPermission(device, pendingIntent)
            Logger.i(
                TAG,
                "已发起USB权限申请: ${device.deviceName} (VID=${device.vendorId}, PID=${device.productId})"
            )
            return true
        } catch (e: Exception) {
            requestingPermission = false
            waitingDeviceKey = null
            Logger.e(TAG, "申请USB权限失败", e)
            return false
        }
    }

    /**
     * 检查设备是否已授权
     */
    fun hasPermission(manager: UsbManager, device: UsbDevice): Boolean =
        manager.hasPermission(device)
}
