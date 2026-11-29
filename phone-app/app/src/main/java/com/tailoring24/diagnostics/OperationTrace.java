package com.tailoring24.diagnostics;

import android.content.Context;
import android.os.SystemClock;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/** Bounded, local diagnostic history. Only structured metadata reaches the file. */
public final class OperationTrace {
    private static final String SESSION = UUID.randomUUID().toString();
    private static final long FILE_LIMIT = 2L * 1024 * 1024;
    private static final AtomicLong sequence = new AtomicLong();
    private static final AtomicLong dropped = new AtomicLong();
    private static final ThreadPoolExecutor writer = new ThreadPoolExecutor(
            1, 1, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(512),
            (task, executor) -> {
                dropped.incrementAndGet();
                if (task instanceof ReviewTask) ((ReviewTask) task).unavailable();
            });
    private static volatile File directory;
    private static String app;
    private static Context application;

    private OperationTrace() {}

    public static synchronized void init(Context context) {
        if (directory != null) return;
        File external = context.getExternalFilesDir(null);
        if (external == null) external = context.getFilesDir();
        application = context.getApplicationContext();
        app = context.getPackageName();
        directory = new File(external, "diagnostics");
        mark("session", "", "started", 0);
        try {
            detail("app_version", "", "installed", "code", context.getPackageManager()
                    .getPackageInfo(context.getPackageName(), 0).getLongVersionCode());
        } catch (android.content.pm.PackageManager.NameNotFoundException ignored) { }
        writer.execute(() -> {
            network("startup", "");
            try {
                android.app.ActivityManager manager = (android.app.ActivityManager) application.getSystemService(Context.ACTIVITY_SERVICE);
                long after = application.getSharedPreferences("diagnostic_state", 0).getLong("exit_after", 0);
                long newest = after;
                if (manager != null) for (android.app.ApplicationExitInfo exit : manager.getHistoricalProcessExitReasons(app, 0, 16)) {
                    if (exit.getTimestamp() <= after) continue;
                    newest = Math.max(newest, exit.getTimestamp());
                    detail("process_exit", "", "observed", "reason", exit.getReason(), "at_ms", exit.getTimestamp(), "importance", exit.getImportance());
                }
                application.getSharedPreferences("diagnostic_state", 0).edit().putLong("exit_after", newest).apply();
            } catch (RuntimeException ignored) { mark("process_exit", "", "state_unavailable", 0); }
        });
    }

    public static Span begin(String payload) {
        if (directory == null) return new Span("", "", "", "");
        String mode = "read";
        String ref = "";
        String receiptRef = "";
        if (payload != null) {
            try {
                JSONObject body = new JSONObject(payload);
                mode = token(body.optString("mode", "write"));
                for (String key : new String[]{"requestId", "scanId", "claimId", "opId", "receiptId", "txn"}) {
                    ref = reference(body.optString(key));
                    if (!ref.isEmpty()) break;
                }
                JSONObject row = body.optJSONObject("row");
                if (row == null) row = body.optJSONObject("daily");
                receiptRef = reference(row == null ? body.optString("txn", body.optString("receiptId"))
                        : row.optString("txId"));
                if (ref.isEmpty()) ref = receiptRef;
                if (ref.isEmpty()) {
                    String number = body.optString("receipt", body.optString("number"));
                    if (number.matches("[0-9]{4,7}|[0-9]{2}-[0-9]{3,5}")) ref = "receipt:" + number;
                }
            } catch (JSONException ignored) {
                mode = "unknown";
            }
        }
        return start(mode, ref, receiptRef);
    }

    public static Span beginStage(String stage, String ref) {
        return start(token(stage), reference(ref), "");
    }

    private static Span start(String mode, String ref, String receiptRef) {
        if (directory == null) return new Span("", "", "", "");
        Span span = new Span(mode, ref, receiptRef, UUID.randomUUID().toString());
        record(mode, ref, receiptRef, "started", span.id, 0, 0, System.currentTimeMillis());
        return span;
    }

    public static final class Span {
        private final String mode;
        private final String ref;
        private final String receiptRef;
        private final String id;
        private final long started;
        private final java.util.concurrent.atomic.AtomicBoolean ended = new java.util.concurrent.atomic.AtomicBoolean();

        private Span(String mode, String ref, String receiptRef, String id) {
            this.mode = mode;
            this.ref = ref;
            this.receiptRef = receiptRef;
            this.id = id;
            this.started = id.isEmpty() ? 0 : SystemClock.elapsedRealtime();
        }

