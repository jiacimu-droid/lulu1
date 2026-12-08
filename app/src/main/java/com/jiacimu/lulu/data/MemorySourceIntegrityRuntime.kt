package com.jiacimu.lulu.data

import android.content.Context
import com.jiacimu.lulu.LuluRepositories
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * One-time repair for stores written before commit-time source validation.
 * New edits, deletions and recall receipts invalidate their dependent entries
 * at the event boundary. Idle processes do not need a sweep job.
 */
internal object MemorySourceIntegrityRuntime {
    private val repairMutex = Mutex()

    suspend fun repairLegacyAfterBackfill(
        context: Context,
        reconcile: suspend () -> Boolean = LuluRepositories.memory::reconcileLegacyDerivedSources,
    ) = repairMutex.withLock {
        val prefs = context.applicationContext.getSharedPreferences("lulu_memory_integrity_v1", Context.MODE_PRIVATE)
        if (prefs.getBoolean("legacy_repaired", false) || !reconcile()) return@withLock
        check(prefs.edit().putBoolean("legacy_repaired", true).commit()) {
            "记忆来源检查进度保存失败"
        }
    }
}
