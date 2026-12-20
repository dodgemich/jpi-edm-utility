package com.zerotreedelta.merge.jpi;

import java.time.Instant;
import java.util.List;

/**
 * One decoded flight from a JPI EDM download. Values are the raw accumulated
 * field values per record (see {@link JpiFile} for the field index map).
 */
public class JpiFlight {

    // Field indexes in the EDM 700-style record (8 bytes x 8 bits = 64 fields).
    public static final int EGT1 = 0;      // EGT1..6 = 0..5, high bytes at 48..53
    public static final int T1 = 6;        // TIT1 (high byte 54)
    public static final int T2 = 7;        // TIT2 (high byte 55)
    public static final int CHT1 = 8;      // CHT1..6 = 8..13
    public static final int CLD = 14;      // CHT cooling rate, deg F/min (signed)
    public static final int OIL = 15;      // Oil temp, deg F
    public static final int MARK = 16;
    public static final int BAT = 20;      // volts x10
    public static final int OAT = 21;      // deg F (as configured on the EDM)
    public static final int USD = 22;      // fuel used, gal x10 (cumulative since EDM reset)
    public static final int FF = 23;       // fuel flow, gph x10
    public static final int HI_BYTE_BASE = 48;

    private final int number;
    private final Instant start;
    private final int intervalSec;
    private final List<int[]> records;
    private final int headerWord3;
    private final int headerWord4;
    private Double engineHoursEnd;

    public JpiFlight(int number, Instant start, int intervalSec, List<int[]> records, int headerWord3, int headerWord4) {
        this.number = number;
        this.start = start;
        this.intervalSec = intervalSec;
        this.records = records;
        this.headerWord3 = headerWord3;
        this.headerWord4 = headerWord4;
    }

    public int getNumber() { return number; }
    public Instant getStart() { return start; }
    public int getIntervalSec() { return intervalSec; }
    public int size() { return records.size(); }
    public int getHeaderWord3() { return headerWord3; }
    public int getHeaderWord4() { return headerWord4; }

    /** EDM engine-hours counter at the start of this flight (header word 4, tenths of an hour). */
    public double getEngineHoursStart() { return headerWord4 / 10.0; }

    /**
     * Counter at the end of this flight: the next flight's start value, or the download's $T value for the last
     * flight in the file. Null when unknown.
     */
    public Double getEngineHoursEnd() { return engineHoursEnd; }

    void setEngineHoursEnd(Double hours) { this.engineHoursEnd = hours; }

    public Instant getEnd() { return start.plusSeconds((long) records.size() * intervalSec); }

    public long durationSec() { return (long) records.size() * intervalSec; }

    public int raw(int rec, int field) { return records.get(rec)[field]; }

    public int egt(int rec, int cyl) { return raw(rec, EGT1 + cyl) + 256 * raw(rec, HI_BYTE_BASE + cyl); }

    public int tit(int rec, int which) { return raw(rec, T1 + which) + 256 * raw(rec, HI_BYTE_BASE + 6 + which); }

    public int cht(int rec, int cyl) { return raw(rec, CHT1 + cyl); }

    public double ff(int rec) { return raw(rec, FF) / 10.0; }

    public double fuelUsed(int rec) { return raw(rec, USD) / 10.0; }

    public double volts(int rec) { return raw(rec, BAT) / 10.0; }

    public double maxFf() {
        double m = 0;
        for (int i = 0; i < size(); i++) m = Math.max(m, ff(i));
        return m;
    }

    /** True if the field changes at any point in the flight (constant fields are usually probes that aren't fitted). */
    public boolean varies(int field) {
        if (records.isEmpty()) return false;
        int first = records.get(0)[field];
        for (int[] r : records) if (r[field] != first) return true;
        return false;
    }

    /** True for a real flight rather than a ground run/stub: long enough and shows takeoff-power fuel flow. */
    public boolean looksLikeFlight() {
        return durationSec() >= 10 * 60 && maxFf() >= 12.0;
    }

    @Override
    public String toString() {
        return String.format(java.util.Locale.US, "#%d start=%s records=%d interval=%ds duration=%dm maxFF=%.1f fuelUsed=%.1f->%.1f edmHours=%.1f->%s",
                number, start, size(), intervalSec, durationSec() / 60, maxFf(),
                size() > 0 ? fuelUsed(0) : 0, size() > 0 ? fuelUsed(size() - 1) : 0,
                getEngineHoursStart(), engineHoursEnd == null ? "?" : String.format(java.util.Locale.US, "%.1f", engineHoursEnd));
    }
}
