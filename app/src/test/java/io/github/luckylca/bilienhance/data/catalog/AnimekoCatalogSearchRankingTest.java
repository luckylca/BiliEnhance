package io.github.luckylca.bilienhance.data.catalog;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

public final class AnimekoCatalogSearchRankingTest {
    @Test public void largeIdentityPagesKeepLookAheadAndAdvanceByRawPageSize() throws Exception {
        JSONArray records = new JSONArray();
        for (int id = 1; id <= 200; id++)
            records.put(new JSONObject().put("id", id).put("name", "Title " + id));
        JSONObject response = new JSONObject().put("items", records);
        CatalogModels.Page<CatalogModels.Subject> page =
                AnimekoCatalogSource.parseSearchPage(199, 199, response, true);
        assertEquals(199, page.items.size());
        assertTrue(page.hasMore);
        assertEquals(398, page.nextOffset());

        JSONArray lastRecords = new JSONArray();
        lastRecords.put(new JSONObject().put("id", 201).put("name", "Title 201"));
        CatalogModels.Page<CatalogModels.Subject> last = AnimekoCatalogSource.parseSearchPage(
                398, 199, new JSONObject().put("items", lastRecords), true);
        assertFalse(last.hasMore);
        assertEquals(-1, last.nextOffset());
    }

    @Test public void keepsServerOrderAndPagesUntilEmpty() throws Exception {
        JSONArray records = new JSONArray()
                .put(new JSONObject().put("id", 321).put("name", "作品 第二季"))
                .put(new JSONObject().put("id", 123).put("name", "作品"));
        CatalogModels.Page<CatalogModels.Subject> page = AnimekoCatalogSource.parseSearchPage(
                0, 20, new JSONObject().put("items", records), false);
        assertEquals("321", page.items.get(0).identity.remoteKey);
        assertEquals("123", page.items.get(1).identity.remoteKey);
        assertEquals(20, page.nextOffset());
        assertFalse(AnimekoCatalogSource.parseSearchPage(
                20, 20, new JSONObject().put("items", new JSONArray()), false).hasMore);
    }
}
