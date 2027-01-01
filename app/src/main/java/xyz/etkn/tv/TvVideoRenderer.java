package xyz.etkn.tv;

import android.content.Context;
import android.media.MediaFormat;
import android.os.Handler;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.exoplayer.RendererCapabilities;
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo;
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector;
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil;
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer;
import androidx.media3.exoplayer.video.VideoRendererEventListener;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Prefer native Dolby Vision hardware decoding with HEVC HDR10 fallback for P7/P8, or force HDR10 in compat mode. */
@androidx.annotation.OptIn(markerClass=androidx.media3.common.util.UnstableApi.class)
final class TvVideoRenderer extends MediaCodecVideoRenderer {
    private final boolean forceHdr10BaseLayer;
    TvVideoRenderer(Context context,MediaCodecSelector selector,Handler handler,VideoRendererEventListener listener,long joining){
        this(context,selector,handler,listener,joining,false);
    }
    TvVideoRenderer(Context context,MediaCodecSelector selector,Handler handler,VideoRendererEventListener listener,long joining,boolean forceHdr10BaseLayer){
        super(new Builder(context).setMediaCodecSelector(selector).setEnableDecoderFallback(true)
            .setEventHandler(handler).setEventListener(listener).setAllowedJoiningTimeMs(joining));
        this.forceHdr10BaseLayer=forceHdr10BaseLayer;
    }
    static boolean hasHevcBaseLayer(Format format){
        return io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FfmpegLibrary.hasHevcBaseLayer(format);
    }
    static boolean isDualLayerDolbyVision(Format format){
        if(format==null||!MimeTypes.VIDEO_DOLBY_VISION.equals(format.sampleMimeType))return false;
        if(TvExtractorsFactory.isDolbyVisionProfile7(format))return true;
        if(format.codecs!=null){
            String lower=format.codecs.toLowerCase(Locale.ROOT);
            if(lower.matches("dv(?:he|h1)\\.0?[48](?:\\..*)?"))return true;
            if(lower.matches("dv(?:he|h1)\\.0?5(?:\\..*)?"))return false;
        }
        return hasHevcBaseLayer(format);
    }
    static boolean hasHardwareDolbyVisionDecoder(MediaCodecSelector selector){
        try{
            for(MediaCodecInfo codec:selector.getDecoderInfos(MimeTypes.VIDEO_DOLBY_VISION,false,false)){
                if(codec.hardwareAccelerated)return true;
            }
        }catch(MediaCodecUtil.DecoderQueryException ignored){}
        return false;
    }
    static boolean shouldForceHdr10BaseLayer(boolean userFallbackSetting,boolean runtimeFallbackRetry,boolean softwareVideo,boolean hasHardwareDolbyVision){
        return userFallbackSetting||runtimeFallbackRetry||softwareVideo||!hasHardwareDolbyVision;
    }
    static boolean shouldRetryDolbyVisionAsHdr10(boolean softwareVideo,boolean userFallbackSetting,boolean alreadyRetried,boolean transcoding,Format errorFormat,Format activeFormat,JSONObject source){
        if(softwareVideo||userFallbackSetting||alreadyRetried||transcoding)return false;
        if(errorFormat!=null)return isDualLayerDolbyVision(errorFormat);
        if(activeFormat!=null)return isDualLayerDolbyVision(activeFormat);
        return PlaybackSelection.isDualLayerDolbyVisionSource(source);
    }
    static Format toHevcBaseLayerFormat(Format format){
        return format.buildUpon().setSampleMimeType(MimeTypes.VIDEO_H265).setCodecs(null).build();
    }
    static int combineFormatSupport(int nativeSupport,int hevcSupport){
        return RendererCapabilities.getFormatSupport(hevcSupport)>RendererCapabilities.getFormatSupport(nativeSupport)?hevcSupport:nativeSupport;
    }
    static List<MediaCodecInfo> orderDecoders(Format format,List<MediaCodecInfo> nativeDecoders,List<MediaCodecInfo> hevcDecoders,boolean forceHdr10BaseLayer){
        if(!isDualLayerDolbyVision(format))return nativeDecoders;
        List<MediaCodecInfo> result=new ArrayList<>();
        if(forceHdr10BaseLayer){
            addUnique(result,hevcDecoders);
            addUnique(result,nativeDecoders);
        }else{
            for(MediaCodecInfo decoder:nativeDecoders){
                if(MimeTypes.VIDEO_DOLBY_VISION.equals(decoder.mimeType))addUnique(result,decoder);
            }
            addUnique(result,nativeDecoders);
            addUnique(result,hevcDecoders);
        }
        return result;
    }
    private static void addUnique(List<MediaCodecInfo> target,List<MediaCodecInfo> candidates){
        for(MediaCodecInfo decoder:candidates)addUnique(target,decoder);
    }
    private static void addUnique(List<MediaCodecInfo> target,MediaCodecInfo decoder){
        if(decoder==null)return;
        for(MediaCodecInfo existing:target){
            if(existing.name.equals(decoder.name)&&existing.mimeType.equals(decoder.mimeType))return;
        }
        target.add(decoder);
    }
    @Override protected int supportsFormat(MediaCodecSelector selector,Format format)throws MediaCodecUtil.DecoderQueryException{
        if(!isDualLayerDolbyVision(format))return super.supportsFormat(selector,format);
        if(forceHdr10BaseLayer)return super.supportsFormat(selector,toHevcBaseLayerFormat(format));
        int nativeSupport=super.supportsFormat(selector,format);
        if(RendererCapabilities.getFormatSupport(nativeSupport)==C.FORMAT_HANDLED)return nativeSupport;
        return combineFormatSupport(nativeSupport,super.supportsFormat(selector,toHevcBaseLayerFormat(format)));
    }
    @Override protected List<MediaCodecInfo> getDecoderInfos(MediaCodecSelector selector,Format format,boolean secure)throws MediaCodecUtil.DecoderQueryException{
        List<MediaCodecInfo> original=super.getDecoderInfos(selector,format,secure);
        if(!isDualLayerDolbyVision(format))return original;
        List<MediaCodecInfo> hevc=selector.getDecoderInfos(MimeTypes.VIDEO_H265,secure,false);
        return orderDecoders(format,original,hevc,forceHdr10BaseLayer);
    }
    @Override protected MediaFormat getMediaFormat(Format format,String mime,CodecMaxValues maximum,float rate,boolean noPostProcess,int audioSession){
        if(isDualLayerDolbyVision(format)&&MimeTypes.VIDEO_H265.equals(mime))format=toHevcBaseLayerFormat(format);
        return super.getMediaFormat(format,mime,maximum,rate,noPostProcess,audioSession);
    }
}
