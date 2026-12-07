package com.jiacimu.lulu.data

import android.content.Context
import org.junit.Assert.assertTrue

/** Open a fresh reader against the same SQLite chat rows the application wrote.
 * Legacy preference-only tests intentionally keep their own v1 Store setup. */
internal fun reopenProductionChatFromDisk(context: Context): InMemoryLuluChatStore {
    assertTrue("The production Store must have migrated to SQLite", ChatRowStorage.enabled(context))
    return InMemoryLuluChatStore(incrementalStorage = true).also { it.initialize(context) }
}
