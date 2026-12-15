package com.huangguo.mobile;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

final class CoverDiskCache {
    static final long MAX_BYTES = 64L * 1024L * 1024L;
    private static final long TRIM_TARGET_RATIO = 85L;
    private static final long TOUCH_INTERVAL_MS = 60_000L;
    private static final long TEMP_MAX_AGE_MS = 60L * 60L * 1000L;
    private static final int WRITES_BEFORE_SCAN = 64;
    private static final Pattern FILE_NAME = Pattern.compile("[0-9a-f]{32}\\.(webp|gif|png|jpg)");
    private static final Object LOCK = new Object();
    private static final AtomicLong ESTIMATED_BYTES = new AtomicLong(-1L);
    private static final AtomicLong CLEAR_GENERATION = new AtomicLong();
    private static final AtomicInteger WRITES_SINCE_SCAN = new AtomicInteger();
    private static final AtomicBoolean TRIM_QUEUED = new AtomicBoolean();
    private static final ScheduledExecutorService WORKER = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "cover-cache-maintenance");
        thread.setDaemon(true);
        return thread;
    });

    private CoverDiskCache() { }

    static void scheduleStartupTrim(File directory) {
        scheduleTrim(directory, 2_000L);
    }

    static long generation() {
        return CLEAR_GENERATION.get();
    }

    static boolean write(File directory, File target, byte[] bytes) throws IOException {
        if (bytes == null || bytes.length == 0) return false;
        if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("无法创建封面缓存目录");
        long expectedGeneration = generation();
        File temporary = File.createTempFile(".cover-", ".tmp", directory);
        try {
            try (FileOutputStream output = new FileOutputStream(temporary)) {
                output.write(bytes);
            }
            synchronized (LOCK) {
                if (CLEAR_GENERATION.get() != expectedGeneration) return false;
                long previous = target.isFile() ? target.length() : 0L;
                try {
                    Files.move(temporary.toPath(), target.toPath(),
                            StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException unsupported) {
                    Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
                }
                target.setLastModified(System.currentTimeMillis());
                adjustEstimateLocked(bytes.length - previous);
            }
            int writes = WRITES_SINCE_SCAN.incrementAndGet();
            if (writes >= WRITES_BEFORE_SCAN || ESTIMATED_BYTES.get() >= MAX_BYTES) {
                scheduleTrim(directory, 500L);
            }
            return true;
        } finally {
            if (temporary.exists()) temporary.delete();
        }
    }

    static void touch(File file) {
        long now = System.currentTimeMillis();
        long modified = file.lastModified();
        if (modified > 0L && now - modified < TOUCH_INTERVAL_MS) return;
        synchronized (LOCK) {
            modified = file.lastModified();
            if (modified > 0L && now - modified >= TOUCH_INTERVAL_MS) file.setLastModified(now);
        }
    }

    static InputStream open(File directory, String name) throws IOException {
        if (name == null || !FILE_NAME.matcher(name).matches()) return null;
        synchronized (LOCK) {
            File file = new File(directory, name);
            if (!file.isFile()) return null;
            touch(file);
            return new FileInputStream(file);
        }
    }

    static void delete(File file) {
        synchronized (LOCK) {
            long length = file.length();
            if (file.delete() && ESTIMATED_BYTES.get() >= 0L) {
                ESTIMATED_BYTES.updateAndGet(value -> Math.max(0L, value - length));
            }
        }
    }

    static long size(File directory) {
        synchronized (LOCK) {
            return scanLocked(directory, Long.MAX_VALUE, false);
        }
    }

    static long trim(File directory, long maxBytes) {
        synchronized (LOCK) {
            return scanLocked(directory, maxBytes, true);
        }
    }

    static void clear(File directory) {
        synchronized (LOCK) {
            CLEAR_GENERATION.incrementAndGet();
            WRITES_SINCE_SCAN.set(0);
            File[] files = directory.listFiles();
            if (files != null) for (File file : files) if (file.isFile()) file.delete();
            ESTIMATED_BYTES.set(0L);
        }
    }

    private static long scanLocked(File directory, long maxBytes, boolean enforce) {
        File[] listed = directory.listFiles();
        if (listed == null) {
            ESTIMATED_BYTES.set(0L);
            return 0L;
        }
        long now = System.currentTimeMillis();
        long total = 0L;
        List<CoverEntry> entries = new ArrayList<>();
        for (File file : listed) {
            if (!file.isFile()) continue;
            String name = file.getName();
            if (name.startsWith(".cover-") && name.endsWith(".tmp")) {
                if (now - file.lastModified() > TEMP_MAX_AGE_MS) file.delete();
                continue;
            }
            if (!FILE_NAME.matcher(name).matches()) continue;
            long length = file.length();
            if (length <= 0L) {
                file.delete();
                continue;
            }
            entries.add(new CoverEntry(file, length, file.lastModified()));
            total += length;
        }
        ESTIMATED_BYTES.set(total);
        if (!enforce || total <= maxBytes) return total;
        entries.sort(Comparator.comparingLong((CoverEntry item) -> item.modified)
                .thenComparing(item -> item.file.getName()));
        long target = maxBytes * TRIM_TARGET_RATIO / 100L;
        for (CoverEntry item : entries) {
            if (total <= target) break;
            if (item.file.delete()) total -= item.length;
        }
        ESTIMATED_BYTES.set(total);
        return total;
    }

    private static void adjustEstimateLocked(long delta) {
        long current = ESTIMATED_BYTES.get();
        if (current < 0L) {
            ESTIMATED_BYTES.set(Math.max(0L, delta));
        } else {
            ESTIMATED_BYTES.set(Math.max(0L, current + delta));
        }
    }

    private static void scheduleTrim(File directory, long delayMs) {
        if (!TRIM_QUEUED.compareAndSet(false, true)) return;
        WORKER.schedule(() -> {
            try {
                trim(directory, MAX_BYTES);
            } finally {
                WRITES_SINCE_SCAN.set(0);
                TRIM_QUEUED.set(false);
            }
        }, delayMs, TimeUnit.MILLISECONDS);
    }

    private static final class CoverEntry {
        final File file;
        final long length;
        final long modified;
        CoverEntry(File file, long length, long modified) {
            this.file = file;
            this.length = length;
            this.modified = modified;
        }
    }
}
