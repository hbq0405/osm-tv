package xyz.etkn.tv;

import android.content.Intent;
import android.os.CancellationSignal;
import android.view.View;
import android.widget.Button;
import android.widget.GridLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Each Web search filter has its own result set and paging cursor. */
final class CatalogSearch {
    enum Type {
        MOVIE("电影","Movie"), SERIES("剧集","Series"), PERSON("演员","Person"),
        ARTIST("歌手","artists"), ALBUM("专辑","albums"), SONG("歌曲","Audio"), MV("MV","videos");

        final String label, value;
        Type(String label,String value){this.label=label;this.value=value;}
        boolean film(){return this==MOVIE||this==SERIES;}
        boolean musicGroup(){return this==ARTIST||this==ALBUM||this==MV;}
        String path(String user,String query,int start){
            String route=musicGroup()?"/Music?Tab="+value
                :"/Items?Recursive=true&IncludeItemTypes="+value+"&Fields=Overview,PrimaryImageAspectRatio";
            return user+route+"&SearchTerm="+EtknApi.encode(query.trim())+"&Limit=60&StartIndex="+start;
        }
    }

    private final HomeActivity host;
    private final String term;
    private final BooleanSupplier current,canDiscover;
    private final Consumer<LinearLayout> discover;
    private final EnumMap<Type,Section> sections=new EnumMap<>(Type.class);
    private final LinearLayout groups,remote;
    private final TextView summary;
    private boolean autoExpand=true;
    private int songRequest;

