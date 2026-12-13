package com.emogoth.android.phone.mimi.service;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.Uri;
import android.os.Build;
import android.text.TextUtils;
import android.util.Log;
import android.webkit.MimeTypeMap;

import androidx.annotation.NonNull;
import androidx.core.app.NotificationCompat;
import androidx.documentfile.provider.DocumentFile;
import androidx.work.BackoffPolicy;
import androidx.work.Constraints;
import androidx.work.Data;
import androidx.work.ForegroundInfo;
import androidx.work.NetworkType;
import androidx.work.OneTimeWorkRequest;
import androidx.work.OutOfQuotaPolicy;
import androidx.work.WorkManager;
import androidx.work.WorkRequest;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

import com.emogoth.android.phone.mimi.R;
import com.emogoth.android.phone.mimi.activity.StartupActivity;
import com.emogoth.android.phone.mimi.util.HttpClientFactory;
import com.emogoth.android.phone.mimi.util.IOUtils;
import com.emogoth.android.phone.mimi.util.NetworkError;
import com.emogoth.android.phone.mimi.util.MimiPrefs;
import com.emogoth.android.phone.mimi.util.MimiUtil;
import com.emogoth.android.phone.mimi.util.MediaContract;
import com.emogoth.android.phone.mimi.util.NotificationUtils;
import com.emogoth.android.phone.mimi.viewmodel.ChanDataSource;
import com.emogoth.android.phone.mimi.viewmodel.GalleryViewModel;
import com.mimireader.chanlib.models.ChanPost;
import com.mimireader.chanlib.models.ChanThread;
import com.mimireader.chanlib.models.ErrorChanThread;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import okhttp3.Call;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.BufferedSink;
import okio.BufferedSource;
import okio.Okio;

public final class BatchDownloadWorker extends Worker {
    private static final String LOG_TAG = BatchDownloadWorker.class.getSimpleName();
    static final String WORK_TAG = "mimi_batch_download";
    private static final String KEY_DIRECTORY_URI = "directory_uri";
    private static final String KEY_BOARD = "board";
    private static final String KEY_THREAD_ID = "thread_id";
    private static final String KEY_POST_IDS = "post_ids";
    private static final String KEY_PROGRESS = "progress";
    private static final String KEY_COMPLETED = "completed";
    private static final String KEY_FAILED = "failed";
    private static final int IO_BUFFER_SIZE = 64 * 1024;
    private static final int MAX_ATTEMPTS = 3;
    private static final int BASE_NOTIFICATION_ID = 2100;
    // Enough to hide per-file latency without hammering the media server.
    private static final int MAX_PARALLEL_DOWNLOADS = 4;

    private final Set<Call> activeCalls = Collections.newSetFromMap(new ConcurrentHashMap<>());
    // Fraction (0..1) of each file currently downloading, keyed by its filename.
    private final Map<String, Double> inFlightProgress = new ConcurrentHashMap<>();
    private final AtomicInteger finishedFiles = new AtomicInteger();
    private int lastProgress = -1;

    public BatchDownloadWorker(@NonNull Context appContext,
                               @NonNull WorkerParameters workerParams) {
        super(appContext, workerParams);
    }

    @NonNull
    public static UUID enqueue(@NonNull Context context,
                               @NonNull Uri directoryUri,
                               @NonNull String board,
                               long threadId,
                               @NonNull long[] postIds) {
        return enqueue(context, directoryUri, board, threadId, postIds, 0L);
    }

    @NonNull
    static UUID enqueue(@NonNull Context context,
                        @NonNull Uri directoryUri,
                        @NonNull String board,
                        long threadId,
                        @NonNull long[] postIds,
                        long initialDelayMillis) {
        final OneTimeWorkRequest request = createWorkRequest(
                directoryUri, board, threadId, postIds, initialDelayMillis);
        WorkManager.getInstance(context.getApplicationContext()).enqueueUniqueWork(
                uniqueWorkName(directoryUri, board, threadId, postIds),
                androidx.work.ExistingWorkPolicy.KEEP,
                request);
        return request.getId();
    }

