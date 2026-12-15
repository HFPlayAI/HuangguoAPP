package com.huangguo.mobile;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import androidx.test.platform.app.InstrumentationRegistry;

import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

import java.io.File;

@RunWith(JUnit4.class)
public class BoundedContentCacheTest {
    @Test public void readsWritesAndExpiresEntries() throws Exception {
        File directory = freshDirectory("cache-expiry");
        BoundedContentCache cache = new BoundedContentCache(directory, 1024 * 1024, 1_200);
        JSONObject entry = new JSONObject()
                .put("at", System.currentTimeMillis())
                .put("data", new JSONObject().put("title", "缓存命中"));

        cache.write("home", entry);
        JSONObject restored = cache.read("home");

        assertNotNull(restored);
        assertEquals("缓存命中", restored.getJSONObject("data").getString("title"));
        Thread.sleep(1_400);
        assertNull(cache.read("home"));
    }

    @Test public void enforcesSizeLimit() throws Exception {
        File directory = freshDirectory("cache-limit");
        BoundedContentCache cache = new BoundedContentCache(directory, 180, 60_000);
        String largeValue = "abcdefghijklmnopqrstuvwxyz0123456789abcdefghijklmnopqrstuvwxyz0123456789";

        cache.write("first", new JSONObject()
                .put("at", System.currentTimeMillis())
                .put("data", new JSONObject().put("value", largeValue)));
        Thread.sleep(20);
        cache.write("second", new JSONObject()
                .put("at", System.currentTimeMillis())
                .put("data", new JSONObject().put("value", largeValue)));

        assertTrue(cache.sizeBytes() <= 180);
        assertNull(cache.read("first"));
        assertNotNull(cache.read("second"));
        cache.clear();
        assertEquals(0, cache.sizeBytes());
    }

    private static File freshDirectory(String name) {
        File base = new File(InstrumentationRegistry.getInstrumentation().getTargetContext().getCacheDir(),
                name + "-" + System.nanoTime());
        //noinspection ResultOfMethodCallIgnored
        base.mkdirs();
        return base;
    }
}
