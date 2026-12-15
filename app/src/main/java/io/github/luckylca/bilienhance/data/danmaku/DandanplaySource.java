package io.github.luckylca.bilienhance.data.danmaku;

import org.json.*;
import java.io.*;
import java.math.BigDecimal;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.Normalizer;
import java.util.*;
import java.util.regex.*;

/** Independent reader of the published v2 API. No application credentials are bundled. */
public final class DandanplaySource {
    public interface Transport { JSONObject get(String path) throws IOException, JSONException; }
    public static final int MAX_ITEMS = 10000;
    public static final class Request {
        public final Set<String> titles;
        public final Map<String,String> queries=new LinkedHashMap<>();
        public final int year, localNumber;
        public final double sort;
        public final String episodeTitle, episodeDate;
        public Request(Collection<String> titles, int year, double sort, int localNumber, String episodeTitle, String episodeDate) {
            this.titles=new LinkedHashSet<>(); for(String title:titles)if(!key(title).isEmpty()){
                this.titles.add(key(title)); if(queries.size()<4)queries.putIfAbsent(key(title),title.trim());
            }
            this.year=year;this.sort=sort;this.localNumber=localNumber;
            this.episodeTitle=key(episodeTitle);this.episodeDate=episodeDate==null?"":episodeDate;
        }
    }
    public static final class Result {
        public final List<ThirdPartyDanmaku> items;
        public final String status;
        public final long episodeId;
        public final boolean incomplete;
        public Result(List<ThirdPartyDanmaku> items,String status,long episodeId,boolean incomplete) {
            this.items=Collections.unmodifiableList(items);this.status=status;this.episodeId=episodeId;this.incomplete=incomplete;
        }
    }
    private DandanplaySource() { }

