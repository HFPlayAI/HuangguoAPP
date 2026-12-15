package com.huangguo.mobile;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;

import android.content.Context;
import androidx.test.platform.app.InstrumentationRegistry;
import org.json.JSONObject;
import org.junit.Test;

public class SiteProfileCoverCacheTest {
    @Test public void coverCacheIdentitySurvivesOriginRotationButTracksDecryptionRules() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        SiteProfile first = new SiteProfile(context, new JSONObject().put("origin", "https://one.example.com"));
        SiteProfile rotated = new SiteProfile(context, new JSONObject().put("origin", "https://two.example.com"));
        assertNotEquals(first.fingerprint, rotated.fingerprint);
        assertEquals(first.coverFingerprint, rotated.coverFingerprint);

        SiteProfile differentKey = new SiteProfile(context, new JSONObject()
                .put("origin", "https://three.example.com")
                .put("cover", new JSONObject().put("key", "1234567890123456")));
        assertNotEquals(first.coverFingerprint, differentKey.coverFingerprint);
    }
}
