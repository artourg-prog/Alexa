package com.tailoring24.diagnostics;

import org.json.JSONArray;
import org.json.JSONObject;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;

/** Immutable bounded packets; reducing a chunk never drops a record or replaces a pending batch. */
public final class SupportPackets {
    private SupportPackets() {}
    public static JSONArray pack(JSONObject snapshot, String batch, String install, String app, long build, long now, String device) throws Exception {
        JSONArray records=snapshot.getJSONArray("records"),events=snapshot.optJSONArray("events");
        if(events==null)events=new JSONArray();
        int recordLimit=50,eventLimit=30;
        while(true) {
            int count=Math.max(1,Math.max((records.length()+recordLimit-1)/recordLimit,(events.length()+eventLimit-1)/eventLimit));
            if(count>200)throw new IOException("Diagnostic report exceeds receiver packet count; retained locally");
            JSONArray out=new JSONArray(); boolean large=false;
            for(int part=0;part<count;part++) {
                JSONArray rows=new JSONArray(),trace=new JSONArray();
                for(int i=part*recordLimit;i<Math.min(records.length(),(part+1)*recordLimit);i++)rows.put(records.getJSONObject(i));
                for(int i=part*eventLimit;i<Math.min(events.length(),(part+1)*eventLimit);i++)trace.put(events.getJSONObject(i));
                JSONObject p=new JSONObject().put("schema",1).put("batch",batch).put("install",install).put("app",app).put("build",build)
                    .put("device",device).put("captureState",snapshot.optString("captureState","OK"))
                    .put("createdAt",now).put("part",part).put("parts",count).put("records",rows).put("events",trace)
                    .put("truncated",snapshot.getBoolean("truncated")).put("total",records.length()).put("waiting",snapshot.getInt("waiting"));
                String payload=p.toString();
                if(payload.length()>40000){large=true;break;}
                byte[] h=MessageDigest.getInstance("SHA-256").digest(payload.getBytes(StandardCharsets.UTF_8));StringBuilder hash=new StringBuilder();
                for(byte b:h)hash.append(String.format(Locale.ROOT,"%02x",b&255));
                out.put(new JSONObject().put("payload",payload).put("hash",hash.toString()));
            }
            if(!large)return out;
            if(recordLimit==1&&eventLimit==1)throw new IOException("One diagnostic entry exceeds receiver packet size");
            recordLimit=Math.max(1,recordLimit/2);eventLimit=Math.max(1,eventLimit/2);
        }
    }
}
