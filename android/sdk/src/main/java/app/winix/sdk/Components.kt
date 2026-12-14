package app.winix.sdk

import android.app.Service
import android.app.job.JobParameters
import android.app.job.JobService
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.os.IBinder
import android.os.Handler
import android.os.Looper

class WinixInitializer : ContentProvider() {
    override fun onCreate(): Boolean {
        context?.let {
            Winix.attach(it)
            Winix.initializeFromManifest(it)
        }
        return true
    }
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, order: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?): Int = 0
}

class WinixJobService : JobService() {
    private val handler = Handler(Looper.getMainLooper())
    private var stopped = false
    override fun onStartJob(params: JobParameters): Boolean {
        stopped = false
        val deadline = System.currentTimeMillis() + 20000
        Winix.attach(this)
        Winix.initializeFromManifest(this)
        Winix.flush()
        fun check() {
            if (stopped) return
            Winix.diagnostics().whenComplete { result, _ ->
                handler.post {
                    if (!stopped) {
                        if (result == null || result.queued == 0 || System.currentTimeMillis() >= deadline) {
                            stopped = true
                            jobFinished(params, result != null && result.queued > 0)
                        } else handler.postDelayed({ check() }, 500)
                    }
                }
            }
        }
        handler.postDelayed({ check() }, 200)
        return true
    }
    override fun onStopJob(params: JobParameters): Boolean {
        stopped = true
        handler.removeCallbacksAndMessages(null)
        return true
    }
}

class WinixDiscoveryService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null
}
