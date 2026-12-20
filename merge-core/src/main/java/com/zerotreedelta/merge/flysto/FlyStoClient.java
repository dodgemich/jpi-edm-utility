package com.zerotreedelta.merge.flysto;

import com.zerotreedelta.merge.net.Http;
import com.zerotreedelta.merge.net.Json;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * FlySto public API client: upload, processing state, duplicate lookup and tags. Blocking; run off the UI thread.
 * Docs: https://www.flysto.net/public-api/swagger ("Upload Logs" in the knowledge base).
 *
 * Token permissions used: Upload log files; Get processing state and created flights of an uploaded file;
 * Export flight list or individual flights; Change flight tags; Get aircraft list (settings only).
 */
public class FlyStoClient {

    private static final String BASE = "https://www.flysto.net/public-api";
    public static final String OFFSET_TAG_PREFIX = "edm-offset";
    public static final String HOURS_TAG_PREFIX = "edm-hrs-";

    private final String token;
    private final Http http = new Http();

    public static class UploadResult {
        public int httpStatus;
        public String fileId;
        public String body;
        public boolean duplicate;
    }

    public static class ProcessingState {
        public boolean processed;
        public String error;
        public List<String> logIds = new ArrayList<>();
        public String body;
    }

    /** An existing FlySto log that looks like the same flight. */
    public static class Match {
        public String logId;
        public String aircraft;
        public Instant takeoff;
        public long deltaSec;
    }

    public static class Aircraft {
        public String id;
        public String tailNumber;
        public String model;
        @Override public String toString() { return tailNumber + (model == null ? "" : " (" + model + ")"); }
    }

    public FlyStoClient(String token) {
        if (token == null || token.trim().isEmpty()) throw new IllegalArgumentException("FlySto token missing");
        this.token = token.trim();
    }

    public void cancel() { http.cancel(); }

    public static String logUrl(String logId) { return "https://www.flysto.net/logs/" + logId; }

    /** Tag used to mark which EDM flight a FlySto log came from (EDM flight numbers are unique per aircraft). */
    public static String edmTag(int flightNumber) { return "edm-" + flightNumber; }

    /** Tag recording the EDM clock offset applied when merging, e.g. "edm-offset+415s". */
    public static String offsetTag(long offsetSec) {
        return OFFSET_TAG_PREFIX + (offsetSec >= 0 ? "+" : "") + offsetSec + "s";
    }

    /** Tag with the EDM engine-hours counter at the end of the flight, e.g. "edm-hrs-1970.9". */
    public static String hoursTag(double hours) {
        return HOURS_TAG_PREFIX + String.format(java.util.Locale.US, "%.1f", hours);
    }

    // ---- aircraft (settings) ----

    public List<Aircraft> aircraft() throws IOException {
        Http.Response r = http.get(BASE + "/aircraft", headers());
        check(r, "aircraft list");
        List<Aircraft> out = new ArrayList<>();
        for (Object o : Json.arr(Json.obj(Json.parse(r.body)).get("aircraft"))) {
            Map<String, Object> m = Json.obj(o);
            Aircraft a = new Aircraft();
            a.id = Json.str(m.get("id"));
            a.tailNumber = Json.str(m.get("tail-number"));
            a.model = Json.str(m.get("model"));
            out.add(a);
        }
        return out;
    }

    // ---- upload ----

