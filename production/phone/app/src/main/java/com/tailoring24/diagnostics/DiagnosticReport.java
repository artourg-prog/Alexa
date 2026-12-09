package com.tailoring24.diagnostics;

import org.json.JSONObject;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.text.DateFormat;
import java.util.*;

/** Local, bounded review of observed events. Heuristics are explicitly not diagnoses. */
public final class DiagnosticReport {
    private DiagnosticReport() { }
    public static String read(File dir, long now) throws IOException {
        List<String> lines = new ArrayList<>();
        if (dir != null) {
            for (String name : new String[]{"operations.previous.jsonl", "operations.jsonl"}) {
                File f = new File(dir, name);
                if (!f.isFile() || f.length() > 3L * 1024 * 1024) continue;
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) if (line.length() <= 16384) lines.add(line);
                }
            }
        }
        String report = summarize(lines, now);
        if (dir != null && dir.isDirectory()) {
            try (Writer writer = new OutputStreamWriter(new FileOutputStream(new File(dir, "review-latest.txt")), StandardCharsets.UTF_8)) {
                writer.write(report);
            }
        }
        return report;
    }

    public static String summarize(Iterable<String> lines, long now) {
        Map<String, Integer> problems = new TreeMap<>(), signals = new TreeMap<>();
        Map<String, Long> maximum = new TreeMap<>();
        Map<String, Integer> erasures = new TreeMap<>();
        Map<String, JSONObject> open = new HashMap<>();
        int events = 0, malformed = 0;
        long first = Long.MAX_VALUE, last = 0, lost = 0, version = 0;
        for (String line : lines) {
            try {
                JSONObject e = new JSONObject(line);
                long at = e.optLong("at_ms");
                JSONObject observedMetrics = e.optJSONObject("metrics");
                if (e.optString("stage").equals("process_exit") && observedMetrics != null && observedMetrics.has("at_ms")) at = observedMetrics.optLong("at_ms");
                if (at < now - 24L * 60 * 60 * 1000 || at > now) continue;
                String stage = e.optString("stage"), outcome = e.optString("outcome");
                events++;
                first = Math.min(first, at); last = Math.max(last, at);
                lost = Math.max(lost, e.optLong("previous_events_lost"));
                JSONObject metrics = e.optJSONObject("metrics");
                if (stage.equals("app_version") && metrics != null) version = metrics.optLong("code");
                String id = e.optString("session") + ":" + e.optString("span");
                if (!e.optString("span").isEmpty()) {
                    if (outcome.equals("started")) open.put(id, e); else open.remove(id);
                }
                String label = stage + " / " + outcome;
                if (stage.startsWith("field_") && metrics != null && metrics.optLong("row", -1) >= 0) label += " / row " + (metrics.optLong("row") + 1);
                if (stage.equals("http_reply") && metrics != null) label += " / HTTP " + metrics.optLong("code");
                if (stage.startsWith("network_") && metrics != null && metrics.optLong("wifi") == 0)
                    signals.merge(stage + " / no_wifi_transport", 1, Integer::sum);
                if (stage.equals("process_exit") && metrics != null) {
                    long reason = metrics.optLong("reason");
                    // Android ApplicationExitInfo stable public reason constants: low memory, crash, native crash, ANR.
                    if (reason == 3 || reason == 4 || reason == 5 || reason == 6)
                        problems.merge("process_exit / " + (reason == 3 ? "low_memory" : reason == 6 ? "not_responding" : "crash"), 1, Integer::sum);
                }
                if (stage.startsWith("field_") && outcome.equals("after_erase")) erasures.merge(stage + " / " + e.optString("ref"), 1, Integer::sum);
                if (Arrays.asList("failed", "FAILED", "timeout", "host_unreachable", "connect_failed", "invalid_reply",
                        "missing_fields", "ink_unresolved", "model_not_ready", "unreachable", "refused", "REJECTED",
                        "no_active_network", "service_error", "not_accepted", "not_read", "http_error", "permission_denied", "storage_full", "storage_io").contains(outcome)) problems.merge(label, 1, Integer::sum);
                if (Arrays.asList("repeated", "stale_result", "screen_changed", "no_change", "still_pending", "canceled", "none_found", "queued_behind_response").contains(outcome))
                    signals.merge(label, 1, Integer::sum);
                long value = e.optLong("value");
                // Only measured-duration stages; counters and IDs are never interpreted as milliseconds.
                if ((!e.optString("span").isEmpty() && !outcome.equals("started")) || stage.startsWith("scribe_latency_") || stage.equals("print_queue_wait") || stage.equals("scribe_finish")) {
                    maximum.merge(stage, value, Math::max);
                    if (value >= 3000) signals.merge(stage + " / over_3_seconds", 1, Integer::sum);
                }
            } catch (Exception ignored) { malformed++; }
        }
        erasures.forEach((key, count) -> { if (count >= 3) signals.put(key + " / multiple_erasures", count); });
        for (JSONObject e : open.values()) {
            if (now - e.optLong("at_ms") > 30000) signals.merge(e.optString("stage") + " / no_completion_record", 1, Integer::sum);
        }
        StringBuilder out = new StringBuilder("Sofia diagnostic review — last 24 hours\n");
        out.append("Generated: ").append(DateFormat.getDateTimeInstance().format(new Date(now))).append('\n');
        out.append("Events: ").append(events).append("; installed build observed: ").append(version == 0 ? "not recorded" : version).append('\n');
        if (events > 0) out.append("Coverage: ").append(DateFormat.getDateTimeInstance().format(new Date(first))).append(" — ")
                .append(DateFormat.getDateTimeInstance().format(new Date(last))).append('\n');
        section(out, "Recorded failures / blocked actions", problems);
        section(out, "Review signals (possible difficulty, not confirmed defects)", signals);
        out.append("\nLongest measured stages (ms)\n");
        maximum.forEach((k, v) -> out.append(k).append(": ").append(v).append('\n'));
        out.append("\nMissing events reported: ").append(lost).append("; unreadable lines: ").append(malformed).append('\n');
        out.append("No recorded failure does not prove that every action succeeded. Logs rotate; closed processes may leave incomplete spans.\n")
                .append("Printer acceptance confirms transfer only, not a physical printed page. Network state does not prove printer reachability.\n")
                .append("No audio, recognized customer words, handwriting images, keys, network names or printer addresses are included.\n");
        return out.toString();
    }
    private static void section(StringBuilder out, String heading, Map<String, Integer> values) {
        out.append('\n').append(heading).append('\n');
        if (values.isEmpty()) out.append("None recorded in retained events.\n");
        values.forEach((k, v) -> out.append(k).append(": ").append(v).append('\n'));
    }
}
