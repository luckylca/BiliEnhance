package io.github.luckylca.bilienhance.data.danmaku;

import android.os.CancellationSignal;
import android.os.SystemClock;
import org.json.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;

/** Fixed official origin. Credentials are attached only here, inside :catalog. */
public final class DandanplayHttp implements DandanplaySource.Transport {
    private final DandanplaySettings settings;
    private final CancellationSignal signal;
    private final long deadline=SystemClock.elapsedRealtime()+45000;
    public DandanplayHttp(DandanplaySettings settings,CancellationSignal signal){this.settings=settings;this.signal=signal;}
    @Override public JSONObject get(String path)throws IOException,JSONException{
        if(!settings.enabled||!settings.configured())throw new IOException("dandanplay not configured");
        if(!path.matches("/api/v2/(?:search/anime\\?keyword=[^#]*|bangumi/[0-9]+|comment/[0-9]+\\?chConvert=0&withRelated=true)"))
            throw new IOException("dandanplay path rejected");
        if(signal!=null)signal.throwIfCanceled();
        long remaining=deadline-SystemClock.elapsedRealtime();if(remaining<=0)throw new SocketTimeoutException("dandanplay deadline");
        URL url=new URL("https://api.dandanplay.net"+path);
        HttpURLConnection connection=(HttpURLConnection)url.openConnection();
        try{
            connection.setInstanceFollowRedirects(false);connection.setUseCaches(false);
            connection.setConnectTimeout((int)Math.min(8000,remaining));connection.setReadTimeout((int)Math.min(12000,remaining));
            connection.setRequestProperty("Accept","application/json");connection.setRequestProperty("Accept-Encoding","identity");
            connection.setRequestProperty("User-Agent","BiliCacheFix/1.563 (read-only danmaku)");
            long now=System.currentTimeMillis()/1000;
            connection.setRequestProperty("X-AppId",settings.appId);connection.setRequestProperty("X-Timestamp",Long.toString(now));
            connection.setRequestProperty("X-Signature",DandanplaySource.signature(settings.appId,now,url.getPath(),settings.secret));
            if(signal!=null)signal.setOnCancelListener(connection::disconnect);
            if(signal!=null)signal.throwIfCanceled();
            int status=connection.getResponseCode();if(status!=200)throw new IOException("dandanplay HTTP "+status);
            ByteArrayOutputStream body=new ByteArrayOutputStream();
            try(InputStream input=connection.getInputStream()){
                byte[] buffer=new byte[8192];int n;
                while((n=input.read(buffer))>=0){
                    if(signal!=null)signal.throwIfCanceled();
                    if(Thread.currentThread().isInterrupted())throw new InterruptedIOException();
                    if(SystemClock.elapsedRealtime()>=deadline)throw new SocketTimeoutException("dandanplay deadline");
                    if(body.size()+n>16*1024*1024)throw new IOException("dandanplay response limit");body.write(buffer,0,n);
                }
            }
            return new JSONObject(body.toString(StandardCharsets.UTF_8.name()));
        }finally{if(signal!=null)signal.setOnCancelListener(null);connection.disconnect();}
    }
}
