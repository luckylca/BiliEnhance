package io.github.luckylca.bilienhance.data.danmaku;

import org.json.*;
import org.junit.Test;
import java.io.IOException;
import java.util.*;
import static org.junit.Assert.*;

public final class DandanplaySourceTest {
    static JSONObject row(int id,String packed,String text)throws JSONException{return new JSONObject().put("cid",id).put("p",packed).put("m",text);}
    static JSONObject comments()throws JSONException{return new JSONObject().put("comments",new JSONArray()
            .put(row(1,"1.25,1,16777215,[BiliBili]fixture","Related comment"))
            .put(row(2,"2.50,5,255,fixture","Top comment"))
            .put(row(3,"3,4,65535,fixture","Bottom comment")));}
    static JSONObject episode(int id,String name,int number)throws JSONException{
        return new JSONObject().put("episodeId",id).put("episodeTitle",name).put("episodeNumber",Integer.toString(number)).put("airDate","2023-09-29");
    }
    static JSONObject work(int id,int year,JSONArray episodes)throws JSONException{
        if(episodes.length()>0)episodes.getJSONObject(0).put("airDate",year+"-09-29");
        return new JSONObject().put("animeId",id).put("animeTitle","Fixture Work").put("episodes",episodes);
    }
    static DandanplaySource.Request request(double sort,int local,String title){return new DandanplaySource.Request(
            Collections.singletonList("Fixture Work"),2023,sort,local,title,"2023-09-29");}
    @Test public void signsThePublishedPathWithCallerSuppliedApplicationConfiguration()throws Exception{
        assertEquals("QJfu9LcofAr/RNvgU9QdX3vDBBj1+U18wBrur/lb4WM=",DandanplaySource.signature("fixture-app",1700000000,"/api/v2/comment/123","fixture-secret"));
    }
    @Test(expected=IOException.class)public void queryIsNotPartOfTheSigningPath()throws Exception{
        DandanplaySource.signature("fixture-app",1,"/api/v2/comment/1?withRelated=true","fixture-secret");
    }
    @Test public void exactWorkYearAndEpisodeLeadToRelatedCommentsInTheProvidersOwnNamespace()throws Exception{
        List<String> calls=new ArrayList<>();
        DandanplaySource.Result result=DandanplaySource.fetch(request(1,1,"Opening"),path->{
            calls.add(path);
            if(path.startsWith("/api/v2/search/"))return new JSONObject().put("animes",new JSONArray().put(new JSONObject().put("animeId",123).put("animeTitle","Fixture Work")));
            if(path.equals("/api/v2/bangumi/123"))return new JSONObject().put("bangumi",work(123,2023,new JSONArray().put(episode(7788,"第1话 Opening",1))));
            assertEquals("/api/v2/comment/7788?chConvert=0&withRelated=true",path);return comments();
        });
        assertEquals(3,result.items.size());assertEquals(7788,result.episodeId);assertTrue(result.items.get(0).sourceId.startsWith("dandanplay:7788:"));
        assertEquals(1250,result.items.get(0).playTimeMillis);assertEquals(ThirdPartyDanmaku.Location.TOP,result.items.get(1).location);
        assertTrue(calls.get(0).contains("Fixture+Work"));
    }
    @Test public void sameNameInAnotherKnownYearDoesNotMatch()throws Exception{
        DandanplaySource.Result result=DandanplaySource.fetch(request(1,1,""),path->{
            if(path.startsWith("/api/v2/search/"))return new JSONObject().put("animes",new JSONArray().put(new JSONObject().put("animeId",1).put("animeTitle","Fixture Work")));
            assertEquals("/api/v2/bangumi/1",path);return new JSONObject().put("bangumi",work(1,2020,new JSONArray().put(episode(11,"第1话 Opening",1))));
        });assertEquals("no_match",result.status);
    }
    @Test public void ambiguousWorksAndIncompleteSearchFailClosed()throws Exception{
        DandanplaySource.Result ambiguous=DandanplaySource.fetch(request(1,1,""),path->{
            if(path.startsWith("/api/v2/search/"))return new JSONObject().put("animes",new JSONArray()
                    .put(new JSONObject().put("animeId",1).put("animeTitle","Fixture Work"))
                    .put(new JSONObject().put("animeId",2).put("animeTitle","Fixture Work")));
            int id=Integer.parseInt(path.substring(path.lastIndexOf('/')+1));return new JSONObject().put("bangumi",work(id,2023,new JSONArray().put(episode(id*10,"第1话 Opening",1))));
        });assertEquals("no_match",ambiguous.status);
        assertEquals("no_match",DandanplaySource.fetch(request(1,1,""),p->new JSONObject().put("hasMore",true)).status);
    }
    @Test public void splitSeasonCannotChooseBetweenLocalAndSeriesNumbersWithoutEpisodeEvidence()throws Exception{
        JSONObject work=work(1,2023,new JSONArray().put(episode(1,"第1话 First",1)).put(episode(13,"第13话 Return",13)));
        assertEquals(0,DandanplaySource.matchEpisode(work,request(13,1,"")));
        assertEquals(13,DandanplaySource.matchEpisode(work,request(13,1,"Return")));
    }
    @Test public void unknownYearDoesNotTriggerRemoteRequests()throws Exception{
        assertEquals("no_match",DandanplaySource.fetch(new DandanplaySource.Request(Collections.singletonList("x"),0,1,1,"",""),p->{throw new AssertionError();}).status);
    }
    @Test public void invalidRowsAreSkippedAndRemoteCountShortfallIsReported()throws Exception{
        JSONObject response=comments();response.getJSONArray("comments").put(row(4,"NaN,1,1,x","bad"))
                .put(row(5,"-1,1,1,x","bad")).put(row(6,"1,7,1,x","unsupported"))
                .put(row(7,"1,1,-1,x","bad"));response.put("count",20);
        DandanplaySource.Result result=DandanplaySource.comments(response,9);
        assertEquals(3,result.items.size());assertTrue(result.incomplete);
    }
    @Test(expected=IOException.class)public void serverFailureIsNotAnEmptySuccess()throws Exception{
        DandanplaySource.comments(new JSONObject().put("success",false).put("errorCode",1),1);
    }
}
