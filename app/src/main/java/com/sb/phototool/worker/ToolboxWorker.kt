package com.sb.phototool.worker

import android.Manifest
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.sb.phototool.MainActivity
import com.sb.phototool.R
import com.sb.phototool.ToolboxApplication
import com.sb.phototool.data.CompressionOriginalStore
import com.sb.phototool.data.DiagnosticLog
import com.sb.phototool.data.JobStore
import com.sb.phototool.data.OutputStore
import com.sb.phototool.data.SavedFile
import com.sb.phototool.data.SavedOutputIntents
import com.sb.phototool.media.MediaProcessor
import com.sb.phototool.media.ProcessingSummary
import com.sb.phototool.model.CompressJob
import com.sb.phototool.model.CompressionCheckpoint
import com.sb.phototool.model.JobSpec
import com.sb.phototool.model.JobType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * Only a collage or a GIF / animation result is offered again as 보기 / 공유. Compression and
 * split write their files to the gallery and stop there, so they never keep a saved-output
 * record and their completion notification carries no 공유 action.
 */
private val JobSpec.offersSavedOutputs: Boolean
    get() = type == JobType.COLLAGE || type == JobType.GIF

class ToolboxWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun getForegroundInfo(): ForegroundInfo = createForegroundInfo("작업 준비 중", 0, 1)

    override suspend fun doWork(): Result {
        val jobId = inputData.getString(KEY_JOB_ID) ?: return Result.failure()
        val store = JobStore(applicationContext)
        val job = store.load(jobId) ?: return Result.failure(workDataOf(KEY_MESSAGE to "작업 정보를 찾을 수 없어요."))
        return try {
            DiagnosticLog.record(applicationContext, "worker/${job.type}", "started")
            setForeground(createForegroundInfo("작업 준비 중", 0, 1))
            if (job is CompressJob) runCompression(job, store) else runOnce(job, store)
        } catch (cancelled: CancellationException) {
            DiagnosticLog.record(applicationContext, "worker/${job.type}", "cancelled")
            withContext(NonCancellable) {
                store.remove(jobId)
            }
            throw cancelled
        } catch (error: Throwable) {
            // A thrown Error (an out-of-memory bitmap, for example) must not leave the job
            // specification behind, or the next start would report an unknown stale job.
            if (error is Exception) DiagnosticLog.recordException(applicationContext, "worker/${job.type}", error)
            else DiagnosticLog.record(applicationContext, "worker/${job.type}", "throwable:${error.javaClass.simpleName}")
            withContext(NonCancellable) { store.remove(jobId) }
            Result.failure(workDataOf(KEY_MESSAGE to (error.message ?: "작업하지 못했어요.")))
        }
    }

    private suspend fun runOnce(job: JobSpec, store: JobStore): Result {
        val summary = MediaProcessor(applicationContext).execute(job) { current, total, label ->
            report(label, current, total)
        }
        return finish(job, store, summary)
    }

    /**
     * Compresses one batch and pauses before WorkManager's execution limit. The finished photos
     * and their counters live in a checkpoint, so the next run continues with the remaining ones
     * instead of the job simply disappearing from the progress card.
     */
    private suspend fun runCompression(job: CompressJob, store: JobStore): Result {
        val checkpoint = store.loadCheckpoint(job.id) ?: CompressionCheckpoint()
        val deadline = SystemClock.elapsedRealtime() + COMPRESS_BATCH_BUDGET_MS
        val summary = MediaProcessor(applicationContext).execute(
            job = job,
            resume = checkpoint,
            deadlineMillis = deadline,
        ) { current, total, label -> report(label, current, total) }

        if (summary.resumeIndex >= 0) {
            store.saveCheckpoint(
                job.id,
                CompressionCheckpoint(
                    nextIndex = summary.resumeIndex,
                    succeeded = summary.succeeded,
                    failed = summary.failed,
                    details = summary.details,
                    inputBytes = summary.inputBytes,
                    outputBytes = summary.outputBytes,
                    measuredFiles = summary.measuredFiles,
                    compressedOriginalUris = summary.compressedOriginalUris,
                ),
            )
            DiagnosticLog.record(applicationContext, "worker/${job.type}", "batch_paused; next=${summary.resumeIndex}/${job.uris.size}")
            report("다음 사진부터 이어서 처리할게요 (${summary.resumeIndex}/${job.uris.size})", summary.resumeIndex, job.uris.size)
            return Result.retry()
        }
        return finish(job, store, summary)
    }

    private suspend fun finish(job: JobSpec, store: JobStore, summary: ProcessingSummary): Result {
        var cleanupSaved = false
        if (job is CompressJob) {
            try {
                cleanupSaved = CompressionOriginalStore(applicationContext).complete(job.id, summary.compressedOriginalUris)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                DiagnosticLog.recordException(applicationContext, "compress/archive_save", failure)
            }
        }
        // 보기 / 공유 exists for collage and GIF only, so the other types store nothing here.
        val savedOutputs = if (job.offersSavedOutputs) summary.outputs else emptyList<SavedFile>()
        if (savedOutputs.isNotEmpty()) {
            try {
                OutputStore(applicationContext).save(job.id, savedOutputs)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                DiagnosticLog.recordException(applicationContext, "outputs/save", failure)
            }
        }
        store.remove(job.id)
        DiagnosticLog.record(applicationContext, "worker/${job.type}", "completed; saved=${summary.succeeded}; failed=${summary.failed}")
        notifyCompletion(job.id, summary, savedOutputs)
        return Result.success(
            workDataOf(
                KEY_MESSAGE to summary.userMessage,
                KEY_SUCCEEDED to summary.succeeded,
                KEY_FAILED to summary.failed,
                KEY_INPUT_BYTES to summary.inputBytes,
                KEY_OUTPUT_BYTES to summary.outputBytes,
                KEY_MEASURED_FILES to summary.measuredFiles,
                KEY_OUTPUT_JOB_ID to if (savedOutputs.isNotEmpty()) job.id else null,
                KEY_OUTPUT_COUNT to savedOutputs.size,
                KEY_COMPRESSION_JOB_ID to if (cleanupSaved) job.id else null,
                KEY_COMPRESSION_CLEANUP_UNAVAILABLE to (job is CompressJob && !cleanupSaved),
            ),
        )
    }

    private suspend fun report(label: String, current: Int, total: Int) {
        val safeTotal = total.coerceAtLeast(1)
        setProgress(workDataOf(KEY_CURRENT to current, KEY_TOTAL to safeTotal, KEY_LABEL to label))
        setForeground(createForegroundInfo(label, current, safeTotal))
    }

    private fun createForegroundInfo(label: String, current: Int, total: Int): ForegroundInfo {
        val notification: Notification = NotificationCompat.Builder(applicationContext, ToolboxApplication.WORK_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle(applicationContext.getString(R.string.work_notification_title))
            .setContentText(label)
            .setContentIntent(openAppPendingIntent(OPEN_REQUEST_CODE))
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setProgress(total, current.coerceIn(0, total), false)
            .build()
        return ForegroundInfo(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    }

    /**
     * Reports the finished job in the tray. The 보기 / 공유 path is attached only for the outputs
     * that [offersSavedOutputs] allows, so a finished compression or split shows a plain summary
     * with no 공유 action.
     */
    private fun notifyCompletion(jobId: String, summary: ProcessingSummary, outputs: List<SavedFile>) {
        if (outputs.isEmpty() && summary.succeeded == 0) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(applicationContext, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val builder = NotificationCompat.Builder(applicationContext, ToolboxApplication.WORK_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(applicationContext.getString(R.string.work_notification_done_title))
            .setContentText(summary.userMessage.lineSequence().firstOrNull().orEmpty())
            .setStyle(NotificationCompat.BigTextStyle().bigText(summary.userMessage))
            .setContentIntent(openAppPendingIntent(OPEN_REQUEST_CODE, jobId.takeIf { outputs.isNotEmpty() }))
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
        if (outputs.isNotEmpty()) {
            val share = sharePendingIntent(outputs)
            if (share != null) builder.addAction(0, applicationContext.getString(R.string.work_notification_share), share)
        }
        try {
            NotificationManagerCompat.from(applicationContext).notify(COMPLETION_NOTIFICATION_ID, builder.build())
        } catch (failure: Exception) {
            DiagnosticLog.recordException(applicationContext, "notification/completion", failure)
        }
    }

    private fun sharePendingIntent(files: List<SavedFile>): PendingIntent? {
        val share = SavedOutputIntents.share(files) ?: return null
        return PendingIntent.getActivity(
            applicationContext,
            SHARE_REQUEST_CODE,
            Intent.createChooser(share, applicationContext.getString(R.string.work_notification_share)),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private fun openAppPendingIntent(requestCode: Int, outputJobId: String? = null): PendingIntent = PendingIntent.getActivity(
        applicationContext,
        requestCode,
        Intent(applicationContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            if (outputJobId != null) putExtra(MainActivity.EXTRA_OUTPUT_JOB_ID, outputJobId)
        },
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    companion object {
        const val KEY_JOB_ID = "job_id"
        const val KEY_CURRENT = "current"
        const val KEY_TOTAL = "total"
        const val KEY_LABEL = "label"
        const val KEY_MESSAGE = "message"
        const val KEY_SUCCEEDED = "succeeded"
        const val KEY_FAILED = "failed"
        const val KEY_INPUT_BYTES = "input_bytes"
        const val KEY_OUTPUT_BYTES = "output_bytes"
        const val KEY_MEASURED_FILES = "measured_files"
        const val KEY_OUTPUT_JOB_ID = "output_job_id"
        const val KEY_OUTPUT_COUNT = "output_count"
        const val KEY_COMPRESSION_JOB_ID = "compression_job_id"
        const val KEY_COMPRESSION_CLEANUP_UNAVAILABLE = "compression_cleanup_unavailable"

        /**
         * One execution stays well inside the ~10 minute limit the system gives WorkManager, even
         * when a single photo needs a long re-encode. The rest resumes in the next run.
         */
        private const val COMPRESS_BATCH_BUDGET_MS = 6 * 60 * 1000L
        private const val NOTIFICATION_ID = 2109
        private const val COMPLETION_NOTIFICATION_ID = 2110
        private const val OPEN_REQUEST_CODE = 2111
        private const val SHARE_REQUEST_CODE = 2112
    }
}