    @NonNull
    static OneTimeWorkRequest createWorkRequest(@NonNull Uri directoryUri,
                                                @NonNull String board,
                                                long threadId,
                                                @NonNull long[] postIds,
                                                long initialDelayMillis) {
        final Data input = new Data.Builder()
                .putString(KEY_DIRECTORY_URI, directoryUri.toString())
                .putString(KEY_BOARD, board)
                .putLong(KEY_THREAD_ID, threadId)
                .putLongArray(KEY_POST_IDS, postIds)
                .build();

        final Constraints constraints = new Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build();

        final OneTimeWorkRequest.Builder request =
                new OneTimeWorkRequest.Builder(BatchDownloadWorker.class)
                .setInputData(input)
                .setConstraints(constraints)
                .setBackoffCriteria(
                        BackoffPolicy.EXPONENTIAL,
                        WorkRequest.MIN_BACKOFF_MILLIS,
                        TimeUnit.MILLISECONDS)
                .addTag(WORK_TAG);
        if (initialDelayMillis > 0L) {
            request.setInitialDelay(initialDelayMillis, TimeUnit.MILLISECONDS);
        } else {
            // Start right away instead of whenever the scheduler gets to it. Expedited work
            // cannot be delayed, so this only applies to immediate requests.
            request.setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST);
        }
        return request.build();
    }

    @NonNull
    static String uniqueWorkName(@NonNull Uri directoryUri,
                                 @NonNull String board,
                                 long threadId,
                                 @NonNull long[] postIds) {
        return WORK_TAG + ':' + board + ':' + threadId + ':'
                + directoryUri.hashCode() + ':' + Arrays.hashCode(postIds);
    }

    @NonNull
    @Override
    public Result doWork() {
        final Context context = getApplicationContext();
        final String directory = getInputData().getString(KEY_DIRECTORY_URI);
        final String board = getInputData().getString(KEY_BOARD);
        final long threadId = getInputData().getLong(KEY_THREAD_ID, -1L);
        final long[] postIds = getInputData().getLongArray(KEY_POST_IDS);

        if (TextUtils.isEmpty(directory) || TextUtils.isEmpty(board)
                || threadId <= 0L || postIds == null || postIds.length == 0) {
            Log.e(LOG_TAG, "Batch download has invalid input data");
            return Result.failure(resultData(0, postIds == null ? 0 : postIds.length));
        }

        final Uri directoryUri = Uri.parse(directory);
        final DocumentFile downloadPath = DocumentFile.fromTreeUri(context, directoryUri);
        if (downloadPath == null || !downloadPath.canWrite()) {
            Log.e(LOG_TAG, "Selected download directory is no longer writable: " + directoryUri);
            showCompletionNotification(false);
            return Result.failure(resultData(0, postIds.length));
        }

        NotificationUtils.ensureDownloadChannel(context);
        setForegroundAsync(createForegroundInfo(0, true));

        final ChanThread thread;
        try {
            thread = new ChanDataSource().fetchThread(board, threadId, 0).blockingGet();
        } catch (Throwable error) {
            Log.e(LOG_TAG, "Could not load thread for batch download", error);
            return retryOrFail(0, postIds.length);
        }

        if (thread == null || (thread instanceof ErrorChanThread && thread.getPosts().isEmpty())) {
            Log.e(LOG_TAG, "No post data available for batch download");
            return retryOrFail(0, postIds.length);
        }

        final Set<Long> selectedIds = new HashSet<>();
        for (long postId : postIds) {
            selectedIds.add(postId);
        }

        final boolean useOriginalFilename = MimiPrefs.userOriginalFilename(context);
        final List<ChanPost> posts = thread.getPosts();
        final int totalFiles = postIds.length;

        // Posts that map to the same filename stay in one group and run one after another,
        // so parallel downloads never write the same file at once.
        final Map<String, List<ChanPost>> postsByFilename = new LinkedHashMap<>();
        for (ChanPost post : posts) {
            if (!selectedIds.contains(post.getNo())) {
                continue;
            }
            final String extension = post.getExt();
            final String remoteName = useOriginalFilename
                    ? post.getFilename() + extension
                    : post.getTim() + extension;
            final String filename = sanitizeFilename(remoteName);
            List<ChanPost> group = postsByFilename.get(filename);
            if (group == null) {
                group = new ArrayList<>();
                postsByFilename.put(filename, group);
            }
            group.add(post);
        }

        // Read the folder once for the whole batch; each finished file is added to this map.
        final Map<String, Uri> children;
        try {
            children = new ConcurrentHashMap<>(IOUtils.childDocumentsByName(context, downloadPath));
        } catch (RuntimeException error) {
            Log.e(LOG_TAG, "Could not list download directory " + directoryUri, error);
            return retryOrFail(0, totalFiles);
        }

        final File galleryCacheDir = new File(context.getCacheDir(), GalleryViewModel.DOWNLOAD_DIR);
        final String imageBaseUrl = MimiUtil.https() + context.getString(R.string.image_link);
        final AtomicInteger completedCount = new AtomicInteger();
        final AtomicInteger failedCount = new AtomicInteger();
        final AtomicBoolean shouldRetry = new AtomicBoolean();

        final ExecutorService executor = Executors.newFixedThreadPool(
                Math.max(1, Math.min(MAX_PARALLEL_DOWNLOADS, postsByFilename.size())));
        final List<Future<?>> tasks = new ArrayList<>();
        try {
            for (final Map.Entry<String, List<ChanPost>> entry : postsByFilename.entrySet()) {
                tasks.add(executor.submit(() -> {
                    for (ChanPost post : entry.getValue()) {
                        if (isStopped()) {
                            return;
                        }
                        final String url = MediaContract.mediaUrl(imageBaseUrl, board, post);
                        final DownloadResult downloadResult = downloadFile(
                                downloadPath, children, galleryCacheFile(galleryCacheDir, post),
                                entry.getKey(), url, post.getFsize(), totalFiles);
                        if (downloadResult == DownloadResult.SUCCESS) {
                            completedCount.incrementAndGet();
                        } else {
                            failedCount.incrementAndGet();
                            if (downloadResult == DownloadResult.RETRY) {
                                shouldRetry.set(true);
                            }
                        }
                        finishedFiles.incrementAndGet();
                        publishProgress(totalFiles);
                    }
                }));
            }
            for (Future<?> task : tasks) {
                try {
                    task.get();
                } catch (ExecutionException error) {
                    Log.e(LOG_TAG, "Unexpected error in batch download task", error.getCause());
                    shouldRetry.set(true);
                }
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            shouldRetry.set(true);
        } finally {
            executor.shutdownNow();
        }

        final int completed = completedCount.get();
        final int failed = failedCount.get() + Math.max(0, totalFiles - completed - failedCount.get());

        if (isStopped()) {
            return Result.failure(resultData(completed, failed));
        }
        if (shouldRetry.get() && getRunAttemptCount() + 1 < MAX_ATTEMPTS) {
            Log.w(LOG_TAG, "Retrying batch download; attempt=" + (getRunAttemptCount() + 1));
            return Result.retry();
        }

        final boolean success = failed == 0;
        showCompletionNotification(success);
        return success
                ? Result.success(resultData(completed, 0))
                : Result.failure(resultData(completed, failed));
    }

    @Override
    public void onStopped() {
        for (Call call : activeCalls) {
            call.cancel();
        }
        super.onStopped();
    }

    /** Needed for expedited work on Android 11 and older, where it runs as a foreground service. */
    @NonNull
    @Override
    public ForegroundInfo getForegroundInfo() {
        return createForegroundInfo(0, true);
    }

    /** The file the gallery already downloaded for this post, if it is still cached. */
    private static File galleryCacheFile(File galleryCacheDir, ChanPost post) {
        final String tim = post.getTim();
        if (TextUtils.isEmpty(tim)) {
            return null;
        }
        return new File(galleryCacheDir, tim + MediaContract.normalizedExtension(post.getExt()));
    }

    private DownloadResult downloadFile(DocumentFile directory,
                                        Map<String, Uri> children,
                                        File cachedFile,
                                        String filename,
                                        String url,
                                        long expectedLength,
                                        int totalFiles) {
        final String extension = MimeTypeMap.getFileExtensionFromUrl(filename)
                .toLowerCase(Locale.ROOT);
        String mimeType = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension);
        if (TextUtils.isEmpty(mimeType)) {
            mimeType = "application/octet-stream";
        }

        // children is the batch's single folder listing, kept up to date as files finish.
        final Context context = getApplicationContext();
        final Uri existingUri = children.get(filename);
        final DocumentFile existing = existingUri == null
                ? null : DocumentFile.fromSingleUri(context, existingUri);
        if (existing != null) {
            if (isCompleteFile(existing.length(), expectedLength)) {
                return DownloadResult.SUCCESS;
            }
            Log.w(LOG_TAG, "Deleting incomplete existing file " + filename
                    + "; actual=" + existing.length() + ", expected=" + expectedLength);
            if (!existing.delete()) {
                return DownloadResult.FAILURE;
            }
            children.remove(filename);
        }

        final String temporaryFilename = temporaryFilename(filename, extension);
        final Uri staleTemporaryUri = children.get(temporaryFilename);
        final DocumentFile staleTemporary = staleTemporaryUri == null
                ? null : DocumentFile.fromSingleUri(context, staleTemporaryUri);
        if (staleTemporary != null && !staleTemporary.delete()) {
            Log.w(LOG_TAG, "Could not remove stale temporary file " + temporaryFilename);
            return DownloadResult.RETRY;
        }
        children.remove(temporaryFilename);

        DocumentFile target = directory.createFile(mimeType, temporaryFilename);
        if (target == null) {
            return DownloadResult.FAILURE;
        }

        // Already viewed in the gallery: copy the cached file instead of downloading it again.
        if (cachedFile != null && cachedFile.isFile()
                && isCompleteFile(cachedFile.length(), expectedLength)) {
            if (IOUtils.copyFile(cachedFile, target.getUri())) {
                return finalizeDownload(target, filename, expectedLength, children);
            }
            Log.w(LOG_TAG, "Could not copy cached " + filename + "; downloading it instead");
            target.delete();
            target = directory.createFile(mimeType, temporaryFilename);
            if (target == null) {
                return DownloadResult.FAILURE;
            }
        }

        try {
            final Request request = new Request.Builder().url(url).get().build();
            final Call call = HttpClientFactory.getInstance().getDownloadClient().newCall(request);
            activeCalls.add(call);
            if (isStopped()) {
                call.cancel();
            }
            try (Response response = call.execute()) {
                if (!response.isSuccessful()) {
                    target.delete();
                    return isRetryableHttpStatus(response.code())
                            ? DownloadResult.RETRY
                            : DownloadResult.FAILURE;
                }

                final ResponseBody body = response.body();
                if (body == null) {
                    target.delete();
                    return DownloadResult.RETRY;
                }

                final long responseLength = body.contentLength();
                if (!areLengthsCompatible(expectedLength, responseLength)) {
                    Log.w(LOG_TAG, "Unexpected content length for " + filename
                            + "; response=" + responseLength + ", expected=" + expectedLength);
                    target.delete();
                    return DownloadResult.RETRY;
                }

                long bytesReadTotal = 0L;
                try (OutputStream output = getApplicationContext().getContentResolver()
                        .openOutputStream(target.getUri(), "w")) {
                    if (output == null) {
                        target.delete();
                        return DownloadResult.FAILURE;
                    }

                    // Buffer writes so each write to the document is 64 KB, not one Okio segment.
                    try (BufferedSource source = body.source();
                         BufferedSink sink = Okio.buffer(Okio.sink(
                                 new BufferedOutputStream(output, IO_BUFFER_SIZE)))) {
                        long bytesRead;
                        while ((bytesRead = source.read(sink.buffer(), IO_BUFFER_SIZE)) != -1L) {
                            if (isStopped()) {
                                throw new IOException("Batch download was cancelled");
                            }
                            bytesReadTotal += bytesRead;
                            sink.emitCompleteSegments();
                            if (responseLength > 0L) {
                                inFlightProgress.put(filename, Math.min(1.0,
                                        (double) bytesReadTotal / (double) responseLength));
                                publishProgress(totalFiles);
                            }
                        }
                        sink.flush();
                    }
                }

                if (!isCompleteTransfer(bytesReadTotal, expectedLength, responseLength)) {
                    Log.w(LOG_TAG, "Incomplete download for " + filename
                            + "; received=" + bytesReadTotal + ", response=" + responseLength
                            + ", expected=" + expectedLength);
                    target.delete();
                    return DownloadResult.RETRY;
                }
            } finally {
                activeCalls.remove(call);
                inFlightProgress.remove(filename);
            }

            return finalizeDownload(target, filename, expectedLength, children);
        } catch (IOException error) {
            Log.e(LOG_TAG, "Error downloading " + url, error);
            target.delete();
            return isStopped() ? DownloadResult.FAILURE : DownloadResult.RETRY;
        } catch (RuntimeException error) {
            Log.e(LOG_TAG, "Could not write " + filename, error);
            target.delete();
            return DownloadResult.FAILURE;
        }
    }

    /** Renames the finished temporary file to its real name and records it in the listing. */
    private DownloadResult finalizeDownload(DocumentFile target,
                                            String filename,
                                            long expectedLength,
                                            Map<String, Uri> children) {
        if (!target.renameTo(filename)) {
            Log.e(LOG_TAG, "Could not finalize temporary file " + target.getName());
            target.delete();
            return DownloadResult.RETRY;
        }
        if (!isCompleteFile(target.length(), expectedLength)) {
            Log.e(LOG_TAG, "Finalized file has an unexpected size " + filename
                    + "; actual=" + target.length() + ", expected=" + expectedLength);
            target.delete();
            return DownloadResult.RETRY;
        }
        children.put(filename, target.getUri());
        return DownloadResult.SUCCESS;
    }

    // Called from several download threads at once.
    private synchronized void publishProgress(int totalFiles) {
        final int finished = finishedFiles.get();
        double inFlight = 0.0;
        for (Double fraction : inFlightProgress.values()) {
            inFlight += fraction;
        }
        final int progress = Math.min(100, (int) Math.round(
                ((finished + inFlight) / Math.max(1, totalFiles)) * 100.0));
        // Never move backwards: a file can leave inFlightProgress just before it is counted.
        if (progress <= lastProgress || (progress < 100 && progress % 2 != 0)) {
            return;
        }

        lastProgress = progress;
        setProgressAsync(new Data.Builder()
                .putInt(KEY_PROGRESS, progress)
                .putInt(KEY_COMPLETED, finished)
                .build());
        setForegroundAsync(createForegroundInfo(progress, false));
    }

    private ForegroundInfo createForegroundInfo(int progress, boolean indeterminate) {
        final Context context = getApplicationContext();
        final Intent openIntent = new Intent(context, StartupActivity.class);
        final PendingIntent openPendingIntent = PendingIntent.getActivity(
                context, getNotificationId(), openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        final PendingIntent cancelPendingIntent = WorkManager.getInstance(context)
                .createCancelPendingIntent(getId());

        final Notification notification = new NotificationCompat.Builder(
                context, NotificationUtils.DOWNLOADER_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(context.getString(R.string.content_title))
                .setContentText(indeterminate
                        ? context.getString(R.string.download_ticker)
                        : context.getString(R.string.percent_complete, progress))
                .setContentIntent(openPendingIntent)
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .setProgress(100, progress, indeterminate)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel,
                        context.getString(R.string.cancel), cancelPendingIntent)
                .build();

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return new ForegroundInfo(
                    getNotificationId(), notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        }
        return new ForegroundInfo(getNotificationId(), notification);
    }

    private void showCompletionNotification(boolean success) {
        final Context context = getApplicationContext();
        if (!NotificationUtils.canPostNotifications(context)) {
            return;
        }
        NotificationUtils.ensureDownloadChannel(context);

        final Intent intent = new Intent(context, StartupActivity.class);
        final PendingIntent contentIntent = PendingIntent.getActivity(
                context, getNotificationId(), intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        final Notification notification = new NotificationCompat.Builder(
                context, NotificationUtils.DOWNLOADER_CHANNEL_ID)
                .setSmallIcon(success
                        ? R.drawable.ic_notification_photo
                        : android.R.drawable.stat_notify_error)
                .setContentTitle(context.getString(R.string.content_title))
                .setContentText(context.getString(success
                        ? R.string.download_complete_success
                        : R.string.download_complete_error))
                .setContentIntent(contentIntent)
                .setAutoCancel(true)
                .build();
        final NotificationManager manager =
                (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager != null) {
            manager.notify(getNotificationId() + 10000, notification);
        }
    }

    private Result retryOrFail(int completed, int failed) {
        if (getRunAttemptCount() + 1 < MAX_ATTEMPTS) {
            return Result.retry();
        }
        showCompletionNotification(false);
        return Result.failure(resultData(completed, failed));
    }

    private Data resultData(int completed, int failed) {
        return new Data.Builder()
                .putInt(KEY_COMPLETED, completed)
                .putInt(KEY_FAILED, failed)
                .build();
    }

    private int getNotificationId() {
        return BASE_NOTIFICATION_ID + Math.abs(getId().hashCode() % 7000);
    }

    static String sanitizeFilename(String filename) {
        final String normalized = (filename == null ? "download" : filename).replace('\\', '/');
        final int separator = normalized.lastIndexOf('/');
        final String leafName = normalized.substring(separator + 1);
        final String sanitized = leafName.trim();
        return sanitized.isEmpty() ? "download" : sanitized;
    }

    static boolean isRetryableHttpStatus(int status) {
        return NetworkError.fromHttpStatus(status).isRetryable();
    }

    static boolean isCompleteFile(long actualLength, long expectedLength) {
        return expectedLength > 0L
                ? actualLength == expectedLength
                : actualLength > 0L;
    }

    static boolean areLengthsCompatible(long expectedLength, long responseLength) {
        return expectedLength <= 0L || responseLength <= 0L || expectedLength == responseLength;
    }

    static boolean isCompleteTransfer(long transferredLength,
                                      long expectedLength,
                                      long responseLength) {
        return transferredLength > 0L
                && (expectedLength <= 0L || transferredLength == expectedLength)
                && (responseLength <= 0L || transferredLength == responseLength);
    }

    static String temporaryFilename(String filename, String extension) {
        return extension == null || extension.isEmpty()
                ? filename + ".mimi-part"
                : filename + ".mimi-part." + extension;
    }

    private enum DownloadResult {
        SUCCESS,
        RETRY,
        FAILURE
    }
}