    /** Zips one file (FlySto wants exactly one log per ZIP) and uploads it. 409 = identical file already uploaded. */
    public UploadResult upload(String fileName, byte[] content, Http.Progress progress) throws IOException {
        ByteArrayOutputStream zipBytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(zipBytes)) {
            zip.putNextEntry(new ZipEntry(fileName));
            zip.write(content);
            zip.closeEntry();
        }
        Http.Response resp = http.send("POST", BASE + "/log-upload", headers(), zipBytes.toByteArray(), "application/zip", progress);
        UploadResult r = new UploadResult();
        r.httpStatus = resp.code;
        r.body = resp.body;
        r.duplicate = resp.code == 409;
        try {
            r.fileId = Json.str(Json.obj(Json.parse(resp.body)).get("fileId"));
        } catch (RuntimeException ignored) {
            // non-JSON error body
        }
        if (!resp.ok() && !r.duplicate) throw new IOException("FlySto upload failed: HTTP " + resp.code + " " + resp.body);
        return r;
    }

    public ProcessingState state(String fileId) throws IOException {
        Http.Response r = http.get(BASE + "/log-files/" + fileId, headers());
        ProcessingState s = new ProcessingState();
        s.body = r.body;
        if (r.code == 404) {
            // seen when FlySto discards a file during processing (e.g. it overlaps a flight already in the account)
            s.processed = true;
            s.error = "file not found - FlySto discarded it (likely a duplicate of an existing flight)";
            return s;
        }
        check(r, "processing state");
        Map<String, Object> m = Json.obj(Json.parse(r.body));
        s.processed = Boolean.TRUE.equals(m.get("processed"));
        s.error = Json.str(m.get("error"));
        for (Object id : Json.arr(m.get("logs"))) if (id instanceof String) s.logIds.add((String) id);
        return s;
    }

    /** Polls the processing state a limited number of times (the docs prefer webhooks; volume here is tiny). */
    public ProcessingState waitProcessed(String fileId, int attempts, long sleepMs, Http.Progress onPoll) throws IOException {
        ProcessingState s = null;
        for (int i = 0; i < attempts; i++) {
            s = state(fileId);
            if (s.processed || s.error != null) return s;
            if (onPoll != null) onPoll.percent(i + 1);
            http.pause(sleepMs);
        }
        return s;
    }

    // ---- duplicate lookup ----

    /** Exact duplicate check: a log on this tail already tagged with the EDM flight number. */
    public Match findByTag(String tailNumber, String tag) throws IOException {
        Http.Response r = http.get(BASE + "/logs?detail=brief&type=all&tags=" + Http.urlEncode(tag), headers());
        check(r, "tag search");
        for (Object o : Json.arr(Json.obj(Json.parse(r.body)).get("logs"))) {
            Map<String, Object> log = Json.obj(o);
            String tail = Json.str(log.get("aircraft"));
            if (tailNumber != null && tail != null && !tail.equalsIgnoreCase(tailNumber)) continue;
            Match m = new Match();
            m.logId = Json.str(log.get("id"));
            m.aircraft = tail;
            return m;
        }
        return null;
    }

    /**
     * Rough duplicate check: an existing log on the same tail whose takeoff is within toleranceSec of ours.
     * Uses the G5 (GPS) takeoff time, which does not move when the JPI alignment is re-tuned.
     */
    public Match findExisting(String tailNumber, Instant takeoff, long toleranceSec) throws IOException {
        LocalDate day = takeoff.atZone(ZoneOffset.UTC).toLocalDate();
        String url = BASE + "/logs?detail=essential&type=all&from-date=" + day.minusDays(1) + "&to-date=" + day.plusDays(1);
        Match best = null;
        int pages = 0;
        while (url != null && pages++ < 10) {
            Http.Response r = http.get(url, headers());
            check(r, "log list");
            Map<String, Object> root = Json.obj(Json.parse(r.body));
            for (Object o : Json.arr(root.get("logs"))) {
                Map<String, Object> log = Json.obj(o);
                String tail = Json.str(log.get("aircraft"));
                if (tailNumber != null && tail != null && !tail.equalsIgnoreCase(tailNumber)) continue;
                for (Instant t : takeoffTimes(log)) {
                    long d = Math.abs(t.getEpochSecond() - takeoff.getEpochSecond());
                    if (d <= toleranceSec && (best == null || d < best.deltaSec)) {
                        best = new Match();
                        best.logId = Json.str(log.get("id"));
                        best.aircraft = tail;
                        best.takeoff = t;
                        best.deltaSec = d;
                    }
                }
            }
            url = Json.str(root.get("next"));
        }
        return best;
    }

    // ---- tags ----

    /** Current tags of a log. FlySto returns them as one comma-separated "Tags" parameter. */
    public List<String> tags(String logId) throws IOException {
        Http.Response r = http.get(BASE + "/logs/" + logId + "?detail=essential", headers());
        check(r, "get log");
        List<String> out = new ArrayList<>();
        Map<String, Object> log = Json.obj(Json.parse(r.body));
        collectTags(log.get("tags"), out);
        for (Object o : Json.arr(log.get("parameters"))) {
            Map<String, Object> p = Json.obj(o);
            if ("Tags".equalsIgnoreCase(Json.str(p.get("name")))) {
                collectTags(p.get("tags"), out);
                collectTags(p.get("value"), out);
            }
        }
        return out;
    }

    public boolean addTag(String logId, String tag) throws IOException {
        return updateTags(logId, Collections.singletonList(tag));
    }

    /**
     * Adds tags while keeping the user's own (the API replaces the whole list). Tags starting with any of
     * replacePrefixes are dropped first so a re-aligned flight doesn't collect stale values. @return false if
     * nothing changed
     */
    public boolean updateTags(String logId, List<String> add, String... replacePrefixes) throws IOException {
        List<String> current = tags(logId);
        List<String> tags = new ArrayList<>();
        for (String t : current) {
            boolean stale = false;
            for (String p : replacePrefixes) if (t.startsWith(p) && !add.contains(t)) stale = true;
            if (!stale) tags.add(t);
        }
        for (String t : add) if (!tags.contains(t)) tags.add(t);
        if (tags.equals(current)) return false;
        StringBuilder b = new StringBuilder("[");
        for (int i = 0; i < tags.size(); i++) {
            if (i > 0) b.append(',');
            b.append('"').append(tags.get(i).replace("\\", "\\\\").replace("\"", "\\\"")).append('"');
        }
        b.append(']');
        Http.Response r = http.send("PUT", BASE + "/logs/" + logId + "/tags", headers(),
                b.toString().getBytes(StandardCharsets.UTF_8), "application/json", null);
        check(r, "set tags");
        return true;
    }

    // ---- helpers ----

    private static void collectTags(Object v, List<String> out) {
        if (v instanceof String) {
            for (String t : ((String) v).split(",")) if (!t.trim().isEmpty() && !out.contains(t.trim())) out.add(t.trim());
        }
        for (Object o : Json.arr(v)) {
            String t = o instanceof String ? (String) o : Json.str(Json.obj(o).get("name"));
            if (t != null && !out.contains(t)) out.add(t);
        }
    }

    private static List<Instant> takeoffTimes(Map<String, Object> log) {
        List<Instant> out = new ArrayList<>();
        for (Object o : Json.arr(log.get("takeoffs"))) addTime(out, Json.str(Json.obj(o).get("time")));
        for (Object o : Json.arr(log.get("parameters"))) {
            Map<String, Object> p = Json.obj(o);
            if ("Takeoff time".equals(Json.str(p.get("name")))) addTime(out, Json.str(p.get("value")));
        }
        return out;
    }

    private static void addTime(List<Instant> out, String iso) {
        if (iso == null) return;
        try { out.add(Instant.parse(iso)); } catch (RuntimeException ignored) { }
    }

    private Map<String, String> headers() {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Authorization", "Bearer " + token);
        h.put("Accept", "application/json");
        return h;
    }

    private static void check(Http.Response r, String what) throws IOException {
        if (!r.ok()) {
            String hint = r.code == 401 ? " (invalid token or missing token permission)" : "";
            throw new IOException("FlySto " + what + " failed: HTTP " + r.code + hint + " " + r.body);
        }
    }
}
