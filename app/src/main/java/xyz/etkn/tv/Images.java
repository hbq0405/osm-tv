package xyz.etkn.tv;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ImageDecoder;
import android.graphics.Rect;
import android.graphics.drawable.AnimatedImageDrawable;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.util.LruCache;
import android.util.Size;
import android.view.View;
import android.view.ViewTreeObserver;
import android.widget.ImageView;
import androidx.annotation.RequiresApi;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.WeakHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

final class Images {
    private static final ExecutorService IO=Executors.newFixedThreadPool(4);
    private static final ExecutorService HERO=Executors.newFixedThreadPool(2);
    private static final long DISK_CACHE_TTL_MS=24*60*60*1000L;
    static final int MAX_ANIMATED_EDGE=640;
    private static final int MAX_WEBP_CHUNKS=64;
    private static final WeakHashMap<Activity,WeakHashMap<ImageView,Boolean>> ACTIVE_ANIMATIONS=new WeakHashMap<>();
    private static final WeakHashMap<Activity,Boolean> PAUSED_ACTIVITIES=new WeakHashMap<>();

    private static final class BitmapCache {
        static final LruCache<String,Bitmap> INSTANCE=new LruCache<>(20*1024*1024) {
            @Override protected int sizeOf(String key,Bitmap image) { return image.getAllocationByteCount(); }
        };
    }

    interface AnimatedHandler {
        boolean isAnimated(Drawable drawable);
        void start(Drawable drawable);
        void stop(Drawable drawable);
    }

    static final AnimatedHandler DEFAULT_ANIMATED_HANDLER=new AnimatedHandler() {
        @Override public boolean isAnimated(Drawable drawable) {
            return Build.VERSION.SDK_INT>=Build.VERSION_CODES.P&&Api28.isAnimatedDrawable(drawable);
        }
        @Override public void start(Drawable drawable) {
            if(Build.VERSION.SDK_INT>=Build.VERSION_CODES.P)Api28.startAnimated(drawable);
        }
        @Override public void stop(Drawable drawable) {
            if(Build.VERSION.SDK_INT>=Build.VERSION_CODES.P)Api28.stopAnimated(drawable);
        }
    };
    static AnimatedHandler animatedHandler=DEFAULT_ANIMATED_HANDLER;

    @RequiresApi(Build.VERSION_CODES.P)
    private static final class Api28 {
        static Drawable decodeAnimated(File file,byte[] payload,int requestedWidth,int requestedHeight) {
            try {
                ImageDecoder.Source source=file!=null&&file.isFile()
                        ?ImageDecoder.createSource(file)
                        :payload!=null?ImageDecoder.createSource(ByteBuffer.wrap(payload)):null;
                if(source==null)return null;
                return ImageDecoder.decodeDrawable(source,(decoder,info,src)->{
                    Size size=info.getSize();
                    int[] target=animatedTargetSize(size.getWidth(),size.getHeight(),requestedWidth,requestedHeight);
                    if(target!=null&&(target[0]!=size.getWidth()||target[1]!=size.getHeight())){
                        decoder.setTargetSize(target[0],target[1]);
                    }
                });
            } catch (Throwable ignored) {
                return null;
            }
        }
        static boolean isAnimatedDrawable(Drawable drawable) {
            return drawable instanceof AnimatedImageDrawable;
        }
        static void startAnimated(Drawable drawable) {
            if(drawable instanceof AnimatedImageDrawable){
                AnimatedImageDrawable animated=(AnimatedImageDrawable)drawable;
                if(!animated.isRunning())animated.start();
            }
        }
        static void stopAnimated(Drawable drawable) {
            if(drawable instanceof AnimatedImageDrawable){
                AnimatedImageDrawable animated=(AnimatedImageDrawable)drawable;
                if(animated.isRunning())animated.stop();
            }
        }
    }

    private static final class AnimatedImageController implements View.OnAttachStateChangeListener {
        Drawable current;
        @Override public void onViewAttachedToWindow(View view) {
            if(!(view instanceof ImageView))return;
            ImageView image=(ImageView)view;
            if(current!=null&&image.getDrawable()==current){
                registerAnimation(image);
                if(!isActivityPaused(activityOf(image.getContext())))animatedHandler.start(current);
            }else if(current!=null){
                animatedHandler.stop(current);
                current=null;
                unregisterAnimation(image);
            }
        }
        @Override public void onViewDetachedFromWindow(View view) {
            if(!(view instanceof ImageView))return;
            ImageView image=(ImageView)view;
            animatedHandler.stop(current);
            animatedHandler.stop(image.getDrawable());
            unregisterAnimation(image);
        }
    }