    CatalogSearch(HomeActivity host,String term,BooleanSupplier current,BooleanSupplier canDiscover,Consumer<LinearLayout> discover){
        this.host=host;this.term=term;this.current=current;this.canDiscover=canDiscover;this.discover=discover;
        TextView heading=host.text("搜索 · "+term,22,TvActivity.TEXT);
        heading.setSingleLine(true);host.content.addView(heading);
        FocusScroll.Row filters=new FocusScroll.Row(host);filters.setHorizontalScrollBarEnabled(false);
        LinearLayout buttons=host.row();filters.addView(buttons);host.content.addView(filters);
        summary=host.text("",14,TvActivity.MUTED);host.content.addView(summary);
        groups=host.column();host.content.addView(groups);
        remote=host.column();host.content.addView(remote);
        for(Type type:Type.values()){
            Section section=new Section(type);
            sections.put(type,section);buttons.addView(section.filter);groups.addView(section.area);
        }
        groups.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener(){
            @Override public void onViewAttachedToWindow(View view){}
            @Override public void onViewDetachedFromWindow(View view){for(Section section:sections.values())section.cancel();}
        });
        for(Section section:sections.values())if(section.type.film())section.select(true);
        sections.get(Type.MOVIE).filter.requestFocus();
        update();
    }

    private void toggle(Section section){
        autoExpand=false;songRequest++;
        remote.removeAllViews();host.status.setText("");
        boolean select=!section.selected||section.empty();
        if(select){
            // Put the newly requested category within reach of the Down key.
            groups.removeView(section.area);groups.addView(section.area,0);
        }
        section.select(select);update();
    }

    private void update(){
        int total=0,selected=0;
        boolean pending=false,failed=false,film=false;
        for(Section section:sections.values()){
            if(!section.selected)continue;
            selected++;total+=section.total;
            pending|=section.request!=null;failed|=section.failed;film|=section.type.film();
        }
        if(autoExpand&&!pending&&!failed){
            autoExpand=false;
            if(total==0){
                for(Section section:sections.values())if(!section.type.film())section.select(true);
                update();return;
            }
        }
        summary.setText(selected==0?"请选择搜索类型":pending?"正在搜索…":failed?"部分结果加载失败，请重试":
                total==0?"暂无匹配的内容":"共 "+total+" 项");
        if(!pending&&!failed&&film&&canDiscover.getAsBoolean()&&remote.getChildCount()==0){
            if(total==0)discover.accept(remote);
            else remote.addView(host.button("搜索更多影视",()->discover.accept(remote)));
        }
    }

    private final class Section {
        final Type type;
        final LinearLayout area=host.column();
        final Button filter,more;
        final TextView label;
        final GridLayout grid;
        final List<JSONObject> videos=new ArrayList<>();
        int start,total;
        boolean selected,loaded,failed;
        CancellationSignal request;

        Section(Type type){
            this.type=type;
            filter=host.button(type.label,()->toggle(this));
            label=host.text(type.label,18,TvActivity.TEXT);area.addView(label);
            boolean wide=type==Type.SONG||type==Type.MV;
            grid=host.grid(area,wide?300:type.musicGroup()?140:132,wide||type.musicGroup()?12:6,56);
            more=host.button("",this::load);area.addView(more);more.setVisibility(View.GONE);
            area.setVisibility(View.GONE);
        }
        boolean empty(){return loaded&&total==0&&!failed;}
        void cancel(){
            if(request!=null)request.cancel();
            request=null;
        }
        void select(boolean value){
            selected=value;
            if(!value)cancel();
            if(value&&(!loaded||empty()||failed))load();
            render();
        }
        void render(){
            boolean active=selected&&!empty();
            filter.setText((active?"✓ ":"")+type.label);
            area.setVisibility(active?View.VISIBLE:View.GONE);
            label.setText(type.label+(request!=null?" · 加载中…":failed?" · 加载失败":" · "+total));
            more.setText(failed?"重试加载":"加载更多"+type.label);
            more.setVisibility(failed||start<total?View.VISIBLE:View.GONE);
        }
        void load(){
            if(request!=null)return;
            CancellationSignal signal=new CancellationSignal();request=signal;failed=false;
            String path=type.path(host.api.userPath(),term,start);
            render();summary.setText("正在搜索…");
            host.async(()->{
                try{return host.api.get(path,signal);}
                catch(EtknApi.AuthException error){throw error;}
                catch(Exception error){return null;}
            },result->{
                if(request!=signal||!current.getAsBoolean()||!TvAppearance.sameSession(host.api,host.api.userId))return;
                request=null;failed=result==null;
                if(!failed){
                    List<JSONObject> rows=EtknApi.rows(result);
                    int before=start;loaded=true;start+=rows.size();
                    total=rows.isEmpty()?start:result.optInt("TotalRecordCount",start);
                    for(JSONObject row:rows)add(row);
                    if(more.hasFocus()&&start>before)grid.getChildAt(before).requestFocus();
                }
                render();update();
            });
        }
        void add(JSONObject item){
            if(type.film())host.mediaCard(grid,item,()->host.detail(item));
            else if(type==Type.PERSON)host.mediaCard(grid,item,()->host.startActivity(new Intent(host,PersonActivity.class)
                    .putExtra("id",item.optString("Id")).putExtra("name",item.optString("Name"))));
            else{
                if(type==Type.MV)videos.add(item);
                MusicViews.card(host,grid,item,()->openMusic(item),type==Type.SONG);
            }
        }
        void openMusic(JSONObject item){
            int ticket=++songRequest;
            String library=item.optString("LibraryId"),title=item.optString("Name");
            if(type==Type.MV){MusicActivity.playVideo(host,item,videos);return;}
            if(type==Type.ARTIST){MusicActivity.open(host,library,"artists",item.optString("Key"),title);return;}
            if(type==Type.ALBUM){
                MusicActivity.openSearchAlbum(host,library,item.optString("Key"),title,item.optInt("VideoCount")>0,"");return;
            }
            if(!library.isEmpty()){openSong(item,library);return;}
            host.async(()->host.api.get("/api/tv/Music/"+EtknApi.encode(item.optString("Id"))+"/Artist"),result->{
                if(ticket==songRequest&&current.getAsBoolean()&&host.hasWindowFocus()&&TvAppearance.sameSession(host.api,host.api.userId))
                    openSong(item,result.optString("LibraryId"));
            });
        }
        void openSong(JSONObject song,String library){
            String album=song.optString("AlbumKey");
            if(library.isEmpty()||album.isEmpty()){host.showAppNotice("无法找到歌曲所属专辑，请重试",3000);return;}
            MusicActivity.openSearchAlbum(host,library,album,song.optString("Album"),true,song.optString("Id"));
        }
    }
}
