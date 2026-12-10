package dev.afina.core.llm

import android.content.ContentValues
import dev.afina.core.storage.CoreStore

/**
 * Budget reservations with settlement. Reserving before the network call and
 * settling after it prevents concurrent requests from all observing the same
 * remaining budget. Provider billing is the source of truth; this is a local
 * safety limit, not an invoice.
 */
class BudgetManager(private val store: CoreStore) {
    private val db get() = store.writableDatabase
    private val reservationKeys = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val seq = java.util.concurrent.atomic.AtomicLong()

    @Synchronized
    fun reserve(requestId: String, userId: String?, category: String, estimateUsd: Double, config: LlmConfig, now: Long = System.currentTimeMillis()): Boolean {
        recoverStale(now)
        val dayStart = now - 24L * 3600 * 1000
        val monthStart = now - 30L * 24 * 3600 * 1000
        val today = spend(dayStart, null, null)
        val month = spend(monthStart, null, null)
        val userToday = if (userId != null) spend(dayStart, userId, null) else 0.0
        val backgroundToday = spend(dayStart, null, "memory")
        val active = activeReservations(now)
        val activeUser = if (userId != null) activeReservations(now, userId) else 0.0
        val activeBackground = activeReservations(now, null, "memory")
        if (config.dailyLimitUsd <= 0 || today + active + estimateUsd > config.dailyLimitUsd) return false
        if (config.monthlyLimitUsd <= 0 || month + active + estimateUsd > config.monthlyLimitUsd) return false
        if (config.userDailyLimitUsd > 0 && userId != null && userToday + activeUser + estimateUsd > config.userDailyLimitUsd) return false
        if (category == "memory" && config.backgroundDailyLimitUsd > 0 &&
            backgroundToday + activeBackground + estimateUsd > config.backgroundDailyLimitUsd) return false
        // One logical request can make a first call and a follow-up after tool
        // execution. The DB key must be unique per call, while settle/release
        // still address the logical request.
        val storedKey = "$requestId#${seq.incrementAndGet()}"
        return try {
            db.insertOrThrow("llm_reservations", null, ContentValues().apply {
                put("reservation_id", "res_" + store.random(12)); put("request_id", storedKey)
                put("user_id", userId); put("category", category)
                put("estimated_cost", estimateUsd); put("actual_cost", 0.0)
                put("status", "active"); put("created_at", now); put("updated_at", now)
            })
            reservationKeys[requestId] = storedKey
            true
        } catch (_: Throwable) { false }
    }

    @Synchronized
    fun settle(requestId: String, actualCost: Double, now: Long = System.currentTimeMillis()) {
        val key = reservationKeys[requestId] ?: requestId
        db.update("llm_reservations", ContentValues().apply {
            put("actual_cost", actualCost); put("status", "settled"); put("updated_at", now)
        }, "request_id=?", arrayOf(key))
    }

    @Synchronized
    fun release(requestId: String, now: Long = System.currentTimeMillis()) {
        val key = reservationKeys[requestId] ?: requestId
        db.update("llm_reservations", ContentValues().apply {
            put("status", "released"); put("updated_at", now)
        }, "request_id=? AND status='active'", arrayOf(key))
    }

    fun recoverStale(now: Long = System.currentTimeMillis()) {
        db.execSQL("UPDATE llm_reservations SET status='released', updated_at=? WHERE status='active' AND created_at<?",
            arrayOf(now, now - 10 * 60_000))
    }

    fun spentToday(now: Long = System.currentTimeMillis()): Double = spend(now - 24L * 3600 * 1000, null, null)

    fun activeCost(now: Long = System.currentTimeMillis()): Double = activeReservations(now)

    private fun spend(since: Long, userId: String?, category: String?): Double {
        val where = StringBuilder("ts>=?")
        val args = mutableListOf<Any>(since)
        if (userId != null) { where.append(" AND user_id=?"); args += userId }
        if (category != null) { where.append(" AND category=?"); args += category }
        val c = db.rawQuery("SELECT COALESCE(SUM(cost),0) FROM llm_usage WHERE $where",
            args.map { it.toString() }.toTypedArray())
        return try { if (c.moveToFirst()) c.getDouble(0) else 0.0 } finally { c.close() }
    }

    private fun activeReservations(now: Long, userId: String? = null, category: String? = null): Double {
        val where = StringBuilder("status='active' AND created_at>=?")
        val args = mutableListOf<Any>(now - 10 * 60_000)
        if (userId != null) { where.append(" AND user_id=?"); args += userId }
        if (category != null) { where.append(" AND category=?"); args += category }
        val c = db.rawQuery("SELECT COALESCE(SUM(estimated_cost),0) FROM llm_reservations WHERE $where",
            args.map { it.toString() }.toTypedArray())
        return try { if (c.moveToFirst()) c.getDouble(0) else 0.0 } finally { c.close() }
    }
}
