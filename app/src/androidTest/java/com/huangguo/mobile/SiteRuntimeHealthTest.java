package com.huangguo.mobile;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;

import androidx.test.platform.app.InstrumentationRegistry;

import org.json.JSONArray;
import org.json.JSONObject;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

@RunWith(JUnit4.class)
public class SiteRuntimeHealthTest {
    @Test public void canonicalOriginDeduplicatesSchemeCaseAndTrailingSlash() {
        assertEquals("https://example.com", SiteRuntime.canonical("HTTPS://Example.COM/"));
        assertEquals("https://example.com:8443",
                SiteRuntime.canonical("example.com:8443/"));
        assertEquals("", SiteRuntime.canonical("https://example.com/path"));
        assertEquals("", SiteRuntime.canonical("https://user@example.com"));
    }

    @Test public void builtInDefaultsKeepCloudFrontPrimaryBeforeBackup() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        SiteProfile profile = new SiteProfile(context, null);
        assertEquals(Arrays.asList(
                "https://d2f1636icqru0f.cloudfront.net",
                "https://d2prlw64zv3q3a.cloudfront.net"), profile.defaultOrigins());
    }

    @Test public void originalRoutesStayRelativeForAnyActiveOrigin() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        String origin = "https://mirror-" + System.nanoTime() + ".example";
        SiteProfile profile = new SiteProfile(context, new JSONObject().put("origin", origin)
                .put("defaultOrigins", new JSONArray()));

        assertEquals("/original/", profile.route("original"));
        assertEquals("/original/2/", profile.route("originalPage", "page", "2"));
        assertEquals("黄果原创", profile.object("sectionNames").getString("original"));
        assertFalse(profile.selector("channelTabs").isEmpty());
        assertEquals("/original/manju/", profile.relative("/original/manju/"));
        assertEquals("", profile.relative("https://foreign.example/original/manju/"));
    }

    @Test public void coverProtocolDefaultsAndRemoteParserFollowCurrentSite() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        SiteProfile profile = new SiteProfile(context, null);

        assertEquals("/static/web/js/plugins/crypto-image-protocol.js",
                profile.route("coverProtocol"));
        assertEquals("auto", profile.object("cover").getString("mode"));
        assertEquals("97b60394abc2fbe1", profile.object("cover").getString("iv"));

        String script = "window.CryptoImageProtocol = Object.freeze({"
                + "\"decryptEnabled\": true, \"decryptKey\": \"f5d965df75336270\","
                + " \"decryptIV\": \"97b60394abc2fbe1\"})";
        String[] parsed = SiteRepository.parseCoverProtocol(script);
        assertEquals("f5d965df75336270", parsed[0]);
        assertEquals("97b60394abc2fbe1", parsed[1]);
        assertTrue(SiteRepository.parseCoverProtocol(
                script.replace("true", "false")) == null);
        assertTrue(SiteRepository.parseCoverProtocol("broken") == null);
    }

    @Test public void coverDeliveryUsesDeclaredWebpCdnWithoutDroppingFallbackIdentity() {
        JSONArray hosts = new JSONArray().put("pic.hfdqcn.cn").put("new.hfdqcn.cn");
        String source = "https://pic.hfdqcn.cn/upload_01/upload/a.jpeg?auth_key=old";
        assertEquals("https://new2.hfdqcn.cn/upload_01/upload/a.jpeg.webp",
                SiteRepository.webpDeliveryUrl(source, "https://new2.hfdqcn.cn",
                        hosts, "https://d2f1636icqru0f.cloudfront.net"));
        assertEquals("https://other.example/a.jpeg",
                SiteRepository.webpDeliveryUrl("https://other.example/a.jpeg",
                        "https://new2.hfdqcn.cn", hosts, "https://site.example"));
        assertEquals("https://pic.hfdqcn.cn/static/a.jpeg",
                SiteRepository.webpDeliveryUrl("https://pic.hfdqcn.cn/static/a.jpeg",
                        "https://new2.hfdqcn.cn", hosts, "https://site.example"));
    }

    @Test public void fastCoverConfigReadsJsonScriptAndSiteWebpDelivery() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        SiteProfile profile = new SiteProfile(context, null);
        SiteRepository repository = new SiteRepository(context, profile);
        String html = "<script id='crypto-image-config' type='application/json'>"
                + "{\"cdn\":{\"webp\":{\"enabled\":true,\"base\":\"https://new2.hfdqcn.cn\","
                + "\"hosts\":[\"pic.hfdqcn.cn\",\"new.hfdqcn.cn\"]}}}</script>";
        repository.captureCoverDelivery(Jsoup.parse(html, profile.origin));

        JSONObject config = repository.coverFastConfig(false);
        assertEquals("https://new2.hfdqcn.cn", config.getString("webpBase"));
        assertEquals(2, config.getJSONArray("webpHosts").length());
        assertEquals("pic.hfdqcn.cn", config.getJSONArray("webpHosts").getString(0));
    }

    @Test public void originalChannelParsesPageTabsCardsAndNextLink() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        String origin = "https://mirror-" + System.nanoTime() + ".example";
        SiteProfile profile = new SiteProfile(context, new JSONObject().put("origin", origin)
                .put("defaultOrigins", new JSONArray()));
        SiteRepository repository = new SiteRepository(context, profile);
        String html = "<html><body><main>"
                + "<div class='hg-channel-tabs'>"
                + "<a class='hg-channel-tabs__item is-active' href='/original/'>全部原创</a>"
                + "<a class='hg-channel-tabs__item' href='/original/manju/'>原创漫剧</a>"
                + "<a class='hg-channel-tabs__item' href='/original/duanju/'>原创短剧</a>"
                + "</div><div class='hg-card-grid' data-panel-total='360'>"
                + "<div class='hg-drama-card' data-track-id='101' data-track-title='作品一' data-track-type-id='24'>"
                + "<div class='hg-drama-card__cover'><img data-src='https://pic.example/a.jpg' src='/placeholder.png'></div>"
                + "<h3 class='hg-drama-card__title'>作品一</h3><span class='hg-drama-card__score'>9.2分</span>"
                + "<span class='hg-drama-card__episode'>更新至第5集</span></div></div>"
                + "<div class='hg-pager'><a href='/original/2/'>2</a>"
                + "<a rel='next' href='https://foreign.example/original/3/'>下一页</a></div>"
                + "</main></body></html>";
        Document document = Jsoup.parse(html, origin);

        JSONObject result = repository.parseOriginal(document, "/original/", 1);

        assertEquals("/original/", result.getString("path"));
        assertEquals(360, result.getInt("total"));
        assertEquals(2, result.getInt("nextPage"));
        assertEquals("/original/2/", result.getString("nextPath"));
        assertEquals(1, result.getJSONArray("items").length());
        assertEquals("101", result.getJSONArray("items").getJSONObject(0).getString("id"));
        JSONArray tabs = result.getJSONArray("tabs");
        assertEquals(3, tabs.length());
        assertEquals("全部原创", tabs.getJSONObject(0).getString("title"));
        assertEquals("/original/manju/", tabs.getJSONObject(1).getString("path"));
        assertTrue(tabs.getJSONObject(0).getBoolean("active"));
        assertEquals("/original/", result.getString("tab"));

        Document relOnly = Jsoup.parse("<div class='hg-pager'><a rel='next' href='/original/2/'>下一页</a></div>", origin);
        JSONObject relResult = repository.parseOriginal(relOnly, "/original/", 1);
        assertEquals(2, relResult.getInt("nextPage"));
        assertEquals("/original/2/", relResult.getString("nextPath"));
    }

    @Test public void failsOverToKnownBackupAndPromotesTheWinner() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        String primary = "https://primary-" + System.nanoTime() + ".example";
        String backup = "https://backup-" + System.nanoTime() + ".example";
        try (PreferencesGuard ignored = new PreferencesGuard(context)) {
            PreferencesGuard.useCandidate(context, backup);
            SiteRuntime runtime = SiteRuntime.get(context);
            runtime.bindRules(profile(context, primary));

            List<String> attempts = new ArrayList<>();
            String result = runtime.execute(SiteRuntime.Capability.CATALOG, (profile, deadline) -> {
                attempts.add(profile.origin);
                if (profile.origin.equals(primary)) throw new IllegalStateException("primary down");
                return "ok";
            });

            assertEquals("ok", result);
            assertEquals(Arrays.asList(primary, backup), attempts);
            assertEquals(SiteRuntime.canonical(backup), runtime.activeOrigin());

            attempts.clear();
            runtime.execute(SiteRuntime.Capability.CATALOG, (profile, deadline) -> {
                attempts.add(profile.origin);
                return "again";
            });
            assertEquals(Arrays.asList(SiteRuntime.canonical(backup)), attempts);
        }
    }

    @Test public void triesBuiltInBackupBeforePersistedDiscoveryOrigin() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        String primary = "https://default-a-" + System.nanoTime() + ".example";
        String fallback = "https://default-b-" + System.nanoTime() + ".example";
        String discovered = "https://discovered-" + System.nanoTime() + ".example";
        try (PreferencesGuard ignored = new PreferencesGuard(context)) {
            PreferencesGuard.useCandidate(context, discovered);
            SiteRuntime runtime = SiteRuntime.get(context);
            JSONObject override = new JSONObject().put("origin", primary)
                    .put("defaultOrigins", new JSONArray().put(primary).put(fallback));
            runtime.bindRules(new SiteProfile(context, override));

            List<String> attempts = new ArrayList<>();
            String result = runtime.execute(SiteRuntime.Capability.CATALOG, (profile, deadline) -> {
                attempts.add(profile.origin);
                if (profile.origin.equals(primary)) throw new IllegalStateException("primary down");
                return "fallback";
            });

            assertEquals("fallback", result);
            assertEquals(Arrays.asList(primary, fallback), attempts);
            assertEquals(SiteRuntime.canonical(fallback), runtime.activeOrigin());
        }
    }

    @Test public void invalidInputDoesNotProbeBackupsOrPolluteHealth() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        String primary = "https://invalid-" + System.nanoTime() + ".example";
        String backup = "https://unused-" + System.nanoTime() + ".example";
        try (PreferencesGuard ignored = new PreferencesGuard(context)) {
            PreferencesGuard.useCandidate(context, backup);
            SiteRuntime runtime = SiteRuntime.get(context);
            runtime.bindRules(profile(context, primary));

            List<String> attempts = new ArrayList<>();
            boolean rejected = false;
            try {
                runtime.execute(SiteRuntime.Capability.DETAIL, (profile, deadline) -> {
                    attempts.add(profile.origin);
                    throw new IllegalArgumentException("bad id");
                });
            } catch (IllegalArgumentException expected) {
                rejected = true;
            }

            assertTrue(rejected);
            assertEquals(Arrays.asList(primary), attempts);
            assertFalse(hasHealth(runtime.status(), primary, "DETAIL"));
        }
    }

    @Test public void healthCellsAreIsolatedByCapability() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        String primary = "https://matrix-" + System.nanoTime() + ".example";
        String backup = "https://matrix-backup-" + System.nanoTime() + ".example";
        try (PreferencesGuard ignored = new PreferencesGuard(context)) {
            PreferencesGuard.useCandidate(context, backup);
            SiteRuntime runtime = SiteRuntime.get(context);
            runtime.bindRules(profile(context, primary));

            runtime.execute(SiteRuntime.Capability.DETAIL, (profile, deadline) -> {
                if (profile.origin.equals(primary)) throw new IllegalStateException("detail down");
                return "ok";
            });

            JSONObject status = runtime.status();
            assertTrue(hasHealth(status, primary, "DETAIL"));
            assertFalse(hasHealth(status, primary, "CATALOG"));
            assertTrue(hasHealth(status, backup, "DETAIL"));
        }
    }

    @Test public void slowPrimaryIsHedgedToBackupAndCancelled() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        String primary = "https://hedge-primary-" + System.nanoTime() + ".example";
        String backup = "https://hedge-backup-" + System.nanoTime() + ".example";
        try (PreferencesGuard ignored = new PreferencesGuard(context)) {
            PreferencesGuard.useCandidate(context, "");
            SiteRuntime runtime = SiteRuntime.get(context);
            JSONObject override = new JSONObject().put("origin", primary)
                    .put("defaultOrigins", new JSONArray().put(primary).put(backup));
            runtime.bindRules(new SiteProfile(context, override));

            List<String> attempts = new ArrayList<>();
            CountDownLatch primaryStarted = new CountDownLatch(1);
            long started = android.os.SystemClock.elapsedRealtime();
            String result = runtime.execute(SiteRuntime.Capability.CATALOG,
                    (profile, deadline) -> {
                        attempts.add(profile.origin);
                        if (profile.origin.equals(primary)) {
                            primaryStarted.countDown();
                            Thread.sleep(3_000L);
                            return "slow";
                        }
                        return "fast";
                    });
            long elapsed = android.os.SystemClock.elapsedRealtime() - started;

            assertEquals("fast", result);
            assertTrue(primaryStarted.await(1, TimeUnit.SECONDS));
            assertTrue("hedge took too long: " + elapsed, elapsed < 2_000L);
            assertEquals(SiteRuntime.canonical(backup), runtime.activeOrigin());
        }
    }

    @Test public void qualityScorePrefersStableSiteAndPenalizesFailures() {
        long stable = SiteDiscovery.qualityScore(new long[]{420, 450, 440}, 0);
        long jittery = SiteDiscovery.qualityScore(new long[]{350, 900, 380}, 0);
        long flaky = SiteDiscovery.qualityScore(new long[]{250, 260, 270}, 1);
        assertTrue(stable < jittery);
        assertTrue(stable < flaky);
    }

    @Test public void builtInOriginsPreferCronetAndOtherHostsDoNot() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        String primary = "https://cronet-a-" + System.nanoTime() + ".example";
        String backup = "https://cronet-b-" + System.nanoTime() + ".example";
        SiteProfile profile = new SiteProfile(context, new JSONObject().put("origin", primary)
                .put("defaultOrigins", new JSONArray().put(primary).put(backup)));

        assertTrue(SiteRepository.prefersCronetFirst(profile, new java.net.URL(primary)));
        assertTrue(SiteRepository.prefersCronetFirst(profile, new java.net.URL(backup)));
        assertTrue(SiteRepository.prefersCronetFirst(profile,
                new java.net.URL("https://example.cloudfront.net/")));
        assertFalse(SiteRepository.prefersCronetFirst(profile,
                new java.net.URL("https://ordinary.example/")));
    }

    private static SiteProfile profile(Context context, String origin) throws Exception {
        return new SiteProfile(context, new JSONObject().put("origin", origin)
                .put("defaultOrigins", new JSONArray()));
    }

    private static boolean hasHealth(JSONObject status, String origin, String capability) throws Exception {
        JSONArray rows = status.optJSONArray("health");
        for (int i = 0; rows != null && i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row != null && origin.equals(row.optString("origin"))
                    && capability.equals(row.optString("capability"))) return true;
        }
        return false;
    }

    private static final class PreferencesGuard implements AutoCloseable {
        final Context context;
        final String autoOrigin;
        final String customOrigin;

        PreferencesGuard(Context context) {
            this.context = context;
            autoOrigin = context.getSharedPreferences("site_discovery", Context.MODE_PRIVATE)
                    .getString("autoOrigin", null);
            customOrigin = context.getSharedPreferences("hot-updates", Context.MODE_PRIVATE)
                    .getString("customOrigin", null);
        }

        static void useCandidate(Context context, String backup) {
            context.getSharedPreferences("site_discovery", Context.MODE_PRIVATE)
                    .edit().putString("autoOrigin", backup).commit();
            context.getSharedPreferences("hot-updates", Context.MODE_PRIVATE)
                    .edit().putString("customOrigin", "").commit();
        }

        @Override public void close() {
            restore("site_discovery", "autoOrigin", autoOrigin);
            restore("hot-updates", "customOrigin", customOrigin);
        }

        private void restore(String file, String key, String value) {
            android.content.SharedPreferences.Editor editor =
                    context.getSharedPreferences(file, Context.MODE_PRIVATE).edit();
            if (value == null) editor.remove(key); else editor.putString(key, value);
            editor.commit();
        }
    }
}
