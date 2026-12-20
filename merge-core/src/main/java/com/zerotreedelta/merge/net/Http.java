package com.zerotreedelta.merge.net;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * Blocking HTTP on HttpURLConnection (Android and desktop alike). Run it off the UI thread. Every call has
 * connect/read timeouts; {@link #cancel()} disconnects the call in flight from another thread; uploads are
 * written in chunks with progress callbacks.
 */
public class Http {

    public interface Progress {
        /** Called with 0..100 as the request body is sent. */
        void percent(int pct);
    }

    public static class Response {
        public final int code;
        public final String body;

        Response(int code, String body) {
            this.code = code;
            this.body = body;
        }

        public boolean ok() { return code >= 200 && code < 300; }
    }

    public static final int CONNECT_TIMEOUT_MS = 20_000;
    public static final int READ_TIMEOUT_MS = 120_000;
    private static final int CHUNK = 32 * 1024;

    private volatile HttpURLConnection current;
    private volatile boolean cancelled;

    public Response get(String url, Map<String, String> headers) throws IOException {
        return send("GET", url, headers, null, null, null);
    }

    public Response send(String method, String url, Map<String, String> headers, byte[] body, String contentType,
                         Progress progress) throws IOException {
        if (cancelled) throw new InterruptedIOException("cancelled");
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        current = c;
        try {
            c.setRequestMethod(method);
            c.setConnectTimeout(CONNECT_TIMEOUT_MS);
            c.setReadTimeout(READ_TIMEOUT_MS);
            if (headers != null) for (Map.Entry<String, String> h : headers.entrySet()) c.setRequestProperty(h.getKey(), h.getValue());
            if (body != null) {
                if (contentType != null) c.setRequestProperty("Content-Type", contentType);
                c.setDoOutput(true);
                c.setFixedLengthStreamingMode(body.length);
                try (OutputStream os = c.getOutputStream()) {
                    int lastPct = -1;
                    for (int off = 0; off < body.length; off += CHUNK) {
                        if (cancelled) throw new InterruptedIOException("cancelled");
                        os.write(body, off, Math.min(CHUNK, body.length - off));
                        int pct = (int) ((off + Math.min(CHUNK, body.length - off)) * 100L / Math.max(1, body.length));
                        if (progress != null && pct / 25 != lastPct / 25) {   // report at 25% steps
                            progress.percent(pct);
                            lastPct = pct;
                        }
                    }
                }
            }
            int code = c.getResponseCode();
            return new Response(code, readBody(c, code));
        } catch (IOException e) {
            if (cancelled) throw new InterruptedIOException("cancelled");
            throw e;
        } finally {
            current = null;
            c.disconnect();
        }
    }

    /** Abort the call in flight (if any) and refuse new ones until {@link #reset()}. Safe from any thread. */
    public void cancel() {
        cancelled = true;
        HttpURLConnection c = current;
        if (c != null) c.disconnect();
    }

    public void reset() { cancelled = false; }

    public boolean isCancelled() { return cancelled; }

    /** Sleep that wakes early (with an exception) if the client is cancelled; for status polling. */
    public void pause(long ms) throws IOException {
        long end = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < end) {
            if (cancelled) throw new InterruptedIOException("cancelled");
            try {
                Thread.sleep(Math.min(250, Math.max(1, end - System.currentTimeMillis())));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("interrupted");
            }
        }
    }

    private static String readBody(HttpURLConnection c, int code) throws IOException {
        InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
        if (in == null) return "";
        try (InputStream is = in) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) b.write(buf, 0, n);
            return new String(b.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    public static String urlEncode(String s) {
        try {
            return java.net.URLEncoder.encode(s, "UTF-8");
        } catch (java.io.UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
    }

    /** application/x-www-form-urlencoded body. */
    public static byte[] form(Map<String, String> fields) {
        StringBuilder b = new StringBuilder();
        for (Map.Entry<String, String> f : fields.entrySet()) {
            if (b.length() > 0) b.append('&');
            b.append(urlEncode(f.getKey())).append('=').append(urlEncode(f.getValue()));
        }
        return b.toString().getBytes(StandardCharsets.UTF_8);
    }
}
