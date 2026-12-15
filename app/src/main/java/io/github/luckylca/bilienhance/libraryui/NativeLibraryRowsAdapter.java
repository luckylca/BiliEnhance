package io.github.luckylca.bilienhance.libraryui;

import android.content.Context;
import android.os.Bundle;
import android.view.*;
import android.widget.*;
import androidx.recyclerview.widget.RecyclerView;
import androidx.recyclerview.widget.GridLayoutManager;
import java.util.*;
import java.util.function.*;

/** Loaded from the installed module APK with the host class loader as parent.
 * Only boot-class callbacks cross that boundary. No native media/account model is created.
 */
public final class NativeLibraryRowsAdapter extends RecyclerView.Adapter<RecyclerView.ViewHolder> {
    private final boolean following;
    private final Consumer<Bundle> open, remove;
    private final BiConsumer<View, Bundle> artwork;
    private List<Bundle> rows = Collections.emptyList();
    private GridLayoutManager grid;
    public NativeLibraryRowsAdapter(boolean following, Consumer<Bundle> open,
            Consumer<Bundle> remove, BiConsumer<View,Bundle> artwork) {
        this.following=following;this.open=open;this.remove=remove;this.artwork=artwork;
    }
    public void setRows(List<Bundle> rows) {
        this.rows=new ArrayList<>(rows);
        if(grid!=null){grid.getSpanSizeLookup().invalidateSpanIndexCache();grid.getSpanSizeLookup().invalidateSpanGroupIndexCache();}
        notifyDataSetChanged();
    }
    public void bindGrid(RecyclerView recycler,RecyclerView.Adapter<?> original) {
        if(!(recycler.getLayoutManager() instanceof GridLayoutManager))return;
        grid=(GridLayoutManager)recycler.getLayoutManager();
        GridLayoutManager.SpanSizeLookup nativeLookup=grid.getSpanSizeLookup();
        grid.setSpanSizeLookup(new GridLayoutManager.SpanSizeLookup(){
            @Override public int getSpanSize(int position){
                int nativePosition=position-getItemCount();
                if(nativePosition<0||nativePosition>=original.getItemCount())return 1;
                return Math.max(1,Math.min(grid.getSpanCount(),nativeLookup.getSpanSize(nativePosition)));
            }
        });
    }
    @Override public int getItemCount(){return rows.size();}
    @Override public RecyclerView.ViewHolder onCreateViewHolder(ViewGroup parent,int type) {
        try {
            ClassLoader loader=parent.getContext().getClassLoader();
            String adapter=following?"Me1.G":"tv.danmaku.bili.ui.favorites.adapter.a";
            Class<?> nativeType=Class.forName(adapter,true,loader);
            Object nativeAdapter=following?nativeType.getConstructors()[0].newInstance(new Object[]{null})
                    :nativeType.getConstructors()[0].newInstance(null,false,null);
            RecyclerView.ViewHolder holder=(RecyclerView.ViewHolder)nativeType
                    .getMethod("onCreateViewHolder",ViewGroup.class,int.class).invoke(nativeAdapter,parent,0);
            View root=holder.itemView;
            // Use the official row layout, replacing only its image loader with the isolated loopback loader.
            Object binding=holder.getClass().getField("c").get(holder);
            View cover=(View)binding.getClass().getField(following?"d":"e").get(binding);
            if(cover!=null&&cover.getParent() instanceof ViewGroup) {
                ViewGroup container=(ViewGroup)cover.getParent();int index=container.indexOfChild(cover);
                ImageView image=new ImageView(parent.getContext());image.setId(cover.getId());
                image.setTag("bcf-library-cover");
                ViewGroup.LayoutParams params=cover.getLayoutParams();
                params.width=dp(parent.getContext(),140);params.height=dp(parent.getContext(),79);
                if(params instanceof ViewGroup.MarginLayoutParams)((ViewGroup.MarginLayoutParams)params).leftMargin=dp(parent.getContext(),12);
                try {
                    Class<?> sizing=Class.forName("com.bilibili.playset.utils.b",true,loader);
                    Class<?> card=Class.forName("com.bilibili.app.comm.list.common.utils.ListCardType",true,loader);
                    Object kind=sizing.getDeclaredMethod("a",Context.class).invoke(null,parent.getContext());
                    Class<?> companion=Class.forName(card.getName()+"$a",true,loader);
                    Object dimensions=companion.getDeclaredMethod("f",card).invoke(null,kind);
                    params.width=((Number)dimensions.getClass().getMethod("getFirst").invoke(dimensions)).intValue();
                    params.height=((Number)dimensions.getClass().getMethod("getSecond").invoke(dimensions)).intValue();
                    if(params instanceof ViewGroup.MarginLayoutParams)((ViewGroup.MarginLayoutParams)params).leftMargin=
                            ((Number)sizing.getDeclaredMethod("c",Context.class,int.class,boolean.class).invoke(null,parent.getContext(),6,false)).intValue();
                }catch(ReflectiveOperationException unavailable){android.util.Log.i("BiliCacheFixLibrary","nativeRowSizingFallback");}
                if(!following){
                    ((View)binding.getClass().getField("b").get(binding)).setVisibility(View.GONE);
                    if(params instanceof ViewGroup.MarginLayoutParams)((ViewGroup.MarginLayoutParams)params).leftMargin=0;
                    View placeholder=(View)binding.getClass().getField("f").get(binding);
                    ViewGroup.LayoutParams size=placeholder.getLayoutParams();size.width=params.width;size.height=params.height;placeholder.setLayoutParams(size);
                    placeholder.setVisibility(View.INVISIBLE);
                    int spacing=((Number)Class.forName("com.bilibili.playset.utils.b",true,loader)
                            .getDeclaredMethod("c",Context.class,int.class,boolean.class).invoke(null,parent.getContext(),6,false)).intValue();
                    root.setPadding(spacing,root.getPaddingTop(),spacing,root.getPaddingBottom());
                }
                image.setScaleType(ImageView.ScaleType.CENTER_CROP);image.setBackgroundColor(0xffe3e5e7);
                image.setOutlineProvider(new ViewOutlineProvider(){@Override public void getOutline(View view,android.graphics.Outline outline){outline.setRoundRect(0,0,view.getWidth(),view.getHeight(),dp(view.getContext(),5));}});
                image.setClipToOutline(true);
                container.removeViewAt(index);container.addView(image,index,params);
            }
            return new RecyclerView.ViewHolder(root){};
        }catch(Exception failure){throw new IllegalStateException("native library row unavailable",failure);}
    }
    @Override public void onBindViewHolder(RecyclerView.ViewHolder holder,int position) {
        Bundle entry=new Bundle(rows.get(position));View root=holder.itemView;root.setTag(entry.getString("identity"));
        clearTexts(root);text(root,"title",entry.getString("title",""));
        for(String name:new String[]{"tag_new","checkbox","cover_blur","progress","video_time","left_text","right_text"}) {
            View view=find(root,name);if(view!=null)view.setVisibility(View.GONE);
        }
        text(root,following?"bottom_text_1":"up_name","番剧");
        text(root,"cover_tag","番剧");
        View image=root.findViewWithTag("bcf-library-cover");if(image instanceof ImageView)((ImageView)image).setImageDrawable(null);
        View more=find(root,"more");
        if(more!=null){more.setVisibility(View.VISIBLE);more.setContentDescription("更多");more.setOnClickListener(v->remove.accept(entry));}
        root.setOnClickListener(v->open.accept(entry));root.setOnLongClickListener(v->{remove.accept(entry);return true;});
        artwork.accept(root,entry);
    }
    private static void clearTexts(View v){
        if(v instanceof TextView)((TextView)v).setText("");
        if(v instanceof ViewGroup)for(int i=0;i<((ViewGroup)v).getChildCount();i++)clearTexts(((ViewGroup)v).getChildAt(i));
    }
    public static View find(View root,String name){int id=root.getResources().getIdentifier(name,"id",root.getContext().getPackageName());return id==0?null:root.findViewById(id);}
    private static void text(View root,String name,String value){View v=find(root,name);if(v instanceof TextView){((TextView)v).setText(value);v.setVisibility(View.VISIBLE);}}
    private static int dp(Context c,int n){return Math.round(c.getResources().getDisplayMetrics().density*n);}
}
