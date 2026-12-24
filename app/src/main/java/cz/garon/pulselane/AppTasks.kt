package cz.garon.pulselane

import android.app.Activity
import android.app.ActivityManager
import android.content.Intent

/** Shares are entries into one library, not independent Android documents. */
internal object AppTasks {
    /** A sender may omit NEW_TASK. Leave its stack and copy the entire URI grant/payload. */
    fun forwardForeignShare(activity: Activity, incoming: Intent): Boolean {
        if (incoming.action !in listOf(Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE) || activity.isTaskRoot) return false
        val tasks = activity.getSystemService(ActivityManager::class.java).appTasks
        // AppTasks contains tasks owned by our UID, not another app's stack hosting our Activity.
        if (tasks.any { runCatching { it.taskInfo.taskId == activity.taskId }.getOrDefault(false) }) return false
        val grants = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
            Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
        activity.startActivity(Intent(incoming).setClass(activity, MainActivity::class.java).apply {
            flags = (incoming.flags and grants) or Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        })
        activity.finish()
        return true
    }

    /** Clean cards left by pre-0.19.1 document shares, without ending a game or another app. */
    fun removeLegacyDuplicates(activity: Activity) {
        if (!activity.isTaskRoot) return
        for (task in activity.getSystemService(ActivityManager::class.java).appTasks) {
            runCatching {
                val info = task.taskInfo
                if (info.taskId == activity.taskId || info.numActivities > 1) return@runCatching
                val root = info.baseIntent.component ?: return@runCatching
                if (root.packageName != activity.packageName || root.className != MainActivity::class.java.name) return@runCatching
                if (info.topActivity != null && info.topActivity != root) return@runCatching
                task.finishAndRemoveTask()
            }
        }
    }
}