        public void reply(JSONObject reply) {
            if (id.isEmpty()) return;
            String state = reply.optString("status", reply.optString("result", reply.optString("state")));
            switch (state) {
                case "ACCEPTED": case "ADDED": case "ALREADY": case "REJECTED":
                case "QUEUED": case "SENDING": case "SENT": case "FAILED": case "UNSURE":
                case "OK": case "NO_ANSWER": case "BAD_REQUEST":
                    end(state, reply.optLong("server_now"));
                    return;
                default:
                    end(reply.has("ok") ? (reply.optBoolean("ok") ? "ok" : "refused") : "reply",
                            reply.optLong("server_now"));
            }
        }

        public void failed(Exception failure) {
            Throwable cause = failure;
            for (int i = 0; i < 8 && cause.getCause() != null && cause.getCause() != cause; i++) cause = cause.getCause();
            String outcome = "failed";
            if (cause instanceof java.net.SocketTimeoutException) outcome = "timeout";
            else if (cause instanceof java.net.UnknownHostException) outcome = "host_unreachable";
            else if (cause instanceof java.net.ConnectException) outcome = "connect_failed";
            else if (cause instanceof JSONException) outcome = "invalid_reply";
            else if (cause instanceof SecurityException) outcome = "permission_denied";
            else if (cause instanceof android.database.sqlite.SQLiteFullException) outcome = "storage_full";
            else if (cause instanceof android.database.sqlite.SQLiteDiskIOException) outcome = "storage_io";
            end(outcome, 0);
        }

        public void outcome(String value) {
            end(token(value), 0);
        }

        private void end(String outcome, long serverAt) {
            if (!id.isEmpty() && ended.compareAndSet(false, true)) record(mode, ref, receiptRef, outcome, id, SystemClock.elapsedRealtime() - started, serverAt, System.currentTimeMillis());
        }
    }

    public static void mark(String stage, String ref, String outcome, long value) {
        markAt(stage, ref, outcome, value, System.currentTimeMillis());
    }

    public static void markAt(String stage, String ref, String outcome, long value, long at) {
        record(token(stage), reference(ref), "", token(outcome), "", value, 0, at);
    }

    /** Numeric measurements only: no words, audio, addresses or credentials. */
    public static void detail(String stage, String ref, String outcome, Object... measurements) {
        java.util.Map<String, Long> data = new java.util.LinkedHashMap<>();
        for (int i = 0; i + 1 < measurements.length; i += 2) {
            if (measurements[i] instanceof String && measurements[i + 1] instanceof Number) {
                String key = (String) measurements[i];
                if (key.matches("[a-z_]{1,32}")) data.put(key, ((Number) measurements[i + 1]).longValue());
            }
        }
        record(token(stage), reference(ref), "", token(outcome), "", 0, 0,
                System.currentTimeMillis(), data);
    }

