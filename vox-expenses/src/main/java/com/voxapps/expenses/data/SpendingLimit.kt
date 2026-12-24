package com.voxapps.expenses.data

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * A user-configured spending limit, checked periodically by
 * [com.voxapps.expenses.domain.limits.SpendingLimitCheckWorker]. [categoryId] null means an overall
 * limit across all expenses; otherwise it applies only to that category. [amountHomeCurrency] is
 * always in the user's home currency (see `ExpensesSettings.homeCurrency`) — comparisons convert each
 * expense's own currency into it at check time via [com.voxapps.expenses.data.ExchangeRateRepository],
 * on the cached rates that the reports use too.
 */
@Entity(
    tableName = "spending_limits",
    indices = [Index("categoryId")]
)
data class SpendingLimit(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val categoryId: Long? = null,
    val amountHomeCurrency: Double,
    val period: String,
    val createdAt: Long = System.currentTimeMillis(),
    /**
     * Whether only records made on this device count toward the limit — true by default, so someone
     * else's spending that a device sync adds to the ledger does not count against a personal
     * budget. Unticked, records from every device count: a shared budget.
     */
    val ownDeviceOnly: Boolean = true
) {
    companion object {
        const val PERIOD_WEEKLY = "WEEKLY"
        const val PERIOD_MONTHLY = "MONTHLY"
    }
}
