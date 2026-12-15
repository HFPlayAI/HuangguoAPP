package com.huangguo.mobile;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import androidx.test.platform.app.InstrumentationRegistry;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public class CoverDiskCacheTest {
    @Test public void trimsOldestFilesToTargetAfterOverflow() throws Exception {
        File directory = freshDirectory("cover-trim");
        long base = System.currentTimeMillis() - 500_000L;
        for (int i = 0; i < 5; i++) {
            File file = writeFile(directory, coverName(i), 100);
            assertTrue(file.setLastModified(base + i * 10_000L));
        }

        long remaining = CoverDiskCache.trim(directory, 400L);

        assertEquals(300L, remaining);
        assertFalse(new File(directory, coverName(0)).exists());
        assertFalse(new File(directory, coverName(1)).exists());
        assertTrue(new File(directory, coverName(2)).exists());
        assertTrue(new File(directory, coverName(4)).exists());
    }

    @Test public void touchingAnEntryProtectsItFromLruEviction() throws Exception {
        File directory = freshDirectory("cover-touch");
        long now = System.currentTimeMillis();
        File oldest = writeFile(directory, coverName(0), 100);
        File middle = writeFile(directory, coverName(1), 100);
        File newest = writeFile(directory, coverName(2), 100);
        assertTrue(oldest.setLastModified(now - 300_000L));
        assertTrue(middle.setLastModified(now - 200_000L));
        assertTrue(newest.setLastModified(now - 100_000L));

        CoverDiskCache.touch(oldest);
        CoverDiskCache.trim(directory, 250L);

        assertTrue(oldest.exists());
        assertFalse(middle.exists());
        assertTrue(newest.exists());
    }

    @Test public void writesAtomicallyAndIgnoresTemporaryFilesInSize() throws Exception {
        File directory = freshDirectory("cover-atomic");
        File target = new File(directory, coverName(0));
        byte[] bytes = "complete-image-payload".getBytes(StandardCharsets.UTF_8);

        assertTrue(CoverDiskCache.write(directory, target, bytes));
        File temporary = new File(directory, ".cover-stale.tmp");
        try (FileOutputStream output = new FileOutputStream(temporary)) {
            output.write(new byte[100]);
        }

        assertEquals(bytes.length, CoverDiskCache.size(directory));
        assertEquals(bytes.length, target.length());
        for (File file : directory.listFiles()) assertFalse(file.getName().endsWith(".tmp") && !file.equals(temporary));
    }

    private static File freshDirectory(String name) {
        File directory = new File(
                InstrumentationRegistry.getInstrumentation().getTargetContext().getCacheDir(),
                name + "-" + System.nanoTime());
        //noinspection ResultOfMethodCallIgnored
        directory.mkdirs();
        return directory;
    }

    private static File writeFile(File directory, String name, int length) throws Exception {
        File file = new File(directory, name);
        try (FileOutputStream output = new FileOutputStream(file)) {
            output.write(new byte[length]);
        }
        return file;
    }

    private static String coverName(int value) {
        return String.format(java.util.Locale.ROOT, "%032x.webp", value + 1);
    }
}
