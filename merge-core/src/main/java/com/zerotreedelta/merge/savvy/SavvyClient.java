package com.zerotreedelta.merge.savvy;

import com.zerotreedelta.merge.net.Http;
import com.zerotreedelta.merge.net.Json;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * SavvyAviation engine-data upload (https://github.com/savvyaviation/api-docs), blocking, no Volley:
 * get-aircraft -> request_upload_url -> multipart POST to S3 -> poll upload_status.
 */
public class SavvyClient {

    private static final String BASE = "https://apps.savvyaviation.com";
    /** Statuses that mean "keep polling"; anything else is final (success, duplication, failure, ...). */
    private static final List<String> NON_FINAL = Arrays.asList("init", "waiting_for_file_upload", "compute_hash_digest", "parsing");

    private final String token;
    private final Http http = new Http();

    public static class Aircraft {
        public String id;
        public String registration;
        @Override public String toString() { return registration; }
    }

    public interface StatusListener {
        void status(String status);
    }

    public SavvyClient(String token) {
        if (token == null || token.trim().isEmpty()) throw new IllegalArgumentException("Savvy token missing");
        this.token = token.trim();
    }

    public void cancel() { http.cancel(); }

    public List<Aircraft> aircraft() throws IOException {
        Map<String, String> f = new LinkedHashMap<>();
        f.put("token", token);
        Http.Response r = http.send("POST", BASE + "/get-aircraft/", null, Http.form(f), "application/x-www-form-urlencoded", null);
        if (r.code == 404) throw new IOException("Savvy rejected the API token");
        if (!r.ok()) throw new IOException("Savvy aircraft list failed: HTTP " + r.code + " " + r.body);
        List<Aircraft> out = new ArrayList<>();
        for (Object o : Json.arr(Json.parse(r.body))) {
            Map<String, Object> m = Json.obj(o);
            Aircraft a = new Aircraft();
            a.id = idString(m.get("id"));
            a.registration = Json.str(m.get("registration_no"));
            out.add(a);
        }
        return out;
    }

    /**
     * Uploads a .JPI file and waits (bounded) for Savvy to finish parsing.
     * @return the final status, e.g. "success", "duplication", "failure"; or the last status if polling ran out
     */
    public String upload(String aircraftId, String fileName, byte[] content, Http.Progress progress, StatusListener listener)
            throws IOException {
        // 1. temporary S3 upload URL + signed fields
        Map<String, String> f = new LinkedHashMap<>();
        f.put("token", token);
        f.put("filename", fileName);
        Http.Response r = http.send("POST", BASE + "/request_upload_url/" + aircraftId + "/", null, Http.form(f),
                "application/x-www-form-urlencoded", null);
        if (!r.ok()) throw new IOException("Savvy upload URL request failed: HTTP " + r.code + " " + r.body);
        Map<String, Object> u = Json.obj(Json.parse(r.body));
        String fileId = idString(u.get("id"));
        String uploadUrl = Json.str(u.get("upload_url"));
        if (uploadUrl == null) uploadUrl = "https://savvyanalysis.s3.amazonaws.com/";
        Map<String, Object> fields = Json.obj(u.get("fields"));
        // never log the body here: it carries temporary S3 credentials
        if (fileId == null || fields.isEmpty()) throw new IOException("Savvy upload URL response missing id/fields");

        // 2. multipart POST to S3: signed fields first (in the order given), file part last; success = 204
        String boundary = "----jpiedm" + UUID.randomUUID().toString().replace("-", "");
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        for (Map.Entry<String, Object> e : fields.entrySet()) {
            write(body, "--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + e.getKey() + "\"\r\n\r\n"
                    + e.getValue() + "\r\n");
        }
        write(body, "--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"" + fileName
                + "\"\r\nContent-Type: application/octet-stream\r\n\r\n");
        body.write(content);
        write(body, "\r\n--" + boundary + "--\r\n");
        Http.Response s3 = http.send("POST", uploadUrl, null, body.toByteArray(), "multipart/form-data; boundary=" + boundary, progress);
        if (!s3.ok()) throw new IOException("Savvy S3 upload failed: HTTP " + s3.code);

        // 3. poll status
        Map<String, String> auth = new LinkedHashMap<>();
        auth.put("Authorization", "Bearer " + token);
        String status = "unknown";
        for (int i = 0; i < 24; i++) {
            Http.Response st = http.get(BASE + "/upload_status/" + fileId + "/", auth);
            if (st.ok()) {
                status = String.valueOf(Json.obj(Json.parse(st.body)).get("status"));
                if (listener != null) listener.status(status);
                if (!NON_FINAL.contains(status)) return status;
            }
            http.pause(5000);
        }
        return status;
    }

    /** Savvy ids come back as JSON numbers (or strings); render without a decimal point. */
    private static String idString(Object id) {
        if (id instanceof Double) return String.valueOf(((Double) id).longValue());
        return id == null ? null : String.valueOf(id);
    }

    private static void write(ByteArrayOutputStream b, String s) {
        byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
        b.write(bytes, 0, bytes.length);
    }
}
