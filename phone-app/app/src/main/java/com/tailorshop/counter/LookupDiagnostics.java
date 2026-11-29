package com.tailorshop.counter;

import android.content.Context;
import android.content.SharedPreferences;
import com.tailoring24.diagnostics.OperationTrace;
import org.json.JSONObject;
import org.json.JSONException;
import java.time.LocalDate;
import java.time.ZoneId;

/** One bounded daily counter set, included in the existing support packet. No business records or queries. */
public final class LookupDiagnostics {
    private static final String[] COUNTERS={"requests","finished","slow","errors","stalled","max_ms","max_queue_ms","max_record_ms","max_sheets_ms","searches","reopens","work_entries"};
    private LookupDiagnostics(){}
    public static String day(){return LocalDate.now(ZoneId.of("America/Los_Angeles")).toString();}
    private static SharedPreferences prefs(Context c){return c.getApplicationContext().getSharedPreferences("lookup-diagnostics",0);}
    public static synchronized void queued(Context c,LookupTiming t){
        SharedPreferences p=prefs(c);boolean same=t.day.equals(p.getString("day",""));SharedPreferences.Editor e=p.edit();
        if(!same)e.clear();e.putString("day",t.day).putLong("requests",(same?p.getLong("requests",0):0)+1);
        String kind=t.kind==1?"searches":t.kind==2?"reopens":"work_entries";
        e.putLong(kind,(same?p.getLong(kind,0):0)+1).apply();
    }
    public static synchronized void stalled(Context c,LookupTiming t){
        SharedPreferences p=prefs(c);if(t.day.equals(p.getString("day","")))p.edit().putLong("stalled",p.getLong("stalled",0)+1).apply();
        LookupTiming.Sample s=t.sample();emit("sofia_lookup_stalled",t.ref,"waiting",s);
    }
    public static synchronized void finished(Context c,LookupTiming t){
        LookupTiming.Sample s=t.finish();if(s==null)return;
        SharedPreferences p=prefs(c);
        if(t.day.equals(p.getString("day",""))){
            SharedPreferences.Editor e=p.edit().putLong("finished",p.getLong("finished",0)+1)
                .putLong("slow",p.getLong("slow",0)+(s.slow()?1:0)).putLong("errors",p.getLong("errors",0)+(s.error()?1:0));
            e.putLong("max_ms",Math.max(p.getLong("max_ms",0),s.totalMs)).putLong("max_queue_ms",Math.max(p.getLong("max_queue_ms",0),s.queueMs))
                .putLong("max_record_ms",Math.max(p.getLong("max_record_ms",0),s.recordMs)).putLong("max_sheets_ms",Math.max(p.getLong("max_sheets_ms",0),s.sheetsMs)).apply();
        }
        emit("sofia_lookup_timing",t.ref,s.result.name().toLowerCase(java.util.Locale.ROOT),s);
    }
    private static void emit(String stage,String ref,String outcome,LookupTiming.Sample s){
        OperationTrace.detail(stage,ref,outcome,"total_ms",s.totalMs,"queued_ms",s.queueMs,"record_ms",s.recordMs,"sheets_ms",s.sheetsMs,
            "slow",s.slow()?1:0,"record_failed",s.recordFailed?1:0,"sheets_failed",s.sheetsFailed?1:0,"kind",s.kind);
    }
    public static synchronized JSONObject summary(Context c)throws JSONException{
        SharedPreferences p=prefs(c);String day=day();boolean same=day.equals(p.getString("day",""));JSONObject m=new JSONObject();
        for(String key:COUNTERS)m.put(key,same?p.getLong(key,0):0);
        m.put("unfinished",Math.max(0,m.getLong("requests")-m.getLong("finished")))
            .put("slow_limit_ms",LookupTiming.SLOW_MS).put("stall_limit_ms",LookupTiming.STALL_MS).put("day",Long.parseLong(day.replace("-","")));
        return new JSONObject().put("at",System.currentTimeMillis()).put("stage","sofia_lookup_totals").put("outcome","observed").put("ref","").put("value",0).put("metrics",m);
    }
}
