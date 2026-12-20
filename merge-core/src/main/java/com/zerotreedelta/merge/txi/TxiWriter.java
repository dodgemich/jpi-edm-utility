package com.zerotreedelta.merge.txi;

import com.zerotreedelta.merge.align.FlightAligner;
import com.zerotreedelta.merge.g5.G5Log;
import com.zerotreedelta.merge.jpi.JpiFlight;

import java.io.IOException;
import java.io.Writer;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/**
 * Writes the merged flight as a Garmin flight-display CSV (the "#airframe_info" TXi/G1000/G3X layout that
 * FlySto and fly.garmin import). One row per second over the aligned span; engine values are held from the
 * most recent EDM record.
 */
public class TxiWriter {

    static final String[] COLUMNS = {
            "Lcl Date", "Lcl Time", "UTCOfst", "AtvWpt", "Latitude", "Longitude", "AltB", "BaroA", "AltMSL", "OAT",
            "IAS", "GndSpd", "VSpd", "Pitch", "Roll", "LatAc", "NormAc", "HDG", "TRK", "amp1", "bus1volts",
            "FQtyL", "FQtyR", "FQtyLlbs", "FQtyRlbs", "E1 FFlow", "E1 FPres", "E1 OilT", "E1 OilP", "E1 MAP", "E1 RPM",
            "E1 CHT1", "E1 CHT2", "E1 CHT3", "E1 CHT4", "E1 CHT5", "E1 CHT6", "E1 CHT CLD",
            "E1 EGT1", "E1 EGT2", "E1 EGT3", "E1 EGT4", "E1 EGT5", "E1 EGT6", "E1 TIT1", "E2 TIT1", "E1 IAT", "E1 CDT",
            "AltGPS", "TAS", "HSIS", "CRS", "NAV1", "NAV2", "HCDI", "VCDI", "WndSpd", "WndDr", "WptDst", "WptBrg",
            "MagVar", "AfcsOn", "RollM", "PitchM", "RollC", "PitchC", "VSpdG", "GPSfix", "HAL", "VAL", "HPLwas",
            "HPLfd", "VPLwas", "AltPress"};

    static final String[] UNITS = {
            "#yyy-mm-dd", "hh:mm:ss", "hh:mm", "ident", "degrees", "degrees", "ft Baro", "inch", "ft msl", "deg C",
            "kt", "kt", "fpm", "deg", "deg", "G", "G", "deg", "deg", "amps", "volts", "gals", "gals", "lbs", "lbs",
            "gph", "psi", "deg F", "psi", "Hg", "rpm", "deg F", "deg F", "deg F", "deg F", "deg F", "deg F", "deg F/min",
            "deg F", "deg F", "deg F", "deg F", "deg F", "deg F", "deg F", "deg F", "deg F", "deg F", "ft wgs", "kt",
            "enum", "deg", "MHz", "MHz", "fsd", "fsd", "kt", "deg", "nm", "deg", "deg", "bool", "enum", "enum", "deg",
            "deg", "fpm", "enum", "mt", "mt", "mt", "mt", "mt", "ft"};

    public static class Options {
        /** One fixed UTC offset for the whole file (set at takeoff), like a real Garmin unit; no mid-file DST switch. */
        public ZoneOffset utcOffset = ZoneOffset.UTC;
        public String airframeName = "N5503D";
        public String systemId = "JPIG5MERGE";
        /**
         * Fuel on board (gal) when the EDM's fuel-used counter was last reset (the EDM's programmed full-fuel
         * capacity, from the JPI $F header); null = don't write fuel quantity.
         */
        public Double startFuelGal;
        public double fuelLbsPerGal = 6.0;
    }

    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss");
    private static final DateTimeFormatter OFS = DateTimeFormatter.ofPattern("xxx");

    private final Options opt;

    public TxiWriter(Options opt) { this.opt = opt; }

