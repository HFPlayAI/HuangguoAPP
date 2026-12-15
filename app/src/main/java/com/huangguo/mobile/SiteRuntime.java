package com.huangguo.mobile;

import android.content.Context;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Application-wide content-site health matrix and request-level failover.
 * Cover CDNs deliberately stay outside this matrix: their host is independent
 * of the content origin and must not make a healthy site look unavailable.
 */
final class SiteRuntime {
    enum Capability { CATALOG, DETAIL, EPISODE }

    interface Attempt<T> {
        T run(SiteProfile profile, long deadlineElapsed) throws Exception;
    }

    static final long REQUEST_BUDGET_MS = 25_000L;
    private static final long FIRST_ATTEMPT_SHARE = 60L;
    private static final long MIN_ATTEMPT_BUDGET_MS = 2_500L;
    private static final long BASE_COOLDOWN_MS = 30_000L;
    private static final long MAX_COOLDOWN_MS = 300_000L;
    private static final int MAX_CANDIDATES = 8;
    private static final int MAX_ATTEMPTS = 2;
    private static final long HEDGE_DELAY_MS = 800L;
    private static final long MIN_HEDGE_REMAINING_MS = 1_500L;
    private static final ExecutorService ATTEMPT_EXECUTOR = Executors.newCachedThreadPool(task -> {
        Thread thread = new Thread(task, "site-attempt");
        thread.setDaemon(true);
        return thread;
    });

    private static volatile SiteRuntime instance;

    static SiteRuntime get(Context context) {
        SiteRuntime current = instance;
        if (current != null) return current;
        synchronized (SiteRuntime.class) {
            if (instance == null) instance = new SiteRuntime(context.getApplicationContext());
            return instance;
        }
    }

    private final Context appContext;
    private final Object rulesLock = new Object();
    private final ConcurrentHashMap<String, Health> health = new ConcurrentHashMap<>();
    private volatile SiteProfile rules;
    private volatile String preferredOrigin;
    private volatile long generation;

    private SiteRuntime(Context context) {
        appContext = context;
        rules = HotUpdateManager.get(context).currentSite();
        preferredOrigin = rules.origin;
    }

    void bindRules(SiteProfile next) {
        if (next == null) return;
        synchronized (rulesLock) {
            boolean changed = rules != null && !rules.fingerprint.equals(next.fingerprint);
            rules = next;
            if (changed) {
                generation++;
                health.clear();
                preferredOrigin = next.origin;
            } else if (preferredOrigin == null || preferredOrigin.isEmpty()) {
                preferredOrigin = next.origin;
            }
        }
    }

    String activeOrigin() {
        String preferred = preferredOrigin;
        return preferred == null || preferred.isEmpty() ? rules.origin : preferred;
    }

    void preferOrigin(String raw) {
        String origin = canonical(raw);
        if (origin.isEmpty()) return;
        synchronized (rulesLock) {
            if (origin.equals(preferredOrigin)) return;
            preferredOrigin = origin;
            generation++;
        }
    }

    SiteProfile activeProfile() {
        try {
            return rules.withOrigin(activeOrigin());
        } catch (Exception ignored) {
            return rules;
        }
    }

    <T> T execute(Capability capability, Attempt<T> attempt) throws Exception {
        return execute(capability, true, attempt);
    }