    static void rounded(android.view.View view,int radiusPx) {
        GradientDrawable outline=new GradientDrawable();outline.setColor(Color.TRANSPARENT);outline.setCornerRadius(radiusPx);
        view.setBackground(outline);view.setClipToOutline(true);
    }
    static GradientDrawable border(int radiusPx) {
        GradientDrawable border=new GradientDrawable();border.setColor(Color.TRANSPARENT);border.setCornerRadius(radiusPx);border.setStroke(1,Color.BLACK);return border;
    }

    /** 轻量化检测内存字节是否为标准 Animated WebP（RIFF+WEBP 且含 VP8X 动画标志位 0x02 或 ANIM chunk）。 */
    static boolean isAnimatedWebP(byte[] data) {
        if(data==null||data.length<20)return false;
        if(!matchFourCC(data,0,'R','I','F','F')||!matchFourCC(data,8,'W','E','B','P'))return false;
        long riffSize=uint32LE(data,4);
        if(riffSize<12||8L+riffSize>data.length)return false;
        long limit=8L+riffSize;
        long pos=12;
        for(int chunks=0;pos+8<=limit&&chunks<MAX_WEBP_CHUNKS;chunks++){
            int offset=(int)pos;
            long chunkSize=uint32LE(data,offset+4);
            long payloadEnd=pos+8+chunkSize;
            if(payloadEnd>limit)return false;
            if(matchFourCC(data,offset,'V','P','8','X')){
                if(chunkSize>=10&&(data[offset+8]&0x02)!=0)return true;
            }else if(matchFourCC(data,offset,'A','N','I','M')){
                if(chunkSize>=6)return true;
            }
            pos=payloadEnd+(chunkSize&1L);
        }
        return false;
    }

    /** 轻量化检测本地文件头是否为标准 Animated WebP，仅按 chunk 头跳转读取，不将整文件载入堆内存。 */
    static boolean isAnimatedWebP(File file) {
        if(file==null||!file.isFile())return false;
        long fileLen=file.length();
        if(fileLen<20)return false;
        try(RandomAccessFile raf=new RandomAccessFile(file,"r")){
            byte[] header=new byte[12];
            if(readFully(raf,header,12)<12)return false;
            if(!matchFourCC(header,0,'R','I','F','F')||!matchFourCC(header,8,'W','E','B','P'))return false;
            long riffSize=uint32LE(header,4);
            if(riffSize<12||8L+riffSize>fileLen)return false;
            long limit=8L+riffSize;
            byte[] chunkHeader=new byte[8];
            long pos=12;
            for(int chunks=0;pos+8<=limit&&chunks<MAX_WEBP_CHUNKS;chunks++){
                raf.seek(pos);
                if(readFully(raf,chunkHeader,8)<8)return false;
                long chunkSize=uint32LE(chunkHeader,4);
                long payloadEnd=pos+8+chunkSize;
                if(payloadEnd>limit)return false;
                if(matchFourCC(chunkHeader,0,'V','P','8','X')){
                    if(chunkSize>=10){
                        int flags=raf.read();
                        if(flags>=0&&(flags&0x02)!=0)return true;
                    }
                }else if(matchFourCC(chunkHeader,0,'A','N','I','M')){
                    if(chunkSize>=6)return true;
                }
                pos=payloadEnd+(chunkSize&1L);
            }
            return false;
        }catch(IOException ignored){
            return false;
        }
    }

    private static boolean matchFourCC(byte[] bytes,int offset,char a,char b,char c,char d) {
        return bytes[offset]==(byte)a&&bytes[offset+1]==(byte)b&&bytes[offset+2]==(byte)c&&bytes[offset+3]==(byte)d;
    }
    private static long uint32LE(byte[] bytes,int offset) {
        return (bytes[offset]&0xFFL)|((bytes[offset+1]&0xFFL)<<8)|((bytes[offset+2]&0xFFL)<<16)|((bytes[offset+3]&0xFFL)<<24);
    }
    private static int readFully(RandomAccessFile raf,byte[] target,int count) throws IOException {
        int total=0;
        while(total<count){
            int read=raf.read(target,total,count-total);
            if(read<0)break;
            total+=read;
        }
        return total;
    }