    public static String signature(String appId, long timestamp, String path, String secret) throws IOException {
        if(!path.startsWith("/api/v2/")||path.contains("?")||path.contains("#"))throw new IOException("invalid signing path");
        try {return Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256")
                .digest((appId+timestamp+path+secret).getBytes(StandardCharsets.UTF_8)));}
        catch(java.security.NoSuchAlgorithmException error){throw new IOException("SHA-256 unavailable",error);}
    }

    public static Result fetch(Request request,Transport transport) throws IOException,JSONException {
        if(request.year<1900||request.titles.isEmpty())return noMatch();
        LinkedHashMap<Long,JSONObject> matches=new LinkedHashMap<>();
        Set<Long> visited=new HashSet<>();
        for(String title:request.queries.values()) {
            JSONObject search=transport.get("/api/v2/search/anime?keyword="+URLEncoder.encode(title,"UTF-8"));
            success(search);
            if(search.optBoolean("hasMore"))return noMatch();
            JSONArray candidates=search.optJSONArray("animes");
            if(candidates==null)continue;
            if(candidates.length()>50)throw new IOException("dandan search limit");
            for(int i=0;i<candidates.length();i++) {
                JSONObject candidate=candidates.optJSONObject(i);
                if(candidate==null||!request.titles.contains(key(candidate.optString("animeTitle"))))continue;
                long id=candidate.optLong("animeId");if(id<=0||!visited.add(id))continue;
                if(visited.size()>8)throw new IOException("dandan candidate limit");
                JSONObject detail=transport.get("/api/v2/bangumi/"+id);success(detail);
                JSONObject work=detail.optJSONObject("bangumi");
                if(work!=null&&!detail.optBoolean("hasMore")&&work.optLong("animeId",id)==id
                        &&request.titles.contains(key(work.optString("animeTitle")))&&firstYear(work)==request.year)
                    matches.put(id,work);
            }
        }
        // Exact normalized titles and a known year must identify one work. No cross-provider numeric-ID reuse.
        if(matches.size()!=1)return noMatch();
        long episode=matchEpisode(matches.values().iterator().next(),request);
        if(episode<=0)return noMatch();
        return comments(transport.get("/api/v2/comment/"+episode+"?chConvert=0&withRelated=true"),episode);
    }

    static Result noMatch(){return new Result(new ArrayList<>(),"no_match",0,false);}
    static void success(JSONObject response)throws IOException {
        if(!response.optBoolean("success",true)||response.optInt("errorCode",0)!=0)throw new IOException("dandan API rejected");
    }
    static int firstYear(JSONObject work) {
        JSONArray episodes=work.optJSONArray("episodes");int first=0;
        if(episodes!=null)for(int i=0;i<episodes.length();i++){
            JSONObject episode=episodes.optJSONObject(i);if(episode==null)continue;
            String date=episode.optString("airDate");if(!date.matches("[12][0-9]{3}-[0-9]{2}-[0-9]{2}.*"))continue;
            int year=Integer.parseInt(date.substring(0,4));if(first==0||year<first)first=year;
        }
        return first;
    }
    static long matchEpisode(JSONObject work,Request request) {
        JSONArray episodes=work.optJSONArray("episodes");if(episodes==null||episodes.length()>5000)return 0;
        LinkedHashSet<Long> title=new LinkedHashSet<>(),number=new LinkedHashSet<>();
        for(int i=0;i<episodes.length();i++){
            JSONObject episode=episodes.optJSONObject(i);if(episode==null)continue;
            long id=episode.optLong("episodeId");if(id<=0)continue;
            String name=episode.optString("episodeTitle");
            String bare=name.replaceFirst("^(?:第\\s*)?[0-9]+(?:\\.[0-9]+)?\\s*(?:集|话|話|[.、:：])\\s*","");
            if(!request.episodeTitle.isEmpty()&&request.episodeTitle.equals(key(bare)))title.add(id);
            double ordinal=number(episode.optString("episodeNumber"));
            if(!Double.isFinite(ordinal)){
                Matcher prefix=Pattern.compile("^(?:第\\s*)?([0-9]+(?:\\.[0-9]+)?)\\s*(?:集|话|話|[.、:：]|$)").matcher(name);
                if(prefix.find())ordinal=number(prefix.group(1));
            }
            if(Double.isFinite(ordinal)&&(Math.abs(ordinal-request.sort)<0.0001
                    ||request.localNumber>0&&ordinal==request.localNumber))number.add(id);
        }
        if(title.size()==1)return title.iterator().next();
        if(title.size()>1)return 0;
        // Differing series/local candidates are ambiguous without an exact episode title.
        return number.size()==1?number.iterator().next():0;
    }
    static double number(String text){try{return Double.parseDouble(text);}catch(RuntimeException bad){return Double.NaN;}}
    static String key(String value){return Normalizer.normalize(value==null?"":value,Normalizer.Form.NFKC)
            .toLowerCase(Locale.ROOT).replaceAll("[\\p{P}\\p{Z}\\s]","");}

    static Result comments(JSONObject response,long episode)throws IOException,JSONException {
        success(response);JSONArray rows=response.optJSONArray("comments");
        if(rows==null)throw new IOException("dandan comments missing");
        List<ThirdPartyDanmaku> result=new ArrayList<>();Set<String> ids=new HashSet<>();boolean incomplete=false;
        if(rows.length()>200000)throw new IOException("dandan response row limit");
        for(int i=0;i<rows.length();i++){
            JSONObject row=rows.optJSONObject(i);if(row==null)continue;
            String text=row.optString("m").trim(),cid=row.optString("cid"),packed=row.optString("p");
            String[] fields=packed.split(",",4);
            if(fields.length!=4||cid.isEmpty()||cid.length()>100||text.isEmpty()||text.length()>512)continue;
            try {
                long time=new BigDecimal(fields[0]).movePointRight(3).longValueExact();
                int color=Integer.parseInt(fields[2]);
                ThirdPartyDanmaku.Location location="1".equals(fields[1])?ThirdPartyDanmaku.Location.NORMAL
                        :"4".equals(fields[1])?ThirdPartyDanmaku.Location.BOTTOM:"5".equals(fields[1])?ThirdPartyDanmaku.Location.TOP:null;
                if(time<0||time>86400000||color<0||color>0xffffff||location==null)continue;
                String id="dandanplay:"+episode+":"+cid;
                if(ids.add(id))result.add(new ThirdPartyDanmaku(id,"",time,color,text,location));
            }catch(NumberFormatException|ArithmeticException bad){ }
        }
        result.sort(Comparator.comparingLong(item->item.playTimeMillis));
        if(result.size()>MAX_ITEMS){incomplete=true;result=new ArrayList<>(result.subList(0,MAX_ITEMS));}
        incomplete|=response.optInt("count",rows.length())>rows.length();
        return new Result(result,"ready",episode,incomplete);
    }
}
