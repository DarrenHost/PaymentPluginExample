package com.gs.payment.plugin.utils

import java.math.BigDecimal
import java.math.RoundingMode

/** 内部金额统一以分存储，展示/回传时转换为元。 */
object AmountFormatter {
    fun fenToYuan(fen: Long): String =
        BigDecimal(fen).movePointLeft(2).setScale(2, RoundingMode.HALF_UP).toPlainString()
}

fun Long.toYuanText(): String = AmountFormatter.fenToYuan(this)
