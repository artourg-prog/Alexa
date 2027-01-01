package com.tailoring24.updates;

import android.app.*;
import android.app.job.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.net.*;
import android.os.*;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/** Read-only version discovery. Never downloads APKs, installs, or touches business queues. */
public final class UpdateAvailability {
    public static final String PREFS="update-availability", CHANNEL="available_updates";
    static final int ID=241212, JOB=241213;
    /** 116 (review 8197725208, Art 8174380363: no periodic polling): a look when the app opens, at most once an hour; no background job. */
    static final long PERIOD=60*60_000L;
    static final AtomicBoolean busy=new AtomicBoolean();
    static final java.util.concurrent.ExecutorService lane=Executors.newSingleThreadExecutor();
    public static final class Offer {
        public final long code; public final String version;
        public Offer(long code,String version){this.code=code;this.version=version==null?"":version;}
    }
    private UpdateAvailability(){}
    static android.content.SharedPreferences prefs(Context c){return c.getSharedPreferences(PREFS,0);}
    public static long installed(Context c){try{return c.getPackageManager().getPackageInfo(c.getPackageName(),0).getLongVersionCode();}catch(Exception e){return Long.MAX_VALUE;}}
    static String label(Context c){return c.getApplicationInfo().loadLabel(c.getPackageManager()).toString();}
    /** 118 (Art 8200192790): updates over Wi-Fi AND mobile data. Any validated internet connection, whatever its transport.
     *  120 (finding 1): after the shop's final word, any connection with internet: the shop's storage answers or it doesn't. */
    static boolean online(Context c){return com.tailorshop.counter.SwitchDay.online(c);}
    static String probeClass(Context c)throws Exception{return c.getPackageManager().getApplicationInfo(c.getPackageName(),PackageManager.GET_META_DATA).metaData.getString("com.tailoring24.updates.PROBE");}
    static Offer fetch(Context c)throws Exception{return (Offer)Class.forName(probeClass(c)).getMethod("probe",Context.class).invoke(null,c);}
    static void clearInstalled(Context c){long code=prefs(c).getLong("code",0);if(code>0&&code<=installed(c))accept(c,new Offer(0,""));}
    /** Call only after an authoritative, channel-validated version reply. Failure leaves the prior offer intact. */
    public static void accept(Context c,Offer offer){
        if(offer==null)return;
        NotificationManager nm=c.getSystemService(NotificationManager.class);
        if(offer.code<=installed(c)){
            prefs(c).edit().remove("code").remove("version").apply();if(nm!=null)nm.cancel(ID);return;
        }
        prefs(c).edit().putLong("code",offer.code).putString("version",offer.version).apply();
        if(nm==null)return;
        NotificationChannel channel=new NotificationChannel(CHANNEL,"Updates available",NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("New app versions ready to install");channel.setSound(null,null);channel.enableVibration(false);channel.setShowBadge(true);nm.createNotificationChannel(channel);
        Intent open=new Intent(c,UpdateReadyActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        PendingIntent tap=PendingIntent.getActivity(c,ID,open,PendingIntent.FLAG_UPDATE_CURRENT|PendingIntent.FLAG_IMMUTABLE);
        try{nm.notify(ID,new Notification.Builder(c,CHANNEL).setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(label(c)+" update available").setContentText("Version "+offer.version+" — tap for update details")
            .setContentIntent(tap).setOnlyAlertOnce(true).setShowWhen(false).setAutoCancel(false).setCategory(Notification.CATEGORY_STATUS).build());}
        catch(SecurityException ignored){/* In-app fallback on the next resume; never break working screens. */}
    }
    /** Settings: the newer version already known here, or null. */
    public static Offer waiting(Context c){clearInstalled(c);return fetchedNewer(c);}
    static void check(Context c)throws Exception{
        if(!online(c))return;
        Offer offer=fetch(c);if(offer==null)return;accept(c,offer);
        prefs(c).edit().putLong("checked_at",System.currentTimeMillis()).apply();
    }
    static void soon(Context c){
        long last=prefs(c).getLong("checked_at",0),now=System.currentTimeMillis();
        if(now>=last&&now-last<PERIOD)return;
        if(!busy.compareAndSet(false,true))return;
        lane.execute(()->{try{check(c);}catch(Exception ignored){}finally{busy.set(false);}});
    }
    /** 116: no timer. Cancels the 30-minute job that builds up to 115 scheduled (it was persisted, so it outlives the update). */
    /** 116: the database's "updates" push (036, a new build in its storage): look now, whatever the hourly limit; then install as
     *  the app's own updater does (same checks: package, higher version, SHA-256, same key), on Wi-Fi or mobile data (118). */
    public static void pushed(Context c){
        if(!busy.compareAndSet(false,true))return;
        lane.execute(()->{try{check(c);Offer o=fetchedNewer(c);if(o!=null&&online(c))install(c);}catch(Exception ignored){}finally{busy.set(false);}});
    }
    static Offer fetchedNewer(Context c){long code=prefs(c).getLong("code",0);return code>installed(c)?new Offer(code,prefs(c).getString("version","")):null;}
    static void install(Context c)throws Exception{
        Class.forName(probeClass(c)).getMethod("install",Context.class).invoke(null,c);
    }
    static void schedule(Context c){
        JobScheduler js=c.getSystemService(JobScheduler.class);if(js!=null)js.cancel(JOB);
    }
    static void resumed(Activity a){
        if(a instanceof UpdateReadyActivity)return;
        clearInstalled(a);soon(a.getApplicationContext());
        if(Build.VERSION.SDK_INT>=33&&a.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED
                &&!prefs(a).getBoolean("permission_asked",false)){
            prefs(a).edit().putBoolean("permission_asked",true).apply();a.requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS},24121);
        }
        long code=prefs(a).getLong("code",0);if(code<=installed(a))return;
        NotificationManager nm=a.getSystemService(NotificationManager.class);
        boolean tapped=a.getIntent().getBooleanExtra("show_available_update",false);
        NotificationChannel notificationChannel=nm==null?null:nm.getNotificationChannel(CHANNEL);
        boolean blocked=nm==null||!nm.areNotificationsEnabled()||(notificationChannel!=null&&notificationChannel.getImportance()==NotificationManager.IMPORTANCE_NONE);
        if(!tapped&&(!blocked||prefs(a).getLong("fallback_seen",0)==code))return;
        a.getIntent().removeExtra("show_available_update");prefs(a).edit().putLong("fallback_seen",code).apply();
        String version=prefs(a).getString("version","");
        new AlertDialog.Builder(a).setTitle(label(a)+" update available").setMessage("Version "+version+" is ready. Open this app's Updates control to install it. Your current work is kept.")
            .setPositiveButton("OK",null).show();
    }
}
