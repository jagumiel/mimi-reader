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

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ThreadPoolExecutor;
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
    // How many files may download ahead of the one being written to the folder.
    private static final int DOWNLOAD_LOOKAHEAD = MAX_PARALLEL_DOWNLOADS * 2;
    private static final String BATCH_CACHE_DIR = "batch_downloads";
    private static final long QUICK_RETRY_DELAY_MILLIS = 2_000L;
    // Bound the worker's wait; the executor owns cleanup even if it takes longer to stop.
    private static final long SHUTDOWN_TIMEOUT_MILLIS = 5_000L;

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

        final List<ChanPost> selectedPosts = new ArrayList<>();
        final List<String> filenames = new ArrayList<>();
        for (ChanPost post : posts) {
            if (!selectedIds.contains(post.getNo())) {
                continue;
            }
            final String extension = post.getExt();
            final String remoteName = useOriginalFilename
                    ? post.getFilename() + extension
                    : post.getTim() + extension;
            selectedPosts.add(post);
            filenames.add(sanitizeFilename(remoteName));
        }

        // Read the folder once for the whole batch; each saved file is added to this map.
        final Map<String, Uri> children;
        try {
            children = new ConcurrentHashMap<>(IOUtils.childDocumentsByName(context, downloadPath));
        } catch (RuntimeException error) {
            Log.e(LOG_TAG, "Could not list download directory " + directoryUri, error);
            return retryOrFail(0, totalFiles);
        }

        final File galleryCacheDir = new File(context.getCacheDir(), GalleryViewModel.DOWNLOAD_DIR);
        final File batchCacheDir = new File(context.getCacheDir(), BATCH_CACHE_DIR + "/" + getId());
        final String imageBaseUrl = MimiUtil.https() + context.getString(R.string.image_link);
        int completed = 0;
        int failedFiles = 0;
        // Files that failed with a temporary server error: tried once more after the rest is saved.
        final List<Integer> deferred = new ArrayList<>();

        // Files download in parallel into private storage, then get written to the chosen folder
        // one at a time in thread order, so they land in the folder in the same order as the thread.
        final ExecutorService executor = newBatchExecutor(batchCacheDir, MAX_PARALLEL_DOWNLOADS);
        final List<Future<DownloadResult>> downloads = new ArrayList<>(selectedPosts.size());
        final List<File> localFiles = new ArrayList<>(selectedPosts.size());
        try {
            for (int i = 0; i < selectedPosts.size(); i++) {
                // Only start downloads a few files ahead of the writer so the cache stays small.
                while (downloads.size() < selectedPosts.size()
                        && downloads.size() < i + DOWNLOAD_LOOKAHEAD) {
                    final int index = downloads.size();
                    startDownload(executor, downloads, localFiles, children, selectedPosts.get(index),
                            filenames.get(index), index, imageBaseUrl, board,
                            galleryCacheDir, batchCacheDir, totalFiles);
                }
                if (isStopped()) {
                    break;
                }

                final File localFile = localFiles.get(i);
                DownloadResult downloadResult;
                try {
                    downloadResult = downloads.get(i).get();
                } catch (ExecutionException error) {
                    Log.e(LOG_TAG, "Unexpected error in batch download task", error.getCause());
                    downloadResult = DownloadResult.DEFER;
                }
                // A null local file means the folder already had this file complete.
                if (downloadResult == DownloadResult.SUCCESS && localFile != null) {
                    downloadResult = saveToFolderWithRetry(downloadPath, children, localFile,
                            filenames.get(i), selectedPosts.get(i).getFsize());
                }

                if (downloadResult == DownloadResult.SUCCESS) {
                    completed++;
                } else if (downloadResult == DownloadResult.DEFER) {
                    deferred.add(i);
                } else {
                    failedFiles++;
                }
                discardLocalFile(localFile, batchCacheDir);
                if (downloadResult != DownloadResult.DEFER) {
                    finishedFiles.incrementAndGet();
                    publishProgress(totalFiles);
                }
            }

            // End pass: each deferred file gets one more try. They are saved in whatever order they
            // finish, and any that fail now are skipped for good.
            if (!deferred.isEmpty() && !isStopped()) {
                Log.i(LOG_TAG, "Retrying " + deferred.size() + " deferred batch downloads");
                final ExecutorCompletionService<EndPassResult> endPass =
                        new ExecutorCompletionService<>(executor);
                for (final int index : deferred) {
                    final ChanPost post = selectedPosts.get(index);
                    final File localFile = batchFile(batchCacheDir, post, index);
                    final String url = MediaContract.mediaUrl(imageBaseUrl, board, post);
                    final long expectedLength = post.getFsize();
                    endPass.submit(() -> new EndPassResult(index, localFile,
                            downloadToFile(url, localFile, expectedLength, totalFiles)));
                }
                for (int n = 0; n < deferred.size() && !isStopped(); n++) {
                    DownloadResult result = DownloadResult.SKIP;
                    File localFile = null;
                    try {
                        final EndPassResult endPassResult = endPass.take().get();
                        localFile = endPassResult.localFile;
                        result = endPassResult.result;
                        if (result == DownloadResult.SUCCESS) {
                            result = saveToFolderWithRetry(downloadPath, children, localFile,
                                    filenames.get(endPassResult.index),
                                    selectedPosts.get(endPassResult.index).getFsize());
                        }
                    } catch (ExecutionException error) {
                        Log.e(LOG_TAG, "Unexpected error in batch end pass", error.getCause());
                    }

                    if (result == DownloadResult.SUCCESS) {
                        completed++;
                    } else {
                        failedFiles++;
                    }
                    discardLocalFile(localFile, batchCacheDir);
                    finishedFiles.incrementAndGet();
                    publishProgress(totalFiles);
                }
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        } finally {
            cancelActiveCalls();
            if (!stopDownloads(executor, SHUTDOWN_TIMEOUT_MILLIS)) {
                Log.w(LOG_TAG, "Batch cache cleanup deferred until the download threads stop");
            }
        }

        // Anything not saved counts as failed, including posts no longer in the thread.
        final int failed = Math.max(0, totalFiles - completed);

        if (isStopped()) {
            return Result.failure(resultData(completed, failed));
        }

        // Failed files have already been retried or skipped, so the job itself is not re-run.
        showCompletionNotification(completed, failed);
        return failed == 0
                ? Result.success(resultData(completed, 0))
                : Result.failure(resultData(completed, failed));
    }

    @Override
    public void onStopped() {
        cancelActiveCalls();
        super.onStopped();
    }

    private void cancelActiveCalls() {
        for (Call call : activeCalls) {
            call.cancel();
        }
    }

    /**
     * Queues the file for one post. Files already complete in the folder, or already downloaded
     * by the gallery, finish immediately; everything else downloads into the batch cache.
     */
    private void startDownload(ExecutorService executor,
                               List<Future<DownloadResult>> downloads,
                               List<File> localFiles,
                               Map<String, Uri> children,
                               ChanPost post,
                               String filename,
                               int index,
                               String imageBaseUrl,
                               String board,
                               File galleryCacheDir,
                               File batchCacheDir,
                               int totalFiles) {
        final long expectedLength = post.getFsize();
        final Uri existingUri = children.get(filename);
        if (existingUri != null) {
            final DocumentFile existing = DocumentFile.fromSingleUri(getApplicationContext(), existingUri);
            if (existing != null && isCompleteFile(existing.length(), expectedLength)) {
                downloads.add(completedFuture(DownloadResult.SUCCESS));
                localFiles.add(null);
                return;
            }
        }

        // Already viewed in the gallery: write the cached file instead of downloading it again.
        final File cachedFile = galleryCacheFile(galleryCacheDir, post);
        if (cachedFile != null && cachedFile.isFile()
                && isCompleteFile(cachedFile.length(), expectedLength)) {
            downloads.add(completedFuture(DownloadResult.SUCCESS));
            localFiles.add(cachedFile);
            return;
        }

        final File localFile = batchFile(batchCacheDir, post, index);
        final String url = MediaContract.mediaUrl(imageBaseUrl, board, post);
        downloads.add(executor.submit(
                () -> downloadWithQuickRetry(url, localFile, expectedLength, totalFiles)));
        localFiles.add(localFile);
    }

    private static Future<DownloadResult> completedFuture(DownloadResult result) {
        final FutureTask<DownloadResult> task = new FutureTask<>(() -> result);
        task.run();
        return task;
    }

    /** The file the gallery already downloaded for this post, if it is still cached. */
    private static File galleryCacheFile(File galleryCacheDir, ChanPost post) {
        final String tim = post.getTim();
        if (TextUtils.isEmpty(tim)) {
            return null;
        }
        return new File(galleryCacheDir, tim + MediaContract.normalizedExtension(post.getExt()));
    }

    static ExecutorService newBatchExecutor(File cacheDir, int parallelism) {
        return new ThreadPoolExecutor(parallelism, parallelism, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>()) {
            @Override
            protected void terminated() {
                deleteDirectory(cacheDir);
            }
        };
    }

    /** Stops downloads and waits up to the deadline for the executor to finish its cleanup. */
    static boolean stopDownloads(ExecutorService executor, long timeoutMillis) {
        executor.shutdownNow();
        // awaitTermination() throws at once if this thread is already interrupted, so clear the
        // flag while waiting and restore it afterwards.
        boolean interrupted = Thread.interrupted();
        boolean terminated;
        try {
            terminated = executor.awaitTermination(timeoutMillis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException error) {
            interrupted = true;
            terminated = executor.isTerminated();
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
        return terminated;
    }

    private static void deleteDirectory(File directory) {
        final File[] files = directory.listFiles();
        if (files != null) {
            for (File file : files) {
                file.delete();
            }
        }
        directory.delete();
    }

    private static File batchFile(File batchCacheDir, ChanPost post, int index) {
        return new File(batchCacheDir, post.getNo() + "_" + index + ".part");
    }

    /** Deletes a file from the batch cache once it is saved or given up on. */
    private void discardLocalFile(File localFile, File batchCacheDir) {
        if (localFile == null) {
            return;
        }
        inFlightProgress.remove(localFile.getName());
        if (batchCacheDir.equals(localFile.getParentFile())) {
            localFile.delete();
        }
    }

    /**
     * First-pass download. A dropped connection, timeout or partial download is retried once after
     * a short pause; if that also fails, the file is deferred to the end pass.
     */
    private DownloadResult downloadWithQuickRetry(String url,
                                                  File localFile,
                                                  long expectedLength,
                                                  int totalFiles) {
        final DownloadResult result = downloadToFile(url, localFile, expectedLength, totalFiles);
        if (result != DownloadResult.RETRY_NOW) {
            return result;
        }
        try {
            Thread.sleep(QUICK_RETRY_DELAY_MILLIS);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return DownloadResult.DEFER;
        }
        if (isStopped()) {
            return DownloadResult.SKIP;
        }
        final DownloadResult retry = downloadToFile(url, localFile, expectedLength, totalFiles);
        return retry == DownloadResult.RETRY_NOW ? DownloadResult.DEFER : retry;
    }

    /** Writes into the folder, trying once more if the first write fails, then gives up. */
    private DownloadResult saveToFolderWithRetry(DocumentFile directory,
                                                 Map<String, Uri> children,
                                                 File localFile,
                                                 String filename,
                                                 long expectedLength) {
        if (saveToFolder(directory, children, localFile, filename, expectedLength)
                == DownloadResult.SUCCESS) {
            return DownloadResult.SUCCESS;
        }
        if (isStopped()) {
            return DownloadResult.SKIP;
        }
        Log.w(LOG_TAG, "Retrying write of " + filename + " to the download folder");
        return saveToFolder(directory, children, localFile, filename, expectedLength)
                == DownloadResult.SUCCESS ? DownloadResult.SUCCESS : DownloadResult.SKIP;
    }

    /** Downloads url into a private file. Runs on the download threads. */
    private DownloadResult downloadToFile(String url,
                                          File localFile,
                                          long expectedLength,
                                          int totalFiles) {
        final String progressKey = localFile.getName();
        boolean success = false;
        try {
            final File parent = localFile.getParentFile();
            if (parent != null && !ensureDirectory(parent)) {
                Log.e(LOG_TAG, "Could not create batch cache directory " + parent);
                return DownloadResult.SKIP;
            }

            final Request request = new Request.Builder().url(url).get().build();
            final Call call = HttpClientFactory.getInstance().getDownloadClient().newCall(request);
            activeCalls.add(call);
            if (isStopped()) {
                call.cancel();
            }
            try (Response response = call.execute()) {
                if (!response.isSuccessful()) {
                    // Busy or timed-out server: try again at the end. Anything else (404, 410,
                    // 403...) will not fix itself, so skip it for good.
                    return isRetryableHttpStatus(response.code())
                            ? DownloadResult.DEFER
                            : DownloadResult.SKIP;
                }

                final ResponseBody body = response.body();
                if (body == null) {
                    return DownloadResult.RETRY_NOW;
                }

                final long responseLength = body.contentLength();
                if (!areLengthsCompatible(expectedLength, responseLength)) {
                    Log.w(LOG_TAG, "Unexpected content length for " + url
                            + "; response=" + responseLength + ", expected=" + expectedLength);
                    return DownloadResult.RETRY_NOW;
                }

                long bytesReadTotal = 0L;
                try (BufferedSource source = body.source();
                     BufferedSink sink = Okio.buffer(Okio.sink(localFile))) {
                    long bytesRead;
                    while ((bytesRead = source.read(sink.buffer(), IO_BUFFER_SIZE)) != -1L) {
                        if (isStopped()) {
                            throw new IOException("Batch download was cancelled");
                        }
                        bytesReadTotal += bytesRead;
                        sink.emitCompleteSegments();
                        if (responseLength > 0L) {
                            inFlightProgress.put(progressKey, Math.min(1.0,
                                    (double) bytesReadTotal / (double) responseLength));
                            publishProgress(totalFiles);
                        }
                    }
                    sink.flush();
                }

                if (!isCompleteTransfer(bytesReadTotal, expectedLength, responseLength)) {
                    Log.w(LOG_TAG, "Incomplete download for " + url
                            + "; received=" + bytesReadTotal + ", response=" + responseLength
                            + ", expected=" + expectedLength);
                    return DownloadResult.RETRY_NOW;
                }
                success = true;
                return DownloadResult.SUCCESS;
            } finally {
                activeCalls.remove(call);
            }
        } catch (IOException error) {
            Log.e(LOG_TAG, "Error downloading " + url, error);
            // Dropped connection or timeout: worth one quick retry.
            return isStopped() ? DownloadResult.SKIP : DownloadResult.RETRY_NOW;
        } catch (RuntimeException error) {
            Log.e(LOG_TAG, "Could not download " + url, error);
            return DownloadResult.SKIP;
        } finally {
            if (!success) {
                // A finished file keeps counting as done until it is written to the folder.
                inFlightProgress.remove(progressKey);
                localFile.delete();
            }
        }
    }

    /** Copies a downloaded file into the chosen folder. Runs on the worker thread, in thread order. */
    private DownloadResult saveToFolder(DocumentFile directory,
                                        Map<String, Uri> children,
                                        File localFile,
                                        String filename,
                                        long expectedLength) {
        final String extension = MimeTypeMap.getFileExtensionFromUrl(filename)
                .toLowerCase(Locale.ROOT);
        String mimeType = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension);
        if (TextUtils.isEmpty(mimeType)) {
            mimeType = "application/octet-stream";
        }

        // children is the batch's single folder listing, kept up to date as files are saved.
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
                return DownloadResult.SKIP;
            }
            children.remove(filename);
        }

        final String temporaryFilename = temporaryFilename(filename, extension);
        final Uri staleTemporaryUri = children.get(temporaryFilename);
        final DocumentFile staleTemporary = staleTemporaryUri == null
                ? null : DocumentFile.fromSingleUri(context, staleTemporaryUri);
        if (staleTemporary != null && !staleTemporary.delete()) {
            Log.w(LOG_TAG, "Could not remove stale temporary file " + temporaryFilename);
            return DownloadResult.SKIP;
        }
        children.remove(temporaryFilename);

        final DocumentFile target = directory.createFile(mimeType, temporaryFilename);
        if (target == null) {
            return DownloadResult.SKIP;
        }

        try {
            if (!IOUtils.copyFile(localFile, target.getUri())) {
                Log.e(LOG_TAG, "Could not write " + filename + " to the download folder");
                target.delete();
                return DownloadResult.SKIP;
            }
            return finalizeDownload(target, filename, expectedLength, children);
        } catch (RuntimeException error) {
            Log.e(LOG_TAG, "Could not write " + filename, error);
            target.delete();
            return DownloadResult.SKIP;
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
            return DownloadResult.SKIP;
        }
        if (!isCompleteFile(target.length(), expectedLength)) {
            Log.e(LOG_TAG, "Finalized file has an unexpected size " + filename
                    + "; actual=" + target.length() + ", expected=" + expectedLength);
            target.delete();
            return DownloadResult.SKIP;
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

    /** Success if everything saved, the plain error if nothing did, otherwise how many failed. */
    private void showCompletionNotification(int completed, int failed) {
        if (failed == 0) {
            showCompletionNotification(true);
        } else if (completed == 0) {
            showCompletionNotification(false);
        } else {
            showCompletionNotification(false, getApplicationContext().getResources()
                    .getQuantityString(R.plurals.batch_download_failed_count, failed, failed));
        }
    }

    private void showCompletionNotification(boolean success) {
        showCompletionNotification(success, getApplicationContext().getString(success
                ? R.string.download_complete_success
                : R.string.download_complete_error));
    }

    private void showCompletionNotification(boolean success, CharSequence text) {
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
                .setContentText(text)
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

    /**
     * Creates the directory if needed. mkdirs() also returns false when another download thread
     * created the directory first, so check again before treating that as a failure.
     */
    static boolean ensureDirectory(File directory) {
        return directory.isDirectory() || directory.mkdirs() || directory.isDirectory();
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
        /** Dropped connection, timeout or partial download: retry once straight away. */
        RETRY_NOW,
        /** Temporary server error: try again in the end pass. */
        DEFER,
        /** Won't succeed (404, 410, 403, write failure...): give up on this file. */
        SKIP
    }

    private static final class EndPassResult {
        final int index;
        final File localFile;
        final DownloadResult result;

        EndPassResult(int index, File localFile, DownloadResult result) {
            this.index = index;
            this.localFile = localFile;
            this.result = result;
        }
    }
}
