package io.github.luckylca.bilienhance.data.catalog;
import org.junit.Test;
import static org.junit.Assert.*;
public final class CatalogLibraryListPolicyTest {
    @Test public void savedRowsCannotEnterNativeExposureOrAccountActions(){
        assertEquals(-1,CatalogLibraryListPolicy.nativePosition(-1,2));
        assertEquals(-1,CatalogLibraryListPolicy.nativePosition(0,2));
        assertEquals(-1,CatalogLibraryListPolicy.nativePosition(1,2));
        assertEquals(0,CatalogLibraryListPolicy.nativePosition(2,2));
        assertEquals(20,CatalogLibraryListPolicy.nativePosition(22,2));
        assertEquals(0,CatalogLibraryListPolicy.nativePosition(0,0));
    }
    @Test public void animeDoesNotLeakIntoDramaCollectionsOrArticles(){
        assertTrue(CatalogLibraryListPolicy.acceptsTab(true,"全部"));
        assertTrue(CatalogLibraryListPolicy.acceptsTab(true,"追番"));
        assertFalse(CatalogLibraryListPolicy.acceptsTab(true,"追剧"));
        assertFalse(CatalogLibraryListPolicy.acceptsTab(true,"合集"));
        assertTrue(CatalogLibraryListPolicy.acceptsTab(false,"全部"));
        assertTrue(CatalogLibraryListPolicy.acceptsTab(false,"视频"));
        assertFalse(CatalogLibraryListPolicy.acceptsTab(false,"图文"));
    }
}