    /** @param hedged true starts a short-delay backup race; false reserves the
     *  second candidate for normal sequential failover (used by multi-request
     *  operations such as home so a slow aggregate is not downloaded twice). */
    <T> T execute(Capability capability, boolean hedged, Attempt<T> attempt) throws Exception {
        long now = SystemClock.elapsedRealtime();
        long overallDeadline = now + REQUEST_BUDGET_MS;
        SiteProfile base;
        String preferred;
        long snapshotGeneration;
        synchronized (rulesLock) {
            base = rules;
            preferred = preferredOrigin == null || preferredOrigin.isEmpty() ? base.origin : preferredOrigin;
            snapshotGeneration = generation;
        }

        List<Candidate> candidates = candidates(base, preferred, capability, now);
        List<Candidate> eligible = new ArrayList<>();
        for (Candidate candidate : candidates) {
            Health currentHealth = peekHealth(candidate.origin, capability);
            if (currentHealth == null || !currentHealth.isCooling(now)) eligible.add(candidate);
        }
        if (eligible.isEmpty()) throw new IOException("内容站暂不可用（候选均在冷却中）");

        int limit = Math.min(MAX_ATTEMPTS, eligible.size());
        ExecutorCompletionService<AttemptOutcome<T>> completion =
                new ExecutorCompletionService<>(ATTEMPT_EXECUTOR);
        List<Future<AttemptOutcome<T>>> active = new ArrayList<>();
        Exception failure = null;
        int submitted = 0;
        long hedgeAt = now + HEDGE_DELAY_MS;
        try {
            while (submitted < limit || !active.isEmpty()) {
                now = SystemClock.elapsedRealtime();
                boolean canSubmit = submitted < limit && overallDeadline - now >= 900L;
                boolean startInitial = active.isEmpty() && canSubmit;
                boolean startHedge = hedged && active.size() == 1 && canSubmit
                        && now >= hedgeAt && overallDeadline - now >= MIN_HEDGE_REMAINING_MS;
                if (startInitial || startHedge) {
                    int index = submitted++;
                    Candidate candidate = eligible.get(index);
                    long candidateDeadline = overallDeadline;
                    if (!hedged && index == 0) {
                        long budget = overallDeadline - now;
                        candidateDeadline = Math.min(overallDeadline,
                                now + Math.max(MIN_ATTEMPT_BUDGET_MS,
                                        budget * FIRST_ATTEMPT_SHARE / 100L));
                    }
                    final long attemptDeadline = candidateDeadline;
                    active.add(completion.submit(
                            () -> runAttempt(candidate, base, attempt, attemptDeadline)));
                    if (submitted == 1) hedgeAt = now + HEDGE_DELAY_MS;
                    continue;
                }
                if (active.isEmpty()) break;

                now = SystemClock.elapsedRealtime();
                long waitUntil = overallDeadline;
                if (hedged && submitted < limit && active.size() == 1 && hedgeAt < waitUntil) {
                    waitUntil = hedgeAt;
                }
                long waitMs = waitUntil - now;
                if (waitMs <= 0L) {
                    if (now >= overallDeadline) break;
                    continue;
                }

                Future<AttemptOutcome<T>> done;
                try {
                    done = completion.poll(waitMs, TimeUnit.MILLISECONDS);
                } catch (InterruptedException interrupted) {
                    cancelAll(active);
                    Thread.currentThread().interrupt();
                    throw interrupted;
                }
                if (done == null) continue;
                active.remove(done);

                AttemptOutcome<T> outcome;
                try {
                    outcome = done.get();
                } catch (ExecutionException execution) {
                    Throwable cause = execution.getCause() == null ? execution : execution.getCause();
                    Exception error = cause instanceof Exception
                            ? (Exception) cause : new Exception(cause);
                    outcome = new AttemptOutcome<>(null, null, error, false, 0L);
                } catch (InterruptedException interrupted) {
                    cancelAll(active);
                    Thread.currentThread().interrupt();
                    throw interrupted;
                }

                if (outcome.candidate == null) {
                    cancelAll(active);
                    if (outcome.error instanceof RuntimeException) throw (RuntimeException) outcome.error;
                    throw new IOException(message(outcome.error), outcome.error);
                }
                if (outcome.invalidInput) {
                    cancelAll(active);
                    if (outcome.error instanceof IllegalArgumentException) {
                        throw (IllegalArgumentException) outcome.error;
                    }
                    throw new IllegalArgumentException(message(outcome.error), outcome.error);
                }
                if (outcome.error == null) {
                    cancelAll(active);
                    noteSuccess(outcome.candidate.origin, capability,
                            Math.max(1L, outcome.latencyMs), snapshotGeneration);
                    return outcome.result;
                }

                noteFailure(outcome.candidate.origin, capability, outcome.error);
                if (failure == null) {
                    failure = outcome.error;
                } else {
                    failure.addSuppressed(new IOException("备用站 " + outcome.candidate.origin
                            + "：" + message(outcome.error), outcome.error));
                }
            }
        } finally {
            cancelAll(active);
        }

        if (failure != null) {
            if (submitted <= 1) throw failure;
            throw new IOException("所有内容站均请求失败：" + message(failure), failure);
        }
        throw new IOException("内容站暂不可用");
    }

