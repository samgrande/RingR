package com.hexcorp.ringr.service

import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import com.hexcorp.ringr.MainActivity
import com.hexcorp.ringr.R
import com.hexcorp.ringr.RingRApp
import com.hexcorp.ringr.extractor.ExtractorManager
import com.hexcorp.ringr.extractor.PcmData
import com.hexcorp.ringr.extractor.RingRExtractionException
import com.hexcorp.ringr.extractor.VideoMeta
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File

data class DownloadResult(
    val jobId: String,
    val cleanUrl: String,
    val meta: VideoMeta,
    val sourceFile: File,
    val pcmFile: File?,
    val pcmData: PcmData?,
    val waveform: List<Float>,
)

enum class LoadingStage {
    FETCHING_INFO,
    DOWNLOADING_AUDIO,
    PREPARING_AUDIO,
    BUILDING_WAVEFORM,
    CREATING_RINGTONE,
}

data class LoadingProgress(
    val stage: LoadingStage,
    val fraction: Float?,
)

object DownloadEventBus {
    private val _result = MutableStateFlow<DownloadResult?>(null)
    val result: StateFlow<DownloadResult?> = _result.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    private val _progress = MutableStateFlow<LoadingProgress?>(null)
    val progress: StateFlow<LoadingProgress?> = _progress.asStateFlow()

    fun post(result: DownloadResult) { _result.value = result }
    fun postError(msg: String) { _error.value = msg }
    fun postProgress(stage: LoadingStage, fraction: Float?) {
        _progress.value = LoadingProgress(stage, fraction?.coerceIn(0f, 1f))
    }
    fun clear() {
        _result.value = null
        _error.value = null
        _progress.value = null
    }
}

class DownloadService : Service() {

    private lateinit var manager: ExtractorManager
    private var downloadJob: Job? = null
    private var activeJobId: String? = null
    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    override fun onCreate() {
        super.onCreate()
        manager = ExtractorManager(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                cancelDownload(intent.getStringExtra(EXTRA_JOB_ID))
                return START_NOT_STICKY
            }
            else -> {
                val url = intent?.getStringExtra(EXTRA_URL) ?: return START_NOT_STICKY
                val jobId = intent?.getStringExtra(EXTRA_JOB_ID) ?: return START_NOT_STICKY
                val cleanUrl = intent?.getStringExtra(EXTRA_CLEAN_URL) ?: url
                startDownload(url, jobId, cleanUrl)
                return START_NOT_STICKY
            }
        }
    }

    private var cancelled = false

    private fun startDownload(url: String, jobId: String, cleanUrl: String) {
        cancelled = false
        activeJobId = jobId
        DownloadEventBus.clear()
        reportProgress(jobId, LoadingStage.FETCHING_INFO, null)
        startForeground(NOTIFICATION_ID, buildForegroundNotification())

        downloadJob = serviceScope.launch {
            try {
                if (!isActive || cancelled) return@launch
                val extracted = manager.fetchAndExtract(url, jobId) { fraction ->
                    reportProgress(jobId, LoadingStage.DOWNLOADING_AUDIO, fraction)
                }
                if (!isActive || cancelled) return@launch
                val meta = extracted.meta
                val sourceFile = extracted.file
                val pcmFile = manager.pcmFile(jobId)
                reportProgress(jobId, LoadingStage.PREPARING_AUDIO, null)
                val pcmData = manager.extractPcm(
                    sourceFile = sourceFile,
                    pcmOutFile = pcmFile,
                    durationSeconds = meta.durationSeconds,
                ) { fraction ->
                    reportProgress(jobId, LoadingStage.PREPARING_AUDIO, fraction)
                }
                if (!isActive || cancelled) return@launch
                reportProgress(jobId, LoadingStage.PREPARING_AUDIO, 1f)
                reportProgress(jobId, LoadingStage.BUILDING_WAVEFORM, 0f)
                val waveform = manager.extractWaveform(pcmFile, pcmData) { fraction ->
                    reportProgress(jobId, LoadingStage.BUILDING_WAVEFORM, fraction)
                }

                if (cancelled) return@launch
                reportProgress(jobId, LoadingStage.BUILDING_WAVEFORM, 1f)
                DownloadEventBus.post(DownloadResult(jobId, cleanUrl, meta, sourceFile, pcmFile, pcmData, waveform))

                if (!RingRApp.isForeground) {
                    showReadyNotification(meta.title)
                }
            } catch (e: CancellationException) {
                Log.i(TAG, "Download cancelled for $url")
                throw e
            } catch (e: RingRExtractionException) {
                if (!cancelled) {
                    Log.e(TAG, "Download failed for $url", e)
                    val msg = e.message ?: "Download failed"
                    DownloadEventBus.postError(msg)
                    if (!RingRApp.isForeground) {
                        showFailedNotification(msg)
                    }
                }
            } catch (e: Exception) {
                if (!cancelled) {
                    Log.e(TAG, "Download failed for $url", e)
                    val msg = e.message ?: "Download failed"
                    DownloadEventBus.postError(msg)
                    if (!RingRApp.isForeground) {
                        showFailedNotification(msg)
                    }
                }
            } finally {
                if (activeJobId == jobId) {
                    activeJobId = null
                    stopSelf()
                }
            }
        }
    }

    private fun reportProgress(jobId: String, stage: LoadingStage, fraction: Float?) {
        if (!cancelled && activeJobId == jobId) {
            DownloadEventBus.postProgress(stage, fraction)
        }
    }

    private fun cancelDownload(jobId: String?) {
        cancelled = true
        activeJobId = null
        jobId?.let { manager.cancel(it) }
        downloadJob?.cancel()
        downloadJob = null
        stopSelf()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        super.onDestroy()
        cancelled = true
        activeJobId = null
        downloadJob?.cancel()
        downloadJob = null
        serviceScope.cancel()
    }

    private fun buildForegroundNotification() = NotificationCompat.Builder(this, RingRApp.DOWNLOAD_CHANNEL_ID)
        .setContentTitle("Downloading audio")
        .setContentText("Preparing your ringtone...")
        .setSmallIcon(R.drawable.ic_notification_tune)
        .setOngoing(true)
        .build()

    private fun showReadyNotification(title: String) {
        showNotification("Ringtone ready to crop!", title)
    }

    private fun showFailedNotification(message: String) {
        showNotification("Download failed", message)
    }

    private fun showNotification(title: String, text: String) {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(this, RingRApp.READY_CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_notification_tune)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .build()

        val mgr = getSystemService(android.app.NotificationManager::class.java)
        mgr.notify(READY_NOTIFICATION_ID, notification)
    }

    companion object {
        const val ACTION_CANCEL = "com.hexcorp.ringr.action.CANCEL"
        const val EXTRA_URL = "url"
        const val EXTRA_JOB_ID = "job_id"
        const val EXTRA_CLEAN_URL = "clean_url"
        private const val NOTIFICATION_ID = 1
        private const val READY_NOTIFICATION_ID = 2
        private const val TAG = "DownloadService"
    }
}
