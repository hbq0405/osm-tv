package xyz.etkn.tv;

import android.content.Context;
import android.content.SharedPreferences;
import androidx.media3.common.C;
import androidx.media3.common.ColorInfo;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.exoplayer.RendererCapabilities;
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo;
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

@androidx.annotation.OptIn(markerClass = androidx.media3.common.util.UnstableApi.class)
public class DolbyVisionPolicyTest {

    private static MediaCodecInfo codec(String name, String mime, boolean hardware) {
        return MediaCodecInfo.newInstance(
                name, mime, mime, null, hardware, !hardware, hardware, false, false);
    }

    private static Format dvFormat(String codecs) {
        return new Format.Builder()
                .setSampleMimeType(MimeTypes.VIDEO_DOLBY_VISION)
                .setCodecs(codecs)
                .setWidth(3840)
                .setHeight(2160)
                .build();
    }

    private static Format dvFormatWithHdr10(String codecs) {
        ColorInfo hdr10 = new ColorInfo.Builder()
                .setColorSpace(C.COLOR_SPACE_BT2020)
                .setColorTransfer(C.COLOR_TRANSFER_ST2084)
                .build();
        return dvFormat(codecs).buildUpon().setColorInfo(hdr10).build();
    }

    private static JSONObject sourceWithVideo(JSONObject video) throws Exception {
        return new JSONObject().put("MediaStreams", new JSONArray().put(video.put("Type", "Video")));
    }

    @Test
    public void defaultModeRanksNativeDvHardwareBeforeHevcFallbackForP8AndP7() {
        MediaCodecInfo dvHw = codec("c2.amlogic.dolby.vision.decoder", MimeTypes.VIDEO_DOLBY_VISION, true);
        MediaCodecInfo hevcHw = codec("c2.amlogic.hevc.decoder", MimeTypes.VIDEO_H265, true);

        // Even if Media3 soft-match or sorting returned HEVC before DV, native DV stays first.
        for (String codecs : new String[]{"dvhe.08.06", "dvh1.08.06", "dvhe.07.06", "dvh1.07.06"}) {
            Format format = dvFormat(codecs);
            assertTrue("Expected dual-layer DV for " + codecs, TvVideoRenderer.isDualLayerDolbyVision(format));

            List<MediaCodecInfo> ordered = TvVideoRenderer.orderDecoders(
                    format, Arrays.asList(hevcHw, dvHw), Collections.singletonList(hevcHw), false);
            assertEquals(2, ordered.size());
            assertEquals("DV decoder must be first for " + codecs, dvHw.name, ordered.get(0).name);
            assertEquals(MimeTypes.VIDEO_DOLBY_VISION, ordered.get(0).mimeType);
            assertEquals("HEVC decoder must be fallback for " + codecs, hevcHw.name, ordered.get(1).name);
            assertEquals(MimeTypes.VIDEO_H265, ordered.get(1).mimeType);
        }
    }

    @Test
    public void deviceWithoutDvHardwareFallsBackSeamlesslyToHevcHdr10() throws Exception {
        MediaCodecInfo hevcHw = codec("OMX.amlogic.hevc.decoder.awesome", MimeTypes.VIDEO_H265, true);
        MediaCodecInfo hevcSw = codec("c2.android.hevc.decoder", MimeTypes.VIDEO_H265, false);
        MediaCodecSelector nonDvDevice = (mime, secure, tunneling) ->
                MimeTypes.VIDEO_H265.equals(mime) ? Arrays.asList(hevcHw, hevcSw) : Collections.emptyList();

        assertFalse(TvVideoRenderer.hasHardwareDolbyVisionDecoder(nonDvDevice));
        assertTrue(TvVideoRenderer.shouldForceHdr10BaseLayer(false, false, false, false));

        // Hardware-only selector strips software HEVC decoders so 60Mbps never falls to SW HEVC.
        MediaCodecSelector hwOnly = TvRenderersFactory.hardwareOnlySelector(nonDvDevice);
        List<MediaCodecInfo> hwHevc = hwOnly.getDecoderInfos(MimeTypes.VIDEO_H265, false, false);
        assertEquals(1, hwHevc.size());
        assertEquals(hevcHw.name, hwHevc.get(0).name);

        // Even if orderDecoders is called with forceHdr10BaseLayer=false and empty DV list, HEVC is used.
        for (Format format : new Format[]{dvFormat("dvhe.07.06"), dvFormat("dvhe.08.06")}) {
            List<MediaCodecInfo> ordered = TvVideoRenderer.orderDecoders(
                    format, Collections.emptyList(), hwHevc, false);
            assertEquals(1, ordered.size());
            assertEquals(hevcHw.name, ordered.get(0).name);
        }
    }

