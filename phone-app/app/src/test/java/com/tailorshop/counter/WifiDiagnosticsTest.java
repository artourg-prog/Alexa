package com.tailorshop.counter;
import android.app.Application;
import android.content.Context;
import androidx.test.core.app.ApplicationProvider;
import java.io.File;
import java.nio.file.Files;
import org.json.*;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;
@RunWith(RobolectricTestRunner.class) @Config(sdk=30,application=Application.class)
public class WifiDiagnosticsTest {
 @Test public void supportSnapshotExportsOnlyCountsAndNeverChangesBusinessQueue()throws Exception {
  Context c=ApplicationProvider.getApplicationContext();File f=new File(c.getFilesDir(),"finish-queue.json");String business="[{\"customer\":\"DO_NOT_EXPORT\",\"phone\":\"PRIVATE_PHONE\",\"receipt\":\"261054\"}]";Files.write(f.toPath(),business.getBytes(java.nio.charset.StandardCharsets.UTF_8));
  JSONObject snap=WifiDiagnostics.snapshot(c);assertEquals(0,snap.getJSONArray("records").length());assertEquals("OK",snap.getString("captureState"));assertEquals(business,new String(Files.readAllBytes(f.toPath()),java.nio.charset.StandardCharsets.UTF_8));
  for(String text:new String[]{"DO_NOT_EXPORT","PRIVATE_PHONE","261054"})assertFalse(snap.toString().contains(text));
 }
 @Test public void unreadableQueueIsNotReportedAsACompleteHealthySnapshot()throws Exception {
  Context c=ApplicationProvider.getApplicationContext();File f=new File(c.getFilesDir(),"finish-queue.json");Files.write(f.toPath(),"broken queue".getBytes(java.nio.charset.StandardCharsets.UTF_8));JSONObject snap=WifiDiagnostics.snapshot(c);assertTrue(snap.getBoolean("truncated"));assertEquals("LOCAL_UNREADABLE",snap.getString("captureState"));assertEquals("broken queue",new String(Files.readAllBytes(f.toPath()),java.nio.charset.StandardCharsets.UTF_8));
 }
 @Test public void immutablePartsHaveContentHashesAndNoBusinessRecords()throws Exception {
  JSONObject snap=new JSONObject().put("records",new JSONArray()).put("events",new JSONArray()).put("truncated",false).put("waiting",0);JSONArray a=WifiDiagnostics.packets(snap,"batch","install","com.tailorshop.counter",96,1);JSONObject p=a.getJSONObject(0);assertEquals(p.getString("hash"),WifiDiagnostics.hash(p.getString("payload")));assertEquals(0,new JSONObject(p.getString("payload")).getInt("total"));assertEquals(a.toString(),WifiDiagnostics.packets(snap,"batch","install","com.tailorshop.counter",96,1).toString());
 }
}
