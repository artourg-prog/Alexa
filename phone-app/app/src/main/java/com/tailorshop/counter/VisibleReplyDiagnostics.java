package com.tailorshop.counter;

import android.content.Context;
import android.content.SharedPreferences;
import com.tailoring24.diagnostics.OperationTrace;
import org.json.JSONObject;
import org.json.JSONException;

/** Frame acknowledgement is stronger than a prepared reply, but is not a physical-screen observation. */
public final class VisibleReplyDiagnostics {
    private static final String[] COUNTS = {"displayed", "slow_displayed", "display_unconfirmed", "reply_unprepared", "screen_closed", "tracking_limit", "max_visible_ms", "max_after_reply_ms"};
    private VisibleReplyDiagnostics() {}
    public static synchronized void record(Context c, String ref, String outcome, long total, long afterReply) {
        SharedPreferences p = c.getApplicationContext().getSharedPreferences("lookup-visible", 0);
        boolean same = LookupDiagnostics.day().equals(p.getString("day", ""));
        SharedPreferences.Editor e = p.edit();
        if (!same) e.clear();
        e.putString("day", LookupDiagnostics.day());
        boolean shown = "frame_acknowledged".equals(outcome);
        String key = shown ? "displayed" : outcome;
        e.putLong(key, (same ? p.getLong(key, 0) : 0) + 1);
        if (shown) {
            e.putLong("slow_displayed", (same ? p.getLong("slow_displayed", 0) : 0) + (total >= LookupTiming.SLOW_MS ? 1 : 0));
            e.putLong("max_visible_ms", Math.max(same ? p.getLong("max_visible_ms", 0) : 0, total));
            e.putLong("max_after_reply_ms", Math.max(same ? p.getLong("max_after_reply_ms", 0) : 0, afterReply));
        }
        e.apply();
        OperationTrace.detail("sofia_lookup_display", ref, outcome, "request_to_frame_ms", total, "reply_to_frame_ms", afterReply);
    }
    public static synchronized JSONObject summary(Context c) throws JSONException {
        SharedPreferences p = c.getApplicationContext().getSharedPreferences("lookup-visible", 0);
        boolean same = LookupDiagnostics.day().equals(p.getString("day", ""));
        JSONObject m = new JSONObject();
        for (String k : COUNTS) m.put(k, same ? p.getLong(k, 0) : 0);
        return new JSONObject().put("at", System.currentTimeMillis()).put("stage", "sofia_display_totals").put("outcome", "observed").put("ref", "").put("value", 0).put("metrics", m);
    }
}
