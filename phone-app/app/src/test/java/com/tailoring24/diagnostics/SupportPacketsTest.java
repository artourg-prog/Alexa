package com.tailoring24.diagnostics;
import org.junit.Test;import org.junit.runner.RunWith;import org.robolectric.RobolectricTestRunner;import org.robolectric.annotation.Config;import android.app.Application;import org.json.*;import static org.junit.Assert.*;
@RunWith(RobolectricTestRunner.class) @Config(sdk=30,application=Application.class)
public class SupportPacketsTest {
 @Test public void largerEvidenceRowsAreRechunkedWithoutLossAndReplayIsStable()throws Exception{
  JSONArray rows=new JSONArray(),events=new JSONArray();for(int i=0;i<101;i++)rows.put(new JSONObject().put("number","26"+i).put("syncReview","x".repeat(1900)));
  for(int i=0;i<100;i++)events.put(new JSONObject().put("value",i));
  JSONObject s=new JSONObject().put("records",rows).put("events",events).put("truncated",false).put("waiting",2);
  JSONArray out=SupportPackets.pack(s,"batch","install","app",1,1,"synthetic");int read=0,trace=0;
  for(int i=0;i<out.length();i++){String payload=out.getJSONObject(i).getString("payload");assertTrue(payload.length()<=40000);JSONObject p=new JSONObject(payload);assertEquals(i,p.getInt("part"));assertEquals(out.length(),p.getInt("parts"));assertEquals(101,p.getInt("total"));
   JSONArray chunk=p.getJSONArray("records");assertTrue(chunk.length()<=50);for(int j=0;j<chunk.length();j++)assertEquals("26"+read++,chunk.getJSONObject(j).getString("number"));trace+=p.getJSONArray("events").length();}
  assertEquals(101,read);assertEquals(100,trace);assertEquals(out.toString(),SupportPackets.pack(s,"batch","install","app",1,1,"synthetic").toString());
 }
 @Test public void oneOversizedEntryFailsExplicitlyInsteadOfDroppingIt()throws Exception{
  JSONObject s=new JSONObject().put("records",new JSONArray().put(new JSONObject().put("data","x".repeat(41000)))).put("truncated",false).put("waiting",1);
  assertThrows(java.io.IOException.class,()->SupportPackets.pack(s,"batch","install","app",1,1,"synthetic"));assertEquals(1,s.getJSONArray("records").length());
 }
}