    /** Observed connectivity, not a claim that the printer or server is reachable. */
    public static void network(String reason, String ref) {
        Context c = application;
        if (c == null) return;
        try {
            android.net.ConnectivityManager cm = (android.net.ConnectivityManager)
                    c.getSystemService(Context.CONNECTIVITY_SERVICE);
            android.net.NetworkCapabilities n = cm == null ? null : cm.getNetworkCapabilities(cm.getActiveNetwork());
            detail("network_" + token(reason), ref, n == null ? "no_active_network" : "active",
                    "wifi", n != null && n.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) ? 1 : 0,
                    "internet_validated", n != null && n.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED) ? 1 : 0);
        } catch (RuntimeException e) { mark("network_" + token(reason), ref, "state_unavailable", 0); }
    }

    /** Queued after earlier events, keeping file reads/writes off the screen thread. */
    public static void report(java.util.function.Consumer<String> done) {
        writer.execute(new ReviewTask(done));
    }

    /** Bounded support export from structured events only; never reads logcat, settings or customer fields. */
    public static org.json.JSONArray supportEvents() throws IOException, JSONException {
        java.util.ArrayDeque<JSONObject> kept=new java.util.ArrayDeque<>();File dir=directory;if(dir==null)return new org.json.JSONArray();
        long oldest=System.currentTimeMillis()-24L*60*60*1000;
        for(String name:new String[]{"operations.previous.jsonl","operations.jsonl"}){
            File f=new File(dir,name);if(!f.isFile()||f.length()>3L*1024*1024)continue;
            try(java.io.BufferedReader r=new java.io.BufferedReader(new java.io.InputStreamReader(new java.io.FileInputStream(f),StandardCharsets.UTF_8))){
                String line;while((line=r.readLine())!=null){
                    if(line.length()>16384)continue;
                    try{
                        JSONObject raw=new JSONObject(line);if(raw.optLong("at_ms")<oldest)continue;
                        JSONObject e=new JSONObject().put("at",raw.optLong("at_ms")).put("stage",token(raw.optString("stage")))
                                .put("outcome",token(raw.optString("outcome"))).put("ref",reference(raw.optString("ref"))).put("value",raw.optLong("value"));
                        JSONObject metrics=raw.optJSONObject("metrics"),safe=new JSONObject();
                        if(metrics!=null){java.util.Iterator<String> keys=metrics.keys();int count=0;while(keys.hasNext()&&count++<16){String k=keys.next();Object value=metrics.opt(k);if(k.matches("[a-zA-Z0-9_]{1,48}")&&value instanceof Number)safe.put(k,((Number)value).longValue());}}
                        e.put("metrics",safe);kept.addLast(e);if(kept.size()>300)kept.removeFirst();
                    }catch(JSONException ignored){ }
                }
            }
        }
        return new org.json.JSONArray(kept);
    }

    private static final class ReviewTask implements Runnable {
        private final java.util.function.Consumer<String> done;
        ReviewTask(java.util.function.Consumer<String> done) { this.done = done; }
        private void deliver(String text) {
            new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> done.accept(text));
        }
        void unavailable() { deliver("The diagnostic writer is busy. Try Review diagnostics again shortly."); }
        @Override public void run() {
            String result;
            try {
                result = DiagnosticReport.read(directory, System.currentTimeMillis())
                        + "Current unwritten diagnostic events: " + dropped.get() + "\n";
            } catch (Exception e) { result = "Diagnostic report could not be read. The application data was not changed."; }
            deliver(result);
        }
    }

    private static String token(String value) {
        return value.matches("[a-zA-Z0-9_-]{1,48}") ? value : "unknown";
    }

    private static String reference(String value) {
        return value.matches("(?:[a-zA-Z]{1,12}-)?[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}|(?:[a-zA-Z]{1,12}-)?[0-9a-fA-F]{32}|rev:[0-9]{1,15}|receipt:(?:[0-9]{4,7}|[0-9]{2}-[0-9]{3,5})")
                ? value : "";
    }

    private static void record(String stage, String ref, String receiptRef, String outcome, String span, long value, long serverAt, long at) {
        record(stage, ref, receiptRef, outcome, span, value, serverAt, at, java.util.Collections.emptyMap());
    }

    private static void record(String stage, String ref, String receiptRef, String outcome, String span,
                               long value, long serverAt, long at, java.util.Map<String, Long> measurements) {
        File dir = directory;
        if (dir == null) return;
        long elapsed = SystemClock.elapsedRealtime();
        long seq = sequence.incrementAndGet();
        writer.execute(() -> {
            try {
                JSONObject event = new JSONObject().put("v", 1).put("app", app).put("session", SESSION)
                        .put("seq", seq).put("at_ms", at).put("elapsed_ms", elapsed).put("stage", stage)
                        .put("outcome", outcome).put("ref", ref).put("span", span).put("value", value);
                if (!measurements.isEmpty()) event.put("metrics", new JSONObject(measurements));
                if (!receiptRef.isEmpty()) event.put("receipt_ref", receiptRef);
                if (serverAt > 0) event.put("server_at_ms", serverAt);
                long skipped = dropped.get();
                if (skipped > 0) event.put("previous_events_lost", skipped);
                if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("diagnostics directory");
                File active = new File(dir, "operations.jsonl");
                byte[] bytes = (event + "\n").getBytes(StandardCharsets.UTF_8);
                if (active.length() + bytes.length > FILE_LIMIT) {
                    File old = new File(dir, "operations.previous.jsonl");
                    if ((old.exists() && !old.delete()) || !active.renameTo(old)) throw new IOException("rotation");
                }
                try (FileOutputStream out = new FileOutputStream(active, true)) {
                    out.write(bytes);
                }
                dropped.addAndGet(-skipped);
            } catch (IOException | JSONException | RuntimeException ignored) {
                dropped.incrementAndGet();
            }
        });
    }
}