    /** @return number of data rows written */
    public int write(FlightAligner.Result a, G5Log g5, Writer out) throws IOException {
        JpiFlight f = a.flight;
        boolean oil = f.varies(JpiFlight.OIL);
        boolean tit = f.varies(JpiFlight.T1);

        out.write("#airframe_info, log_version=\"1.00\", airframe_name=\"" + opt.airframeName
                + "\", unit_software_part_number=\"006-B2014-1G\", unit_software_version=\"2.20\", system_software_part_number=\"006-B2014-1G\", system_id=\""
                + opt.systemId + "\", mode=NORMAL,\n");
        out.write(String.join(",", UNITS) + "\n");
        out.write(String.join(",", COLUMNS) + "\n");

        long engStart = f.getStart().getEpochSecond() + a.offsetSec;
        int interval = f.getIntervalSec();
        String[] v = new String[COLUMNS.length];
        String[] live = new String[COLUMNS.length];
        G5Log.Row lastFix = null;   // most recent row with a GPS position and ground speed
        int rowsWritten = 0;
        for (long t = a.outStart; t <= a.outEnd; t++) {
            for (int i = 0; i < v.length; i++) v[i] = "";

            G5Log.Row g = g5.at(t);
            boolean hasFix = g != null && !g.get("GPS Fix Status").isEmpty() && !g.get("Latitude").isEmpty()
                    && !g.get("GndSpd").isEmpty();
            if (hasFix) {
                lastFix = g;
                fillG5(g, v);
            } else if (lastFix != null && lastFix.num("GndSpd") <= 1.0) {
                // Stopped and the G5 lost GPS / power (master off) or its log ended: hold the parked state,
                // overlaying whatever the G5 still reports (attitude etc. on its backup battery).
                fillG5(lastFix, v);
                if (g != null) {
                    for (int i = 0; i < live.length; i++) live[i] = "";
                    fillG5(g, live);
                    for (String col : LIVE_WHEN_PARKED) {
                        String val = live[index(col)];
                        if (!val.isEmpty()) set(v, col, val);
                    }
                }
                set(v, "IAS", "0.0");
                set(v, "TAS", "0");
                set(v, "GndSpd", "0.0");
                set(v, "VSpd", "0");
                set(v, "WndSpd", "");
                set(v, "WndDr", "");
            } else if (g != null) {
                fillG5(g, v);
            }
            OffsetDateTime local = Instant.ofEpochSecond(t).atOffset(opt.utcOffset);
            v[0] = DATE.format(local);
            v[1] = TIME.format(local);
            v[2] = OFS.format(local);

            long k = Math.floorDiv(t - engStart, interval);
            if (k >= 0 && k < f.size()) fillEngine(f, (int) k, v, oil, tit);

            out.write(String.join(",", v));
            out.write('\n');
            rowsWritten++;
        }
        return rowsWritten;
    }

    private void fillG5(G5Log.Row g, String[] v) {
        set(v, "Latitude", g.get("Latitude"));
        set(v, "Longitude", g.get("Longitude"));
        set(v, "AltB", g.get("AltB"));
        set(v, "BaroA", g.get("Baro Setting (inch Hg)"));
        set(v, "AltMSL", g.get("AltB"));          // G5 has no geoid MSL; baro-corrected altitude is the closest
        set(v, "AltPress", g.get("AltMSL"));      // G5 short name "AltMSL" is pressure altitude
        set(v, "AltGPS", g.get("AltGPS"));
        set(v, "OAT", g.get("OAT"));
        set(v, "IAS", g.get("IAS"));
        set(v, "TAS", g.get("TAS"));
        set(v, "GndSpd", g.get("GndSpd"));
        set(v, "VSpd", g.get("VSpd"));
        set(v, "Pitch", g.get("Pitch"));
        set(v, "Roll", g.get("Roll"));
        set(v, "LatAc", g.get("Lateral Acceleration (G)"));
        double nz = g.num("Normal Acceleration (G)");
        if (!Double.isNaN(nz)) set(v, "NormAc", fmt(nz - 1.0, 3));  // Garmin flight-display logs are 1G-relative
        set(v, "HDG", g.get("HDG"));
        set(v, "TRK", g.get("TRK"));
        set(v, "MagVar", g.get("MagVar"));
        set(v, "CRS", g.get("Nav Course (deg)"));
        set(v, "HCDI", g.get("Horizontal Deviation"));
        set(v, "VCDI", g.get("Vertical Deviation"));
        String src = g.get("Active Nav Source");
        if (!src.isEmpty()) set(v, "HSIS", src.equals("GPS") ? "GPS1" : src);
        String fix = g.get("GPS Fix Status");
        int sp = fix.indexOf(' ');
        set(v, "GPSfix", sp > 0 ? fix.substring(0, sp) : fix);

        String ws = g.get("WndSpd"), wd = g.get("WndDr");
        if (!ws.isEmpty() && !wd.isEmpty()) {
            set(v, "WndSpd", ws);
            set(v, "WndDr", wd);
        } else {
            double[] w = deriveWind(g);
            if (w != null) {
                set(v, "WndSpd", fmt(w[0], 1));
                set(v, "WndDr", fmt(w[1], 0));
            }
        }
    }

