package xyz.etkn.tv;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public class WanAutoTranscodeTest {
    private static JSONObject wanSource() throws Exception {
        return new JSONObject()
                .put("Id", "version-42")
                .put("Container", "mkv")
                .put("Bitrate", 24_000_000)
                .put("PreferAutoTranscode", true)
                .put("AutoTranscodeReason", "network_limit")
                .put("AutoTranscodeBitrate", 4_000_000)
                .put("AutoTranscodeWidth", 1920)
                .put("AutoTranscodeHeight", 1080);
    }

    @Test
    public void triggersWanAutoPlanAndBuildsPayloadWhenAutoSelected() throws Exception {
        JSONObject source = wanSource();
        TranscodeChoice.WanAutoPlan plan = TranscodeChoice.wanAutoPlan(source, TranscodeChoice.AUTO, false, false);
        assertNotNull(plan);
        assertEquals("network_limit", plan.reason);
        assertEquals(4_000_000, plan.bitrate);
        assertEquals(1920, plan.maxWidth);
        assertEquals(1080, plan.maxHeight);

        TranscodeChoice.RequestLimits limits = TranscodeChoice.resolveRequestLimits(TranscodeChoice.AUTO, plan);
        assertEquals(4_000_000, limits.bitrate);
        assertEquals(1920, limits.maxWidth);
        assertEquals(1080, limits.maxHeight);

        JSONArray h264 = new JSONArray().put(new JSONObject().put("Width", 1920).put("Height", 1080).put("FrameRate", 60).put("Bitrate", 20_000_000));
        JSONObject payload = TranscodeChoice.buildTranscodePayload(
                "version-42", "play-1", 120_000_000L, plan.reason, limits, 0,
                h264, new JSONArray(), new JSONArray(), 1, -1);
        assertEquals("version-42", payload.getString("MediaSourceId"));
        assertEquals("play-1", payload.getString("PlaySessionId"));
        assertEquals(120_000_000L, payload.getLong("PositionTicks"));
        assertEquals("network_limit", payload.getString("Reason"));
        assertEquals(4_000_000, payload.getInt("Bitrate"));
        assertEquals(1920, payload.getInt("MaxWidth"));
        assertEquals(1080, payload.getInt("MaxHeight"));
        assertEquals(0, payload.getInt("NetworkBitrate"));
        assertEquals(1, payload.getInt("AudioStreamIndex"));
        assertEquals(-1, payload.getInt("SubtitleIndex"));
        assertEquals(1, payload.getJSONArray("H264").length());
    }

    @Test
    public void defaultsReasonAndDimensionsWhenServerOmitsOptionalHintFields() throws Exception {
        JSONObject source = new JSONObject()
                .put("Container", "mp4")
                .put("PreferAutoTranscode", true)
                .put("AutoTranscodeBitrate", 2_000_000);
        TranscodeChoice.WanAutoPlan plan = TranscodeChoice.wanAutoPlan(source, TranscodeChoice.AUTO, false, false);
        assertNotNull(plan);
        assertEquals("network_limit", plan.reason);
        assertEquals(2_000_000, plan.bitrate);
        assertEquals(1280, plan.maxWidth);
        assertEquals(720, plan.maxHeight);

        source.put("AutoTranscodeReason", "unknown_reason");
        TranscodeChoice.WanAutoPlan sanitized = TranscodeChoice.wanAutoPlan(source, TranscodeChoice.AUTO, false, false);
        assertNotNull(sanitized);
        assertEquals("network_limit", sanitized.reason);
    }

    @Test
    public void noBehaviorChangeWhenHintFalseMissingIsoTranscodingOrDisabled() throws Exception {
        assertNull(TranscodeChoice.wanAutoPlan(null, TranscodeChoice.AUTO, false, false));

        JSONObject missing = new JSONObject().put("Container", "mkv").put("Bitrate", 20_000_000);
        assertNull(TranscodeChoice.wanAutoPlan(missing, TranscodeChoice.AUTO, false, false));

        JSONObject disabledHint = wanSource().put("PreferAutoTranscode", false);
        assertNull(TranscodeChoice.wanAutoPlan(disabledHint, TranscodeChoice.AUTO, false, false));

        JSONObject isoLower = wanSource().put("Container", "iso");
        assertNull(TranscodeChoice.wanAutoPlan(isoLower, TranscodeChoice.AUTO, false, false));

        JSONObject isoUpper = wanSource().put("Container", "ISO");
        assertNull(TranscodeChoice.wanAutoPlan(isoUpper, TranscodeChoice.AUTO, false, false));

        JSONObject alreadyTranscoding = wanSource().put("IsTranscoding", true);
        assertNull(TranscodeChoice.wanAutoPlan(alreadyTranscoding, TranscodeChoice.AUTO, false, false));

        assertNull(TranscodeChoice.wanAutoPlan(wanSource(), TranscodeChoice.AUTO, false, true));
    }

    @Test
    public void manualOriginalOverridePreventsAutoTranscodeAndNeverLoopsOrSendsNegativeBitrate() throws Exception {
        JSONObject source = wanSource();
        int quality = TranscodeChoice.effectiveQualitySelection(TranscodeChoice.AUTO, true);
        assertEquals(TranscodeChoice.ORIGINAL, quality);
        assertEquals("原画", TranscodeChoice.label(quality));
        assertFalse(TranscodeChoice.required(source, quality));
        assertNull(TranscodeChoice.wanAutoPlan(source, quality, true, false));
        assertNull(TranscodeChoice.wanAutoPlan(source, TranscodeChoice.AUTO, true, false));
        assertNull(TranscodeChoice.wanAutoPlan(source, TranscodeChoice.ORIGINAL, false, false));

        // Even if error recovery triggers requestAssistance while in manual Original mode,
        // Bitrate/MaxWidth/MaxHeight must normalize to 0 (never -1).
        TranscodeChoice.RequestLimits fallbackLimits = TranscodeChoice.resolveRequestLimits(TranscodeChoice.ORIGINAL, null);
        assertEquals(0, fallbackLimits.bitrate);
        assertEquals(0, fallbackLimits.maxWidth);
        assertEquals(0, fallbackLimits.maxHeight);

        // Next episode / new movie resets manualOriginalOverride to false while saved preference stays AUTO.
        int nextEpisodeQuality = TranscodeChoice.effectiveQualitySelection(TranscodeChoice.AUTO, false);
        assertEquals(TranscodeChoice.AUTO, nextEpisodeQuality);
        assertNotNull(TranscodeChoice.wanAutoPlan(source, nextEpisodeQuality, false, false));
    }

    @Test
    public void userManualBitrateTierTakesPriorityAndStricterCapWinsWhenCombined() throws Exception {
        JSONObject source = wanSource();

        // User explicitly picked a lower bitrate tier (720p · 2Mbps < server 1080p · 4Mbps):
        // WAN auto plan is not triggered; user_bitrate uses the lower user cap.
        int lowerUserLimit = 2_000_000;
        assertNull(TranscodeChoice.wanAutoPlan(source, lowerUserLimit, false, false));
        assertTrue(TranscodeChoice.required(source, lowerUserLimit));
        TranscodeChoice.RequestLimits userLimits = TranscodeChoice.resolveRequestLimits(lowerUserLimit, null);
        assertEquals(2_000_000, userLimits.bitrate);
        assertEquals(1280, userLimits.maxWidth);
        assertEquals(720, userLimits.maxHeight);

        // User explicitly picked a higher bitrate tier (1080p · 20Mbps > server 1080p · 4Mbps):
        // User manual choice still takes priority and is not overwritten by PreferAutoTranscode.
        int higherUserLimit = 20_000_000;
        assertNull(TranscodeChoice.wanAutoPlan(source, higherUserLimit, false, false));
        TranscodeChoice.RequestLimits higherLimits = TranscodeChoice.resolveRequestLimits(higherUserLimit, null);
        assertEquals(20_000_000, higherLimits.bitrate);
        assertEquals(1920, higherLimits.maxWidth);
        assertEquals(1080, higherLimits.maxHeight);

        // When combining both a user cap and a WAN plan explicitly, the stricter cap wins
        // while preserving valid resolution pairs.
        TranscodeChoice.WanAutoPlan plan = TranscodeChoice.wanAutoPlan(source, TranscodeChoice.AUTO, false, false);
        assertNotNull(plan);
        TranscodeChoice.RequestLimits stricterUser = TranscodeChoice.resolveRequestLimits(lowerUserLimit, plan);
        assertEquals(2_000_000, stricterUser.bitrate);
        assertEquals(1280, stricterUser.maxWidth);
        assertEquals(720, stricterUser.maxHeight);

        TranscodeChoice.RequestLimits stricterServer = TranscodeChoice.resolveRequestLimits(higherUserLimit, plan);
        assertEquals(4_000_000, stricterServer.bitrate);
        assertEquals(1920, stricterServer.maxWidth);
        assertEquals(1080, stricterServer.maxHeight);
    }
}
