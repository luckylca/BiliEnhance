package io.github.luckylca.bilienhance;

import android.app.*;
import android.content.Context;
import android.os.*;
import android.view.*;
import android.widget.*;
import java.util.*;
import java.util.concurrent.*;
import io.github.luckylca.bilienhance.data.catalog.*;
import de.robv.android.xposed.*;

/** Independent membership rendered by native rows in the official favorites/follow RecyclerView. */
final class NativeCatalogLibraryBridge {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ThreadPoolExecutor IO = new ThreadPoolExecutor(1,1,30,TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(64), r -> { Thread t=new Thread(r,"bcf-library"); t.setDaemon(true); return t; });
    private static final WeakHashMap<BangumiDetailHeader, Binding> HEADERS = new WeakHashMap<>();
    private static final WeakHashMap<Object, ListBinding> LISTS = new WeakHashMap<>();
    private static final ThreadPoolExecutor ART = new ThreadPoolExecutor(2,2,30,TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(64),r->{Thread t=new Thread(r,"bcf-library-art");t.setDaemon(true);return t;});
    private static Class<?> adapterType;
    private static boolean installed;
    private NativeCatalogLibraryBridge() { }

    static void install(ClassLoader loader) {
        if (installed) return; installed=true;
        try {
            XposedHelpers.findAndHookMethod(Activity.class,"onResume",new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    String name=p.thisObject.getClass().getName();
                    if(name.equals("tv.danmaku.bili.MainActivityV2")
                            ||name.equals("tv.danmaku.bili.ui.favorites.FavoritesActivityV2")
                            ||name.equals("com.bilibili.ship.theseus.detail.UnitedBizDetailsActivity")) publish();
                }
            });
        } catch(Throwable unavailable) { log("catalogLibraryResumeHookUnavailable"); }
        try {
            XposedHelpers.findAndHookMethod("androidx.fragment.app.Fragment",loader,"onDestroyView",new XC_MethodHook(){
                @Override protected void beforeHookedMethod(MethodHookParam p){
                    ListBinding b=LISTS.remove(p.thisObject);
                    if(b!=null){b.revision++;if(b.layoutListener!=null&&b.root.getViewTreeObserver().isAlive())b.root.getViewTreeObserver().removeOnGlobalLayoutListener(b.layoutListener);}
                }
            });
        }catch(Throwable unavailable){log("catalogLibraryDestroyHookUnavailable");}
        for (String name : new String[]{"FavoritesTabFragment", "FollowTabFragment"}) {
            try {
                Class<?> type = XposedHelpers.findClass("tv.danmaku.bili.ui.favorites.fragment."+name,loader);
                XposedBridge.hookAllMethods(type,"onViewCreated",new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        if (!(p.args[0] instanceof View)) return;
                        View original=(View)p.args[0];
                        boolean follow = name.equals("FollowTabFragment");
                        Bundle args=(Bundle)XposedHelpers.callMethod(p.thisObject,"getArguments");
                        String sub=args==null?"":args.getString("second_tab_name", "");
                        if(!CatalogLibraryListPolicy.acceptsTab(follow,sub))return;
                        try { attach(p.thisObject,original,follow,loader); }
                        catch(Throwable failure){log("catalogLibraryListAttachFailed error="+failure.getClass().getSimpleName());}
                    }
                });
                XposedBridge.hookAllMethods(type,"nf",new XC_MethodHook(){
                    @Override protected void beforeHookedMethod(MethodHookParam p){
                        ListBinding b=LISTS.get(p.thisObject);if(b==null||p.args.length!=1)return;
                        int position=CatalogLibraryListPolicy.nativePosition((Integer)p.args[0],b.count);
                        // Native exposure/reporting must never receive our rows or a shifted official index.
                        if(position<0)p.setResult(null);else p.args[0]=position;
                    }
                });
            } catch (Throwable unavailable) { log("catalogLibraryHookUnavailable class="+name); }
        }
    }

    private static final class Binding {
        final CatalogLibraryStore.Entry metadata;
        boolean favorite, following, ready, busy;
        int revision;
        Binding(CatalogLibraryStore.Entry metadata) { this.metadata=metadata; }
    }
    static void bind(BangumiDetailHeader view, CatalogIdentity id, String title,
            String query,String source,String sourceTitle,CatalogIdentity origin) {
        if (id==null) return;
        Binding old=HEADERS.get(view);
        if (old!=null && old.metadata.identity.equals(id)) return;
        final Binding b;
        try { b=new Binding(new CatalogLibraryStore.Entry(id.key,title,query,source,sourceTitle,
                origin==null?"":origin.key,false,false,0)); }
        catch (IllegalArgumentException unsupported) { return; }
        HEADERS.put(view,b); view.setLibraryState(false,false,false);
        view.setLibraryActions(() -> change(view,b,false),() -> change(view,b,true));
        view.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            public void onViewAttachedToWindow(View v) { refresh(view,b); }
            public void onViewDetachedFromWindow(View v) { }
        });
        refresh(view,b);
    }
    private static void refresh(BangumiDetailHeader view,Binding b) {
        if(b.busy)return; int revision=++b.revision;
        Bundle args=new Bundle(); args.putString("op","get"); args.putString("identity",b.metadata.identity.key);
        submit(view.getContext(),args,result -> {
            if (HEADERS.get(view)!=b || revision!=b.revision) return;
            Bundle entry=result==null?null:result.getBundle("entry");
            b.ready=result!=null;
            if(result!=null) { b.favorite=entry!=null&&entry.getBoolean("favorite"); b.following=entry!=null&&entry.getBoolean("following"); }
            view.setLibraryState(b.favorite,b.following,b.ready);
            if(result==null) {
                // Leave an explicit retry action instead of a permanently disabled control.
                view.setLibraryState(b.favorite,b.following,true);
            }
        });
    }
    private static void change(BangumiDetailHeader view,Binding b,boolean following) {
        if(b.busy)return;
        if(!b.ready) { toast(view.getContext(),"正在读取列表，请稍后再试"); refresh(view,b); return; }
        boolean selected=!(following?b.following:b.favorite); b.busy=true; ++b.revision;
        view.setLibraryState(b.favorite,b.following,false);
        Bundle args=new Bundle(); args.putString("op","set"); args.putString("list",following?"following":"favorite");
        args.putBoolean("selected",selected); args.putBundle("entry",CatalogLibrary.encode(b.metadata));
        submit(view.getContext(),args,result -> {
            b.busy=false;
            if(HEADERS.get(view)!=b){if(result!=null)publish();return;}
            if(result==null) { view.setLibraryState(b.favorite,b.following,true); toast(view.getContext(),"保存失败，请重试"); return; }
            Bundle entry=result.getBundle("entry"); b.favorite=entry.getBoolean("favorite"); b.following=entry.getBoolean("following");
            view.setLibraryState(b.favorite,b.following,true);
            log("catalogLibraryMembershipSaved list="+(following?"following":"favorite")+" selected="+selected);
            toast(view.getContext(),selected?(following?"已追番":"已收藏"):(following?"已取消追番":"已取消收藏"));
            publish();
        });
    }
    private static void publish() {
        for(Map.Entry<BangumiDetailHeader,Binding> e:new ArrayList<>(HEADERS.entrySet())) refresh(e.getKey(),e.getValue());
        for(ListBinding b:new ArrayList<>(LISTS.values()))if(b.recycler.isAttachedToWindow())b.load();
    }
    private interface Reply { void accept(Bundle result); }
    private static void submit(Context context,Bundle args,Reply reply) {
        Context app=context.getApplicationContext();
        try { IO.execute(() -> {
            Bundle result;
            try { result=CatalogProviderClient.library(app,args); }
            catch(Exception failure) { result=null; log("catalogLibraryRequestFailed op="+args.getString("op")+" error="+failure.getClass().getSimpleName()); }
            Bundle completed=result; MAIN.post(() -> reply.accept(completed));
        }); } catch(RejectedExecutionException full) { MAIN.post(() -> reply.accept(null)); }
    }

    private static void attach(Object fragment,View root,boolean following,ClassLoader loader)throws Exception {
        View recycler=find(root,"recycler_view");if(recycler==null)return;
        Object original=XposedHelpers.callMethod(recycler,"getAdapter");if(original==null)return;
        if(adapterType==null){
            String apk=root.getContext().getPackageManager().getApplicationInfo("io.github.luckylca.bilienhance",0).sourceDir;
            ClassLoader isolated=new dalvik.system.DexClassLoader(apk,root.getContext().getCodeCacheDir().getPath(),null,loader);
            adapterType=Class.forName("io.github.luckylca.bilienhance.libraryui.NativeLibraryRowsAdapter",true,isolated);
        }
        Context context=root.getContext();
        java.util.function.Consumer<Bundle> open=data->{
            CatalogLibraryStore.Entry e=CatalogLibrary.decode(data);
            if(!NativeCatalogDetail.openSourceFromRoute(context,e.identity.key,e.query,e.sourceName,e.sourceTitle,e.origin))
                toast(context,"暂时无法打开此条目");
        };
        java.util.function.Consumer<Bundle> remove=data->new AlertDialog.Builder(context)
                .setItems(new String[]{following?"取消追番":"取消收藏"},(d,w)->remove(context,data,following)).show();
        java.util.function.BiConsumer<View,Bundle> artwork=(view,data)->loadArtwork(view,data,following);
        Object own=adapterType.getConstructor(boolean.class,java.util.function.Consumer.class,
                java.util.function.Consumer.class,java.util.function.BiConsumer.class).newInstance(following,open,remove,artwork);
        Class<?> adapter=XposedHelpers.findClass("androidx.recyclerview.widget.RecyclerView$Adapter",loader);
        Object adapters=java.lang.reflect.Array.newInstance(adapter,2);
        java.lang.reflect.Array.set(adapters,0,own);java.lang.reflect.Array.set(adapters,1,original);
        Class<?> concat=XposedHelpers.findClass("androidx.recyclerview.widget.ConcatAdapter",loader);
        Object merged=concat.getConstructor(adapters.getClass()).newInstance(adapters);
        ListBinding binding=new ListBinding(root,recycler,own,following);
        XposedHelpers.callMethod(own,"bindGrid",recycler,original);
        LISTS.put(fragment,binding);XposedHelpers.callMethod(recycler,"setAdapter",merged);
        try {
            Object nativeBinding=XposedHelpers.callMethod(fragment,"if");
            binding.placeholder=(View)XposedHelpers.getObjectField(nativeBinding,"g");
            binding.swipe=(View)XposedHelpers.getObjectField(nativeBinding,"n");
            binding.placeholderVisibility=binding.placeholder.getVisibility();
            binding.swipeVisibility=binding.swipe.getVisibility();
            binding.layoutListener=binding::preserveVisibleRows;
            root.getViewTreeObserver().addOnGlobalLayoutListener(binding.layoutListener);
        }catch(Throwable unavailable){log("catalogLibraryEmptyViewUnavailable");}
        recycler.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener(){
            public void onViewAttachedToWindow(View v){binding.load();}
            public void onViewDetachedFromWindow(View v){binding.revision++;}
        });
        binding.load();log("catalogLibraryNativeAdapterAttached list="+(following?"following":"favorite"));
    }
    private static final class ListBinding {
        final View root,recycler;final Object adapter;final boolean following;
        ViewTreeObserver.OnGlobalLayoutListener layoutListener;
        View placeholder,swipe;int count,revision,placeholderVisibility,swipeVisibility;boolean suppressed;
        ListBinding(View root,View recycler,Object adapter,boolean following){this.root=root;this.recycler=recycler;this.adapter=adapter;this.following=following;}
        void load(){
            int ticket=++revision;Context app=recycler.getContext().getApplicationContext();
            try{IO.execute(()->{
                ArrayList<Bundle> rows=new ArrayList<>();boolean success=false;
                try{
                    int offset=0;
                    do{
                        Bundle response=CatalogProviderClient.library(app,listArgs(following,offset));
                        ArrayList<Bundle> page=response.getParcelableArrayList("rows");if(page==null)throw new java.io.IOException("library page missing");
                        rows.addAll(page);int next=response.getInt("next",-1);
                        if(next>=0&&next<=offset)throw new java.io.IOException("library pagination did not advance");
                        offset=next;
                    }while(offset>=0&&rows.size()<=2000);
                    success=true;
                }catch(Exception failed){log("catalogLibraryListLoadFailed error="+failed.getClass().getSimpleName());}
                boolean loaded=success;
                MAIN.post(()->{
                    if(ticket!=revision||!loaded)return;
                    count=rows.size();XposedHelpers.callMethod(adapter,"setRows",rows);preserveVisibleRows();
                    log("catalogLibraryRowsApplied list="+(following?"following":"favorite")+" own="+count+" total="+XposedHelpers.callMethod(recycler,"getAdapter").getClass().getSimpleName());
                });
            });}catch(RejectedExecutionException full){log("catalogLibraryListBusy");}
        }
        void preserveVisibleRows(){
            if(placeholder==null||swipe==null)return;
            if(count>0){
                if(!suppressed){placeholderVisibility=placeholder.getVisibility();swipeVisibility=swipe.getVisibility();suppressed=true;}
                if(placeholder.getVisibility()!=View.GONE){placeholderVisibility=placeholder.getVisibility();placeholder.setVisibility(View.GONE);}
                if(swipe.getVisibility()!=View.VISIBLE){swipeVisibility=swipe.getVisibility();swipe.setVisibility(View.VISIBLE);}
            }else if(suppressed){placeholder.setVisibility(placeholderVisibility);swipe.setVisibility(swipeVisibility);suppressed=false;}
        }
    }
    private static Bundle listArgs(boolean following,int offset){
        Bundle b=new Bundle();b.putString("op","list");b.putString("list",following?"following":"favorite");b.putInt("offset",offset);return b;
    }
    private static void remove(Context context,Bundle data,boolean following){
        Bundle args=new Bundle();args.putString("op","set");args.putString("list",following?"following":"favorite");
        args.putBoolean("selected",false);args.putBundle("entry",data);
        submit(context,args,result->{if(result==null)toast(context,"操作失败，请重试");else{toast(context,following?"已取消追番":"已取消收藏");publish();}});
    }
    private static final Map<String,Bundle> ART_CACHE=Collections.synchronizedMap(new LinkedHashMap<String,Bundle>(64,.75f,true){
        @Override protected boolean removeEldestEntry(Map.Entry<String,Bundle> e){return size()>64;}
    });
    private static void loadArtwork(View root,Bundle data,boolean following){
        String identity=data.getString("identity","");Bundle cached=ART_CACHE.get(identity);
        if(cached!=null&&SystemClock.elapsedRealtime()-cached.getLong("cached_at")<60000){applyArtwork(root,identity,cached,following);return;}
        try{ART.execute(()->{
            try{
                Bundle meta=CatalogProviderClient.libraryArtwork(root.getContext().getApplicationContext(),identity);
                meta.putLong("cached_at",SystemClock.elapsedRealtime());ART_CACHE.put(identity,meta);
                MAIN.post(()->applyArtwork(root,identity,meta,following));
            }catch(Exception failed){log("catalogLibraryArtworkUnavailable error="+failed.getClass().getSimpleName());}
        });}catch(RejectedExecutionException full){log("catalogLibraryArtworkBusy");}
    }
    private static void applyArtwork(View root,String identity,Bundle meta,boolean following){
        if(!identity.equals(root.getTag()))return;
        View image=root.findViewWithTag("bcf-library-cover");if(image instanceof ImageView)NativeCatalogDetail.loadDetailCover((ImageView)image,meta.getString("cover_url",""));
        int episodes=meta.getInt("episode_count",-1);String date=meta.getString("air_date","");
        String info=episodes>0?"全 "+episodes+" 话":date;
        View text=find(root,following?"bottom_text_1":"up_name");if(text instanceof TextView)((TextView)text).setText(info.isEmpty()?"番剧":info);
        long position=meta.getLong("position_ms",0)/1000;
        View progress=find(root,"bottom_text_2");
        if(progress instanceof TextView)((TextView)progress).setText(position>0?String.format(java.util.Locale.ROOT,"观看至 %02d:%02d",position/60,position%60):"");
    }
    private static View find(View root,String name){int id=root.getResources().getIdentifier(name,"id",root.getContext().getPackageName());return id==0?null:root.findViewById(id);}
    private static void toast(Context c,String s){Toast.makeText(c,s,Toast.LENGTH_SHORT).show();}
    private static void log(String text){XposedBridge.log("BiliCacheFixLibrary: "+text);}
}