    @Test
    public void softwareOnlyDvDecoderDoesNotCountAsHardwareDvCapability() {
        MediaCodecInfo dvSw = codec("c2.android.dolby.vision.sw", MimeTypes.VIDEO_DOLBY_VISION, false);
        MediaCodecSelector swOnlySelector = (mime, secure, tunneling) ->
                MimeTypes.VIDEO_DOLBY_VISION.equals(mime) ? Collections.singletonList(dvSw) : Collections.emptyList();
        assertFalse(TvVideoRenderer.hasHardwareDolbyVisionDecoder(swOnlySelector));

        MediaCodecInfo dvHw = codec("c2.mtk.dv.decoder", MimeTypes.VIDEO_DOLBY_VISION, true);
        MediaCodecSelector hwSelector = (mime, secure, tunneling) ->
                MimeTypes.VIDEO_DOLBY_VISION.equals(mime) ? Arrays.asList(dvSw, dvHw) : Collections.emptyList();
        assertTrue(TvVideoRenderer.hasHardwareDolbyVisionDecoder(hwSelector));
    }

    @Test
    public void profileFiveSingleLayerNeverFallsBackToHevcInEitherMode() {
        MediaCodecInfo dvHw = codec("c2.vendor.dv.decoder", MimeTypes.VIDEO_DOLBY_VISION, true);
        MediaCodecInfo hevcHw = codec("c2.vendor.hevc.decoder", MimeTypes.VIDEO_H265, true);

        for (String codecs : new String[]{"dvhe.05.06", "dvh1.05.06"}) {
            Format p5 = dvFormat(codecs);
            assertFalse(TvVideoRenderer.isDualLayerDolbyVision(p5));
            assertSame(p5, TvExtractorsFactory.baseLayer(p5, false));
            assertSame(p5, TvExtractorsFactory.baseLayer(p5, true));

            List<MediaCodecInfo> defaultOrder = TvVideoRenderer.orderDecoders(
                    p5, Collections.singletonList(dvHw), Collections.singletonList(hevcHw), false);
            List<MediaCodecInfo> compatOrder = TvVideoRenderer.orderDecoders(
                    p5, Collections.singletonList(dvHw), Collections.singletonList(hevcHw), true);
            assertEquals(1, defaultOrder.size());
            assertEquals(dvHw.name, defaultOrder.get(0).name);
            assertEquals(1, compatOrder.size());
            assertEquals(dvHw.name, compatOrder.get(0).name);
        }
    }

    @Test
    public void compatSwitchRestoresHevcPriorityAndExtractorP7Rewrite() {
        MediaCodecInfo dvHw = codec("c2.vendor.dv.decoder", MimeTypes.VIDEO_DOLBY_VISION, true);
        MediaCodecInfo hevcHw = codec("c2.vendor.hevc.decoder", MimeTypes.VIDEO_H265, true);

        assertFalse(TvVideoRenderer.shouldForceHdr10BaseLayer(false, false, false, true));
        assertTrue(TvVideoRenderer.shouldForceHdr10BaseLayer(true, false, false, true));
        assertTrue(TvVideoRenderer.shouldForceHdr10BaseLayer(false, true, false, true));
        assertTrue(TvVideoRenderer.shouldForceHdr10BaseLayer(false, false, true, true));

        Format p7 = dvFormat("dvhe.07.06");
        Format p8 = dvFormat("dvhe.08.06");

        // Default mode: extractor keeps P7 as Dolby Vision.
        assertSame(p7, TvExtractorsFactory.baseLayer(p7, false));
        assertSame(p8, TvExtractorsFactory.baseLayer(p8, false));

        // Compat mode: extractor rewrites P7 to HEVC base layer; P8 stays DV until renderer picks HEVC first.
        Format rewrittenP7 = TvExtractorsFactory.baseLayer(p7, true);
        assertEquals(MimeTypes.VIDEO_H265, rewrittenP7.sampleMimeType);
        assertEquals(3840, rewrittenP7.width);
        assertEquals(2160, rewrittenP7.height);
        assertSame(p8, TvExtractorsFactory.baseLayer(p8, true));

        // Compat mode renderer puts HEVC before DV for both P7 and P8.
        for (Format format : new Format[]{p7, p8}) {
            List<MediaCodecInfo> ordered = TvVideoRenderer.orderDecoders(
                    format, Arrays.asList(dvHw, hevcHw), Collections.singletonList(hevcHw), true);
            assertEquals(2, ordered.size());
            assertEquals(hevcHw.name, ordered.get(0).name);
            assertEquals(dvHw.name, ordered.get(1).name);
        }
    }

