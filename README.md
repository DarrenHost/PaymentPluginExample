# Payment plugin debugging

Android 支付插件示例。当前设备为 **MDB 纸币器 + 刷卡器，无投币器**，使用 `lib-hw-payment-release.jar` 中的 `HardwarePayment` 完成现金收钞、刷卡、找零与退款。

支付方式通过常驻悬浮窗选择：

- `Cash Payment`：纸币收钞，可用本地余额抵扣（默认开启）
- `Card Payment`：MDB 刷卡，可用本地余额抵扣（默认关闭）

## 1. 依赖

| 依赖 | 作用 |
| --- | --- |
| `app/libs/lib-hw-payment-release.jar` | MDB 支付协议库，提供 `HardwarePayment`、纸币器/刷卡器/硬币器控制器 |
| `app/libs/lib-hw-common-release.jar` | payment jar 的依赖库（Logger、Transport 等公共类），必须同时引入 |
| `com.github.chyi-dev:ok-serialport` | 串口连接与粘包处理（AAR，含 so） |
| WorkManager / XLog | 服务保活监控 / 日志 |

> payment jar 是薄包，不包含 common 的类；单独引入会在编译或运行时缺少 `com.gs.lib.hw.common.*`。

## 2. 核心模块

| 文件 | 职责 |
| --- | --- |
| `MainActivity.kt` | 调试界面、日志展示、串口路径切换、悬浮窗权限、广播测试入口 |
| `service/PaymentService.kt` | 前台服务，初始化 `HardwarePayment` 并保持串口连接 |
| `service/PayKeepAliveService.kt` | 常驻前台服务 + `TYPE_APPLICATION_OVERLAY` 支付方式悬浮窗 |
| `receiver/StartPayReceiver.kt` | 接收 `PAY_ACTION`，启动常驻服务并展示支付方式选择 |
| `receiver/CancelPayReceiver.kt` | 接收 `PAY_CANCEL_ACTION`，取消并退款 |
| `receiver/FeedbackPayReceiver.kt` | 接收 `MAKE_STATE_ACTION`，处理制作结果 |
| `receiver/PaymentBroadcast.kt` | 金额回传广播契约，向外部 APP 回传纸币金额 |
| `mdb/MdbBillPaymentManager.kt` | 基于 `HardwarePayment` 的支付会话管理：现金/刷卡、余额、找零与退款 |
| `domain/DelimiterStickPacketHandle.kt` | MDB 的 `\r\n` 拆包，自动识别 ASCII 十六进制文本与原始二进制帧 |
| `domain/LocalAccount.kt` | 本地账户余额（分）读写：余额抵扣、交易失败后恢复、现金找零未结清沉淀 |
| `utils/PaymentSettings.kt` | 现金/刷卡余额抵扣开关、用户退出释放串口标志 |
| `receiver/BootReceiver.kt`、`work/*` | 开机自启与周期性服务监控 |

## 3. 启动与初始化流程

```
MainActivity.onCreate / BootReceiver
        │
        ▼
PaymentService.start()
        │  onStartCommand()
        ▼
MdbBillPaymentManager.prepare()
        ├─ 读取 SerialPortConfig 串口路径，默认 /dev/ttyS3
        ├─ HardwarePayment.create(
        │      HardwarePaymentConfig(
        │          TransportMode.EMBEDDED,
        │          ConnectConfig(path, 9600, DelimiterStickPacketHandle(), 500L, 20L),
        │          PayVersion.MDB,
        │          changeEnabled = false
        │      )
        │  )
        ├─ connect() 建立串口连接
        └─ initializePaymentDevices()
```

`changeEnabled = false` 关闭找零功能位，库会跳过 `FEATURE ENABLE(0x37 01)`，避免不支持该功能位的纸币器返回 NAK 导致初始化失败。

拆包器按 `\r\n` 分帧后自动识别两种传输形态：

- ASCII 十六进制文本（如 `31 30 20 30 30 0D 0A` → `10 00`）解码为 MDB 字节；
- 原始二进制帧（如 `10 09 56 44 4B ... 60 E3`）原样透传。

`30 09` 轮询帧只交给协议层处理，不打印日志。

`PaymentService` 为前台服务，`START_STICKY`；`onDestroy()` 会断开 `HardwarePayment` 会话，同时通过 `RestartWatchWorker` 延时 10 秒尝试拉起服务。开机由 `BootReceiver` 延时 10 秒启动服务，`MonitoringWorker` 每 15 分钟检查服务是否存活。

