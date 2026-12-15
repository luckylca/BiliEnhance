package io.github.luckylca.bilienhance.data.catalog;

import android.content.Context;
import android.os.Bundle;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/** Small normalized IPC protocol; never contains Bilibili account or media identifiers. */
public final class CatalogLibrary {
    private CatalogLibrary() { }
    public static Bundle handle(Context context, Bundle args) throws IOException {
        CatalogLibraryStore store = new CatalogLibraryStore(new File(context.getFilesDir(), "catalog-library-v1.properties"));
        String op = args.getString("op", ""); Bundle result = new Bundle(); result.putBoolean("ok", true);
        if ("list".equals(op)) {
            List<CatalogLibraryStore.Entry> rows = store.list(followList(args));
            int offset = Math.max(0, args.getInt("offset"));
            ArrayList<Bundle> page = new ArrayList<>();
            for (int i=offset;i<rows.size() && i<offset+50;i++) page.add(encode(rows.get(i)));
            result.putParcelableArrayList("rows", page); result.putInt("total", rows.size());
            result.putInt("next", offset+page.size()<rows.size() ? offset+page.size() : -1);
        } else if ("get".equals(op)) {
            CatalogLibraryStore.Entry row = store.get(CatalogLibraryStore.subject(args.getString("identity", "")));
            if (row != null) result.putBundle("entry", encode(row));
        } else if ("set".equals(op)) {
            Bundle entry = args.getBundle("entry");
            if (entry == null || !args.containsKey("selected")) throw new IllegalArgumentException("library set shape");
            result.putBundle("entry", encode(store.set(decode(entry), followList(args), args.getBoolean("selected"))));
        } else throw new IllegalArgumentException("library operation");
        return result;
    }
    private static boolean followList(Bundle args) {
        String list = args.getString("list", "");
        if (!"favorite".equals(list) && !"following".equals(list)) throw new IllegalArgumentException("library list");
        return "following".equals(list);
    }
    public static Bundle encode(CatalogLibraryStore.Entry e) {
        Bundle b=new Bundle(); b.putString("identity",e.identity.key); b.putString("title",e.title);
        b.putString("query",e.query); b.putString("source",e.sourceName); b.putString("source_title",e.sourceTitle);
        b.putString("origin",e.origin==null?"":e.origin.key); b.putBoolean("favorite",e.favorite);
        b.putBoolean("following",e.following); b.putLong("updated",e.updated); return b;
    }
    public static CatalogLibraryStore.Entry decode(Bundle b) {
        return new CatalogLibraryStore.Entry(b.getString("identity", ""),b.getString("title", ""),
                b.getString("query", ""),b.getString("source", ""),b.getString("source_title", ""),
                b.getString("origin", ""),b.getBoolean("favorite"),b.getBoolean("following"),b.getLong("updated"));
    }
}
