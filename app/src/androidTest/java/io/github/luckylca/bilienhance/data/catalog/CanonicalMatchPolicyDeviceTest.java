package io.github.luckylca.bilienhance.data.catalog;

import static org.junit.Assert.*;

import org.junit.Test;
import java.util.Arrays;
import java.util.Collections;

public final class CanonicalMatchPolicyDeviceTest {
    @Test public void sourceIdentityCannotMapWithoutYearOrAcrossAmbiguity() {
        CatalogModels.Subject source = subject("animeko_src_senzhiwu-dongman", "site", "2023");
        CatalogModels.Subject standard = subject("animeko", "10", "2023-10-01");
        CatalogModels.Subject other = subject("animeko", "11", "2023-04-01");
        assertEquals(standard, CanonicalMatchPolicy.uniqueSubject(source,
                Collections.singletonList(standard), true));
        assertNull(CanonicalMatchPolicy.uniqueSubject(source, Arrays.asList(standard, other), true));
        assertNull(CanonicalMatchPolicy.uniqueSubject(subject(source.identity.provider, "site", ""),
                Collections.singletonList(standard), true));
    }

    private static CatalogModels.Subject subject(String provider, String id, String date) {
        return new CatalogModels.Subject(CatalogIdentity.fromSource(provider, "subject", id),
                "测试作品", "", "", "", date, "", 2, 12, 0);
    }
}
