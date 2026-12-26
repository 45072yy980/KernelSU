package me.diksu.ultra.shizuku

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.PersistableBundle
import android.util.Log

/**
 * 内置 Shizuku 的开机自启入口。
 *
 * 3.x 把这件事挂在 [me.diksu.ultra.susfs.SusfsBootReceiver] 的尾部，而那个
 * 接收器在 SUSFS 未加载 / 重放失败次数超限时会提前 return，导致自启被整段
 * 跳过 —— 这是"开机自启时好时坏、多数时候根本没启动"的根因。
 *
 * 现在自启独立成广播接收器：
 * - `BOOT_COMPLETED`：开机完成（用户解锁后才会派发，此时私有存储可读）；
 * - `MY_PACKAGE_REPLACED`：应用更新后补一次，避免更新后要手动开一次；
 * - [ACTION_START_NOW]：面板里的"立即自启"，走同一条路径，行为可预期。
 *
 * 等待与重试都交给 [ShizukuAutostart]，结果持久化后由面板读取展示。
 */
class ShizukuBootReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "ShizukuBootReceiver"

        /** 面板"立即自启"用的一次性动作。 */
        const val ACTION_START_NOW = "me.diksu.ultra.action.START_SHIZUKU"
        private const val JOB_ID = 0x53485A4B
    }

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED &&
            action != ACTION_START_NOW
        ) {
            return
        }
        if (!ShizukuServiceManager.isEnabled()) {
            Log.i(TAG, "autostart disabled, skip ($action)")
            return
        }

        val appContext = context.applicationContext
        val scheduler = appContext.getSystemService(JobScheduler::class.java)
        if (scheduler == null) {
            Log.w(TAG, "JobScheduler unavailable, cannot schedule Shizuku autostart")
            return
        }
        val source = when (action) {
            Intent.ACTION_BOOT_COMPLETED -> "boot"
            Intent.ACTION_MY_PACKAGE_REPLACED -> "package-replaced"
            else -> "manual"
        }
        val extras = PersistableBundle().apply {
            putString(ShizukuAutostartJobService.EXTRA_SOURCE, source)
        }
        val job = JobInfo.Builder(
            JOB_ID,
            ComponentName(appContext, ShizukuAutostartJobService::class.java),
        )
            .setMinimumLatency(if (action == ACTION_START_NOW) 0L else 1_000L)
            .setOverrideDeadline(10_000L)
            .setExtras(extras)
            .build()
        val scheduled = scheduler.schedule(job)
        Log.i(TAG, "Shizuku autostart job scheduled ($action): $scheduled")
    }
}