    /** Wind triangle from TAS/true heading vs GS/track; only when airborne. {speed kt, direction from, deg true}. */
    static double[] deriveWind(G5Log.Row g) {
        double tas = g.num("TAS"), hdg = g.num("HDG"), gs = g.num("GndSpd"), trk = g.num("TRK"), ias = g.num("IAS");
        double var = g.num("MagVar");
        if (Double.isNaN(tas) || Double.isNaN(hdg) || Double.isNaN(gs) || Double.isNaN(trk) || Double.isNaN(ias) || ias < 70) return null;
        double th = Math.toRadians(hdg + (Double.isNaN(var) ? 0 : var));
        double tr = Math.toRadians(trk);
        // wind vector (blowing toward) = ground vector - air vector
        double wx = gs * Math.sin(tr) - tas * Math.sin(th);
        double wy = gs * Math.cos(tr) - tas * Math.cos(th);
        double spd = Math.hypot(wx, wy);
        double from = (Math.toDegrees(Math.atan2(wx, wy)) + 180 + 360) % 360;
        return new double[]{spd, from};
    }

    private void fillEngine(JpiFlight f, int k, String[] v, boolean oil, boolean tit) {
        for (int c = 0; c < 6; c++) {
            set(v, "E1 EGT" + (c + 1), Integer.toString(f.egt(k, c)));
            set(v, "E1 CHT" + (c + 1), Integer.toString(f.cht(k, c)));
        }
        set(v, "E1 CHT CLD", Integer.toString(f.raw(k, JpiFlight.CLD)));
        set(v, "E1 FFlow", fmt(f.ff(k), 1));
        set(v, "bus1volts", fmt(f.volts(k), 1));
        if (oil) set(v, "E1 OilT", Integer.toString(f.raw(k, JpiFlight.OIL)));
        if (tit) set(v, "E1 TIT1", Integer.toString(f.tit(k, 0)));
        if (opt.startFuelGal != null) {
            double rem = Math.max(0, opt.startFuelGal - f.fuelUsed(k));
            set(v, "FQtyL", fmt(rem / 2, 1));
            set(v, "FQtyR", fmt(rem / 2, 1));
            set(v, "FQtyLlbs", fmt(rem / 2 * opt.fuelLbsPerGal, 1));
            set(v, "FQtyRlbs", fmt(rem / 2 * opt.fuelLbsPerGal, 1));
        }
    }

    /** G5 values still trusted after GPS loss while parked (AHRS/air data on backup battery); position is held. */
    private static final String[] LIVE_WHEN_PARKED = {"AltB", "BaroA", "AltMSL", "AltPress", "OAT", "Pitch", "Roll",
            "LatAc", "NormAc", "HDG"};

    private static int index(String col) {
        for (int i = 0; i < COLUMNS.length; i++) if (COLUMNS[i].equals(col)) return i;
        throw new IllegalArgumentException("Unknown column " + col);
    }

    private static void set(String[] v, String col, String val) {
        for (int i = 0; i < COLUMNS.length; i++) {
            if (COLUMNS[i].equals(col)) { v[i] = val == null ? "" : val; return; }
        }
        throw new IllegalArgumentException("Unknown column " + col);
    }

    private static String fmt(double d, int places) {
        return String.format(Locale.US, "%." + places + "f", d);
    }
}
