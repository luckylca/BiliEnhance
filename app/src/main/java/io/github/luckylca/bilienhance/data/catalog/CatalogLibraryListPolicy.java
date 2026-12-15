package io.github.luckylca.bilienhance.data.catalog;

/** Adapter positions are distinct from native ViewModel indices. */
public final class CatalogLibraryListPolicy {
    private CatalogLibraryListPolicy() { }
    public static int nativePosition(int position,int savedCount) {
        if(position<0||savedCount<0||position<savedCount)return -1;
        return position-savedCount;
    }
    public static boolean acceptsTab(boolean following,String subTab) {
        if(following)return subTab==null||subTab.isEmpty()||"全部".equals(subTab)||"追番".equals(subTab);
        return subTab==null||subTab.isEmpty()||"全部".equals(subTab)||"视频".equals(subTab);
    }
}
