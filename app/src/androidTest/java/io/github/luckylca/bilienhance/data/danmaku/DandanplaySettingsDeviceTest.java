package io.github.luckylca.bilienhance.data.danmaku;

import android.content.*;
import android.os.Bundle;
import androidx.test.platform.app.InstrumentationRegistry;
import io.github.luckylca.bilienhance.data.catalog.CatalogProvider;
import java.io.*;
import java.util.UUID;
import org.junit.Test;
import static org.junit.Assert.*;

public final class DandanplaySettingsDeviceTest {
    @Test public void privateAtomicSettingsRetainSecretOnlyForTheSameApplication()throws Exception{
        Context context=InstrumentationRegistry.getInstrumentation().getTargetContext();
        File dir=new File(context.getCacheDir(),"dandan-settings-fixture-"+UUID.randomUUID());assertTrue(dir.mkdir());
        Context isolated=new ContextWrapper(context){@Override public File getNoBackupFilesDir(){return dir;}};
        try{
            assertFalse(DandanplaySettings.read(isolated).configured());
            DandanplaySettings.save(isolated,true,"fixture-app","fixture-secret",false);
            DandanplaySettings first=DandanplaySettings.read(isolated);assertTrue(first.enabled);assertTrue(first.configured());
            DandanplaySettings.save(isolated,true,"fixture-app","",false);
            assertEquals("fixture-secret",DandanplaySettings.read(isolated).secret);
            try{DandanplaySettings.save(isolated,true,"changed-app","",false);fail();}catch(IOException expected){ }
            assertEquals("fixture-app",DandanplaySettings.read(isolated).appId);
            DandanplaySettings.save(isolated,false,"","",true);assertFalse(DandanplaySettings.read(isolated).configured());
        }finally{for(String name:new String[]{"dandanplay-settings.json","dandanplay-settings.json.bak","dandanplay-settings.json.new"})new File(dir,name).delete();dir.delete();}
    }
    @Test public void publicModuleSettingsNeverReturnTheSavedSecret()throws Exception{
        Context context=InstrumentationRegistry.getInstrumentation().getTargetContext();
        Bundle result=context.getContentResolver().call(CatalogProvider.CONTENT_URI,"danmakuSettings",null,null);
        assertNotNull(result);assertTrue(result.getBoolean("ok"));assertFalse(result.containsKey("secret"));
    }
    @Test public void unconfiguredTransportStopsBeforeOpeningTheOfficialEndpoint()throws Exception{
        try{new DandanplayHttp(new DandanplaySettings(false,"","",0),null).get("/api/v2/comment/1?chConvert=0&withRelated=true");fail();}
        catch(IOException expected){assertEquals("dandanplay not configured",expected.getMessage());}
    }
    @Test public void credentialsCannotBeAttachedToAnArbitraryPathOrOrigin()throws Exception{
        for(String path:new String[]{"https://other.test/api/v2/comment/1","/api/v2/user","/api/v2/comment/1?redirect=https://other.test"}){
            try{new DandanplayHttp(new DandanplaySettings(true,"fixture-app","fixture-secret",0),null).get(path);fail();}
            catch(IOException expected){assertEquals("dandanplay path rejected",expected.getMessage());}
        }
    }
}