    static boolean shouldDecodeAnimated(boolean allowAnimated,int sdkInt) {
        return allowAnimated&&sdkInt>=Build.VERSION_CODES.P;
    }

    static String staticCacheKey(String key,boolean animatedSource) {
        return animatedSource?key+"#static":key;
    }

    static int[] animatedTargetSize(int sourceWidth,int sourceHeight,int requestedWidth,int requestedHeight) {
        return animatedTargetSize(sourceWidth,sourceHeight,requestedWidth,requestedHeight,MAX_ANIMATED_EDGE);
    }

    static int[] animatedTargetSize(int sourceWidth,int sourceHeight,int requestedWidth,int requestedHeight,int maxEdge) {
        if(sourceWidth<=0||sourceHeight<=0)return null;
        float scale=1f;
        if(requestedWidth>0&&requestedHeight>0){
            scale=Math.min(1f,Math.max((float)requestedWidth/sourceWidth,(float)requestedHeight/sourceHeight));
        }
        int targetWidth=Math.max(1,Math.round(sourceWidth*scale));
        int targetHeight=Math.max(1,Math.round(sourceHeight*scale));
        int longest=Math.max(targetWidth,targetHeight);
        if(maxEdge>0&&longest>maxEdge){
            float clamp=(float)maxEdge/longest;
            targetWidth=Math.max(1,Math.round(targetWidth*clamp));
            targetHeight=Math.max(1,Math.round(targetHeight*clamp));
        }
        return new int[]{targetWidth,targetHeight};
    }

    /** 安全提取任意 Drawable 的静态首帧 Bitmap，避免将 AnimatedImageDrawable 强转为 BitmapDrawable。 */
    static Bitmap bitmapOf(Drawable drawable) {
        if(drawable==null)return null;
        if(drawable instanceof BitmapDrawable)return ((BitmapDrawable)drawable).getBitmap();
        int width=drawable.getIntrinsicWidth(),height=drawable.getIntrinsicHeight();
        if(width<=0||height<=0)return null;
        int[] size=animatedTargetSize(width,height,1280,720,1280);
        if(size==null)return null;
        Bitmap bitmap=Bitmap.createBitmap(size[0],size[1],Bitmap.Config.ARGB_8888);
        Canvas canvas=new Canvas(bitmap);
        Rect saved=drawable.copyBounds();
        drawable.setBounds(0,0,size[0],size[1]);
        drawable.draw(canvas);
        drawable.setBounds(saved);
        return bitmap;
    }

    static void applyBitmap(ImageView view,Bitmap bitmap) {
        stopTrackedAnimation(view,true);
        view.setImageBitmap(bitmap);
    }

    static void applyDrawable(ImageView view,Drawable drawable) {
        stopTrackedAnimation(view,true);
        view.setImageDrawable(drawable);
        if(animatedHandler.isAnimated(drawable)){
            AnimatedImageController controller=ensureController(view);
            controller.current=drawable;
            if(view.isAttachedToWindow()){
                registerAnimation(view);
                if(!isActivityPaused(activityOf(view.getContext())))animatedHandler.start(drawable);
            }
        }
    }

    static void clear(ImageView view) {
        if(view==null)return;
        view.setTag(null);
        stopTrackedAnimation(view,true);
        view.setImageDrawable(null);
    }

    static void stopAnimation(ImageView view) {
        if(view==null)return;
        stopTrackedAnimation(view,false);
    }

    static void pauseAnimations(Activity activity) {
        if(activity==null)return;
        PAUSED_ACTIVITIES.put(activity,Boolean.TRUE);
        WeakHashMap<ImageView,Boolean> views=ACTIVE_ANIMATIONS.get(activity);
        if(views==null)return;
        for(ImageView view:new ArrayList<>(views.keySet())){
            if(view==null)continue;
            AnimatedImageController controller=controllerOf(view);
            if(controller!=null){
                animatedHandler.stop(controller.current);
                if(view.getDrawable()!=controller.current){
                    controller.current=null;
                    views.remove(view);
                }
            }
            animatedHandler.stop(view.getDrawable());
        }
    }

