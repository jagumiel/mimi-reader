package com.emogoth.android.phone.mimi.service;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class BatchDownloadWorkerTest {
    @Rule
    public final TemporaryFolder temporaryFolder = new TemporaryFolder();

    @Test
    public void bothDownloadsSucceedWhenRacingToCreateTheCacheDirectory() throws Exception {
        final String path = new File(temporaryFolder.getRoot(), "batch_downloads/job").getPath();
        // Holds each thread inside mkdirs() until both have seen that the directory is missing.
        final CyclicBarrier bothSawItMissing = new CyclicBarrier(2);
        final ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            final Future<Boolean> first = executor.submit(() ->
                    BatchDownloadWorker.ensureDirectory(new RacingDirectory(path, bothSawItMissing)));
            final Future<Boolean> second = executor.submit(() ->
                    BatchDownloadWorker.ensureDirectory(new RacingDirectory(path, bothSawItMissing)));

            assertTrue(first.get(10, TimeUnit.SECONDS));
            assertTrue(second.get(10, TimeUnit.SECONDS));
            assertTrue(new File(path).isDirectory());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    public void reportsFailureWhenTheCacheDirectoryCannotBeCreated() throws Exception {
        final File blockingFile = temporaryFolder.newFile("batch_downloads");
        assertFalse(BatchDownloadWorker.ensureDirectory(new File(blockingFile, "job")));
    }

    @Test
    public void cleanupWaitsForDownloadsThatAreStillStopping() throws Exception {
        final File cacheDir = new File(temporaryFolder.getRoot(), "batch_downloads/job");
        final ExecutorService executor = startDownloadThatStopsSlowly(cacheDir);

        assertTrue(BatchDownloadWorker.stopDownloads(executor, 10_000L));

        assertTrue(executor.isTerminated());
        assertFalse(cacheDir.exists());
    }

    @Test
    public void cleanupStillWaitsWhenTheWorkerThreadIsInterrupted() throws Exception {
        final File cacheDir = new File(temporaryFolder.getRoot(), "batch_downloads/job");
        final ExecutorService executor = startDownloadThatStopsSlowly(cacheDir);

        final boolean terminated;
        final boolean interruptRestored;
        Thread.currentThread().interrupt();
        try {
            terminated = BatchDownloadWorker.stopDownloads(executor, 10_000L);
        } finally {
            // Also clears the flag so it cannot leak into other tests.
            interruptRestored = Thread.interrupted();
        }

        assertTrue(terminated);
        assertTrue(interruptRestored);
        assertFalse(cacheDir.exists());
    }

    @Test
    public void cleanupStillRunsAfterTheWorkersWaitExpires() throws Exception {
        final File cacheDir = temporaryFolder.newFolder("batch");
        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final ExecutorService executor = BatchDownloadWorker.newBatchExecutor(cacheDir, 1);
        try {
            Future<Boolean> lateWrite = executor.submit(() -> {
                started.countDown();
                try {
                    if (!release.await(10, TimeUnit.SECONDS)) {
                        return false;
                    }
                } catch (InterruptedException stopped) {
                    if (!release.await(10, TimeUnit.SECONDS)) {
                        return false;
                    }
                }
                return BatchDownloadWorker.ensureDirectory(cacheDir)
                        && new File(cacheDir, "late.part").createNewFile();
            });
            assertTrue(started.await(10, TimeUnit.SECONDS));
            assertFalse(BatchDownloadWorker.stopDownloads(executor, 0L));
            assertTrue(cacheDir.isDirectory());
            release.countDown();
            assertTrue(lateWrite.get(10, TimeUnit.SECONDS));
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
            assertFalse(cacheDir.exists());
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    /** Starts a task that, once cancelled, still writes one last file before it ends. */
    private static ExecutorService startDownloadThatStopsSlowly(File cacheDir) throws Exception {
        final CountDownLatch started = new CountDownLatch(1);
        final ExecutorService executor = BatchDownloadWorker.newBatchExecutor(cacheDir, 1);
        executor.submit(() -> {
            started.countDown();
            try {
                Thread.sleep(30_000L);
            } catch (InterruptedException cancelled) {
                Thread.sleep(200L);
            }
            return BatchDownloadWorker.ensureDirectory(cacheDir)
                    && new File(cacheDir, "late.part").createNewFile();
        });
        assertTrue(started.await(10, TimeUnit.SECONDS));
        return executor;
    }

    @Test
    public void retriesTransientHttpFailures() {
        assertTrue(BatchDownloadWorker.isRetryableHttpStatus(408));
        assertTrue(BatchDownloadWorker.isRetryableHttpStatus(429));
        assertTrue(BatchDownloadWorker.isRetryableHttpStatus(500));
        assertTrue(BatchDownloadWorker.isRetryableHttpStatus(503));
    }

    @Test
    public void doesNotRetryPermanentHttpFailures() {
        assertFalse(BatchDownloadWorker.isRetryableHttpStatus(400));
        assertFalse(BatchDownloadWorker.isRetryableHttpStatus(403));
        assertFalse(BatchDownloadWorker.isRetryableHttpStatus(404));
    }

    @Test
    public void acceptsOnlyExistingFilesWithTheExpectedSize() {
        assertTrue(BatchDownloadWorker.isCompleteFile(6_210_678L, 6_210_678L));
        assertFalse(BatchDownloadWorker.isCompleteFile(5_010_799L, 6_210_678L));
        assertFalse(BatchDownloadWorker.isCompleteFile(0L, 0L));
        assertTrue(BatchDownloadWorker.isCompleteFile(1L, 0L));
    }

    @Test
    public void rejectsConflictingExpectedAndHttpLengths() {
        assertTrue(BatchDownloadWorker.areLengthsCompatible(6_210_678L, 6_210_678L));
        assertTrue(BatchDownloadWorker.areLengthsCompatible(6_210_678L, -1L));
        assertTrue(BatchDownloadWorker.areLengthsCompatible(0L, 6_210_678L));
        assertFalse(BatchDownloadWorker.areLengthsCompatible(6_210_678L, 5_010_799L));
    }

    @Test
    public void acceptsOnlyCompleteTransfers() {
        assertTrue(BatchDownloadWorker.isCompleteTransfer(
                6_210_678L, 6_210_678L, 6_210_678L));
        assertTrue(BatchDownloadWorker.isCompleteTransfer(
                6_210_678L, 6_210_678L, -1L));
        assertFalse(BatchDownloadWorker.isCompleteTransfer(
                5_010_799L, 6_210_678L, 6_210_678L));
        assertFalse(BatchDownloadWorker.isCompleteTransfer(0L, 0L, -1L));
    }

    @Test
    public void sanitizesMissingEmptyAndNestedFilenames() {
        assertEquals("download", BatchDownloadWorker.sanitizeFilename(null));
        assertEquals("download", BatchDownloadWorker.sanitizeFilename("   "));
        assertEquals("photo.mp4", BatchDownloadWorker.sanitizeFilename("../photo.mp4"));
        assertEquals("video.webm", BatchDownloadWorker.sanitizeFilename("my/video.webm"));
        assertEquals("video.webm", BatchDownloadWorker.sanitizeFilename("my\\video.webm"));
    }

    @Test
    public void createsTemporaryNamesThatRetainTheMediaExtension() {
        assertEquals("photo.jpg.mimi-part.jpg",
                BatchDownloadWorker.temporaryFilename("photo.jpg", "jpg"));
        assertEquals("download.mimi-part",
                BatchDownloadWorker.temporaryFilename("download", ""));
        assertEquals("download.mimi-part",
                BatchDownloadWorker.temporaryFilename("download", null));
    }

    private static final class RacingDirectory extends File {
        private final CyclicBarrier barrier;

        RacingDirectory(String path, CyclicBarrier barrier) {
            super(path);
            this.barrier = barrier;
        }

        @Override
        public boolean mkdirs() {
            try {
                barrier.await(5, TimeUnit.SECONDS);
            } catch (Exception error) {
                throw new AssertionError(error);
            }
            return super.mkdirs();
        }
    }
}
