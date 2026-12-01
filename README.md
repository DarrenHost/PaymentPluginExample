# Payment plugin debugging

Android 支付插件示例。当前支付通道为 **MDB 纸币器**，使用 `lib-hw-payment-release.jar` 中的 `MdbBillController` / `MdbEventDispatcher` 完成收钞、入账与找零；原 MDB 刷卡器（Cashless）实现已移除。

## 1. 依赖

| 依赖 | 作用 |
| --- | --- |
| `app/libs/lib-hw-payment-release.jar` | MDB 支付协议库，提供纸币器控制器、事件分发器、命令模型 |
| `app/libs/lib-hw-common-release.jar` | payment jar 的依赖库（Logger、MdbFrameType 等公共类），必须同时引入 |
| `com.github.chyi-dev:ok-serialport` | 串口连接与粘包处理（AAR，含 so） |
| WorkManager / XLog | 服务保活监控 / 日志 |

> payment jar 是薄包，不包含 common 的类；单独引入会在编译或运行时缺少 `com.gs.lib.hw.common.*`。

## 2. 核心模块

| 文件 | 职责 |
| --- | --- |
| `MainActivity.kt` | 调试界面、日志展示、串口路径切换、广播测试入口 |
| `service/PaymentService.kt` | 前台服务，打开串口并关联 MDB 纸币器 |
| `receiver/StartPayReceiver.kt` | 接收 `PAY_ACTION`，发起纸币支付 |
| `receiver/CancelPayReceiver.kt` | 接收 `PAY_CANCEL_ACTION`，取消并退款 |
| `receiver/FeedbackPayReceiver.kt` | 接收 `MAKE_STATE_ACTION`，处理制作结果 |
| `receiver/PaymentBroadcast.kt` | 金额回传广播契约，向外部 APP 回传纸币金额 |
| `mdb/MdbBillPaymentManager.kt` | 纸币器支付会话管理：初始化、收钞、入账、退款 |
| `mdb/HwMdbTransport.kt` | 把 jar 的 `MdbTransport` 桥接到本工程的 `SerialPortManager` |
| `domain/SerialPortManager.kt` | OkSerialPort 单例封装，收发字节与注册全局事件进程 |
| `domain/LocalAccount.kt` | 本地账户余额（分）读写，处理找零失败后的余额沉淀 |
| `receiver/BootReceiver.kt`、`work/*` | 开机自启与周期性服务监控 |

`CommandBuilder` 中保留的支付命令/结果监听为旧串口协议调试代码，不参与当前 MDB 纸币器流程。

## 3. 启动与初始化流程

```
MainActivity.onCreate / BootReceiver
        │
        ▼
PaymentService.start()
        │  onStartCommand()
        ▼
SerialPortManager.openSerialPort(path, 9600)
        │  串口路径来自 SerialPortConfig，默认 /dev/ttyS3
        ▼
MdbBillPaymentManager.prepare()
        ├─ HwMdbTransport.registerEventDispatcher(jar 的 MdbEventDispatcher)
        │     └─ 向 OkSerialPort 注册全局 ResponseProcess，接收纸币器主动上报
        ├─ 订阅 dispatcher.events（BillAccepted / BillStatus）
        └─ 等待串口连接（最多 2s）→ bill.initialize()
              └─ BillSetup → BillChangeEnable → BillChangeUnit
```

`PaymentService` 为前台服务，`START_STICKY`；`onDestroy()` 会关闭纸币器会话并关闭串口，同时通过 `RestartWatchWorker` 延时 10 秒尝试拉起服务。开机由 `BootReceiver` 延时 10 秒启动服务，`MonitoringWorker` 每 15 分钟检查服务是否存活。

## 4. 支付状态机

变量定义：

- `P`：商品价（`ORDER_MONEY` 转分）
- `B`：本地账户余额（`LocalAccount`，SharedPreferences 持久化）
- `C`：本次投币金额（MDB 纸币器上报面额累加）
- `T = C + B`：可用于支付的资金总额
- `R = T - P`：找零金额

内部计算统一以“分”存储以保证精度；界面展示、提示语、日志和广播金额统一转换为“元”（保留两位小数）。

```
[空闲 IDLE]
   │ 选商品 P
   ▼
[待支付 WAIT_PAY] ──读取余额 B──▶ 展示「余额 B，尚需投币 P-B」
   │ 纸币器实收 C（MDB 上报面额）
   ▼
[资金校验 CHECK]
   ├─ T = C + B ≥ P ──▶ [制作中 BREWING]
   └─ T < P ─────────▶ 回到 [待支付 WAIT_PAY]

[制作中 BREWING]
   ├─ 成功 SUCCESS ──▶ [结算找零 PAYOUT]
   └─ 失败 FAIL ─────▶ [全额退款 REFUND]

[结算找零 PAYOUT]  R = T - P
   ├─ 找零成功 ──▶ [完成 DONE]（资金结清）
   └─ 找零失败 ──▶ [余额沉淀 SAVE_BALANCE]：R 写入本地账户，记录异常 ──▶ [完成 DONE]

[全额退款 REFUND]  应退 = C（本次新投币）
   ├─ 退款成功 ──▶ [完成 DONE]
   └─ 退款失败 ──▶ [余额沉淀 SAVE_BALANCE]：C 写入本地账户 ──▶ [完成 DONE]

[完成 DONE] ──▶ 回 [空闲 IDLE]
```

### 4.1 状态机到代码的映射