用户主动退出应用时（`MainActivity.onDestroy` 且 `isFinishing`）会释放串口：置 `PaymentSettings.setServiceDisabledByUser(true)`，停止 `PaymentService` 与悬浮窗服务，串口随之断开；`RestartWatchWorker`、`MonitoringWorker` 检测到该标志会跳过自动拉起。收到 `PAY_ACTION` 时 `StartPayReceiver` 先 `PaymentService.start()` 清除标志并重新连接串口。

## 4. 支付流程

```
PAY_ACTION
    │
    ▼
StartPayReceiver
    │ 启动 PayKeepAliveService
    │ 发送 SHOW_INPUT_ACTION
    ▼
悬浮窗：Cash Payment / Card Payment
    │
    ▼
MdbBillPaymentManager.startPayment(
    orderId, productName, priceFen, onResult, method
)
```

### 4.1 支付方式决策

变量：

- `P`：商品价（分）
- `B`：本地账户余额（分）
- `C`：本次纸币实收（分）
- `R = C + B - P`：应找零金额
- `cashOffset` / `cardOffset`：调试界面中现金、刷卡的“本地余额抵扣”开关（默认分别为开、关）

规则：

| 场景 | 处理 |
| --- | --- |
| `B >= P`，且该方式抵扣开启 | 只扣商品价 `P`，保留 `B - P`；直接进入 `BREWING`，不调用任何 MDB 支付 |
| `B < P`，现金且 `cashOffset` 开 | 使用 `B` 抵扣，剩余 `P - B` 走 MDB 收纸币；`R = C - (P - B)` |
| `B < P`，现金且 `cashOffset` 关 | `B` 不参与，全额 `P` 走纸币 |
| `B < P`，刷卡且 `cardOffset` 开 | 使用 `B` 抵扣，剩余 `P - B` 走 MDB 刷卡；无现金找零 |
| `B < P`，刷卡且 `cardOffset` 关 | 不使用余额，全额 `P` 走 MDB 刷卡；无现金找零 |
| 制作成功 | 调用 `finishTransaction(success=true)`：现金按 `R` 找零；刷卡无找零，直接结束 |
| 制作失败/取消 | 调用 `finishTransaction(success=false)` 或 `cancelPay()`：退回本次现金/刷卡金额，并恢复已扣余额 |
| 找零/退款不足 | 进入 `SAVE_BALANCE`：现金未结清金额 `deposit()` 到本地账户；刷卡未结清金额仅记录日志 |

### 4.2 状态机

```
[IDLE]
   │ startPayment
   ▼
[WAIT_PAY]
   ├─ B >= P ──────────────▶ [BREWING]（余额支付，无 MDB）
   └─ B < P ──▶ 硬件支付 ───▶ [BREWING]
                                 │
                                 ├─ MAKE success ──▶ 有找零 ? [PAYOUT] : [DONE]
                                 │                      └─ 找零不足 ──▶ [SAVE_BALANCE] ──▶ [DONE]
                                 └─ MAKE fail / 取消 ──▶ [REFUND] ──▶ [DONE]
                                                              └─ 退款不足 ──▶ [SAVE_BALANCE] ──▶ [DONE]
[DONE] ──▶ [IDLE]
```

说明：

- `PAYOUT` 只在确实存在找零金额时出现
- 金额为 `0` 时直接 `DONE`，日志为：`无需找零/退款，交易结清`
- `REFUND` 用于现金退款或取消后恢复余额
- `SAVE_BALANCE` 在 `settle()` 检测到“应退 > 实退”时出现：现金把未结清金额 `deposit()` 到本地账户（下次可抵扣），刷卡只记录日志不写余额
- 状态机中没有独立的“资金校验”状态：现金/刷卡的金额回调与支付完成回调直接把 `WAIT_PAY` 推进到 `BREWING`

## 5. 无投币器处理

当前工程按 **无投币器设备** 运行：

```kotlin
private const val COIN_DEVICE_SUPPORTED = false
```

