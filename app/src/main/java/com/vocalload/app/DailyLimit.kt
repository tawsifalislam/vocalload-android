package com.vocalload.app

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class DailyLimit(context: Context) {
    private val preferences =
        context.getSharedPreferences("daily-limit", Context.MODE_PRIVATE)

    fun usedToday(): Int {
        if (preferences.getString(KEY_DATE, null) != today()) return 0
        return preferences.getInt(KEY_COUNT, 0).coerceIn(0, DAILY_LIMIT)
    }

    fun recordSuccess(): Int {
        val count = (usedToday() + 1).coerceAtMost(DAILY_LIMIT)
        check(preferences.edit().putString(KEY_DATE, today()).putInt(KEY_COUNT, count).commit()) {
            "Could not save today's separation count."
        }
        return count
    }

    private fun today(): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    private companion object {
        const val KEY_DATE = "date"
        const val KEY_COUNT = "count"
        const val DAILY_LIMIT = 4
    }
}
