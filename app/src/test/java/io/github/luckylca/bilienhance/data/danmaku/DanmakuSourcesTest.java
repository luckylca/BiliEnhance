package io.github.luckylca.bilienhance.data.danmaku;

import org.junit.Test;
import java.io.*;
import java.util.*;
import static org.junit.Assert.*;

public final class DanmakuSourcesTest {
    static DanmakuSources.SourceResult data(String text)throws IOException{
        return new DanmakuSources.SourceResult(DanmakuWindowLoader.load((from,to)->new DanmakuWindowLoader.Window(
                Collections.singletonList(new ThirdPartyDanmaku("same-id","",1000,0xffffff,text,ThirdPartyDanmaku.Location.NORMAL)),false,0),2000),"ready");
    }
    @Test public void relatedSourceAddsRowsAndTheFirstSourceIsDeliveredBeforeTheSecondFinishes()throws Exception{
        List<DanmakuSources.Result> updates=new ArrayList<>();
        DanmakuSources.Result result=DanmakuSources.load(source->{
            if(source.equals("dandanplay"))assertEquals(1,updates.get(0).items.size());return data(source);
        },updates::add);
        assertEquals(2,result.items.size());assertNotEquals(result.items.get(0).sourceId,result.items.get(1).sourceId);
        assertEquals(Integer.valueOf(1),result.counts.get("animeko"));assertEquals(Integer.valueOf(1),result.counts.get("dandanplay"));
    }
    @Test public void eitherSourceCanFailWithoutDiscardingTheOther()throws Exception{
        for(String failing:new String[]{"animeko","dandanplay"}){
            DanmakuSources.Result result=DanmakuSources.load(source->{if(source.equals(failing))throw new IOException();return data(source);},null);
            assertEquals(1,result.items.size());assertTrue(result.incomplete);assertEquals("unavailable",result.statuses.get(failing));
        }
    }
    @Test(expected=IOException.class)public void allFailuresAreNotAnEmptySuccess()throws Exception{
        DanmakuSources.load(s->{throw new IOException();},null);
    }
    @Test public void missingConfigurationDoesNotTurnTheOnlyActiveSourcesFailureIntoAnEmptySuccess()throws Exception{
        List<DanmakuSources.Result> updates=new ArrayList<>();
        try{
            DanmakuSources.load(source->{
                if(source.equals("animeko"))throw new IOException();
                return new DanmakuSources.SourceResult(DanmakuWindowLoader.load((f,t)->new DanmakuWindowLoader.Window(Collections.emptyList(),false,0),1),"unconfigured");
            },updates::add);fail();
        }catch(IOException expected){assertTrue(updates.isEmpty());}
    }
    @Test public void interruptionDoesNotStartTheSecondSource()throws Exception{
        List<String> called=new ArrayList<>();
        try{DanmakuSources.load(s->{called.add(s);throw new InterruptedIOException();},null);fail();}
        catch(InterruptedIOException expected){assertEquals(Collections.singletonList("animeko"),called);}
    }
}
