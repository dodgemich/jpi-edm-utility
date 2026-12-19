package com.zerotreedelta.merge.g5;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Garmin G5 DATA_LOG.CSV reader. The file is an append log: "#info" line, long header, short header, rows
 * (1 Hz, UTC). Header blocks may repeat later in the file; each one resets the column map.
 *
 * Only rows inside [from, to] are kept so a large card log doesn't have to sit in memory.
 */
public class G5Log {

    /** One 1 Hz row: values addressed by the short header name (e.g. "IAS", "GndSpd"). */
    public static class Row {
        public final long epochSec;
        private final String[] values;
        private final Map<String, Integer> columns;

        Row(long epochSec, String[] values, Map<String, Integer> columns) {
            this.epochSec = epochSec;
            this.values = values;
            this.columns = columns;
        }

        /** Cleaned string value ("+-0.07" -> "-0.07", "+44.9" -> "44.9"), or "" if missing. */
        public String get(String col) {
            Integer i = columns.get(col);
            if (i == null || i >= values.length) return "";
            return clean(values[i]);
        }

        /** Numeric value, or NaN if missing/unparseable. */
        public double num(String col) {
            String s = get(col);
            if (s.isEmpty()) return Double.NaN;
            try { return Double.parseDouble(s); } catch (NumberFormatException e) { return Double.NaN; }
        }
    }

    /** A continuous power-on run of the G5 (no gap longer than the split threshold). */
    public static class Segment {
        public final List<Row> rows = new ArrayList<>();
        public long start() { return rows.get(0).epochSec; }
        public long end() { return rows.get(rows.size() - 1).epochSec; }
        @Override public String toString() {
            return Instant.ofEpochSecond(start()) + " -> " + Instant.ofEpochSecond(end()) + " (" + rows.size() + " rows)";
        }
    }

    private final TreeMap<Long, Row> rows = new TreeMap<>();
    private String serialNumber = "";
    private String softwareVersion = "";

    /** A G5 log file: a path on the desktop, a SAF document on Android. */
    public interface Source {
        String name();
        InputStream open() throws IOException;
    }

    public static Source fileSource(final Path p) {
        return new Source() {
            @Override public String name() { return p.getFileName().toString(); }
            @Override public InputStream open() throws IOException { return Files.newInputStream(p); }
        };
    }

    public static G5Log read(List<Path> files, Instant from, Instant to) throws IOException {
        List<Source> sources = new java.util.ArrayList<>();
        for (Path p : files) sources.add(fileSource(p));
        return readSources(sources, from, to);
    }

    /** Reads only rows in [from, to] (null = unbounded) from each source; the first row seen for a second wins. */
    public static G5Log readSources(List<Source> sources, Instant from, Instant to) throws IOException {
        G5Log log = new G5Log();
        for (Source src : sources) {
            try (InputStream in = src.open()) {
                log.readStream(in, from == null ? Long.MIN_VALUE : from.getEpochSecond(),
                        to == null ? Long.MAX_VALUE : to.getEpochSecond());
            }
        }
        return log;
    }

    public void readStream(InputStream in, long from, long to) throws IOException {
        BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.ISO_8859_1), 1 << 16);
        Map<String, Integer> columns = null;
        String line;
        boolean expectShortHeader = false;
        while ((line = br.readLine()) != null) {
            if (line.isEmpty()) continue;
            if (line.startsWith("#info")) {
                parseInfo(line);
                expectShortHeader = false;
                continue;
            }
            if (line.startsWith("UTC Date")) {
                // long header comes first, then the short header; keep the last one seen
                Map<String, Integer> m = new HashMap<>();
                String[] h = line.split(",", -1);
                for (int i = 0; i < h.length; i++) m.put(h[i].trim(), i);
                if (!expectShortHeader) {
                    expectShortHeader = true;
                    columns = m;
                } else {
                    // short header: add short names alongside the long ones
                    columns.putAll(m);
                    expectShortHeader = false;
                }
                continue;
            }
            expectShortHeader = false;
            if (columns == null) continue;
            // date/time are the first two fields
            int c1 = line.indexOf(','), c2 = c1 < 0 ? -1 : line.indexOf(',', c1 + 1);
            if (c2 < 0) continue;
            long t;
            try {
                t = LocalDate.parse(line.substring(0, c1)).atTime(LocalTime.parse(line.substring(c1 + 1, c2)))
                        .toEpochSecond(ZoneOffset.UTC);
            } catch (RuntimeException e) {
                continue;
            }
            if (t < from || t > to) continue;
            if (!rows.containsKey(t)) rows.put(t, new Row(t, line.split(",", -1), columns));
        }
    }

    private void parseInfo(String line) {
        for (String part : line.split(",")) {
            String[] kv = part.split("=", 2);
            if (kv.length != 2) continue;
            String v = kv[1].replace("\"", "").trim();
            if (kv[0].trim().equals("serial_number")) serialNumber = v;
            if (kv[0].trim().equals("software_version")) softwareVersion = v;
        }
    }

    /** Split rows into power-on segments wherever the log has a gap longer than maxGapSec. */
    public List<Segment> segments(int maxGapSec) {
        List<Segment> out = new ArrayList<>();
        Segment cur = null;
        long prev = Long.MIN_VALUE;
        for (Row r : rows.values()) {
            if (cur == null || r.epochSec - prev > maxGapSec) {
                cur = new Segment();
                out.add(cur);
            }
            cur.rows.add(r);
            prev = r.epochSec;
        }
        return out;
    }

    public Row at(long epochSec) { return rows.get(epochSec); }
    public int size() { return rows.size(); }
    public String getSerialNumber() { return serialNumber; }
    public String getSoftwareVersion() { return softwareVersion; }

    static String clean(String s) {
        if (s == null) return "";
        s = s.trim();
        if (s.startsWith("+-")) s = s.substring(1);
        else if (s.startsWith("+")) s = s.substring(1);
        return s;
    }
}
