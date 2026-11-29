package com.tailorshop.counter;
import org.json.JSONArray;import org.json.JSONObject;import org.json.JSONException;
/** Metadata-only interpretation of existing queue formats. Completed history is not pending work. */
final class SofiaQueueHealth {
 private SofiaQueueHealth(){}
 static void collect(JSONArray rows,boolean finish,JSONObject metrics)throws JSONException {
  int pending=0,blocked=0,reports=0,messages=0;long oldest=0;
  for(int k=0;k<rows.length();k++){
   JSONObject r=rows.getJSONObject(k);boolean waiting;
   if(finish){
    String scan=r.optString("scan");boolean applied=Finishes.Companion.getSCAN_APPLIED().contains(scan);
    boolean report=applied&&!("RECORDED".equals(r.optString("reportState"))&&ReportConfirmation.INSTANCE.validDay(r.optString("workday")));
    boolean sms=r.optBoolean("sendSms")&&!Finishes.Companion.getSMS_FINAL().contains(r.optString("sms"));
    waiting=!Finishes.Companion.getSCAN_FINAL().contains(scan)||report||sms;
    if("HELD".equals(scan)||"REJECTED".equals(scan))blocked++;
    if(report)reports++;if(sms)messages++;
   }else{
    String status=r.optString("status");waiting=!r.optBoolean("resolved")&&!Pickups.Companion.getDONE().contains(status);
    if(waiting&&Pickups.Companion.getUNRESOLVED().contains(status))blocked++;
   }
   if(waiting){pending++;long at=r.optLong(finish?"createdMs":"at",0);if(at>0)oldest=oldest==0?at:Math.min(oldest,at);}
  }
  String prefix=finish?"finish_":"pickup_";
  metrics.put(prefix+"pending",pending).put(prefix+"blocked",blocked).put(prefix+"oldest_at",oldest);
  if(finish)metrics.put("report_pending",reports).put("sms_pending",messages);
 }
}
