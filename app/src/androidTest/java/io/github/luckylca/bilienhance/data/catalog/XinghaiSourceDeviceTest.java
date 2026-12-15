package io.github.luckylca.bilienhance.data.catalog;

import android.content.Context;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;
import androidx.test.platform.app.InstrumentationRegistry;
import java.util.*;
import org.junit.Test;
import static org.junit.Assert.*;

/** Explicit live regression for the user's exact work, not a claim about all sources. */
public final class XinghaiSourceDeviceTest {
    private Context context(){return InstrumentationRegistry.getInstrumentation().getTargetContext();}
    @Test public void catalogSearchIncludesTheExactPrologue() throws Exception {
        CatalogModels.Page<CatalogModels.Subject> page=CatalogProviderClient.search(context(),"animeko",
                "凡人修仙传 星海飞驰篇 序章",0,null);
        assertTrue(page.items.stream().anyMatch(s->s.identity.key.equals("animeko:subject:445681")));
    }
    @Test public void originalSourceFindsTheRequestedPrologue() throws Exception {
        CatalogIdentity subject=CatalogIdentity.fromSource("animeko","subject","445681");
        CatalogIdentity episode=CatalogIdentity.fromSource("animeko","episode","1233186");
        String route=UUID.randomUUID().toString().replace("-","");
        Bundle found=null;
        try {
            long end=SystemClock.elapsedRealtime()+65000;
            while(SystemClock.elapsedRealtime()<end) {
                Bundle scan=CatalogProviderClient.animekoSourceScan(context(),subject,episode,route,"snapshot","",false);
                ArrayList<Bundle> rows=scan.getParcelableArrayList("sources");
                if(rows!=null)for(Bundle row:rows)if(row.getString("source_key","").contains("dongman-gongheguo")) {
                    String state=row.getString("state","");
                    if(Set.of("ready","empty","error","timeout").contains(state)){found=row;break;}
                }
                if(found!=null)break;
                Thread.sleep(250);
            }
            assertNotNull("source did not finish",found);
            ArrayList<Bundle> variants=found.getParcelableArrayList("variants");
            Log.i("BiliCacheFixXinghai","baseline source="+found.getString("source")+" state="+found.getString("state")
                    +" detail="+found.getString("detail")+" candidates="+(variants==null?0:variants.size()));
            assertTrue("original source has no matching prologue: "+found.getString("detail"),variants!=null&&!variants.isEmpty());
            assertTrue(variants.stream().allMatch(v->v.getDouble("catalog_episode_sort")==73));
            assertTrue("source must identify the prologue by total sort or its explicit part label",
                    variants.stream().allMatch(v -> v.getDouble("source_episode_sort") == 73
                            || v.getDouble("source_episode_sort") == 1
                            && v.getString("source_episode_name", "").contains("序章")));
        } finally {CatalogProviderClient.animekoSourceScan(context(),subject,episode,route,"close","",false);}
    }
}
