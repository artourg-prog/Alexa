package com.tailorshop.counter;
import org.json.*;import org.junit.Test;import static org.junit.Assert.*;
public class SofiaQueueHealthTest {
 @Test public void recordedHistoryIsNotAnUnfinishedReport()throws Exception{
  JSONArray rows=new JSONArray().put(new JSONObject().put("scan","ADDED").put("reportState","RECORDED").put("workday","2026-11-29").put("createdMs",1))
   .put(new JSONObject().put("scan","ALREADY").put("reportState","UNCONFIRMED").put("createdMs",20).put("sendSms",true).put("sms","QUEUED"));
  JSONObject m=new JSONObject();SofiaQueueHealth.collect(rows,true,m);assertEquals(1,m.getInt("finish_pending"));assertEquals(1,m.getInt("report_pending"));assertEquals(1,m.getInt("sms_pending"));assertEquals(20,m.getLong("finish_oldest_at"));
 }
 @Test public void collectedHistoryIsIgnoredWhileHeldPickupRemainsVisible()throws Exception{
  JSONArray rows=new JSONArray().put(new JSONObject().put("status","APPLIED").put("at",1)).put(new JSONObject().put("resolved",true).put("status","NOT_READY").put("at",2)).put(new JSONObject().put("status","NOT_READY").put("at",30));
  JSONObject m=new JSONObject();SofiaQueueHealth.collect(rows,false,m);assertEquals(1,m.getInt("pickup_pending"));assertEquals(1,m.getInt("pickup_blocked"));assertEquals(30,m.getLong("pickup_oldest_at"));
 }
}
