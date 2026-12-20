package com.zerotreedelta.merge.jpi;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Parser for the binary .JPI download produced by JPI EDM monitors (verified against an EDM-700).
 *
 * Layout: ASCII header lines "$X,...*CS\r\n" ending with "$L", then each flight listed in a "$D,num,words"
 * line, back to back, each "words" 16-bit words long.
 *
 * Flight: big-endian header of 7 words (flight number, flags lo, flags hi, ?, ?, date, time) + checksum byte,
 * then delta-compressed records:
 *   decodeFlags (byte, repeated twice), repeatCount (byte),
 *   fieldFlags[k] for each bit k set in decodeFlags,
 *   signFlags[k]  for each bit k set in decodeFlags except k = 6, 7,
 *   one delta byte per set field-flag bit, then a checksum byte.
 *   High-byte fields 48..63 (flag bytes 6, 7) use the sign bit of their low field (0..15).
 * Field values start at 0xF0 (high-byte fields 48..55 start at 0) and accumulate the signed deltas.
 */
public class JpiFile {

    private static final int DEFAULT_INTERVAL = 6;

    private final List<String> headerLines = new ArrayList<>();
    private final List<JpiFlight> flights = new ArrayList<>();
    private String tailNumber = "";
    private int model;
    private Integer fuelCapacityGal;
    private LocalDateTime downloadClock;
    private Double downloadEngineHours;

    public static JpiFile parse(Path path, ZoneId edmClockZone, Integer intervalOverride) throws IOException {
        return parse(Files.readAllBytes(path), edmClockZone, intervalOverride);
    }

    public static JpiFile parse(byte[] data, ZoneId edmClockZone, Integer intervalOverride) {
        JpiFile f = new JpiFile();
        int pos = 0;
        List<int[]> flightIndex = new ArrayList<>();
        while (pos < data.length) {
            int nl = indexOf(data, (byte) '\n', pos);
            if (nl < 0) throw new IllegalArgumentException("No $L header terminator found");
            String line = new String(data, pos, nl - pos, StandardCharsets.US_ASCII).trim();
            pos = nl + 1;
            f.headerLines.add(line);
            String body = line.contains("*") ? line.substring(0, line.indexOf('*')) : line;
            String[] parts = body.split(",");
            if (line.startsWith("$U")) {
                f.tailNumber = parts.length > 1 ? parts[1].replace("_", "").trim() : "";
            } else if (line.startsWith("$F")) {
                // $F,<?>,<full-fuel capacity>,<?>,<K-factor>,<K-factor>  e.g. "$F,0, 54, 40,2872,2872"
                int cap = parts.length > 2 ? parseIntSafe(parts[2]) : 0;
                f.fuelCapacityGal = cap > 0 ? cap : null;
            } else if (line.startsWith("$T")) {
                // $T,<month>,<day>,<yy>,<hh>,<mm>,<engine hours x10>: EDM clock (minute resolution) and counter at download
                if (parts.length > 6) {
                    try {
                        f.downloadClock = LocalDateTime.of(2000 + parseIntSafe(parts[3]), parseIntSafe(parts[1]),
                                parseIntSafe(parts[2]), parseIntSafe(parts[4]), parseIntSafe(parts[5]));
                    } catch (RuntimeException e) {
                        f.downloadClock = null;
                    }
                    int h = parseIntSafe(parts[6]);
                    f.downloadEngineHours = h > 0 ? h / 10.0 : null;
                }
            } else if (line.startsWith("$C")) {
                f.model = parseIntSafe(parts.length > 1 ? parts[1] : "0");
            } else if (line.startsWith("$D")) {
                flightIndex.add(new int[]{parseIntSafe(parts[1]), parseIntSafe(parts[2])});
            } else if (line.startsWith("$L")) {
                break;
            }
        }
        int interval = intervalOverride != null ? intervalOverride : DEFAULT_INTERVAL;
        for (int[] fi : flightIndex) {
            int len = fi[1] * 2;
            if (pos + len > data.length) break;
            JpiFlight flight = decodeFlight(data, pos, len, edmClockZone, interval);
            if (flight != null) f.flights.add(flight);
            pos += len;
        }
        for (int i = 0; i < f.flights.size(); i++) {
            JpiFlight cur = f.flights.get(i);
            cur.setEngineHoursEnd(i + 1 < f.flights.size() ? f.flights.get(i + 1).getEngineHoursStart() : f.downloadEngineHours);
        }
        return f;
    }

