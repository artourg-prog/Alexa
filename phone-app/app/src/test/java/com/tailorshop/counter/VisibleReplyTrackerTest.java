package com.tailorshop.counter;
import org.junit.Test;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import static org.junit.Assert.*;
public class VisibleReplyTrackerTest {
 @Test public void preparationIsNotDisplayAndAckIsCountedOnce(){
  AtomicLong now=new AtomicLong(0);List<String> result=new ArrayList<>();List<Long> total=new ArrayList<>(),after=new ArrayList<>();
  VisibleReplyTracker t=new VisibleReplyTracker(now::get,(r,o,a,b)->{result.add(o);total.add(a);after.add(b);});
  t.asked("secret-input-id",0);now.set(6000);t.prepared("secret-input-id");assertTrue(result.isEmpty());
  now.set(6400);t.displayed("secret-input-id");t.displayed("secret-input-id");assertEquals(List.of("frame_acknowledged"),result);assertEquals(6400L,(long)total.get(0));assertEquals(400L,(long)after.get(0));
 }
 @Test public void overlappingRequestsKeepTheirOwnTimings(){
  AtomicLong now=new AtomicLong(0);List<Long> total=new ArrayList<>(),after=new ArrayList<>();
  VisibleReplyTracker t=new VisibleReplyTracker(now::get,(r,o,a,b)->{total.add(a);after.add(b);});
  t.asked("a",0);t.asked("b",100);now.set(300);t.prepared("b");now.set(800);t.prepared("a");now.set(900);t.displayed("a");now.set(1000);t.displayed("b");assertEquals(List.of(900L,900L),total);assertEquals(List.of(100L,700L),after);
 }
 @Test public void absentFrameAndClosedScreenAreNotSuccessfulDisplay(){
  AtomicLong now=new AtomicLong(0);List<String> result=new ArrayList<>();
  VisibleReplyTracker t=new VisibleReplyTracker(now::get,(r,o,a,b)->result.add(o));
  t.asked("a",0);t.prepared("a");t.asked("b",0);now.set(VisibleReplyTracker.LIMIT_MS);t.expire();t.displayed("a");
  t.asked("c",now.get());t.close();assertEquals(List.of("display_unconfirmed","reply_unprepared","screen_closed"),result);
 }
 @Test public void trackingIsBoundedAndCannotExportTheRoutingId(){
  AtomicLong now=new AtomicLong(0);List<String> refs=new ArrayList<>(),outcomes=new ArrayList<>();
  VisibleReplyTracker t=new VisibleReplyTracker(now::get,(r,o,a,b)->{refs.add(r);outcomes.add(o);});
  for(int i=0;i<65;i++)t.asked("PRIVATE_"+i,0);assertEquals(List.of("tracking_limit"),outcomes);t.close();assertEquals(65,refs.size());assertFalse(refs.toString().contains("PRIVATE_"));
 }
}