    private <T> AttemptOutcome<T> runAttempt(Candidate candidate, SiteProfile base,
                                             Attempt<T> attempt, long deadline) {
        long startedAt = SystemClock.elapsedRealtime();
        try {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException("请求已取消");
            SiteProfile bound = base.withOrigin(candidate.origin);
            T result = attempt.run(bound, deadline);
            if (result == null) throw new IllegalStateException("站点返回空内容");
            return new AttemptOutcome<>(candidate, result, null, false,
                    SystemClock.elapsedRealtime() - startedAt);
        } catch (IllegalArgumentException invalidInput) {
            return new AttemptOutcome<>(candidate, null, invalidInput, true,
                    SystemClock.elapsedRealtime() - startedAt);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return new AttemptOutcome<>(candidate, null, interrupted, false,
                    SystemClock.elapsedRealtime() - startedAt);
        } catch (Exception error) {
            return new AttemptOutcome<>(candidate, null, error, false,
                    SystemClock.elapsedRealtime() - startedAt);
        }
    }

    private static void cancelAll(List<? extends Future<?>> active) {
        for (Future<?> future : active) future.cancel(true);
        active.clear();
    }

    private static final class AttemptOutcome<T> {
        final Candidate candidate;
        final T result;
        final Exception error;
        final boolean invalidInput;
        final long latencyMs;

        AttemptOutcome(Candidate candidate, T result, Exception error,
                       boolean invalidInput, long latencyMs) {
            this.candidate = candidate;
            this.result = result;
            this.error = error;
            this.invalidInput = invalidInput;
            this.latencyMs = latencyMs;
        }
    }

    private List<Candidate> candidates(SiteProfile base, String preferred,
            Capability capability, long now) {
        Set<String> unique = new LinkedHashSet<>();
        addCandidate(unique, preferred);
        addCandidate(unique, base.origin);
        for (String defaultOrigin : base.defaultOrigins()) addCandidate(unique, defaultOrigin);
        addCandidate(unique, appContext.getSharedPreferences("site_discovery", Context.MODE_PRIVATE)
                .getString("autoOrigin", ""));
        addCandidate(unique, appContext.getSharedPreferences("hot-updates", Context.MODE_PRIVATE)
                .getString("customOrigin", ""));
        for (String known : SiteRepository.knownOrigins(appContext)) addCandidate(unique, known);
        List<Candidate> result = new ArrayList<>();
        int priority = 0;
        for (String origin : unique) {
            if (result.size() >= MAX_CANDIDATES) break;
            result.add(new Candidate(origin, priority++));
        }
        String preferredKey = canonical(preferred);
        result.sort(Comparator
                .comparingInt((Candidate item) -> group(item, capability, now))
                .thenComparingInt(item -> item.origin.equals(preferredKey) ? 0 : 1)
                .thenComparingInt(item -> item.priority));
        return result;
    }

    private int group(Candidate candidate, Capability capability, long now) {
        Health state = peekHealth(candidate.origin, capability);
        if (state == null) {
            return candidate.origin.equals(canonical(preferredOrigin)) ? 0 : 2;
        }
        synchronized (state) {
            if (state.cooldownUntil > now) return 3;
            if (candidate.origin.equals(canonical(preferredOrigin))) return 0;
            if (state.lastSuccessAt > 0L) return 1;
            return 2;
        }
    }

    private void noteSuccess(String origin, Capability capability, long latencyMs, long snapshotGeneration) {
        Health state = health(origin, capability);
        synchronized (state) {
            state.successes++;
            state.consecutiveFailures = 0;
            state.cooldownUntil = 0L;
            state.lastSuccessAt = SystemClock.elapsedRealtime();
            state.latencyEwmaMs = state.latencyEwmaMs <= 0L
                    ? latencyMs : (state.latencyEwmaMs * 3L + latencyMs) / 4L;
        }
        synchronized (rulesLock) {
            if (generation == snapshotGeneration) preferredOrigin = origin;
        }
        SiteRepository.noteKnownOrigin(appContext, origin);
    }

