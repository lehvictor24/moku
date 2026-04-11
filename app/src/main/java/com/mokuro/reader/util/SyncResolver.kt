package com.mokuro.reader.util

import com.mokuro.reader.model.SyncAnchor
import kotlin.math.max
import kotlin.math.roundToInt

enum class SyncStatus { ANCHORED, INTERPOLATED, UNSYNCED }

data class SyncResult(val en: Int, val status: SyncStatus)

object SyncResolver {
    fun resolve(jpPage: Int, anchors: List<SyncAnchor>): SyncResult {
        if (anchors.isEmpty()) return SyncResult(jpPage, SyncStatus.UNSYNCED)
        val sorted = anchors.sortedBy { it.jp }

        // Exact match
        sorted.find { it.jp == jpPage }?.let {
            return SyncResult(it.en, SyncStatus.ANCHORED)
        }

        val lo = sorted.lastOrNull { it.jp < jpPage }
        val hi = sorted.firstOrNull { it.jp > jpPage }

        return when {
            lo != null && hi != null -> {
                val t = (jpPage - lo.jp).toFloat() / (hi.jp - lo.jp)
                val en = (lo.en + t * (hi.en - lo.en)).roundToInt()
                SyncResult(max(0, en), SyncStatus.INTERPOLATED)
            }
            lo != null -> {
                val offset = lo.en - lo.jp
                SyncResult(max(0, jpPage + offset), SyncStatus.INTERPOLATED)
            }
            hi != null -> {
                val offset = hi.en - hi.jp
                SyncResult(max(0, jpPage + offset), SyncStatus.INTERPOLATED)
            }
            else -> SyncResult(jpPage, SyncStatus.UNSYNCED)
        }
    }
}
