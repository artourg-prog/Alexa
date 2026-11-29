package com.tailoring24.diagnostics;

import org.json.JSONObject;
import org.junit.Test;
import java.util.*;
import static org.junit.Assert.*;

public class DiagnosticReportTest {
    private static final long NOW = 1800000000000L;
    private String event(String stage, String outcome, long value, long at) throws Exception {
        return new JSONObject().put("stage", stage).put("outcome", outcome).put("value", value)
                .put("at_ms", at).put("session", "s").toString();
    }
    @Test public void separatesObservedFailuresFromRepeatAndDelaySignals() throws Exception {
        String report = DiagnosticReport.summarize(Arrays.asList(
                event("field_phone", "ink_unresolved", 0, NOW-1000),
                event("print_request", "repeated", 1, NOW-900),
                event("scribe_latency_apply", "measured", 4500, NOW-800),
                event("sync_queue", "still_pending", 6000, NOW-700)), NOW);
        assertTrue(report.contains("field_phone / ink_unresolved: 1"));
        assertTrue(report.contains("print_request / repeated: 1"));
        assertTrue(report.contains("scribe_latency_apply / over_3_seconds: 1"));
        assertFalse(report.contains("sync_queue / over_3_seconds"));
        assertTrue(report.contains("possible difficulty, not confirmed defects"));
    }
    @Test public void excludesOldFutureAndMalformedEventsWithoutInventingSuccess() throws Exception {
        String report = DiagnosticReport.summarize(Arrays.asList("broken", event("print", "failed", 0, NOW-90000000),
                event("print", "failed", 0, NOW+1000)), NOW);
        assertTrue(report.contains("Events: 0"));
        assertTrue(report.contains("unreadable lines: 1"));
        assertFalse(report.contains("print / failed"));
        assertTrue(report.contains("does not prove that every action succeeded"));
    }
    @Test public void missingCompletionRemainsSignalNotProofOfFailure() throws Exception {
        JSONObject start = new JSONObject(event("print_attempt", "started", 0, NOW-40000)).put("span", "one");
        JSONObject ended = new JSONObject(event("print_transfer", "accepted", 100, NOW-2000)).put("span", "two");
        JSONObject second = new JSONObject(event("print_transfer", "started", 0, NOW-3000)).put("span", "two");
        String report = DiagnosticReport.summarize(Arrays.asList(start.toString(),second.toString(),ended.toString()), NOW);
        assertTrue(report.contains("print_attempt / no_completion_record: 1"));
        assertFalse(report.contains("print_transfer / no_completion_record"));
        assertTrue(report.contains("not a physical printed page"));
    }
    @Test public void doesNotEchoCustomerOrSecretStringsAndUsesActualExitDate() throws Exception {
        JSONObject e = new JSONObject(event("process_exit", "observed", 0, NOW-100));
        e.put("metrics",new JSONObject().put("reason",4).put("at_ms",NOW-90000000));
        e.put("customer","SECRET_CUSTOMER").put("key","SECRET_KEY");
        String report=DiagnosticReport.summarize(Arrays.asList(e.toString()),NOW);
        assertFalse(report.contains("SECRET"));
        assertFalse(report.contains("process_exit / crash"));
    }
}
