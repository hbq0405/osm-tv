package xyz.etkn.tv;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.drawable.Animatable;
import android.graphics.drawable.AnimatedImageDrawable;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.view.View;
import android.widget.ImageView;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.*;

public class AnimatedWebPTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    @After public void restoreHandler() {
        Images.animatedHandler = Images.DEFAULT_ANIMATED_HANDLER;
    }

    @Test public void detectsAnimatedWebPByVp8xFlagAndAnimChunk() throws Exception {
        byte[] vp8xAnimated = webp(
                chunk("VP8X", vp8xPayload((byte) 0x02, 960, 540)),
                chunk("ANIM", new byte[]{0, 0, 0, 0, 0, 0}),
                chunk("ANMF", new byte[16]));
        assertTrue(Images.isAnimatedWebP(vp8xAnimated));
        assertTrue(Images.isAnimatedWebP(writeTemp("anim-vp8x.webp", vp8xAnimated)));

        byte[] vp8xAlphaAnimated = webp(chunk("VP8X", vp8xPayload((byte) (0x10 | 0x02), 960, 540)));
        assertTrue(Images.isAnimatedWebP(vp8xAlphaAnimated));
        assertTrue(Images.isAnimatedWebP(writeTemp("anim-vp8x-alpha.webp", vp8xAlphaAnimated)));

        // Non-strict encoder: VP8X without animation bit, odd-sized ICCP chunk, followed by ANIM chunk.
        byte[] animAfterOddIccp = webp(
                chunk("VP8X", vp8xPayload((byte) 0x20, 960, 540)),
                chunk("ICCP", new byte[]{1, 2, 3, 4, 5}),
                chunk("ANIM", new byte[]{0, 0, 0, 0, 0, 0}));
        assertTrue(Images.isAnimatedWebP(animAfterOddIccp));
        assertTrue(Images.isAnimatedWebP(writeTemp("anim-iccp.webp", animAfterOddIccp)));
    }

    @Test public void rejectsStaticWebPPngJpegGifAndMissingFiles() throws Exception {
        byte[] staticVp8 = webp(chunk("VP8 ", new byte[24]));
        byte[] staticVp8l = webp(chunk("VP8L", new byte[24]));
        byte[] staticVp8x = webp(
                chunk("VP8X", vp8xPayload((byte) 0x10, 960, 540)),
                chunk("ALPH", new byte[8]),
                chunk("VP8 ", new byte[16]));
        byte[] png = new byte[]{(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 0x0D, 'I', 'H', 'D', 'R', 0, 0, 0, 1, 0, 0, 0, 1};
        byte[] jpeg = new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 0, 0x10, 'J', 'F', 'I', 'F', 0, 1, 1, 0, 0, 1, 0, 1, 0, 0};
        byte[] gif = "GIF89a\u0001\u0000\u0001\u0000\u0080\u0000\u0000\u0000\u0000\u0000\u00FF\u00FF\u00FF!".getBytes(StandardCharsets.ISO_8859_1);

        assertFalse(Images.isAnimatedWebP(staticVp8));
        assertFalse(Images.isAnimatedWebP(writeTemp("static-vp8.webp", staticVp8)));
        assertFalse(Images.isAnimatedWebP(staticVp8l));
        assertFalse(Images.isAnimatedWebP(writeTemp("static-vp8l.webp", staticVp8l)));
        assertFalse(Images.isAnimatedWebP(staticVp8x));
        assertFalse(Images.isAnimatedWebP(writeTemp("static-vp8x.webp", staticVp8x)));
        assertFalse(Images.isAnimatedWebP(png));
        assertFalse(Images.isAnimatedWebP(writeTemp("sample.png", png)));
        assertFalse(Images.isAnimatedWebP(jpeg));
        assertFalse(Images.isAnimatedWebP(writeTemp("sample.jpg", jpeg)));
        assertFalse(Images.isAnimatedWebP(gif));
        assertFalse(Images.isAnimatedWebP((byte[]) null));
        assertFalse(Images.isAnimatedWebP(new byte[0]));
        assertFalse(Images.isAnimatedWebP((File) null));
        assertFalse(Images.isAnimatedWebP(new File(temp.getRoot(), "missing.webp")));
        assertFalse(Images.isAnimatedWebP(temp.getRoot()));
    }

    @Test public void rejectsTruncatedAndCorruptedWebPPacketsSafely() throws Exception {
        byte[] validAnim = webp(
                chunk("VP8X", vp8xPayload((byte) 0x02, 960, 540)),
                chunk("ANIM", new byte[]{0, 0, 0, 0, 0, 0}),
                chunk("ANMF", new byte[32]));

        // Truncated before RIFF/WEBP header completes
        byte[] shortHeader = Arrays.copyOf(validAnim, 10);
        assertFalse(Images.isAnimatedWebP(shortHeader));
        assertFalse(Images.isAnimatedWebP(writeTemp("trunc-header.webp", shortHeader)));

        // Truncated inside VP8X chunk payload
        byte[] truncVp8x = Arrays.copyOf(validAnim, 22);
        assertFalse(Images.isAnimatedWebP(truncVp8x));
        assertFalse(Images.isAnimatedWebP(writeTemp("trunc-vp8x.webp", truncVp8x)));

        // Truncated mid-file (RIFF declared length > actual length)
        byte[] truncMid = Arrays.copyOf(validAnim, validAnim.length - 10);
        assertFalse(Images.isAnimatedWebP(truncMid));
        assertFalse(Images.isAnimatedWebP(writeTemp("trunc-mid.webp", truncMid)));

        // Malformed VP8X with declared chunkSize = 0xFFFFFFFF (uint32 overflow guard)
        byte[] overflowChunk = new byte[32];
        System.arraycopy("RIFF".getBytes(StandardCharsets.US_ASCII), 0, overflowChunk, 0, 4);
        writeUint32LE(overflowChunk, 4, 24);
        System.arraycopy("WEBP".getBytes(StandardCharsets.US_ASCII), 0, overflowChunk, 8, 4);
        System.arraycopy("VP8X".getBytes(StandardCharsets.US_ASCII), 0, overflowChunk, 12, 4);
        writeUint32LE(overflowChunk, 16, 0xFFFFFFFFL);
        overflowChunk[20] = 0x02;
        assertFalse(Images.isAnimatedWebP(overflowChunk));
        assertFalse(Images.isAnimatedWebP(writeTemp("overflow.webp", overflowChunk)));

        // Truncated ANIM chunk claiming 6 bytes when only 3 remain
        byte[] truncAnim = new byte[23];
        System.arraycopy("RIFF".getBytes(StandardCharsets.US_ASCII), 0, truncAnim, 0, 4);
        writeUint32LE(truncAnim, 4, 15);
        System.arraycopy("WEBP".getBytes(StandardCharsets.US_ASCII), 0, truncAnim, 8, 4);
        System.arraycopy("ANIM".getBytes(StandardCharsets.US_ASCII), 0, truncAnim, 12, 4);
        writeUint32LE(truncAnim, 16, 6);
        assertFalse(Images.isAnimatedWebP(truncAnim));
    }

    @Test public void enforcesSdkGateStaticCacheKeyIsolationAndTargetBounds() {
        assertFalse(Images.shouldDecodeAnimated(true, Build.VERSION_CODES.O_MR1));
        assertTrue(Images.shouldDecodeAnimated(true, Build.VERSION_CODES.P));
        assertTrue(Images.shouldDecodeAnimated(true, 35));
        assertFalse(Images.shouldDecodeAnimated(false, 35));

        assertEquals("u1/cover", Images.staticCacheKey("u1/cover", false));
        assertEquals("u1/cover#static", Images.staticCacheKey("u1/cover", true));

        assertArrayEquals(new int[]{640, 360}, Images.animatedTargetSize(960, 540, 0, 0));
        assertArrayEquals(new int[]{384, 216}, Images.animatedTargetSize(960, 540, 384, 216));
        assertArrayEquals(new int[]{640, 360}, Images.animatedTargetSize(960, 540, 800, 450));
        assertArrayEquals(new int[]{300, 168}, Images.animatedTargetSize(300, 168, 384, 216));
        assertArrayEquals(new int[]{427, 640}, Images.animatedTargetSize(600, 900, 0, 0));
        assertNull(Images.animatedTargetSize(0, 540, 320, 180));
        assertNull(Images.animatedTargetSize(960, -1, 320, 180));
    }

    @Test public void bitmapOfSafelyHandlesBitmapDrawableNullAndAnimatedImageDrawable() {
        assertNull(Images.bitmapOf(null));

        Bitmap expected = mock(Bitmap.class);
        BitmapDrawable bitmapDrawable = mock(BitmapDrawable.class);
        when(bitmapDrawable.getBitmap()).thenReturn(expected);
        assertSame(expected, Images.bitmapOf(bitmapDrawable));

        // AnimatedImageDrawable must never trigger ClassCastException.
        AnimatedImageDrawable animated = mock(AnimatedImageDrawable.class);
        when(animated.getIntrinsicWidth()).thenReturn(-1);
        when(animated.getIntrinsicHeight()).thenReturn(-1);
        assertNull(Images.bitmapOf(animated));
    }

    @Test public void lifecycleStopsAnimationsOnReplaceDetachPauseAndDestroy() {
        Images.animatedHandler = new Images.AnimatedHandler() {
            @Override public boolean isAnimated(Drawable drawable) { return drawable instanceof Animatable; }
            @Override public void start(Drawable drawable) { if (drawable instanceof Animatable) ((Animatable) drawable).start(); }
            @Override public void stop(Drawable drawable) { if (drawable instanceof Animatable) ((Animatable) drawable).stop(); }
        };

        Activity activity = mock(Activity.class);
        MockImageViewHolder holder = new MockImageViewHolder(activity, true);

        Drawable anim1 = mock(Drawable.class, withSettings().extraInterfaces(Animatable.class));
        Drawable anim2 = mock(Drawable.class, withSettings().extraInterfaces(Animatable.class));
        Bitmap staticBitmap = mock(Bitmap.class);

        // 1. Apply first animated drawable on attached resumed Activity -> starts
        Images.applyDrawable(holder.view, anim1);
        verify((Animatable) anim1, times(1)).start();
        assertNotNull(holder.attachListener);

        // 2. Replace with second animated drawable -> stops first, starts second
        Images.applyDrawable(holder.view, anim2);
        verify((Animatable) anim1, atLeastOnce()).stop();
        verify((Animatable) anim2, times(1)).start();

        // 3. Detach from window -> stops second; re-attach -> restarts second
        holder.attached = false;
        holder.attachListener.onViewDetachedFromWindow(holder.view);
        verify((Animatable) anim2, times(2)).stop(); // controller.current + view.getDrawable()

        holder.attached = true;
        holder.attachListener.onViewAttachedToWindow(holder.view);
        verify((Animatable) anim2, times(2)).start();

        // 4. Activity pause -> stops; Activity resume -> restarts
        Images.pauseAnimations(activity);
        verify((Animatable) anim2, atLeast(3)).stop();

        Images.resumeAnimations(activity);
        verify((Animatable) anim2, times(3)).start();

        // 5. Replacing with static Bitmap stops animated drawable cleanly
        Images.applyBitmap(holder.view, staticBitmap);
        verify((Animatable) anim2, atLeast(4)).stop();
        verify(holder.view).setImageBitmap(staticBitmap);

        // 6. Applying animated drawable while Activity is already paused must not start until resumed
        Drawable anim3 = mock(Drawable.class, withSettings().extraInterfaces(Animatable.class));
        Images.pauseAnimations(activity);
        Images.applyDrawable(holder.view, anim3);
        verify((Animatable) anim3, never()).start();

        Images.resumeAnimations(activity);
        verify((Animatable) anim3, times(1)).start();

        // 7. External setImageDrawable replacement is detected on pause and old animation is stopped
        Drawable externalStatic = mock(Drawable.class);
        holder.currentDrawable = externalStatic;
        Images.pauseAnimations(activity);
        verify((Animatable) anim3, atLeastOnce()).stop();

        // 8. Activity destroy stops and clears tracked animations
        Drawable anim4 = mock(Drawable.class, withSettings().extraInterfaces(Animatable.class));
        Images.resumeAnimations(activity);
        Images.applyDrawable(holder.view, anim4);
        verify((Animatable) anim4, times(1)).start();
        Images.stopAnimations(activity);
        verify((Animatable) anim4, atLeastOnce()).stop();
        Images.resumeAnimations(activity);
        verify((Animatable) anim4, times(1)).start();
    }

    private static final class MockImageViewHolder {
        final ImageView view;
        final Map<Integer, Object> tags = new HashMap<>();
        Drawable currentDrawable;
        boolean attached;
        View.OnAttachStateChangeListener attachListener;

        MockImageViewHolder(Activity activity, boolean initiallyAttached) {
            this.attached = initiallyAttached;
            this.view = mock(ImageView.class);
            when(view.getContext()).thenReturn(activity);
            when(view.isAttachedToWindow()).thenAnswer(inv -> attached);
            when(view.getDrawable()).thenAnswer(inv -> currentDrawable);
            doAnswer(inv -> { currentDrawable = inv.getArgument(0); return null; }).when(view).setImageDrawable(any());
            doAnswer(inv -> { currentDrawable = null; return null; }).when(view).setImageBitmap(any());
            doAnswer(inv -> { tags.put(inv.getArgument(0), inv.getArgument(1)); return null; }).when(view).setTag(anyInt(), any());
            when(view.getTag(anyInt())).thenAnswer(inv -> tags.get(inv.getArgument(0)));
            doAnswer(inv -> { attachListener = inv.getArgument(0); return null; }).when(view).addOnAttachStateChangeListener(any());
        }
    }

    private File writeTemp(String name, byte[] data) throws Exception {
        File file = temp.newFile(name);
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(data);
        }
        return file;
    }

    private static byte[] webp(byte[]... chunks) throws Exception {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write("WEBP".getBytes(StandardCharsets.US_ASCII));
        for (byte[] chunk : chunks) {
            body.write(chunk);
        }
        byte[] content = body.toByteArray();
        ByteArrayOutputStream riff = new ByteArrayOutputStream();
        riff.write("RIFF".getBytes(StandardCharsets.US_ASCII));
        byte[] size = new byte[4];
        writeUint32LE(size, 0, content.length);
        riff.write(size);
        riff.write(content);
        return riff.toByteArray();
    }

    private static byte[] chunk(String fourCC, byte[] payload) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(fourCC.getBytes(StandardCharsets.US_ASCII));
        byte[] size = new byte[4];
        writeUint32LE(size, 0, payload.length);
        out.write(size);
        out.write(payload);
        if ((payload.length & 1) != 0) {
            out.write(0);
        }
        return out.toByteArray();
    }

    private static byte[] vp8xPayload(byte flags, int width, int height) {
        byte[] payload = new byte[10];
        payload[0] = flags;
        int w = width - 1;
        int h = height - 1;
        payload[4] = (byte) (w & 0xFF);
        payload[5] = (byte) ((w >> 8) & 0xFF);
        payload[6] = (byte) ((w >> 16) & 0xFF);
        payload[7] = (byte) (h & 0xFF);
        payload[8] = (byte) ((h >> 8) & 0xFF);
        payload[9] = (byte) ((h >> 16) & 0xFF);
        return payload;
    }

    private static void writeUint32LE(byte[] target, int offset, long value) {
        target[offset] = (byte) (value & 0xFFL);
        target[offset + 1] = (byte) ((value >> 8) & 0xFFL);
        target[offset + 2] = (byte) ((value >> 16) & 0xFFL);
        target[offset + 3] = (byte) ((value >> 24) & 0xFFL);
    }
}
