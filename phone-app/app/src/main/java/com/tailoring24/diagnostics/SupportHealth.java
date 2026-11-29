package com.tailoring24.diagnostics;

import android.content.Context;
import android.content.SharedPreferences;
import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONException;
import java.time.*;
import java.util.*;

/** Bounded support metadata. No receipt text, ink, customer data, exception messages or credentials are persisted. */
public final class SupportHealth {
    public static final int OFF=1,BEFORE_NIGHT=2,BUSY=3,ALREADY_CAPTURED=4,CONFIG=5,OLDER_PACKET=6,NETWORK=7,RECEIVER=8,CAPTURE=9,SCHEDULER=10;
    private static final String PREF="support-health-v1";
    private static final String[] PEN={"recognitions","empty_results","recognizer_failures","typed_erasures","ink_erasures","rewrites","manual_replacements","noise_removed","description_routed","description_overflow"};
    private SupportHealth(){}
    private static SharedPreferences prefs(Context c){return c.getApplicationContext().getSharedPreferences(PREF,0);}
    private static int day(long now){return Integer.parseInt(DiagnosticWindow.at(now).toLocalDate().toString().replace("-",""));}
    private static JSONObject event(long at,String stage,JSONObject metrics)throws JSONException{return new JSONObject().put("at",at).put("stage",stage).put("outcome","observed").put("ref","").put("value",0).put("metrics",metrics);}
    /** Diagnostic failures must never refuse a user's business action. */
    public static synchronized void scheduled(Context c,long at,long due){try{SharedPreferences p=prefs(c);SharedPreferences.Editor e=p.edit().putLong("scheduled_at",Math.max(0,due));if(!p.contains("registered_at"))e.putLong("registered_at",at);e.apply();}catch(RuntimeException ignored){}}
    public static synchronized void nightAttempt(Context c,long now,boolean enabled,boolean busy,String lastDay){try{
        int why=!enabled?OFF:DiagnosticWindow.at(now).getHour()<19?BEFORE_NIGHT:busy?BUSY:DiagnosticWindow.at(now).toLocalDate().toString().equals(lastDay)?ALREADY_CAPTURED:0;
        SharedPreferences.Editor e=prefs(c).edit().putLong("night_attempt_at",now);
        if(why==0)e.putLong("night_started_at",now).putInt("night_skip_reason",0);else e.putLong("night_skip_at",now).putInt("night_skip_reason",why);e.apply();
    }catch(RuntimeException ignored){}}
    public static synchronized void blocked(Context c,boolean manual,int why,long now){try{SharedPreferences.Editor e=prefs(c).edit().putInt("last_block_reason",why);if(!manual)e.putLong("night_skip_at",now).putInt("night_skip_reason",why);e.apply();}catch(RuntimeException ignored){}}
    public static synchronized void prepared(Context c,boolean manual,long now){try{prefs(c).edit().putLong(manual?"manual_prepared_at":"night_prepared_at",now).apply();}catch(RuntimeException ignored){}}
    public static synchronized void received(Context c,boolean manual,long now){try{prefs(c).edit().putLong(manual?"manual_received_at":"night_received_at",now).putInt("last_block_reason",0).apply();}catch(RuntimeException ignored){}}
    public static synchronized void uploadAttempt(Context c,long now){try{SharedPreferences p=prefs(c);p.edit().putLong("upload_attempts",p.getLong("upload_attempts",0)+1).putLong("last_upload_attempt",now).apply();}catch(RuntimeException ignored){}}
    public static synchronized void uploadFailed(Context c,long now){try{SharedPreferences p=prefs(c);p.edit().putLong("upload_failures",p.getLong("upload_failures",0)+1).putLong("last_upload_failure",now).apply();}catch(RuntimeException ignored){}}
    public static synchronized void count(Context c,String metric){
        if(!Arrays.asList(PEN).contains(metric))return;
        try{SharedPreferences p=prefs(c);int day=day(System.currentTimeMillis());boolean same=p.getInt("pen_day",0)==day;SharedPreferences.Editor e=p.edit();
            if(!same)for(String k:PEN)e.remove("pen_"+k);
            e.putInt("pen_day",day).putLong("pen_"+metric,(same?p.getLong("pen_"+metric,0):0)+1).apply();
        }catch(RuntimeException ignored){}
    }
    public static synchronized JSONObject append(Context c,JSONObject snapshot,boolean manual,boolean enabled,long now)throws JSONException,java.io.IOException{
        SharedPreferences p=prefs(c);JSONArray events=snapshot.optJSONArray("events");if(events==null)events=OperationTrace.supportEvents();
        // Only oldest detailed events are displaced; all current summary groups remain in the exported packet.
        while(events.length()>297)events.remove(0);
        JSONObject schedule=new JSONObject().put("automatic",enabled?1:0).put("capture_origin",manual?1:2);
        for(String k:new String[]{"registered_at","scheduled_at","night_attempt_at","night_started_at","night_prepared_at","night_received_at","night_skip_at","manual_prepared_at","manual_received_at"})schedule.put(k,p.getLong(k,0));
        schedule.put("night_skip_reason",p.getInt("night_skip_reason",0));
        ZonedDateTime clock=DiagnosticWindow.at(now);long expected=clock.toLocalDate().atTime(19,0).atZone(DiagnosticWindow.SHOP).toInstant().toEpochMilli();if(clock.getHour()<19)expected=clock.toLocalDate().minusDays(1).atTime(19,0).atZone(DiagnosticWindow.SHOP).toInstant().toEpochMilli();
        schedule.put("expected_window_at",expected);
        events.put(event(now,"diagnostic_schedule",schedule));
        JSONObject transport=new JSONObject();for(String k:new String[]{"upload_attempts","upload_failures","last_upload_attempt","last_upload_failure"})transport.put(k,p.getLong(k,0));
        transport.put("last_block_reason",p.getInt("last_block_reason",0));events.put(event(now,"diagnostic_transport",transport));
        JSONObject pen=new JSONObject().put("day",day(now));boolean same=p.getInt("pen_day",0)==day(now);for(String k:PEN)pen.put(k,same?p.getLong("pen_"+k,0):0);events.put(event(now,"handwriting_quality",pen));
        return snapshot.put("events",events);
    }
}
