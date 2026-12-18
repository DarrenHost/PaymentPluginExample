package com.gs.payment.plugin.domain

import android.content.Context
import android.os.Environment
import com.gs.payment.plugin.PaymentApplication
import com.gs.payment.plugin.utils.Logger
import com.gs.payment.plugin.utils.toYuanText
import java.io.File

private const val TAG = "LocalAccount"

/**
 * 本地账户余额，单位：分。
 * 找零/退款失败时未能退回的金额沉淀到此账户，下次支付可抵扣商品金额。
 *
 * SharedPreferences 会随卸载被删除，因此同时在外部公共目录保存一份；
 * 重新安装后优先从外部文件恢复，避免余额丢失。
 */
object LocalAccount {

    private const val PREF_NAME = "payment_local_account"
    private const val KEY_BALANCE_YUAN = "balance_yuan"
    private const val EXTERNAL_DIR = "A_GSWYData/PaymentPlugin"
    private const val BALANCE_FILE_NAME = "local_balance.txt"

    private val preferences
        get() = PaymentApplication.appContext.getSharedPreferences(
            PREF_NAME,
            Context.MODE_PRIVATE
        )

    private val balanceFile: File
        get() = File(Environment.getExternalStorageDirectory(), "$EXTERNAL_DIR/$BALANCE_FILE_NAME")

    @Synchronized
    fun getBalanceFen(): Long {
        val persisted = readBalanceFromFile()
        if (persisted != null) {
            syncPreferences(persisted)
            return persisted
        }
        val legacy = preferences.getLong(KEY_BALANCE_YUAN, 0L).coerceAtLeast(0L)
        // 首次升级：把老数据迁移到外部文件，卸载重装后也能恢复
        writeBalanceToFile(legacy)
        return legacy
    }

    @Synchronized
    fun setBalanceFen(amountFen: Long) {
        val amount = amountFen.coerceAtLeast(0L)
        syncPreferences(amount)
        writeBalanceToFile(amount)
        Logger.i(TAG, "本地账户余额更新为 ${amount.toYuanText()}元")
    }

    /** 沉淀金额并返回沉淀后的余额。 */
    @Synchronized
    fun deposit(amountFen: Long): Long {
        if (amountFen <= 0L) return getBalanceFen()
        val next = getBalanceFen() + amountFen
        setBalanceFen(next)
        return next
    }

    private fun syncPreferences(amountFen: Long) {
        preferences.edit()
            .putLong(KEY_BALANCE_YUAN, amountFen)
            .apply()
    }

    private fun readBalanceFromFile(): Long? = try {
        balanceFile.takeIf { it.exists() }
            ?.readText(Charsets.UTF_8)
            ?.trim()
            ?.toLongOrNull()
            ?.coerceAtLeast(0L)
    } catch (t: Throwable) {
        Logger.w(TAG, "读取外部余额文件失败: ${t.message}")
        null
    }

    private fun writeBalanceToFile(amountFen: Long) {
        try {
            val dir = balanceFile.parentFile ?: return
            if (!dir.exists() && !dir.mkdirs()) {
                Logger.w(TAG, "无法创建外部余额目录: ${dir.absolutePath}")
                return
            }
            val tempFile = File(dir, "$BALANCE_FILE_NAME.tmp")
            tempFile.writeText(amountFen.toString(), Charsets.UTF_8)
            if (!tempFile.renameTo(balanceFile)) {
                balanceFile.writeText(amountFen.toString(), Charsets.UTF_8)
            }
        } catch (t: Throwable) {
            Logger.w(TAG, "写入外部余额文件失败: ${t.message}")
        }
    }

    //attachCode
    var getAttachCode = ""
}
