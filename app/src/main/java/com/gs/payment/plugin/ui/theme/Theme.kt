package com.gs.payment.plugin.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp

private val CoffeeColorScheme = darkColorScheme(
    primary = CoffeeCaramel,
    onPrimary = CoffeeInk,
    primaryContainer = CoffeeBean,
    onPrimaryContainer = CoffeeCaramel,
    secondary = CoffeeBronze,
    onSecondary = CoffeeCream,
    background = CoffeeEspresso,
    onBackground = CoffeeCream,
    surface = CoffeeRoast,
    onSurface = CoffeeCream,
    surfaceVariant = CoffeeBean,
    onSurfaceVariant = CoffeeMocha,
    surfaceContainerLowest = CoffeeBean,
    surfaceContainerLow = CoffeeRoast,
    surfaceContainer = CoffeeRoast,
    surfaceContainerHigh = CoffeeRoast,
    surfaceContainerHighest = CoffeeRoast,
    outline = CoffeeBronze,
    error = CoffeeTerracotta,
    onError = CoffeeInk
)

private val CoffeeShapes = Shapes(
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(24.dp)
)

/**
 * 与悬浮窗一致的咖啡机暖棕主题。
 * 固定配色，不跟随系统深浅色或 Android 12+ 动态取色，避免两端观感不一致。
 */
@Composable
fun PaymentPluginScannerTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = CoffeeColorScheme,
        typography = Typography,
        shapes = CoffeeShapes,
        content = content
    )
}