    private static JpiFlight decodeFlight(byte[] d, int off, int len, ZoneId zone, int interval) {
        if (len < 15) return null;
        int number = u16(d, off);
        int w3 = u16(d, off + 6);
        int w4 = u16(d, off + 8);
        int date = u16(d, off + 10);
        int time = u16(d, off + 12);
        int day = date & 0x1F, month = (date >> 5) & 0x0F, year = 2000 + (date >> 9);
        int sec = (time & 0x1F) * 2, min = (time >> 5) & 0x3F, hour = time >> 11;
        LocalDateTime ldt;
        try {
            ldt = LocalDateTime.of(year, month, day, hour, min, sec);
        } catch (RuntimeException e) {
            return null;
        }

        int p = off + 15;
        int end = off + len;
        int[] vals = new int[64];
        for (int i = 0; i < 64; i++) vals[i] = (i >= JpiFlight.HI_BYTE_BASE && i < JpiFlight.HI_BYTE_BASE + 8) ? 0 : 0xF0;
        List<int[]> recs = new ArrayList<>();
        int[] fieldFlags = new int[8];
        int[] signFlags = new int[8];

        while (p + 3 <= end) {
            int a = d[p] & 0xFF, b = d[p + 1] & 0xFF, rep = d[p + 2] & 0xFF;
            if (a != b) break;
            int q = p + 3;
            for (int k = 0; k < 8; k++) {
                fieldFlags[k] = 0;
                signFlags[k] = 0;
            }
            for (int k = 0; k < 8; k++) if ((a >> k & 1) != 0) fieldFlags[k] = d[q++] & 0xFF;
            for (int k = 0; k < 8; k++) if ((a >> k & 1) != 0 && k != 6 && k != 7) signFlags[k] = d[q++] & 0xFF;
            int count = 0;
            for (int k = 0; k < 8; k++) count += Integer.bitCount(fieldFlags[k]);
            if (q + count + 1 > end) break;   // truncated / padding
            for (int r = 0; r < rep; r++) recs.add(vals.clone());
            for (int k = 0; k < 8; k++) {
                for (int bit = 0; bit < 8; bit++) {
                    if ((fieldFlags[k] >> bit & 1) != 0) {
                        int v = d[q++] & 0xFF;
                        // bytes 6/7 (high bytes of fields 0..15) have no sign byte: they share the low field's sign
                        int signByte = k >= 6 ? signFlags[k - 6] : signFlags[k];
                        if ((signByte >> bit & 1) != 0) v = -v;
                        vals[k * 8 + bit] += v;
                    }
                }
            }
            q++; // checksum
            recs.add(vals.clone());
            p = q;
        }
        return new JpiFlight(number, ldt.atZone(zone).toInstant(), interval, Collections.unmodifiableList(recs), w3, w4);
    }

    private static int u16(byte[] d, int o) { return ((d[o] & 0xFF) << 8) | (d[o + 1] & 0xFF); }

    private static int indexOf(byte[] d, byte b, int from) {
        for (int i = from; i < d.length; i++) if (d[i] == b) return i;
        return -1;
    }

    private static int parseIntSafe(String s) {
        try { return Integer.parseInt(s.trim()); } catch (RuntimeException e) { return 0; }
    }

    public List<String> getHeaderLines() { return headerLines; }
    public List<JpiFlight> getFlights() { return flights; }
    public String getTailNumber() { return tailNumber; }
    public int getModel() { return model; }

    /** EDM clock when the download was made ($T header, minute resolution, EDM time zone); null if absent. */
    public LocalDateTime getDownloadClock() { return downloadClock; }

    /** EDM engine-hours counter at download ($T header); null if absent. */
    public Double getDownloadEngineHours() { return downloadEngineHours; }

    /** Full-fuel capacity (gal) programmed in the EDM ($F header); null if absent. */
    public Integer getFuelCapacityGal() { return fuelCapacityGal; }
}
