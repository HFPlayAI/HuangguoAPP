package com.huangguo.mobile;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public class CoverRefreshTest {
    @Test public void cachesSuccessAndDoesNotReloadWithinTtl() throws Exception {
        String key = uniqueKey("cache");
        AtomicInteger calls = new AtomicInteger();
        String url = SiteRepository.coordinateCoverRefresh(key, () -> {
            calls.incrementAndGet();
            return "https://cdn.example/cover.webp?auth=1";
        });

        assertEquals("https://cdn.example/cover.webp?auth=1", url);
        assertEquals(url, SiteRepository.coordinateCoverRefresh(key, () -> {
            calls.incrementAndGet();
            return "https://cdn.example/cover.webp?auth=2";
        }));
        assertEquals(1, calls.get());
    }

    @Test public void concurrentRequestsShareOneContentRefresh() throws Exception {
        String key = uniqueKey("inflight");
        AtomicInteger calls = new AtomicInteger();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<String> first = pool.submit(() -> SiteRepository.coordinateCoverRefresh(key, () -> {
                calls.incrementAndGet();
                entered.countDown();
                release.await(2, TimeUnit.SECONDS);
                return "https://cdn.example/shared.webp";
            }));
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            Future<String> second = pool.submit(() -> SiteRepository.coordinateCoverRefresh(key, () -> {
                calls.incrementAndGet();
                return "https://cdn.example/unexpected.webp";
            }));
            Thread.sleep(100L);
            release.countDown();
            assertEquals("https://cdn.example/shared.webp", first.get(3, TimeUnit.SECONDS));
            assertEquals("https://cdn.example/shared.webp", second.get(3, TimeUnit.SECONDS));
            assertEquals(1, calls.get());
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test public void cachesFailuresButNeverCachesInvalidInput() throws Exception {
        String failureKey = uniqueKey("failure");
        AtomicInteger failedCalls = new AtomicInteger();
        for (int i = 0; i < 2; i++) {
            boolean rejected = false;
            try {
                SiteRepository.coordinateCoverRefresh(failureKey, () -> {
                    failedCalls.incrementAndGet();
                    throw new IOException("content page unavailable");
                });
            } catch (IOException expected) {
                rejected = true;
            }
            assertTrue(rejected);
        }
        assertEquals(1, failedCalls.get());

        String invalidKey = uniqueKey("invalid");
        AtomicInteger invalidCalls = new AtomicInteger();
        try {
            SiteRepository.coordinateCoverRefresh(invalidKey, () -> {
                invalidCalls.incrementAndGet();
                throw new IllegalArgumentException("bad locator");
            });
        } catch (IllegalArgumentException expected) { }
        assertEquals("https://cdn.example/retry.webp",
                SiteRepository.coordinateCoverRefresh(invalidKey, () -> {
                    invalidCalls.incrementAndGet();
                    return "https://cdn.example/retry.webp";
                }));
        assertEquals(2, invalidCalls.get());
    }

    @Test public void limitsConcurrentContentRefreshesToTwo() throws Exception {
        AtomicInteger active = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();
        CountDownLatch entered = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            Future<?>[] futures = new Future<?>[3];
            for (int i = 0; i < futures.length; i++) {
                String key = uniqueKey("limit-" + i);
                futures[i] = pool.submit(() -> SiteRepository.coordinateCoverRefresh(key, () -> {
                    int now = active.incrementAndGet();
                    peak.updateAndGet(value -> Math.max(value, now));
                    entered.countDown();
                    release.await(2, TimeUnit.SECONDS);
                    active.decrementAndGet();
                    return "https://cdn.example/" + key;
                }));
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            Thread.sleep(150L);
            assertEquals(2, active.get());
            release.countDown();
            for (Future<?> future : futures) future.get(3, TimeUnit.SECONDS);
            assertEquals(2, peak.get());
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    private static String uniqueKey(String name) {
        return name + ":" + System.nanoTime();
    }
}