    @Test
    public void multiMimeDecoderWithSameNameKeepsBothDvAndHevcEntries() {
        MediaCodecInfo dvRole = codec("c2.soc.unified.decoder", MimeTypes.VIDEO_DOLBY_VISION, true);
        MediaCodecInfo hevcRole = codec("c2.soc.unified.decoder", MimeTypes.VIDEO_H265, true);
        Format p8 = dvFormat("dvhe.08.06");

        List<MediaCodecInfo> defaultOrder = TvVideoRenderer.orderDecoders(
                p8, Collections.singletonList(dvRole), Collections.singletonList(hevcRole), false);
        assertEquals(2, defaultOrder.size());
        assertEquals(MimeTypes.VIDEO_DOLBY_VISION, defaultOrder.get(0).mimeType);
        assertEquals(MimeTypes.VIDEO_H265, defaultOrder.get(1).mimeType);

        List<MediaCodecInfo> compatOrder = TvVideoRenderer.orderDecoders(
                p8, Collections.singletonList(dvRole), Collections.singletonList(hevcRole), true);
        assertEquals(2, compatOrder.size());
        assertEquals(MimeTypes.VIDEO_H265, compatOrder.get(0).mimeType);
        assertEquals(MimeTypes.VIDEO_DOLBY_VISION, compatOrder.get(1).mimeType);
    }

    @Test
    public void combineFormatSupportElevatesP7SupportWhenHevcBaseLayerIsHandled() {
        int unsupported = RendererCapabilities.create(C.FORMAT_UNSUPPORTED_SUBTYPE);
        int exceeds = RendererCapabilities.create(C.FORMAT_EXCEEDS_CAPABILITIES);
        int handled = RendererCapabilities.create(C.FORMAT_HANDLED);

        assertEquals(handled, TvVideoRenderer.combineFormatSupport(unsupported, handled));
        assertEquals(handled, TvVideoRenderer.combineFormatSupport(exceeds, handled));
        assertEquals(handled, TvVideoRenderer.combineFormatSupport(handled, exceeds));
        assertEquals(exceeds, TvVideoRenderer.combineFormatSupport(exceeds, unsupported));
    }