    private void noteFailure(String origin, Capability capability, Exception error) {
        Health state = health(origin, capability);
        long now = SystemClock.elapsedRealtime();
        synchronized (state) {
            state.failures++;
            state.consecutiveFailures++;
            long delay = BASE_COOLDOWN_MS;
            for (int i = 1; i < state.consecutiveFailures && delay < MAX_COOLDOWN_MS; i++) {
                delay = Math.min(MAX_COOLDOWN_MS, delay * 2L);
            }
            state.cooldownUntil = Math.max(state.cooldownUntil, now + delay);
            state.lastFailureAt = now;
            state.lastError = message(error);
        }
    }

    JSONObject status() {
        try {
            JSONArray items = new JSONArray();
            long now = SystemClock.elapsedRealtime();
            for (Capability capability : Capability.values()) {
                for (java.util.Map.Entry<String, Health> entry : health.entrySet()) {
                    if (!entry.getKey().endsWith("|" + capability.name())) continue;
                    String origin = entry.getKey().substring(0, entry.getKey().lastIndexOf('|'));
                    Health state = entry.getValue();
                    synchronized (state) {
                        JSONObject row = new JSONObject();
                        row.put("origin", origin);
                        row.put("capability", capability.name());
                        row.put("successes", state.successes);
                        row.put("failures", state.failures);
                        row.put("cooldownMs", Math.max(0L, state.cooldownUntil - now));
                        row.put("latencyMs", state.latencyEwmaMs);
                        if (state.lastError != null) row.put("lastError", state.lastError);
                        items.put(row);
                    }
                }
            }
            JSONArray candidates = new JSONArray();
            for (Candidate candidate : candidates(rules, activeOrigin(), Capability.CATALOG, now)) {
                candidates.put(candidate.origin);
            }
            return new JSONObject().put("active", activeOrigin())
                    .put("candidates", candidates).put("health", items);
        } catch (Exception error) {
            return new JSONObject();
        }
    }

    private Health health(String origin, Capability capability) {
        String key = origin + "|" + capability.name();
        Health state = health.get(key);
        if (state != null) return state;
        Health created = new Health();
        Health raced = health.putIfAbsent(key, created);
        return raced == null ? created : raced;
    }

    private Health peekHealth(String origin, Capability capability) {
        return health.get(origin + "|" + capability.name());
    }

    private static void addCandidate(Set<String> out, String raw) {
        String origin = canonical(raw);
        if (!origin.isEmpty()) out.add(origin);
    }

    static String canonical(String raw) {
        if (raw == null) return "";
        String value = raw.trim();
        if (value.isEmpty()) return "";
        try {
            if (!value.contains("://")) value = "https://" + value;
            URI uri = new URI(value);
            String host = uri.getHost();
            if (host == null || uri.getUserInfo() != null || uri.getQuery() != null
                    || uri.getFragment() != null) return "";
            String path = uri.getPath();
            if (path != null && !path.isEmpty() && !"/".equals(path)) return "";
            int port = uri.getPort();
            return "https://" + host.toLowerCase(Locale.ROOT) + (port > 0 ? ":" + port : "");
        } catch (Exception ignored) {
            return "";
        }
    }

    private static String message(Exception error) {
        String value = error == null ? "" : error.getMessage();
        return value == null || value.trim().isEmpty()
                ? (error == null ? "未知错误" : error.getClass().getSimpleName()) : value;
    }

    private static final class Candidate {
        final String origin;
        final int priority;
        Candidate(String origin, int priority) {
            this.origin = origin;
            this.priority = priority;
        }
    }

    private static final class Health {
        int successes;
        int failures;
        int consecutiveFailures;
        long cooldownUntil;
        long lastSuccessAt;
        long lastFailureAt;
        long latencyEwmaMs;
        String lastError;

        boolean isCooling(long now) {
            synchronized (this) {
                return cooldownUntil > now;
            }
        }
    }
}
