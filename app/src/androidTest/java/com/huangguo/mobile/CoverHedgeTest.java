package com.huangguo.mobile;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public class CoverHedgeTest {
    @Test public void fastPreferredSkipsFallback() throws Exception {
        byte[] expected = "fast".getBytes();
        AtomicInteger fallbackCalls = new AtomicInteger();
        byte[] result = SiteRepository.raceCoverSources(
                () -> expected,
                () -> {
                    fallbackCalls.incrementAndGet();
                    return "fallback".getBytes();
                },
                150L, 2_000L);

        assertArrayEquals(expected, result);
        assertEquals(0, fallbackCalls.get());
    }

    @Test public void slowPreferredIsCancelledWhenFallbackWins() throws Exception {
        byte[] expected = "fallback".getBytes();
        CountDownLatch primaryInterrupted = new CountDownLatch(1);
        long started = android.os.SystemClock.elapsedRealtime();

        byte[] result = SiteRepository.raceCoverSources(
                () -> {
                    try {
                        Thread.sleep(3_000L);
                        return "slow".getBytes();
                    } catch (InterruptedException interrupted) {
                        primaryInterrupted.countDown();
                        throw interrupted;
                    }
                },
                () -> expected,
                120L, 3_000L);
        long elapsed = android.os.SystemClock.elapsedRealtime() - started;

        assertArrayEquals(expected, result);
        assertTrue("hedged request took too long: " + elapsed, elapsed < 1_500L);
        assertTrue(primaryInterrupted.await(1, TimeUnit.SECONDS));
    }

    @Test public void failedPreferredStartsFallbackWithoutWaitingForHedgeDelay() throws Exception {
        byte[] expected = "fallback".getBytes();
        long started = android.os.SystemClock.elapsedRealtime();

        byte[] result = SiteRepository.raceCoverSources(
                () -> { throw new IOException("preferred failed"); },
                () -> expected,
                2_000L, 3_000L);
        long elapsed = android.os.SystemClock.elapsedRealtime() - started;

        assertArrayEquals(expected, result);
        assertTrue("early failure waited for hedge delay: " + elapsed, elapsed < 1_000L);
    }

    @Test public void reportsFailureWhenBothSourcesFail() {
        boolean rejected = false;
        try {
            SiteRepository.raceCoverSources(
                    () -> { throw new IOException("preferred failed"); },
                    () -> { throw new IOException("original failed"); },
                    50L, 2_000L);
        } catch (Exception expected) {
            rejected = true;
        }
        assertTrue(rejected);
    }
}
