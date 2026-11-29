package com.tailorshop.counter;

import android.app.job.*;
import android.content.*;
import android.net.*;
import android.os.*;
import android.util.AtomicFile;

import org.json.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/** Owner-requested support upload. One immutable, durable batch; never modifies order or message queues. */
public final class WifiDiagnostics extends JobService {
    private static final int JOB=28671;
    private static final int NIGHT=28672;
    private static final java.util.concurrent.ExecutorService lane=Executors.newSingleThreadExecutor();
    public static volatile boolean foreground;
    static String[] connection(Context c)throws Exception{
        JSONObject f=new JSONObject(new String(java.nio.file.Files.readAllBytes(new File(c.getFilesDir(),"finish-config.json").toPath()),StandardCharsets.UTF_8));
        String url=f.getString("url"),secret=f.getString("secret");
        if(!url.startsWith("https://script.google.com/macros/s/")||!url.endsWith("/exec")||secret.isEmpty())throw new IOException("support server unavailable");
        return new String[]{url,secret};
    }
    static JSONObject snapshot(Context c)throws Exception{
        JSONArray events=com.tailoring24.diagnostics.OperationTrace.supportEvents();
        while(events.length()>296)events.remove(0);
        events.put(LookupDiagnostics.summary(c));
        events.put(VisibleReplyDiagnostics.summary(c));
        JSONObject metrics=new JSONObject(),queues=new JSONObject();boolean incomplete=false;
        for(String name:new String[]{"finish-queue.json","pickup-queue.json"}){
            File f=new File(c.getFilesDir(),name);String key=name.startsWith("finish")?"finish_queue":"pickup_queue";
            if(!f.exists()){metrics.put(key,0);continue;}
            try{if(f.length()>8*1024*1024)throw new IOException();JSONArray data=new JSONArray(new String(java.nio.file.Files.readAllBytes(f.toPath()),StandardCharsets.UTF_8));metrics.put(key,data.length());SofiaQueueHealth.collect(data,name.startsWith("finish"),queues);}
            catch(Exception e){incomplete=true;metrics.put(key,-1);}
        }
        File cache=new File(c.getFilesDir(),"orders-cache-v1.json");metrics.put("cache_bytes",cache.exists()?cache.length():0);
        events.put(new JSONObject().put("at",System.currentTimeMillis()).put("stage","sofia_support_state").put("outcome",incomplete?"local_unreadable":"observed").put("ref","").put("value",0).put("metrics",metrics));
        events.put(new JSONObject().put("at",System.currentTimeMillis()).put("stage","sofia_queue_health").put("outcome",incomplete?"local_unreadable":"observed").put("ref","").put("value",0).put("metrics",queues));
        return new JSONObject().put("records",new JSONArray()).put("events",events).put("truncated",incomplete).put("captureState",incomplete?"LOCAL_UNREADABLE":"OK").put("waiting",Math.max(0,queues.optInt("finish_pending"))+Math.max(0,queues.optInt("pickup_pending")));
    }
    static JSONObject post(String url,JSONObject body)throws Exception{
        java.net.HttpURLConnection conn=(java.net.HttpURLConnection)new java.net.URL(url).openConnection();
        conn.setConnectTimeout(15000);conn.setReadTimeout(45000);conn.setRequestMethod("POST");conn.setDoOutput(true);conn.setInstanceFollowRedirects(false);conn.setRequestProperty("Content-Type","application/json");
        try{
            try(java.io.OutputStream out=conn.getOutputStream()){out.write(body.toString().getBytes(StandardCharsets.UTF_8));}
            int status=conn.getResponseCode();
            if(status>=300&&status<400){String redirect=conn.getHeaderField("Location");if(redirect==null||!redirect.startsWith("https://script.googleusercontent.com/"))throw new IOException("untrusted redirect");conn.disconnect();conn=(java.net.HttpURLConnection)new java.net.URL(redirect).openConnection();conn.setConnectTimeout(15000);conn.setReadTimeout(45000);}
            if(conn.getResponseCode()!=200)throw new IOException("support reply unavailable");
            try(java.io.InputStream in=conn.getInputStream()){java.io.ByteArrayOutputStream out=new java.io.ByteArrayOutputStream();byte[] buf=new byte[4096];int n;while((n=in.read(buf))!=-1){if(out.size()+n>65536)throw new IOException("support reply oversized");out.write(buf,0,n);}return new JSONObject(out.toString("UTF-8"));}
        }finally{conn.disconnect();}
    }
    private static AtomicFile file(Context c){return new AtomicFile(new File(c.getFilesDir(),"wifi-diagnostics-pending.json"));}
    private static String install(Context c){
        android.content.SharedPreferences p=c.getSharedPreferences("wifi-diagnostics",0);
        String id=p.getString("install","");
        if(id.isEmpty()){id=UUID.randomUUID().toString();if(!p.edit().putString("install",id).commit())throw new IllegalStateException("diagnostic identity not saved");}
        return id;
    }
    public static String status(Context c){return c.getSharedPreferences("wifi-diagnostics",0).getString("status","No diagnostic report sent yet.");}
    public static boolean automatic(Context c){return c.getSharedPreferences("wifi-diagnostics",0).getBoolean("automatic",true);}
    public static void automatic(Context c,boolean on){c.getSharedPreferences("wifi-diagnostics",0).edit().putBoolean("automatic",on).commit();
        JobScheduler js=(JobScheduler)c.getSystemService(JOB_SCHEDULER_SERVICE);if(js!=null){js.cancel(NIGHT);try{JSONObject q=read(c);if(!on&&q!=null&&!q.optBoolean("manual",true))js.cancel(JOB);}catch(Exception ignored){}}scheduleNight(c);}
    private static void status(Context c,String text){c.getSharedPreferences("wifi-diagnostics",0).edit().putString("status",text).commit();}
    private static boolean wifi(Context c){ConnectivityManager m=(ConnectivityManager)c.getSystemService(CONNECTIVITY_SERVICE);NetworkCapabilities n=m==null?null:m.getNetworkCapabilities(m.getActiveNetwork());return n!=null&&n.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)&&n.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);}
    private static void save(Context c,JSONObject value)throws Exception{
        AtomicFile f=file(c);FileOutputStream out=f.startWrite();try{out.write(value.toString().getBytes(StandardCharsets.UTF_8));f.finishWrite(out);}catch(Exception e){f.failWrite(out);throw e;}
    }
    private static JSONObject read(Context c)throws Exception{
        AtomicFile f=file(c);if(!f.getBaseFile().exists())return null;
        if(f.getBaseFile().length()>8*1024*1024)throw new IOException("diagnostic batch too large");
        return new JSONObject(new String(f.readFully(),StandardCharsets.UTF_8));
    }
    static String hash(String text)throws Exception{byte[] h=MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));StringBuilder s=new StringBuilder();for(byte b:h)s.append(String.format(Locale.ROOT,"%02x",b&255));return s.toString();}
    static JSONArray packets(JSONObject snapshot,String batch,String device,String app,long build,long now)throws Exception{
        return com.tailoring24.diagnostics.SupportPackets.pack(snapshot,batch,device,app,build,now,Build.MANUFACTURER+" "+Build.MODEL);
    }

    /** Called only by Send diagnostics. A pending batch is retried, never silently replaced. */
    public static void send(Context context,Consumer<String> done){
        Context c=context.getApplicationContext();lane.execute(()->{
            try{
                JSONObject queue=read(c);
                if(queue!=null){queue.put("manual",true);save(c,queue);}
                if(queue==null){
                    String[] server=connection(c);if(server[0].isEmpty()||server[1].isEmpty())throw new IOException("server not configured");
                    JSONObject snapshot=snapshot(c);
                    snapshot=com.tailoring24.diagnostics.SupportHealth.append(c,snapshot,true,automatic(c),System.currentTimeMillis());
                    long build=c.getPackageManager().getPackageInfo(c.getPackageName(),0).getLongVersionCode();
                    String batch=UUID.randomUUID().toString();
                    queue=new JSONObject().put("batch",batch).put("next",0).put("manual",true).put("packets",packets(snapshot,batch,install(c),c.getPackageName(),build,System.currentTimeMillis()));
                    save(c,queue);com.tailoring24.diagnostics.SupportHealth.prepared(c,true,System.currentTimeMillis());
                }
                drain(c);schedule(c);
            }catch(Exception e){status(c,"Diagnostics not sent. Saved order data is unchanged; retry Send diagnostics.");schedule(c);}
            new Handler(Looper.getMainLooper()).post(()->done.accept(status(c)));
        });
    }
    private static boolean drain(Context c){
        boolean diagnosticManual=true;
        try{
            JSONObject q=read(c);if(q==null)return false;diagnosticManual=q.optBoolean("manual",true);
            if(!q.optBoolean("manual",true)&&!automatic(c)){status(c,"Automatic diagnostics off; pending report retained.");return true;}
            if(!q.optBoolean("manual",true)&&(com.tailoring24.diagnostics.DiagnosticWindow.at(System.currentTimeMillis()).getHour()<19
                    ||foreground)){status(c,"Nightly diagnostics saved — waiting until after 7 PM and the app is idle.");return true;}
            if(!wifi(c)){com.tailoring24.diagnostics.SupportHealth.blocked(c,diagnosticManual,7,System.currentTimeMillis());status(c,"Diagnostics saved — waiting for Wi-Fi.");return true;}
            String[] server=connection(c);JSONArray parts=q.getJSONArray("packets");
            for(int i=q.getInt("next");i<parts.length();i++){
                JSONObject p=parts.getJSONObject(i);String payload=p.getString("payload"),expected=p.getString("hash");
                com.tailoring24.diagnostics.SupportHealth.uploadAttempt(c,System.currentTimeMillis());
                JSONObject reply=post(server[0],new JSONObject().put("mode","device_diagnostics").put("secret",server[1]).put("payload",payload).put("hash",expected));
                if(!reply.optBoolean("ok")||!"persisted".equals(reply.optString("result"))||!expected.equals(reply.optString("hash"))
                        ||!q.getString("batch").equals(reply.optString("batch"))||reply.optInt("part",-1)!=i)throw new IOException("diagnostic acknowledgement not verified");
                if(i==parts.length()-1&&!reply.optBoolean("complete"))throw new IOException("complete diagnostic report not confirmed");
                q.put("next",i+1);save(c,q);
            }
            com.tailoring24.diagnostics.SupportHealth.received(c,diagnosticManual,System.currentTimeMillis());
            status(c,"Diagnostics received ✓ — report "+q.getString("batch")+" ("+parts.length()+" parts).");file(c).delete();return false;
        }catch(Exception e){com.tailoring24.diagnostics.SupportHealth.uploadFailed(c,System.currentTimeMillis());com.tailoring24.diagnostics.SupportHealth.blocked(c,diagnosticManual,8,System.currentTimeMillis());status(c,"Diagnostics waiting — server receipt not confirmed. Will retry over Wi-Fi.");return true;}
    }
    public static void resume(Context c){Context app=c.getApplicationContext();scheduleNight(app);lane.execute(()->{if(file(app).getBaseFile().exists()){drain(app);schedule(app);}});}
    private static void schedule(Context c){
        if(!file(c).getBaseFile().exists())return;
        long delay=0;try{JSONObject q=read(c);if(q!=null&&!q.optBoolean("manual",true)&&!automatic(c))return;if(q!=null&&!q.optBoolean("manual",true)&&com.tailoring24.diagnostics.DiagnosticWindow.at(System.currentTimeMillis()).getHour()<19)
            delay=com.tailoring24.diagnostics.DiagnosticWindow.delay(System.currentTimeMillis(),"");}catch(Exception ignored){}
        JobScheduler js=(JobScheduler)c.getSystemService(JOB_SCHEDULER_SERVICE);if(js!=null&&js.getPendingJob(JOB)==null)js.schedule(new JobInfo.Builder(JOB,new ComponentName(c,WifiDiagnostics.class))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED).setMinimumLatency(delay).setPersisted(true).setBackoffCriteria(30000,JobInfo.BACKOFF_POLICY_EXPONENTIAL).build());
    }
    private static void scheduleNight(Context c){scheduleNight(c,false);}
    private static void scheduleNight(Context c,boolean replace){
        if(!automatic(c))return;JobScheduler js=(JobScheduler)c.getSystemService(JOB_SCHEDULER_SERVICE);if(js==null||(!replace&&js.getPendingJob(NIGHT)!=null))return;
        long delay=com.tailoring24.diagnostics.DiagnosticWindow.delay(System.currentTimeMillis(),c.getSharedPreferences("wifi-diagnostics",0).getString("last_day",""));
        int diagnosticSchedule=js.schedule(new JobInfo.Builder(NIGHT,new ComponentName(c,WifiDiagnostics.class)).setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
                .setMinimumLatency(delay).setPersisted(true).setBackoffCriteria(600000,JobInfo.BACKOFF_POLICY_EXPONENTIAL).build());
        if(diagnosticSchedule==JobScheduler.RESULT_SUCCESS)com.tailoring24.diagnostics.SupportHealth.scheduled(c,System.currentTimeMillis(),System.currentTimeMillis()+delay);
        else com.tailoring24.diagnostics.SupportHealth.blocked(c,false,10,System.currentTimeMillis());
    }
    private static boolean night(Context c){
        com.tailoring24.diagnostics.SupportHealth.nightAttempt(c,System.currentTimeMillis(),automatic(c),foreground,c.getSharedPreferences("wifi-diagnostics",0).getString("last_day",""));
        if(!automatic(c))return false;long now=System.currentTimeMillis();android.content.SharedPreferences pref=c.getSharedPreferences("wifi-diagnostics",0);
        if(!com.tailoring24.diagnostics.DiagnosticWindow.allowed(now,foreground,pref.getString("last_day","")))return false;
        try{
            if(read(c)!=null){com.tailoring24.diagnostics.SupportHealth.blocked(c,false,6,now);drain(c);schedule(c);return true;}
            String[] server=connection(c);if(server[0].isEmpty()||server[1].isEmpty()){com.tailoring24.diagnostics.SupportHealth.blocked(c,false,5,now);return true;}
            JSONObject snapshot=snapshot(c);
            snapshot=com.tailoring24.diagnostics.SupportHealth.append(c,snapshot,false,automatic(c),now);
            long build=c.getPackageManager().getPackageInfo(c.getPackageName(),0).getLongVersionCode();String batch=UUID.randomUUID().toString();
            save(c,new JSONObject().put("batch",batch).put("next",0).put("manual",false).put("packets",packets(snapshot,batch,install(c),c.getPackageName(),build,now)));
            com.tailoring24.diagnostics.SupportHealth.prepared(c,false,System.currentTimeMillis());
            if(!pref.edit().putString("last_day",com.tailoring24.diagnostics.DiagnosticWindow.at(now).toLocalDate().toString()).commit())return true;
            drain(c);schedule(c);return false;
        }catch(Exception e){com.tailoring24.diagnostics.SupportHealth.blocked(c,false,9,System.currentTimeMillis());status(c,"Nightly diagnostics could not be prepared. Order data is unchanged.");return true;}
    }
    @Override public boolean onStartJob(JobParameters p){lane.execute(()->{Context c=getApplicationContext();
        boolean again=p.getJobId()==NIGHT?night(c):drain(c);jobFinished(p,again);
        if(p.getJobId()==NIGHT&&!again)scheduleNight(c,true);
    });return true;}
    @Override public boolean onStopJob(JobParameters p){return true;}
}