| 状态 | 触发 | 实现 |
| --- | --- | --- |
| `IDLE` | 启动 / 会话结束 | `PaymentService` 初始化后等待广播 |
| `WAIT_PAY` | `PAY_ACTION` | `StartPayReceiver` → `MdbBillPaymentManager.startPayment(orderId, price)`；读取 `LocalAccount.getBalanceFen()` 展示差额并开启收钞通道 |
| `CHECK` | 收到 `BillAccepted` 或 `B ≥ P` | `checkFunds()` 计算 `T = C + B`；不足则继续等待投钞 |
| `BREWING` | `T ≥ P` | 扣除本地余额 B，关闭收钞通道，回调支付成功，业务侧制作 |
| `PAYOUT` | `MAKE_STATE_ACTION(STATE=success)` | `payout()` 计算 `R = T - P`，调用 `bill.executeChange(R)` |
| `REFUND` | `MAKE_STATE_ACTION(STATE=fail)` 或取消 | `refundCash()` 只退本次新投币 C |
| `SAVE_BALANCE` | 找零/退款不足 | `LocalAccount.deposit(remainder)`，记录异常日志 |
| `DONE` → `IDLE` | 结算结束 | `finishSession()` 清空会话并复位纸币器累计金额 |

说明：

- `T ≥ P` 时本地余额 B 计入本次交易并从账户扣除；若找零失败，`R` 中未退回的部分重新写入本地账户。
- 制作失败时按规格只退本次新投币 C，不退回已扣除的 B。
- 非支付会话期间的投币会自动存入本地账户，避免资金丢失。
- 纸币找零通过 `MdbBillController.executeChange()` 完成，返回实际退出金额；应收减去实退即为沉淀金额。
- 单张读取面额等于或大于商品价格时，立即通过 `StartPayReceiver` 的 `sendResult()` 回传 `PAY_STATE_ACTION(STATE=success)`；累计资金校验也会触发同一结果，但一次会话只发送一次。

### 4.2 广播驱动顺序

```
PAY_ACTION ──▶ WAIT_PAY ──▶（投钞）CHECK ──▶ BREWING ──▶ 支付结果广播 success
MAKE_STATE_ACTION(success) ──▶ PAYOUT ──▶ SAVE_BALANCE? ──▶ DONE ──▶ IDLE
MAKE_STATE_ACTION(fail)    ──▶ REFUND  ──▶ SAVE_BALANCE? ──▶ DONE ──▶ IDLE
PAY_CANCEL_ACTION ──▶ 发送停止收钞指令 ──▶（WAIT_PAY 时）REFUND ──▶ DONE ──▶ IDLE
```

## 5. 广播接口

### 5.1 发起支付（输入）

`Action: com.coffeeji.payment.plugin.PAY_ACTION`（`StartPayReceiver.ACTION`）

| Extra | 类型 | 说明 |
| --- | --- | --- |
| `ORDER_ID` | String | 订单号，必填 |
| `ORDER_MONEY` | String | 金额（元），必填，大于 0 |
| `PRODUCT_ID` | String | 商品 ID（记录日志用） |
| `PRODUCT_NAME` | String | 商品名称（记录日志用） |
| `SCAN_CODE` | String | 扫码值（记录日志用） |

### 5.2 支付结果（输出）

`Action: com.coffeeji.payment.plugin.PAY_STATE_ACTION`（`StartPayReceiver.RESULT_ACTION`）

| Extra | 说明 |
| --- | --- |
| `STATE` | `success` / `fail` |
| `MESSAGE` | 结果描述 |
| `MONEY` | 原 `ORDER_MONEY` 值 |

### 5.3 取消支付（输入）

`Action: com.coffeeji.payment.plugin.PAY_CANCEL_ACTION`，携带 `ORDER_ID`、`ORDER_MONEY`。

### 5.4 制作反馈（输入）

`Action: com.coffeeji.payment.plugin.MAKE_STATE_ACTION`，携带 `ORDER_ID`、`ORDER_MONEY`、`STATE`（`success` / `fail`）。

### 5.5 金额回传（输出）

`Action: com.coffeeji.payment.plugin.BILL_AMOUNT_ACTION`（`PaymentBroadcast.AMOUNT_ACTION`）。

仅回传纸币金额，不传递面额表、类型、订单或状态参数。触发时机：每次收到纸币上报。

| Extra | 类型 | 说明 |
| --- | --- | --- |
| `BILL_AMOUNT` | String | 单张纸币金额，单位元，保留两位小数，如 `1.00` |

## 6. 调试界面

`MainActivity` 正文上方显示 `Price/Balance/Cash` 金额（单位元）与提示语（如「余额 B，尚需投币 P-B」），并提供：

- **Initiate payments / Initiate payments-Scanner**：发送 `PAY_ACTION` 测试广播（默认金额 0.01 元）。
- **Cancel payment**：发送取消广播。
- **Feedback payment-success / -Fail**：发送制作反馈广播。

库日志通过 `MdbBillPaymentManager.setLogListener` 接入界面日志列表；`BaseBroadReceiver` 的日志通过 `MainActivity.LOG_ACTION` 广播回传。

## 7. 构建

需要 JDK 17（AGP 8.6）：

```powershell
$env:JAVA_HOME = "C:\Users\13261\.jdks\corretto-17.0.16"
.\gradlew.bat :app:assemblePluginDebug
```

产品风味：`plugin`（默认）、`scanner`。
