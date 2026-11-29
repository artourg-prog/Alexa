package com.tailorshop.counter;

import java.util.UUID;
import java.util.function.LongSupplier;

/** One request's monotonic measurements. Never stores its query, customer, receipt or phone. */
public final class LookupTiming {
    public static final long SLOW_MS=5_000, STALL_MS=10_000;
    public enum Result { ANSWERED, DEGRADED, ACCESS_DENIED, UNAVAILABLE, INVALID_INPUT, FAILED }
    public final String ref=UUID.randomUUID().toString();
    public final String day;
    public final int kind;
    private final long asked;
    private final LongSupplier ticks;
    private long started=-1,recordMs,sheetsMs;
    private boolean recordFailed,sheetsFailed,done,stalled;
    private Result result=Result.FAILED;
    public LookupTiming(long asked,LongSupplier ticks,String day,int kind){this.asked=asked;this.ticks=ticks;this.day=day;this.kind=kind;}
    public synchronized void start(){if(started<0)started=ticks.getAsLong();}
    public long now(){return ticks.getAsLong();}
    public synchronized void record(long from,boolean failed){recordMs=Math.max(0,now()-from);recordFailed=failed;}
    public synchronized void sheets(long from,boolean failed){sheetsMs=Math.max(0,now()-from);sheetsFailed=failed;}
    public synchronized void result(Result value){result=value;}
    public synchronized boolean degraded(){return recordFailed||sheetsFailed;}
    public synchronized boolean watchdog(){if(done||stalled||now()-asked<STALL_MS)return false;stalled=true;return true;}
    public synchronized Sample sample(){long at=now();return new Sample(Math.max(0,at-asked),Math.max(0,(started<0?at:started)-asked),recordMs,sheetsMs,recordFailed,sheetsFailed,result,kind);}
    public synchronized Sample finish(){if(done)return null;done=true;return sample();}
    public static final class Sample {
        public final long totalMs,queueMs,recordMs,sheetsMs;
        public final boolean recordFailed,sheetsFailed;
        public final Result result;public final int kind;
        Sample(long total,long queue,long record,long sheets,boolean rf,boolean sf,Result result,int kind){totalMs=total;queueMs=queue;recordMs=record;sheetsMs=sheets;recordFailed=rf;sheetsFailed=sf;this.result=result;this.kind=kind;}
        public boolean slow(){return totalMs>=SLOW_MS;}
        public boolean error(){return result!=Result.ANSWERED&&result!=Result.INVALID_INPUT;}
    }
}
