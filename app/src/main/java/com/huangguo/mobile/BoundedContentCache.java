package com.huangguo.mobile;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

final class BoundedContentCache {
    private static final Object LOCK = new Object();
    private static final long DEFAULT_MAX_BYTES = 16L * 1024L * 1024L;
    private static final long DEFAULT_MAX_AGE_MS = 7L * 24L * 60L * 60L * 1000L;
    private static final long TRIM_TARGET_RATIO = 85L;
    private static final int READ_BUFFER_BYTES = 8192;

    private final File directory;
    private final long maxBytes;
    private final long maxAgeMs;

    BoundedContentCache(File directory) {
        this(directory, DEFAULT_MAX_BYTES, DEFAULT_MAX_AGE_MS);
    }

    BoundedContentCache(File directory, long maxBytes, long maxAgeMs) {
        this.directory = directory;
        this.maxBytes = maxBytes;
        this.maxAgeMs = maxAgeMs;
    }

    JSONObject read(String key) {
        synchronized (LOCK) {
            return readLocked(key);
        }
    }

    private JSONObject readLocked(String key) {
        File file = fileFor(key);
        if (!file.isFile()) return null;
        long now = System.currentTimeMillis();
        try {
            JSONObject entry = new JSONObject(readText(file));
            long savedAt = entry.optLong("at", 0L);
            if (savedAt <= 0L || now - savedAt > maxAgeMs) {
                file.delete();
                return null;
            }
            file.setLastModified(now);
            return entry;
        } catch (Exception error) {
            file.delete();
            return null;
        }
    }

    void write(String key, JSONObject entry) throws Exception {
        synchronized (LOCK) {
            writeLocked(key, entry);
        }
    }

    private void writeLocked(String key, JSONObject entry) throws Exception {
        if (!ensureDirectory()) throw new IOException("无法创建内容缓存目录");
        File target = fileFor(key);
        File temporary = new File(directory, ".tmp-" + System.nanoTime());
        byte[] bytes = entry.toString().getBytes(StandardCharsets.UTF_8);
        try (FileOutputStream output = new FileOutputStream(temporary)) {
            output.write(bytes);
        }
        if (target.exists() && !target.delete()) {
            temporary.delete();
            throw new IOException("无法替换旧缓存");
        }
        if (!temporary.renameTo(target)) {
            temporary.delete();
            throw new IOException("无法写入内容缓存");
        }
        target.setLastModified(System.currentTimeMillis());
        trim();
    }

    long sizeBytes() {
        synchronized (LOCK) {
            return sizeBytesLocked();
        }
    }

    private long sizeBytesLocked() {
        long total = 0L;
        File[] files = directory.listFiles();
        if (files == null) return 0L;
        for (File file : files) {
            if (file.isFile() && isCacheFile(file)) total += file.length();
        }
        return total;
    }

    void clear() {
        synchronized (LOCK) {
            clearLocked();
        }
    }

    private void clearLocked() {
        File[] files = directory.listFiles();
        if (files == null) return;
        for (File file : files) {
            if (file.isFile()) file.delete();
        }
    }

    private boolean ensureDirectory() {
        return directory.isDirectory() || directory.mkdirs();
    }

    private File fileFor(String key) {
        return new File(directory, hash(key) + ".json");
    }

    private static boolean isCacheFile(File file) {
        return file.getName().endsWith(".json") && !file.getName().startsWith(".tmp-");
    }

    private void trim() {
        File[] listed = directory.listFiles();
        if (listed == null) return;
        List<File> files = new ArrayList<>();
        long total = 0L;
        long now = System.currentTimeMillis();
        for (File file : listed) {
            if (!file.isFile()) continue;
            if (!isCacheFile(file)) {
                file.delete();
                continue;
            }
            long modified = file.lastModified();
            if (modified > 0L && now - modified > maxAgeMs) {
                file.delete();
                continue;
            }
            files.add(file);
            total += file.length();
        }
        if (total <= maxBytes) return;
        files.sort(Comparator.comparingLong(File::lastModified));
        long target = maxBytes * TRIM_TARGET_RATIO / 100L;
        for (File file : files) {
            if (total <= target) break;
            long length = file.length();
            if (file.delete()) total -= length;
        }
    }

    private static String readText(File file) throws IOException {
        try (FileInputStream input = new FileInputStream(file);
             ByteArrayOutputStream output = new ByteArrayOutputStream((int) Math.min(file.length(), 65536L))) {
            byte[] buffer = new byte[READ_BUFFER_BYTES];
            int count;
            while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
            return new String(output.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static String hash(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(String.valueOf(value).getBytes(StandardCharsets.UTF_8));
            StringBuilder builder = new StringBuilder(bytes.length * 2);
            for (byte item : bytes) builder.append(String.format("%02x", item & 0xff));
            return builder.toString();
        } catch (Exception error) {
            return Integer.toHexString(String.valueOf(value).hashCode());
        }
    }
}
