package com.wangzan101.mika.cap.phone.shell

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context

/** Recheck the live top app inside the shell, independently of the sender's
 * window check. Presses only target the helper's current virtual display.
 * Key events also need the UID of the actual Android user running that task. */
@SuppressLint("PrivateApi")
internal object LuluShellInputTarget {
    private val tasks: Any by lazy {
        Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null)!!
    }
    private val taskInfo by lazy { Class.forName("android.app.TaskInfo") }

    internal fun matches(displayId: Int, observedDisplay: Int, requestedPackage: String,
        observedPackage: String?, userId: Int,
    ): Boolean = displayId > 0 && observedDisplay == displayId && requestedPackage.isNotBlank() &&
        requestedPackage == observedPackage && userId >= 0

    fun userOfTopApp(displayId: Int, packageName: String): Int? {
        if (displayId <= 0 || packageName.isBlank()) return null
        return runCatching {
            val manager = tasks
            val onDisplay = manager.javaClass.methods.firstOrNull {
                it.name == "getTasks" && it.parameterCount == 4
            }
            val rows = if (onDisplay != null) {
                onDisplay.invoke(manager, 1, false, false, displayId) as List<*>
            } else {
                val all = manager.javaClass.methods.first { it.name == "getTasks" && it.parameterCount == 3 }
                all.invoke(manager, 40, false, false) as List<*>
            }
            val displayField = taskInfo.getField("displayId")
            val top = rows.firstOrNull { it != null && displayField.getInt(it) == displayId }
                ?: return@runCatching null
            val pkg = (taskInfo.getField("topActivity").get(top) as? ComponentName)?.packageName
            val userId = taskInfo.getField("userId").getInt(top)
            userId.takeIf { matches(displayId, displayField.getInt(top), packageName, pkg, it) }
        }.getOrNull()
    }

    fun uidOfTopApp(context: Context, displayId: Int, packageName: String): Int? {
        val userId = userOfTopApp(displayId, packageName) ?: return null
        val pm = context.packageManager
        return runCatching {
            (if (userId == 0) pm.getPackageUid(packageName, 0) else
                pm.javaClass.getMethod("getPackageUidAsUser", String::class.java,
                    Int::class.java, Int::class.java).invoke(pm, packageName, 0, userId) as Int)
                .takeIf { it >= 0 }
        }.getOrNull()
    }
}
