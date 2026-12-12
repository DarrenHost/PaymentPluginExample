package com.gs.payment.plugin.domain

import com.gs.payment.plugin.mdb.MdbFrameType
import com.gs.payment.plugin.mdb.MdbHex
import com.gs.payment.plugin.utils.Logger
import com.ok.serialport.stick.AbsStickPacketHandle
import java.io.InputStream
import java.nio.charset.StandardCharsets

/** 高频轮询帧 "30 09\r\n" 的原始 hex，日志打印时过滤。 */
private const val POLL_FRAME_HEX = "33 30 20 30 39 0D 0A"

/** 刷卡器设备码。 */
private const val CASHLESS_PREFIX = 0x10

/** 刷卡器应答帧的最小长度（缺校验字节时为 9 字节，补齐后 10 字节）。 */
private const val CASHLESS_MIN_FRAME_SIZE = 9

/**
 * MDB 协议专用粘包处理器：
 * 1. 以 `\r\n`（0x0D 0x0A）作为帧结束标记进行拆包
 * 2. 将 ASCII 格式的十六进制字符串转换为真实 MDB 字节数据
 *    例如：原始数据 "30 32 20 31 39..."（即 "02 19..." 的 ASCII）→ 转换为 0x02 0x19...
 * 3. 按 [MdbFrameType] 分类后差异化校验：
 *    - ACK (0x00) / NAK (0xFF)：单字节响应，无需校验和
 *    - 主动上报帧（设备码 10/08/30 + 数据，CHK 不通过）：跳过校验，原样返回
 *    - 请求应答帧（数据 + 校验码）：末字节校验和验证
 * 4. 部分板卡的刷卡器应答不带末字节校验码（只有数据），此时按整帧累加和补齐校验，
 *    否则会被判为「主动上报帧」而被协议层丢弃。
 * 5. 返回完整的 MDB 真实数据
 *
 * 数据流：原始byte流 → 按 0D0A 拆包 → ASCII字符串 → 转HEX → 校验补齐 → 帧类型分类 → 差异化校验 → MDB协议数据
 *
 * @param delimiter 分隔符字节数组，默认为 `\r\n`（0x0D 0x0A）
 * @param maxBufferSize 缓冲区最大大小，超过时会清空并打印丢弃日志
 * @param logger 日志接口，用于记录丢弃的字节和校验错误，默认为 [HwLog.create]
 */
