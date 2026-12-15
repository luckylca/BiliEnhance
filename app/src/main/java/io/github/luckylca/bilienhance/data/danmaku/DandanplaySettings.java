package io.github.luckylca.bilienhance.data.danmaku;

import android.content.Context;
import android.util.AtomicFile;
import org.json.JSONObject;
import java.io.*;
import java.nio.charset.StandardCharsets;

/** Module-private configuration, outside backups. Never returned through Bilibili IPC. */
public final class DandanplaySettings {
    public final boolean enabled;
    public final String appId,secret;
    public final long revision;
    public DandanplaySettings(boolean enabled,String appId,String secret,long revision){
        this.enabled=enabled;this.appId=appId;this.secret=secret;this.revision=revision;
    }
    private static AtomicFile file(Context context){return new AtomicFile(new File(context.getNoBackupFilesDir(),"dandanplay-settings.json"));}
    public static synchronized DandanplaySettings read(Context context){
        try(InputStream input=file(context).openRead()){
            ByteArrayOutputStream bytes=new ByteArrayOutputStream();byte[] buffer=new byte[1024];int n;
            while((n=input.read(buffer))>=0){if(bytes.size()+n>4096)throw new IOException();bytes.write(buffer,0,n);}
            JSONObject value=new JSONObject(bytes.toString("UTF-8"));
            return new DandanplaySettings(value.optBoolean("enabled"),value.optString("app_id"),value.optString("secret"),value.optLong("revision"));
        }catch(Exception absent){return new DandanplaySettings(false,"","",0);}
    }
    public boolean configured(){return appId.matches("[A-Za-z0-9._-]{1,128}")&&secret.matches("[\\x21-\\x7e]{1,512}");}
    public static synchronized void save(Context context,boolean enabled,String appId,String newSecret,boolean clear)throws IOException{
        DandanplaySettings old=read(context);
        String secret=clear?"":newSecret.isEmpty()&&old.appId.equals(appId)?old.secret:newSecret;
        DandanplaySettings next=new DandanplaySettings(enabled,appId,secret,Math.max(System.currentTimeMillis(),old.revision+1));
        if(!appId.isEmpty()&&!appId.matches("[A-Za-z0-9._-]{1,128}")
                ||!secret.isEmpty()&&!secret.matches("[\\x21-\\x7e]{1,512}"))throw new IOException("invalid application configuration");
        if(enabled&&!next.configured())throw new IOException("AppId/AppSecret required");
        AtomicFile file=file(context);FileOutputStream output=null;
        try{
            byte[] data=new JSONObject().put("enabled",enabled).put("app_id",appId).put("secret",secret).put("revision",next.revision)
                    .toString().getBytes(StandardCharsets.UTF_8);
            output=file.startWrite();output.write(data);file.finishWrite(output);
        }catch(Exception error){if(output!=null)file.failWrite(output);throw new IOException("danmaku settings unavailable");}
    }
}
