package io.github.luckylca.bilienhance.data.catalog;

import org.junit.*;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;
import java.io.*;
import java.nio.file.Files;
import java.util.concurrent.*;

public final class CatalogLibraryStoreTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    private CatalogLibraryStore store() { return new CatalogLibraryStore(new File(temp.getRoot(),"library.properties")); }
    private CatalogLibraryStore.Entry entry(String id) {
        return new CatalogLibraryStore.Entry(id,"凡人修仙传 新年番","凡人修仙传","来源","原作品", "animeko:subject:406306",false,false,0);
    }
    @Test public void membershipPersistsAndListsAreIndependent() throws Exception {
        CatalogLibraryStore s=store(); CatalogLibraryStore.Entry e=entry("animeko:subject:406306");
        s.set(e,false,true);s.set(e,true,true);
        CatalogLibraryStore reopened=store(); assertTrue(reopened.get(e.identity).favorite);assertTrue(reopened.get(e.identity).following);
        reopened.set(e,false,false);assertEquals(0,s.list(false).size());assertEquals(1,s.list(true).size());
        reopened.set(e,true,false);assertNull(s.get(e.identity));assertEquals(0,s.list(true).size());
    }
    @Test public void repeatedSetDoesNotDuplicateAndProvidersStayDistinct() throws Exception {
        CatalogLibraryStore s=store();CatalogLibraryStore.Entry a=entry("animeko:subject:42"),b=entry("bangumi:subject:42");
        s.set(a,false,true);s.set(a,false,true);s.set(b,false,true);assertEquals(2,s.list(false).size());
        s.set(a,false,false);assertTrue(s.get(b.identity).favorite);assertNull(s.get(a.identity));
    }
    @Test public void opaqueSourceIdentityAndReopenContextSurvive() throws Exception {
        CatalogLibraryStore s=store();CatalogLibraryStore.Entry e=entry("animeko_src_senzhiwu-dongman:subject:show:opaque/一");
        s.set(e,true,true);CatalogLibraryStore.Entry r=store().list(true).get(0);
        assertEquals(e.identity,r.identity);assertEquals(e.origin,r.origin);assertEquals(e.query,r.query);
        assertEquals(e.sourceName,r.sourceName);assertEquals(e.sourceTitle,r.sourceTitle);assertEquals(e.title,r.title);
    }
    @Test public void concurrentDifferentListWritesRetainBoth() throws Exception {
        ExecutorService pool=Executors.newFixedThreadPool(2);
        try { CatalogLibraryStore.Entry e=entry("animeko:subject:42");
            Future<?> a=pool.submit(()->{try{store().set(e,false,true);}catch(IOException x){throw new RuntimeException(x);}});
            Future<?> b=pool.submit(()->{try{store().set(e,true,true);}catch(IOException x){throw new RuntimeException(x);}});
            a.get();b.get();assertTrue(store().get(e.identity).favorite);assertTrue(store().get(e.identity).following);
        } finally {pool.shutdownNow();}
    }
    @Test public void corruptStoreIsPreservedAndCannotBeOverwritten() throws Exception {
        File file=new File(temp.getRoot(),"library.properties");byte[] bytes="version=1\ncount=3\n".getBytes("UTF-8");
        Files.write(file.toPath(),bytes);
        try{store().set(entry("animeko:subject:42"),false,true);fail();}catch(IOException expected){}
        assertArrayEquals(bytes,Files.readAllBytes(file.toPath()));
    }
    @Test public void rejectsNativeIdsAndMissingSourceRouteContext() {
        for(String id:new String[]{"bilibili:subject:42","animeko:episode:42","unknown:subject:42"}) {
            try{entry(id);fail(id);}catch(IllegalArgumentException expected){}
        }
        try{new CatalogLibraryStore.Entry("animeko_src_senzhiwu-dongman:subject:42","name","","","","",false,false,0);fail();}
        catch(IllegalArgumentException expected){}
    }
}
