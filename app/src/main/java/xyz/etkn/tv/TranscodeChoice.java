package xyz.etkn.tv;

import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import org.json.*;
import java.util.Locale;

final class TranscodeChoice {
    static final int AUTO=0;
    static final int ORIGINAL=-1;
    static final String DEFAULT_WAN_AUTO_REASON="network_limit";
    static final String WAN_AUTO_NOTICE="外网自动转码";
    static final int[] BITRATES={AUTO,ORIGINAL,80_000_000,60_000_000,40_000_000,20_000_000,12_000_000,8_000_000,4_000_000,2_000_000,1_000_000};
    static final String[] LABELS={"自动 · 优先原画","原画","4K · 80Mbps","4K · 60Mbps","4K · 40Mbps","1080p · 20Mbps","1080p · 12Mbps","1080p · 8Mbps","1080p · 4Mbps","720p · 2Mbps","720p · 1Mbps"};
    static final class WanAutoPlan {
        final String reason;
        final int bitrate;
        final int maxWidth;
        final int maxHeight;
        WanAutoPlan(String reason,int bitrate,int maxWidth,int maxHeight){
            this.reason=reason;this.bitrate=bitrate;this.maxWidth=maxWidth;this.maxHeight=maxHeight;
        }
    }
    static final class RequestLimits {
        final int bitrate;
        final int maxWidth;
        final int maxHeight;
        RequestLimits(int bitrate,int maxWidth,int maxHeight){
            this.bitrate=bitrate;this.maxWidth=maxWidth;this.maxHeight=maxHeight;
        }
    }
    static int effectiveQualitySelection(int savedBitrateLimit,boolean manualOriginalOverride){
        if(manualOriginalOverride)return ORIGINAL;
        return savedBitrateLimit<0?AUTO:savedBitrateLimit;
    }
    static boolean isAllowedReason(String reason){
        if(reason==null)return false;
        switch(reason){
            case "decoder_error":
            case "no_first_frame":
            case "user_bitrate":
            case "hardware_limit":
            case "network_limit":
            case "audio_error":
            case "subtitle":
            case "track_switch":
                return true;
            default:
                return false;
        }
    }
    static WanAutoPlan wanAutoPlan(JSONObject source,int qualitySelection,boolean manualOriginalOverride,boolean assistanceDisabled){
        if(source==null||assistanceDisabled||manualOriginalOverride||qualitySelection!=AUTO)return null;
        if(source.optBoolean("IsTranscoding")||!source.optBoolean("PreferAutoTranscode"))return null;
        if("iso".equalsIgnoreCase(source.optString("Container").trim()))return null;
        String rawReason=source.optString("AutoTranscodeReason").trim();
        String reason=isAllowedReason(rawReason)?rawReason:DEFAULT_WAN_AUTO_REASON;
        int rawBitrate=source.optInt("AutoTranscodeBitrate",0);
        int bitrate=rawBitrate<=0?0:Math.min(80_000_000,rawBitrate);
        int rawWidth=source.optInt("AutoTranscodeWidth",0);
        int rawHeight=source.optInt("AutoTranscodeHeight",0);
        int maxWidth=rawWidth>0&&rawHeight>0?Math.min(3840,rawWidth):width(bitrate);
        int maxHeight=rawWidth>0&&rawHeight>0?Math.min(2160,rawHeight):height(bitrate);
        return new WanAutoPlan(reason,bitrate,maxWidth,maxHeight);
    }
    static RequestLimits resolveRequestLimits(int qualitySelection,WanAutoPlan wanPlan){
        int userLimit=Math.max(0,qualitySelection);
        int userW=width(userLimit),userH=height(userLimit);
        if(wanPlan==null)return new RequestLimits(userLimit,userW,userH);
        if(userLimit<=0)return new RequestLimits(wanPlan.bitrate,wanPlan.maxWidth,wanPlan.maxHeight);
        int bitrate=wanPlan.bitrate>0?Math.min(userLimit,wanPlan.bitrate):userLimit;
        int chosenW,chosenH;
        if(wanPlan.maxWidth<=0||wanPlan.maxHeight<=0){chosenW=userW;chosenH=userH;}
        else if(userW<=0||userH<=0){chosenW=wanPlan.maxWidth;chosenH=wanPlan.maxHeight;}
        else if((long)userW*userH<=(long)wanPlan.maxWidth*wanPlan.maxHeight){chosenW=userW;chosenH=userH;}
        else{chosenW=wanPlan.maxWidth;chosenH=wanPlan.maxHeight;}
        return new RequestLimits(bitrate,chosenW,chosenH);
    }
    static JSONObject buildTranscodePayload(
            String mediaSourceId,String playSessionId,long positionTicks,String reason,
            RequestLimits limits,int networkBitrate,
            JSONArray h264,JSONArray hevc,JSONArray hevcHdr10,
            int audioStreamIndex,int subtitleIndex)throws JSONException{
        RequestLimits safe=limits==null?new RequestLimits(0,0,0):limits;
        return new JSONObject()
                .put("MediaSourceId",mediaSourceId)
                .put("PlaySessionId",playSessionId)
                .put("PositionTicks",Math.max(0L,positionTicks))
                .put("Reason",isAllowedReason(reason)?reason:DEFAULT_WAN_AUTO_REASON)
                .put("Bitrate",Math.max(0,safe.bitrate))
                .put("MaxWidth",Math.max(0,safe.maxWidth))
                .put("MaxHeight",Math.max(0,safe.maxHeight))
                .put("NetworkBitrate",Math.max(0,networkBitrate))
                .put("H264",h264==null?new JSONArray():h264)
                .put("HEVC",hevc==null?new JSONArray():hevc)
                .put("HevcHdr10",hevcHdr10==null?new JSONArray():hevcHdr10)
                .put("AudioStreamIndex",audioStreamIndex)
                .put("SubtitleIndex",subtitleIndex);
    }
    static int index(int limit){for(int i=0;i<BITRATES.length;i++)if(BITRATES[i]==limit)return i;return 0;}
    static int width(int limit){return limit<=0?0:limit>=40_000_000?3840:limit>=4_000_000?1920:1280;}
    static int height(int limit){return limit<=0?0:limit>=40_000_000?2160:limit>=4_000_000?1080:720;}
    static String label(int limit){return LABELS[index(limit)];}
    static long bitrate(JSONObject source){
        long value=source.optLong("Bitrate",source.optLong("BitRate"));
        if(value>0)return value;
        JSONArray streams=source.optJSONArray("MediaStreams");
        if(streams!=null)for(int i=0;i<streams.length();i++){JSONObject stream=streams.optJSONObject(i);if(stream!=null&&!stream.optString("Type").equalsIgnoreCase("Subtitle"))value+=Math.max(0,stream.optLong("BitRate"));}
        if(value>0)return value;
        double seconds=source.optLong("RunTimeTicks")/10_000_000d;
        return seconds>0?(long)(source.optLong("Size")*8/seconds):0;
    }
    static boolean required(JSONObject source,int limit){
        if(limit<=0||source==null)return false;
        if(bitrate(source)>limit)return true;
        JSONArray streams=source.optJSONArray("MediaStreams");
        if(streams!=null)for(int i=0;i<streams.length();i++){
            JSONObject stream=streams.optJSONObject(i);if(stream==null||!stream.optString("Type").equalsIgnoreCase("Video"))continue;
            int w=stream.optInt("Width"),h=stream.optInt("Height");
            if(Math.abs(stream.optInt("Rotation"))%180!=0){int swap=w;w=h;h=swap;}
            return w>width(limit)||h>height(limit);
        }
        return false;
    }
    static JSONObject video(JSONObject source){
        JSONArray streams=source==null?null:source.optJSONArray("MediaStreams");
        if(streams!=null)for(int i=0;i<streams.length();i++){JSONObject stream=streams.optJSONObject(i);if(stream!=null&&stream.optString("Type").equalsIgnoreCase("Video"))return stream;}
        return new JSONObject();
    }
    static boolean hardwareRequired(JSONObject source,JSONArray caps){
        JSONObject video=video(source);int w=video.optInt("Width"),h=video.optInt("Height");
        if(w<=0||h<=0||caps.length()==0)return false;
        double fps=video.optDouble("RealFrameRate",video.optDouble("AverageFrameRate",0));
        long rate=video.optLong("BitRate");
        for(int i=0;i<caps.length();i++){
            JSONObject cap=caps.optJSONObject(i);if(cap==null)continue;
            if(cap.optInt("Width")>=w&&cap.optInt("Height")>=h&&cap.optDouble("FrameRate")+.01>=fps
                    &&(cap.optLong("Bitrate")==0||rate<=cap.optLong("Bitrate")))return false;
        }
        return true;
    }
    static JSONArray sourceCapabilities(JSONObject source){
        JSONObject video=video(source);String codec=video.optString("Codec").toLowerCase(Locale.ROOT);
        if(codec.equals("hevc")||codec.equals("h265"))return capabilities("video/hevc",video.optInt("BitDepth")>8,source);
        if(codec.equals("h264")||codec.equals("avc"))return capabilities("video/avc",false,source);
        return new JSONArray();
    }
    static JSONArray capabilities(){return capabilities(null);}
    static JSONArray capabilities(JSONObject source){return capabilities("video/avc",false,source);}
    static JSONArray hevcCapabilities(){return hevcCapabilities(null);}
    static JSONArray hevcCapabilities(JSONObject source){return capabilities("video/hevc",false,source);}
    static JSONArray hdrCapabilities(android.content.Context context){
        android.view.WindowManager manager=(android.view.WindowManager)context.getSystemService(android.content.Context.WINDOW_SERVICE);
        if(manager!=null)for(int type:manager.getDefaultDisplay().getHdrCapabilities().getSupportedHdrTypes())
            if(type==android.view.Display.HdrCapabilities.HDR_TYPE_HDR10)return capabilities("video/hevc",true,null);
        return new JSONArray();
    }
    static JSONArray hdrCapabilities(android.content.Context context,JSONObject source){
        return hdrCapabilities(context).length()==0?new JSONArray():capabilities("video/hevc",true,source);
    }
    private static JSONArray capabilities(String mime,boolean main10,JSONObject source){
        JSONArray result=new JSONArray();
        JSONObject original=video(source);
        int[][] sizes={{original.optInt("Width"),original.optInt("Height")},{3840,2160},{1920,1080},{1280,720},{854,480}};
        for(int[] size:sizes){
            if(size[0]<2||size[1]<2)continue;
            double rate=0;long bitrate=0;
            for(MediaCodecInfo codec:new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()){
                String name=codec.getName().toLowerCase(Locale.ROOT);
                if(codec.isEncoder()||name.startsWith("omx.google.")||name.startsWith("c2.android.")||name.contains("ffmpeg")||name.contains(".sw.")||name.endsWith(".secure")||name.endsWith(".tunneled"))continue;
                if(android.os.Build.VERSION.SDK_INT>=29&&!codec.isHardwareAccelerated())continue;
                try{
                    MediaCodecInfo.CodecCapabilities caps=codec.getCapabilitiesForType(mime);
                    boolean profileSupported=!main10;
                    if(main10)for(MediaCodecInfo.CodecProfileLevel profile:caps.profileLevels)
                        if(profile.profile==MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10||profile.profile==MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10)profileSupported=true;
                    MediaCodecInfo.VideoCapabilities video=caps.getVideoCapabilities();
                    if(profileSupported&&video!=null&&video.isSizeSupported(size[0],size[1])){
                        double maximum=Math.min(120,video.getSupportedFrameRatesFor(size[0],size[1]).getUpper());
                        long bits=Math.min(1_000_000_000,video.getBitrateRange().getUpper());
                        if(maximum>rate||maximum==rate&&bits>bitrate){rate=maximum;bitrate=bits;}
                    }
                }catch(IllegalArgumentException ignored){}
            }
            if(rate>=1)try{result.put(new JSONObject().put("Width",size[0]).put("Height",size[1]).put("FrameRate",rate).put("Bitrate",bitrate));}catch(JSONException ignored){}
        }
        return result;
    }
}