- 金额上报只统计 `billQty + cardQty`
- 忽略 `coinQty`
- 初始化日志会标记：`投币器=不启用`
- `lib-hw-payment` 内部仍会尝试初始化硬币器，但没有公开开关；初始化失败不会阻断纸币器
- 找零时如果纸币器无法完成，进入 `SAVE_BALANCE`：现金未找零金额转入本地账户余额，不依赖硬币器
- 库内部仍会初始化硬币器（`HardwarePaymentConfig` 无硬币器开关），无硬件时每次 `SETUP` 约 5 秒超时，失败不阻断纸币器
- `changeEnabled = false` 关闭找零功能位：库不再下发 `FEATURE ENABLE(0x37 01)`，收钞不受影响，找零统一走 `SAVE_BALANCE` 沉淀

## 6. 广播接口

### 6.1 发起支付（输入）

`Action: com.coffeeji.payment.plugin.PAY_ACTION`（`StartPayReceiver.ACTION`）

| Extra | 类型 | 说明 |
| --- | --- | --- |
| `ORDER_ID` | String | 订单号，必填；用于支付结果关联 |
| `ORDER_MONEY` | String | 金额（元），必填，大于 0 |
| `PRODUCT_ID` | String | 可选，商品 ID（日志用） |
| `PRODUCT_NAME` | String | 可选，商品名称，悬浮窗展示 |
| `SCAN_CODE` | String | 可选，扫码值，悬浮窗展示 |

### 6.2 支付结果（输出）

`Action: com.coffeeji.payment.plugin.PAY_STATE_ACTION`（`StartPayReceiver.RESULT_ACTION`）

| Extra | 说明 |
| --- | --- |
| `STATE` | `success` / `fail` |
| `MESSAGE` | 结果描述 |
| `MONEY` | 原 `ORDER_MONEY` 值 |
| `ORDER_ID` | 订单号（悬浮窗流程携带；`StartPayReceiver` 直接失败分支不带） |
| `ACCOUNT` | 预留字段（悬浮窗流程携带，当前为空串） |
| `PASSWORD` | 预留字段（悬浮窗流程携带，当前为空串） |

### 6.3 取消支付（输入）

`Action: com.coffeeji.payment.plugin.PAY_CANCEL_ACTION`，携带 `ORDER_ID`、`ORDER_MONEY`。

### 6.4 制作反馈（输入）

`Action: com.coffeeji.payment.plugin.MAKE_STATE_ACTION`，携带 `ORDER_ID`、`ORDER_MONEY`、`STATE`（`success` / `fail`）。

### 6.5 金额回传（输出）

`Action: com.coffeeji.payment.plugin.PAY_AMOUNT_ACTION`（`PaymentBroadcast.AMOUNT_ACTION`）。

仅在现金支付、且硬件金额上报相比上次有增量时回传该增量；刷卡或纯余额支付不回传。

| Extra | 类型 | 说明 |
| --- | --- | --- |
| `PAY_AMOUNT` | String | 本次新增纸币金额，单位元，保留两位小数，如 `1.00` |

## 7. 本地账户

`domain/LocalAccount.kt` 使用 SharedPreferences 持久化余额，内部单位为分。

- `deposit()` 用于两处：交易取消/制作失败时恢复本次实际扣除的余额；现金找零/退款未结清时沉淀剩余金额
- 刷卡场景的未结清金额不写入本地账户，只有日志记录
- 是否允许用余额抵扣由 `PaymentSettings` 控制：`isCashBalanceOffsetEnabled()`（默认 `true`）、`isCardBalanceOffsetEnabled()`（默认 `false`）
- 抵扣开启且 `B >= P` 时，现金/刷卡都直接余额支付，不进入 MDB 流程

## 8. 调试界面

`MainActivity` 提供：

- 串口路径显示与切换
- HTTP 通知地址设置
- 开关：`Cash: deduct local balance`（默认开）、`Card: deduct local balance`（默认关）
- 悬浮窗权限申请
- 常驻前台服务开关
- 测试按钮：
  - `Initiate payments`
  - `Cancel payment`
  - `Feedback payment-success`
  - `Feedback payment-Fail`

支付方式悬浮窗包含：

- 订单金额
- 商品名称
- 扫码值
- `Cash Payment`
- `Card Payment`
- `Cancel`
- 右上角 60 秒倒计时：超时自动取消支付、回传 `STATE=fail`（`MESSAGE=payment timeout`）并移除悬浮窗；选择支付方式或点 `Cancel` 时倒计时停止
- 卡片以外的全屏区域背景透明，不遮挡下层界面

## 9. 构建

需要 JDK 17（AGP 8.6）：

```powershell
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
.\gradlew.bat :app:assemblePluginDebug
```

产品风味：`plugin`（默认）、`scanner`。