class DelimiterStickPacketHandle(
    private val delimiter: ByteArray = byteArrayOf(0x0D, 0x0A),
    private val maxBufferSize: Int = 4096
) : AbsStickPacketHandle {

    private val buffer = mutableListOf<Byte>()

    override fun execute(inputStream: InputStream): ByteArray? {
        val packet = parseBuffer()
        if (packet != null) {
            return packet
        }
        val available = inputStream.available()
        if (available > 0) {
            val data = ByteArray(available)
            val size = inputStream.read(data)
            if (size > 0) {
                val rawHex = data.toHexString(size)
                // 过滤高频轮询帧 "30 09\r\n"，避免日志刷屏
                if (rawHex != POLL_FRAME_HEX) {
                    Logger.i("StickPacket", "hex: $rawHex")
                }
                if (buffer.size + size > maxBufferSize) {
                    val dropped = buffer.toByteArray()
                    Logger.i("StickPacket","DelimiterStickPacketHandle 缓冲区溢出，丢弃 ${dropped.size} 字节: ${dropped.toHexString()}")
                    buffer.clear()
                }
                for (i in 0 until size) {
                    buffer.add(data[i])
                }
                return parseBuffer()
            }
        }
        return null
    }

    /**
     * 解析缓冲区中的数据：
     * 1. 查找分隔符确定一行
     * 2. 提取 ASCII 字符串并转为十六进制字节
     * 3. 刷卡器应答缺校验字节时补齐
     * 4. 校验和验证后返回完整的 MDB 真实数据
     */
    private fun parseBuffer(): ByteArray? {
        while (true) {
            val rawFrame = takeLine() ?: return null

            // "30 09" 为高频轮询帧，仅跳过打印，仍需交给协议层处理
            val printable = rawFrame.toPrintable()
            if (printable != "30 09") {
                Logger.i("StickPacket", "ASCII: $printable")
            }

            val mdbData = decodeMdbData(rawFrame) ?: continue
            return processDecoded(completeChecksumIfMissing(mdbData))
        }
    }

    /**
     * 刷卡器应答帧若缺少末字节校验码，按整帧累加和补齐。
     *
     * 例：`10 01 03 11 56 01 02 FA 0D` → 追加 `85`，与设备原始 10 字节帧一致。
     * 只处理 0x10 开头、长度不小于 9 且校验不通过的帧；正常帧和短帧（如 `10 00`）不受影响。
     */
    private fun completeChecksumIfMissing(data: ByteArray): ByteArray {
        if (data.size < CASHLESS_MIN_FRAME_SIZE) return data
        if ((data[0].toInt() and 0xFF) != CASHLESS_PREFIX) return data
        if (MdbFrameType.passesReplyChecksum(data)) return data

        val checksum = MdbFrameType.calculateChecksum(data)
        val completed = data + checksum.toByte()
        Logger.i("StickPacket", "补齐校验字节: ${data.toHexString()} + ${"%02X".format(checksum)}")
        return completed
    }

    /** 从缓冲区头部取出一行（不含分隔符），没有完整行时返回 null。 */
    private fun takeLine(): ByteArray? {
        if (delimiter.size < 2 || buffer.size < delimiter.size) {
            return null
        }
        for (i in delimiter.lastIndex until buffer.size) {
            if (endsWithDelimiterAt(i)) {
                val frameEndIndex = i - delimiter.size + 1  // 分隔符前的位置
                if (frameEndIndex < 0) {
                    // 只有分隔符没有数据，跳过
                    buffer.subList(0, i + 1).clear()
                    return null
                }
                val raw = buffer.subList(0, frameEndIndex).toByteArray()
                buffer.subList(0, i + 1).clear()
                return raw
            }
        }
        return null
    }

    /** 将 ASCII 报文行解码为 MDB 字节数据。 */
    private fun decodeMdbData(rawFrame: ByteArray): ByteArray? {
        try {
            // Step 1: 将 ASCII 字节转为字符串（如 "02 19 78 00..."）
            val asciiString = String(rawFrame, StandardCharsets.US_ASCII)
                .replace(" ".toRegex(), "")  // 去掉所有空白

            if (asciiString.isEmpty()) {
                Logger.i("StickPacket","DelimiterStickPacketHandle 收到空帧")
                return null
            }

            // Step 2: 将十六进制字符串转为字节数组（要求长度为偶数）
            if (asciiString.length % 2 != 0) {
                Logger.i("StickPacket","DelimiterStickPacketHandle 无效数据长度（非偶数）: ${asciiString.length}, 内容: $asciiString")
                return null
            }

            val mdbData = MdbHex.decode(asciiString)

            if (mdbData.isEmpty()) {
                Logger.i("StickPacket","DelimiterStickPacketHandle 解码后数据为空")
                return null
            }
            return mdbData
        } catch (e: Exception) {
            Logger.i("StickPacket","DelimiterStickPacketHandle 处理 MDB 帧失败: ${rawFrame.toHexString()}")
            return null
        }
    }

    /** 按帧类型分流：ACK/NAK/主动上报直接返回，请求应答校验末字节。 */
    private fun processDecoded(mdbData: ByteArray): ByteArray? =
        when (MdbFrameType.classify(mdbData)) {
            MdbFrameType.Ack, MdbFrameType.Nak, MdbFrameType.UnsolicitedPush -> {
                mdbData
            }

            MdbFrameType.RequestReply -> {
                validateChecksumAndReturn(mdbData)
            }
        }

    /**
     * 请求应答帧校验：末字节为校验和，失败仍返回（让上层决定是否处理）。
     */
    private fun validateChecksumAndReturn(mdbData: ByteArray): ByteArray? {
        if (mdbData.size < 2) {
            Logger.i("StickPacket","DelimiterStickPacketHandle 数据过短，无法校验: ${mdbData.toHexString()}")
            return null
        }

        if (!MdbFrameType.passesReplyChecksum(mdbData)) {
            val receivedChecksum = mdbData.last().toInt() and 0xFF
            val calculatedChecksum = MdbFrameType.calculateChecksum(mdbData, endExclusive = mdbData.size - 1)
            Logger.i("StickPacket", "DelimiterStickPacketHandle 校验和错误: " +
                    "接收=${String.format("%02X", receivedChecksum)}, 计算=${String.format("%02X", calculatedChecksum)}, 数据=${mdbData.toHexString()}")
        }

        return mdbData
    }

    private fun endsWithDelimiterAt(endInclusive: Int): Boolean {
        val start = endInclusive - delimiter.size + 1
        if (start < 0) return false
        for (j in delimiter.indices) {
            if (buffer[start + j] != delimiter[j]) {
                return false
            }
        }
        return true
    }

    private fun ByteArray.toHexString(limit: Int = Int.MAX_VALUE): String {
        val shown = if (size > limit) copyOfRange(0, limit) else this
        val hex = shown.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
        return if (size > limit) "$hex ... (共 $size 字节)" else hex
    }

    /** 把原始字节按 ASCII 打印，控制字符转为 \\r / \\n / \\xNN，便于确认帧格式。 */
    private fun ByteArray.toPrintable(limit: Int = 200): String {
        val shown = if (size > limit) copyOfRange(0, limit) else this
        val sb = StringBuilder()
        for (b in shown) {
            val v = b.toInt() and 0xFF
            when {
                v == 0x0D -> sb.append("\\r")
                v == 0x0A -> sb.append("\\n")
                v in 0x20..0x7E -> sb.append(v.toChar())
                else -> sb.append("\\x").append("%02X".format(v))
            }
        }
        if (size > limit) sb.append(" ... (共 ").append(size).append(" 字节)")
        return sb.toString()
    }
}
