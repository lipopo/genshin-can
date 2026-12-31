package com.teyvat.companion.core.shizuku

internal data class DailyProgress(val completed: Int, val resin: Int?) {
    companion object {
        fun read(summary: List<String>, rewards: List<String>): DailyProgress? {
            if (summary.none { "委托奖励" in it } || rewards.none { "历练" in it }) return null
            val count = summary.mapNotNull { Regex("(?<![0-9])([0-4])/4$").find(it)?.groupValues?.get(1)?.toIntOrNull() }.singleOrNull() ?: return null
            val resin = summary.mapNotNull { Regex("([0-9]{1,3})/120$").find(it.replace("O/120","0/120"))?.groupValues?.get(1)?.toIntOrNull() }.singleOrNull()
            return DailyProgress(count, resin)
        }
    }
}
