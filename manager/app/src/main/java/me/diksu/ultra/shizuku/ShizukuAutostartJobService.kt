package me.diksu.ultra.shizuku

import android.app.job.JobParameters
import android.app.job.JobService
import android.util.Log

/**
 * 把开机自启的重试从 BroadcastReceiver 挪到 JobService。
 *
 * 之前的 receiver 用 goAsync() 睡几分钟等 root，超过广播接收器的后台执行
 * 预算就会被系统杀掉；而且越狱模式的 root 要等用户重新提权，广播早已结束。
 * 这里只负责把 "等 root + 拉起 server" 放进一个可被 JobScheduler 管理的后台
 * 任务；越狱成功后管理器进程重启时，MainActivity 还会再触发一次立即启动。
 */
class ShizukuAutostartJobService : JobService() {

    @Volatile
    private var stopped = false
    private var worker: Thread? = null

    override fun onStartJob(params: JobParameters): Boolean {
        if (!ShizukuServiceManager.isEnabled()) {
            jobFinished(params, false)
            return false
        }
        stopped = false
        val appContext = applicationContext
        val source = params.extras?.getString(EXTRA_SOURCE) ?: "boot"
        val thread = Thread({
            try {
                ShizukuAutostart.run(appContext, source, 5)
            } catch (t: Throwable) {
                Log.w(TAG, "Shizuku autostart job failed", t)
            } finally {
                if (!stopped) {
                    // 开机任务只做这一轮（约 7 分钟）；越狱模式下 root 要等用户
                    // 重新提权，不能在这里无限重排，否则后台会一直耗电。
                    // 重新提权后管理器会被重新拉起，MainActivity 会立即补一次。
                    jobFinished(params, false)
                }
            }
        }, "shizuku-autostart")
        worker = thread
        thread.start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        stopped = true
        worker?.interrupt()
        return true
    }

    companion object {
        const val EXTRA_SOURCE = "autostart_source"
        private const val TAG = "ShizukuAutostartJob"
    }
}