    static void resumeAnimations(Activity activity) {
        if(activity==null)return;
        PAUSED_ACTIVITIES.remove(activity);
        WeakHashMap<ImageView,Boolean> views=ACTIVE_ANIMATIONS.get(activity);
        if(views==null)return;
        for(ImageView view:new ArrayList<>(views.keySet())){
            if(view==null)continue;
            AnimatedImageController controller=controllerOf(view);
            if(view.isAttachedToWindow()&&controller!=null&&controller.current!=null&&view.getDrawable()==controller.current){
                animatedHandler.start(controller.current);
            }else{
                if(controller!=null){
                    animatedHandler.stop(controller.current);
                    if(view.getDrawable()!=controller.current)controller.current=null;
                }
                views.remove(view);
            }
        }
    }

    static void stopAnimations(Activity activity) {
        if(activity==null)return;
        PAUSED_ACTIVITIES.remove(activity);
        WeakHashMap<ImageView,Boolean> views=ACTIVE_ANIMATIONS.remove(activity);
        if(views==null)return;
        for(ImageView view:new ArrayList<>(views.keySet())){
            if(view!=null)stopTrackedAnimation(view,true);
        }
    }

    private static AnimatedImageController controllerOf(ImageView view) {
        Object tag=view.getTag(R.id.animated_image_controller);
        return tag instanceof AnimatedImageController?(AnimatedImageController)tag:null;
    }

    private static AnimatedImageController ensureController(ImageView view) {
        AnimatedImageController controller=controllerOf(view);
        if(controller==null){
            controller=new AnimatedImageController();
            view.setTag(R.id.animated_image_controller,controller);
            view.addOnAttachStateChangeListener(controller);
        }
        return controller;
    }

    private static void stopTrackedAnimation(ImageView view,boolean clearCurrent) {
        AnimatedImageController controller=controllerOf(view);
        if(controller!=null){
            animatedHandler.stop(controller.current);
            if(clearCurrent)controller.current=null;
        }
        animatedHandler.stop(view.getDrawable());
        unregisterAnimation(view);
    }

    private static void registerAnimation(ImageView view) {
        Activity activity=activityOf(view.getContext());
        if(activity==null)return;
        WeakHashMap<ImageView,Boolean> views=ACTIVE_ANIMATIONS.get(activity);
        if(views==null){
            views=new WeakHashMap<>();
            ACTIVE_ANIMATIONS.put(activity,views);
        }
        views.put(view,Boolean.TRUE);
    }

    private static void unregisterAnimation(ImageView view) {
        Activity activity=activityOf(view.getContext());
        if(activity==null)return;
        WeakHashMap<ImageView,Boolean> views=ACTIVE_ANIMATIONS.get(activity);
        if(views!=null){
            views.remove(view);
            if(views.isEmpty())ACTIVE_ANIMATIONS.remove(activity);
        }
    }

    private static boolean isActivityPaused(Activity activity) {
        return activity!=null&&Boolean.TRUE.equals(PAUSED_ACTIVITIES.get(activity));
    }

    private static Activity activityOf(Context context) {
        while(context instanceof ContextWrapper){
            if(context instanceof Activity)return (Activity)context;
            context=((ContextWrapper)context).getBaseContext();
        }
        return null;
    }

