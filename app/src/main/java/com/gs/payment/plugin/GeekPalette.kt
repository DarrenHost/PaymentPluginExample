package com.gs.payment.plugin
/**
 * 咖啡机风格配色的唯一来源（Espresso 深棕 + 焦糖金 + 拿铁奶油色）。
 * 悬浮窗（原生 View）直接使用这里的 ARGB Int；Compose 侧由 ui/theme/Color.kt 转成 Color，
 * 保证 MainActivity 与悬浮窗配色始终一致。
 */
object GeekPalette {
    // 深烘豆机身色
    val PANEL = 0xFF1E1712.toInt()
    // 咖啡机面板/卡片色（深烘）
    val SURFACE = 0xFF2B2119.toInt()
    // 暗部凹槽/输入区（浓缩咖啡）
    val FIELD = 0xFF15100C.toInt()
    // 焦糖金强调色（装饰线、金额、图标）
    val NEON = 0xFFE4A85B.toInt()
    // 古铜边框色
    val NEON_DIM = 0xFF6B4A32.toInt()
    // 拿铁奶油色主文字
    val TEXT_PRIMARY = 0xFFF6E8D5.toInt()
    // 卡布奇诺色次要文字
    val TEXT_SECONDARY = 0xFFBFA58A.toInt()
    // 陶土红警示色
    val DANGER = 0xFFE26D5A.toInt()
    // 焦糖背景上的深咖文字
    val ON_NEON = 0xFF1B120A.toInt()
    // 暖色遮罩
    val SCRIM = 0xE61A120C.toInt()
}
