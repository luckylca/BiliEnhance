package io.github.luckylca.bilienhance.data.catalog;

import android.content.Context;
import android.os.Bundle;
import androidx.test.platform.app.InstrumentationRegistry;
import java.util.*;
import org.junit.Test;
import static org.junit.Assert.*;

/** Exercises the real module provider, atomic file and bounded IPC without source/account HTTP. */
public final class CatalogLibraryDeviceTest {
    private Context context(){return InstrumentationRegistry.getInstrumentation().getTargetContext();}
    private CatalogLibraryStore.Entry entry(String suffix){return new CatalogLibraryStore.Entry(
            "animeko:subject:library-fixture-"+suffix,"本机列表夹具","测试检索词","夹具来源","夹具标题",
            "animeko:subject:406306",false,false,0);}
    private Bundle set(CatalogLibraryStore.Entry e,boolean follow,boolean selected)throws Exception{
        Bundle b=CatalogLibrary.encode(e),a=new Bundle();a.putString("op","set");a.putBundle("entry",b);
        a.putString("list",follow?"following":"favorite");a.putBoolean("selected",selected);
        return CatalogProviderClient.library(context(),a).getBundle("entry");
    }
    private Bundle get(CatalogLibraryStore.Entry e)throws Exception{
        Bundle a=new Bundle();a.putString("op","get");a.putString("identity",e.identity.key);
        return CatalogProviderClient.library(context(),a).getBundle("entry");
    }
    @Test public void actualProviderPersistsSeparateMembershipAndReopenMetadata()throws Exception{
        CatalogLibraryStore.Entry e=entry(UUID.randomUUID().toString());
        try{
            assertTrue(set(e,false,true).getBoolean("favorite"));
            Bundle both=set(e,true,true);assertTrue(both.getBoolean("favorite"));assertTrue(both.getBoolean("following"));
            CatalogLibraryStore.Entry r=CatalogLibrary.decode(get(e));
            assertEquals(e.identity,r.identity);assertEquals(e.query,r.query);assertEquals(e.origin,r.origin);
            set(e,false,false);assertFalse(get(e).getBoolean("favorite"));assertTrue(get(e).getBoolean("following"));
            set(e,true,false);assertNull(get(e));
        }finally{set(e,false,false);set(e,true,false);}
    }
    @Test public void actualProviderPaginatesWithoutDuplicateOrLostRows()throws Exception{
        List<CatalogLibraryStore.Entry> fixtures=new ArrayList<>();String prefix=UUID.randomUUID().toString();
        try{
            for(int i=0;i<53;i++){CatalogLibraryStore.Entry e=entry(prefix+"-"+i);fixtures.add(e);set(e,false,true);}
            Set<String> keys=new HashSet<>();int offset=0,pages=0;
            do{
                Bundle a=new Bundle();a.putString("op","list");a.putString("list","favorite");a.putInt("offset",offset);
                Bundle r=CatalogProviderClient.library(context(),a);ArrayList<Bundle> rows=r.getParcelableArrayList("rows");
                assertTrue(rows.size()<=50);for(Bundle row:rows)assertTrue(keys.add(row.getString("identity")));
                offset=r.getInt("next");pages++;
            }while(offset>=0&&pages<45);
            assertEquals(-1,offset);for(CatalogLibraryStore.Entry e:fixtures)assertTrue(keys.contains(e.identity.key));
            assertTrue(pages>=2);
        }finally{for(CatalogLibraryStore.Entry e:fixtures)set(e,false,false);}
    }
    @Test public void actualProviderRejectsNativeAccountIdentity()throws Exception{
        Bundle a=new Bundle();a.putString("op","get");a.putString("identity","bilibili:subject:42");
        try{CatalogProviderClient.library(context(),a);fail();}catch(java.io.IOException expected){}
    }
}