    static void load(EtknApi api,String url,ImageView view) {
        load(api,url,view,success->{});
    }
    static void load(EtknApi api,String url,ImageView view,java.util.function.Consumer<Boolean> done) {
        load(api,url,view,done,IO);
    }
    /** 用指定账号自己的令牌加载图片：用户选择框中非活动账号的头像按服务端按用户鉴权取图。 */
    static void load(EtknApi api,String url,ImageView view,String token) {
        load(api,url,view,success->{},IO,token);
    }
    /** 背景与 Logo 始终按静态 Bitmap 路径解码，避免后续取位图或模糊时触发强转异常。 */
    static void backdrop(EtknApi api,String url,ImageView view,java.util.function.Consumer<Boolean> done){
        load(api,url,view,done,HERO,api.token,0,0,false);
    }
    static void visible(EtknApi api,String url,ImageView view,java.util.function.Consumer<Boolean> done){
        ViewTreeObserver.OnPreDrawListener listener=new ViewTreeObserver.OnPreDrawListener(){
            @Override public boolean onPreDraw(){
                if(view.isShown()&&view.getGlobalVisibleRect(new android.graphics.Rect())){
                    view.getViewTreeObserver().removeOnPreDrawListener(this);load(api,url,view,done);
                }
                return true;
            }
        };
        view.getViewTreeObserver().addOnPreDrawListener(listener);
    }
    /** Decode category artwork at its displayed size before uploading it to the GPU. */
    static void thumbnail(EtknApi api,String url,ImageView view,int width,int height,java.util.function.Consumer<Boolean> done){
        load(api,url,view,done,IO,api.token,width,height,true);
    }
    /** Decode static-only thumbnails (e.g. blurred wallpaper or seek preview) without AnimatedImageDrawable. */
    static void staticThumbnail(EtknApi api,String url,ImageView view,int width,int height,java.util.function.Consumer<Boolean> done){
        load(api,url,view,done,IO,api.token,width,height,false);
    }
    static void visibleThumbnail(EtknApi api,String url,ImageView view,int width,int height,java.util.function.Consumer<Boolean> done){
        ViewTreeObserver.OnPreDrawListener listener=new ViewTreeObserver.OnPreDrawListener(){
            @Override public boolean onPreDraw(){
                if(view.isShown()&&view.getGlobalVisibleRect(new android.graphics.Rect())){
                    view.getViewTreeObserver().removeOnPreDrawListener(this);thumbnail(api,url,view,width,height,done);
                }
                return true;
            }
        };
        view.getViewTreeObserver().addOnPreDrawListener(listener);
    }
    /** Resolve card requests after measurement, independently of display size levels. */
    static void visibleArtwork(EtknApi api,java.util.function.IntFunction<String> url,ImageView view,java.util.function.Consumer<Boolean> done){
        ViewTreeObserver.OnPreDrawListener listener=new ViewTreeObserver.OnPreDrawListener(){
            @Override public boolean onPreDraw(){
                if(view.isShown()&&view.getWidth()>0&&view.getGlobalVisibleRect(new android.graphics.Rect())){
                    view.getViewTreeObserver().removeOnPreDrawListener(this);thumbnail(api,url.apply(view.getWidth()),view,view.getWidth(),view.getHeight(),done);
                }
                return true;
            }
        };
        view.getViewTreeObserver().addOnPreDrawListener(listener);
    }
    private static Bitmap thumbnail(Bitmap bitmap,int width,int height){
        if(bitmap==null||width<=0||height<=0)return bitmap;
        float scale=Math.min(1f,Math.max((float)width/bitmap.getWidth(),(float)height/bitmap.getHeight()));
        if(scale<1f){Bitmap resized=Bitmap.createScaledBitmap(bitmap,Math.max(1,Math.round(bitmap.getWidth()*scale)),Math.max(1,Math.round(bitmap.getHeight()*scale)),true);if(resized!=bitmap)bitmap.recycle();bitmap=resized;}
        bitmap.prepareToDraw();return bitmap;
    }
    private static Bitmap decode(byte[] payload,String file,int width,int height){
        BitmapFactory.Options options=new BitmapFactory.Options();options.inSampleSize=1;
        if(width>0&&height>0){
            options.inJustDecodeBounds=true;
            if(payload!=null)BitmapFactory.decodeByteArray(payload,0,payload.length,options);else BitmapFactory.decodeFile(file,options);
            while(options.outWidth/(options.inSampleSize*2)>=width&&options.outHeight/(options.inSampleSize*2)>=height)options.inSampleSize*=2;
            options.inJustDecodeBounds=false;
        }
        return thumbnail(payload!=null?BitmapFactory.decodeByteArray(payload,0,payload.length,options):BitmapFactory.decodeFile(file,options),width,height);
    }
    static String digest(String value){
        try{byte[] bytes=MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));StringBuilder result=new StringBuilder();for(byte part:bytes)result.append(String.format(java.util.Locale.ROOT,"%02x",part&255));return result.toString();}
        catch(java.security.NoSuchAlgorithmException impossible){throw new AssertionError(impossible);}
    }
    private static void load(EtknApi api,String url,ImageView view,java.util.function.Consumer<Boolean> done,ExecutorService executor){
        load(api,url,view,done,executor,api.token);
    }
    private static void load(EtknApi api,String url,ImageView view,java.util.function.Consumer<Boolean> done,ExecutorService executor,String token){
        load(api,url,view,done,executor,token,0,0,true);
    }
    private static void load(EtknApi api,String url,ImageView view,java.util.function.Consumer<Boolean> done,ExecutorService executor,String token,int width,int height,boolean allowAnimated){
        String sourceKey=api.session.userId()+url,key=sourceKey+(width>0?"@"+width+"x"+height:"");
        view.setTag(key);
        LruCache<String,Bitmap> cache=BitmapCache.INSTANCE;
        Bitmap cached=allowAnimated?cache.get(key):cache.get(staticCacheKey(key,true));
        if(cached==null&&!allowAnimated)cached=cache.get(key);
        if(cached!=null){applyBitmap(view,cached);done.accept(true);return;}
        boolean canAnimate=shouldDecodeAnimated(allowAnimated,Build.VERSION.SDK_INT);
        int targetWidth=width>0?width:view.getWidth();
        int targetHeight=height>0?height:view.getHeight();
        executor.execute(() -> {
            if(!key.equals(view.getTag()))return;
            HttpURLConnection conn=null;
            try {
                File file=new File(api.cacheDir,digest(sourceKey));
                if(file.isFile()&&System.currentTimeMillis()-file.lastModified()<DISK_CACHE_TTL_MS){
                    boolean storedAnimated=isAnimatedWebP(file);
                    if(Build.VERSION.SDK_INT>=Build.VERSION_CODES.P&&canAnimate&&storedAnimated){
                        Drawable animated=Api28.decodeAnimated(file,null,targetWidth,targetHeight);
                        if(animated!=null){
                            view.post(()->{if(key.equals(view.getTag())){applyDrawable(view,animated);done.accept(true);}else animatedHandler.stop(animated);});
                            return;
                        }
                    }
                    Bitmap stored=decode(null,file.getPath(),width,height);
                    if(stored!=null){
                        cache.put(staticCacheKey(key,storedAnimated),stored);
                        view.post(()->{if(key.equals(view.getTag())){applyBitmap(view,stored);done.accept(true);}});
                        return;
                    }
                }
                conn=Http.image(url,api,token);
                try(java.io.InputStream stream=conn.getInputStream()) {
                    java.io.ByteArrayOutputStream bytes=new java.io.ByteArrayOutputStream();byte[] buffer=new byte[8192];int count;while((count=stream.read(buffer))!=-1)bytes.write(buffer,0,count);byte[] payload=bytes.toByteArray();
                    boolean payloadAnimated=isAnimatedWebP(payload);
                    if(Build.VERSION.SDK_INT>=Build.VERSION_CODES.P&&canAnimate&&payloadAnimated){
                        save(file,payload);
                        Drawable animated=Api28.decodeAnimated(file.isFile()?file:null,payload,targetWidth,targetHeight);
                        if(animated!=null){
                            view.post(()->{if(key.equals(view.getTag())){applyDrawable(view,animated);done.accept(true);}else animatedHandler.stop(animated);});
                            return;
                        }
                    }
                    Bitmap bitmap=decode(payload,null,width,height);
                    if(bitmap!=null){
                        cache.put(staticCacheKey(key,payloadAnimated),bitmap);
                        view.post(() -> {if(key.equals(view.getTag())){applyBitmap(view,bitmap);done.accept(true);}});
                        save(file,payload);
                    }
                    else view.post(()->{if(key.equals(view.getTag()))done.accept(false);});
                }
            }catch(Exception ignored){view.post(()->{if(key.equals(view.getTag()))done.accept(false);});} finally {if(conn!=null)conn.disconnect();}
        });
    }
    private static synchronized void save(File file,byte[] payload){
        try{
            File folder=file.getParentFile();if(folder==null||!folder.isDirectory()&&!folder.mkdirs())return;
            File temporary=File.createTempFile("image-",".tmp",folder);
            try(java.io.FileOutputStream output=new java.io.FileOutputStream(temporary)){output.write(payload);}
            if(!temporary.renameTo(file))temporary.delete();
            File[] files=folder.listFiles();if(files==null)return;long total=0;for(File entry:files)total+=entry.length();
            if(total>64*1024*1024L){java.util.Arrays.sort(files,java.util.Comparator.comparingLong(File::lastModified));for(File entry:files){if(total<=48*1024*1024L)break;long size=entry.length();if(entry.delete())total-=size;}}
        }catch(Exception ignored){}
    }
    static void clear() { BitmapCache.INSTANCE.evictAll(); }
}
