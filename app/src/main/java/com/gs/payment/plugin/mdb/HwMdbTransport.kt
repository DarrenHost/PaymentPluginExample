package com.gs.payment.plugin.mdb

import com.gs.payment.plugin.domain.SerialPortManager
import com.gs.payment.plugin.utils.Logger
import com.ok.serialport.data.Request
import com.ok.serialport.data.ResponseProcess
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private const val TAG = "HwMdbTransport"

/**
 * 把 lib-hw-payment 的 MDB 传输接口桥接到本工程已有的串口管理器。
 * 仅负责收发字节，纸币器协议由 jar 中的 MdbBillController / MdbEventDispatcher 处理。
 */
object HwMdbTransport : com.gs.lib.hw.payment.mdb.transport.MdbTransport {

    private var eventProcess: ResponseProcess? = null

    override fun isConnected(): Boolean = SerialPortManager.isConnected()

    override fun registerEventDispatcher(dispatcher: com.gs.lib.hw.payment.mdb.event.MdbEventDispatcher) {
        unregisterEventDispatcher()
        dispatcher.onAck = { sendAck() }
        val process = dispatcher.createResponseProcess()
        SerialPortManager.addProcess(process)
        eventProcess = process
    }

    override fun unregisterEventDispatcher() {
        eventProcess?.let { SerialPortManager.removeProcess(it) }
        eventProcess = null
    }

    override fun sendAck() {
        if (!isConnected()) {
            Logger.w(TAG, "回复ACK失败：MDB串口未连接")
            return
        }
        SerialPortManager.send(Request(byteArrayOf(0x00)).tag("mdb:ack"))
    }

    override fun <T : Any> send(
        command: com.gs.lib.hw.payment.mdb.command.MdbCommand<T>,
        callback: com.gs.lib.hw.payment.mdb.command.MdbCallback<T>
    ) {
        val localCommand = object : MdbCommand<T>() {
            override val desc: String get() = command.desc
            override fun encode(): ByteArray = command.encode()
            override val responseMode: ResponseMode
                get() = when (command.responseMode) {
                    com.gs.lib.hw.payment.mdb.command.MdbCommand.ResponseMode.ACK_ONLY -> ResponseMode.ACK_ONLY
                    com.gs.lib.hw.payment.mdb.command.MdbCommand.ResponseMode.DATA_ONLY -> ResponseMode.DATA_ONLY
                }
            override val ackTimeout: Long get() = command.ackTimeout
            override val ackRetry: Int get() = command.ackRetry
            override val dataTimeout: Long get() = command.dataTimeout
            override fun matchData(data: ByteArray): Boolean = command.matchData(data)
            override fun decode(data: ByteArray): T = command.decode(data)
        }

        SerialPortManager.send(localCommand, object : MdbCallback<T> {
            override fun onSuccess(data: T) = callback.onSuccess(data)
            override fun onFailure(exception: Exception) = callback.onFailure(exception)
        })
    }

    override suspend fun <T : Any> sendSuspend(
        command: com.gs.lib.hw.payment.mdb.command.MdbCommand<T>
    ): T = suspendCancellableCoroutine { cont ->
        send(command, object : com.gs.lib.hw.payment.mdb.command.MdbCallback<T> {
            override fun onSuccess(data: T) {
                if (cont.isActive) cont.resume(data)
            }

            override fun onFailure(exception: Exception) {
                if (cont.isActive) cont.resumeWithException(exception)
            }
        })
    }
}