    @Test
    public void runtimeDvFailureTriggersSingleSessionHdr10FallbackWithoutLooping() throws Exception {
        Format p7 = dvFormatWithHdr10("dvhe.07.06");
        Format p8 = dvFormat("dvhe.08.06");
        Format p5 = dvFormat("dvhe.05.06");
        Format hevc = new Format.Builder().setSampleMimeType(MimeTypes.VIDEO_H265).build();

        // P7 / P8 MediaCodec failure triggers automatic single-session fallback.
        assertTrue(TvVideoRenderer.shouldRetryDolbyVisionAsHdr10(false, false, false, false, p7, p7, null));
        assertTrue(TvVideoRenderer.shouldRetryDolbyVisionAsHdr10(false, false, false, false, p8, p8, null));

        // No-first-frame timeout (errorFormat == null) uses activeFormat.
        assertTrue(TvVideoRenderer.shouldRetryDolbyVisionAsHdr10(false, false, false, false, null, p7, null));
        assertTrue(TvVideoRenderer.shouldRetryDolbyVisionAsHdr10(false, false, false, false, null, p8, null));
        assertFalse(TvVideoRenderer.shouldRetryDolbyVisionAsHdr10(false, false, false, false, null, p5, null));

        // Never loops after retry, never triggers if compat switch already on, in SW mode, or transcoding.
        assertFalse(TvVideoRenderer.shouldRetryDolbyVisionAsHdr10(false, false, true, false, p7, p7, null));
        assertFalse(TvVideoRenderer.shouldRetryDolbyVisionAsHdr10(false, true, false, false, p7, p7, null));
        assertFalse(TvVideoRenderer.shouldRetryDolbyVisionAsHdr10(true, false, false, false, p7, p7, null));
        assertFalse(TvVideoRenderer.shouldRetryDolbyVisionAsHdr10(false, false, false, true, p7, p7, null));

        // Never falls back P5 or non-DV HEVC.
        assertFalse(TvVideoRenderer.shouldRetryDolbyVisionAsHdr10(false, false, false, false, p5, p5, null));
        assertFalse(TvVideoRenderer.shouldRetryDolbyVisionAsHdr10(false, false, false, false, hevc, hevc, null));

        // JSON metadata fallback when renderer/player formats are unavailable.
        JSONObject p7Json = sourceWithVideo(new JSONObject().put("DvProfile", 7).put("VideoRange", "DolbyVision HDR10"));
        JSONObject p8Json = sourceWithVideo(new JSONObject().put("VideoRangeType", "DOVIWithHDR10"));
        JSONObject p5Json = sourceWithVideo(new JSONObject().put("DvProfile", 5).put("VideoRange", "DolbyVision"));
        JSONObject plainDvJson = sourceWithVideo(new JSONObject().put("VideoRange", "DolbyVision"));
        JSONObject sdrJson = sourceWithVideo(new JSONObject().put("VideoRange", "SDR"));

        assertTrue(TvVideoRenderer.shouldRetryDolbyVisionAsHdr10(false, false, false, false, null, null, p7Json));
        assertTrue(TvVideoRenderer.shouldRetryDolbyVisionAsHdr10(false, false, false, false, null, null, p8Json));
        assertFalse(TvVideoRenderer.shouldRetryDolbyVisionAsHdr10(false, false, false, false, null, null, p5Json));
        assertFalse(TvVideoRenderer.shouldRetryDolbyVisionAsHdr10(false, false, false, false, null, null, plainDvJson));
        assertFalse(TvVideoRenderer.shouldRetryDolbyVisionAsHdr10(false, false, false, false, null, null, sdrJson));
    }

    @Test
    public void dolbyVisionCompatPreferenceDefaultsToFalseAndPersists() {
        Map<String, Boolean> store = new HashMap<>();
        SharedPreferences prefs = mock(SharedPreferences.class);
        SharedPreferences.Editor editor = mock(SharedPreferences.Editor.class);
        Context context = mock(Context.class);

        when(context.getSharedPreferences("tv_preferences", Context.MODE_PRIVATE)).thenReturn(prefs);
        when(prefs.edit()).thenReturn(editor);
        when(prefs.getBoolean(anyString(), anyBoolean())).thenAnswer(inv -> {
            String key = inv.getArgument(0);
            boolean def = inv.getArgument(1);
            return store.containsKey(key) ? store.get(key) : def;
        });
        when(editor.putBoolean(anyString(), anyBoolean())).thenAnswer(inv -> {
            store.put(inv.getArgument(0), inv.getArgument(1));
            return editor;
        });

        assertFalse("Default must prioritize native Dolby Vision", TvPreferences.dolbyVisionHdr10Fallback(context));
        TvPreferences.setDolbyVisionHdr10Fallback(context, true);
        assertTrue(TvPreferences.dolbyVisionHdr10Fallback(context));
        verify(editor, times(1)).apply();

        TvPreferences.setDolbyVisionHdr10Fallback(context, false);
        assertFalse(TvPreferences.dolbyVisionHdr10Fallback(context));
    }
}
