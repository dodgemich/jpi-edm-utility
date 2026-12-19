package com.zerotreedelta.merge.align;

import com.zerotreedelta.merge.g5.G5Log;
import com.zerotreedelta.merge.jpi.JpiFlight;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Lines up a JPI engine flight with the G5 log.
 *
 * 1. Coarse: pick the G5 power-on segment that best overlaps the engine flight (EDM clock is only roughly right).
 * 2. Fine: engine event = fuel-flow jump to takeoff power; G5 event = start of the takeoff roll (last low
 *    ground speed before IAS reaches takeoff speed). offset = g5Event - engineEvent.
 * 3. Bounds: start from the aligned engine span and widen it to cover G5 movement in that segment
 *    (engine logging sometimes starts late / stops early).
 */
public class FlightAligner {

    public static class Options {
        public int coarseWindowSec = 30 * 60;   // how far the EDM clock may be off, for segment matching
        public double takeoffIas = 55;          // kt, "definitely flying/rolling fast"
        public double rollAccelKtPerSec = 1.0;  // takeoff-roll acceleration vs. taxi
        public int padSec = 120;                // extra G5 context before first movement
        public int stopBufferSec = 30;          // stationary rows after the engine log / last movement ends
        public Integer manualOffsetSec;         // skip event detection and use this offset
    }

    public static class Result {
        public JpiFlight flight;
        public G5Log.Segment segment;
        public long offsetSec;                  // add to EDM time to get UTC
        public Long engineEventEpoch;           // EDM clock, takeoff-power FF
        public Long g5EventEpoch;               // takeoff roll start
        public Long g5TakeoffEpoch;             // IAS reached takeoff speed
        public long outStart, outEnd;           // output span, UTC epoch seconds
        public final List<String> notes = new ArrayList<>();
        public boolean ok;
        /** G5 movement span / engine-log span; ~0.7-1.0 when the record interval is right. NaN if unknown. */
        public double movementRatio = Double.NaN;
        /** Set when the engine log length doesn't fit the G5 movement: a record interval that fits better. */
        public Integer suggestedIntervalSec;

        /** Best UTC takeoff estimate for matching against FlySto: G5 (GPS clock) first, else aligned engine FF event. */
        public Long takeoffUtc() {
            if (g5TakeoffEpoch != null) return g5TakeoffEpoch;
            return engineEventEpoch == null ? null : engineEventEpoch + offsetSec;
        }

        public String describe() {
            StringBuilder b = new StringBuilder();
            b.append("Flight #").append(flight.getNumber()).append('\n');
            b.append("  EDM start (raw clock): ").append(flight.getStart()).append("  records=").append(flight.size())
                    .append(" interval=").append(flight.getIntervalSec()).append("s\n");
            b.append("  G5 segment: ").append(segment == null ? "none" : segment.toString()).append('\n');
            if (engineEventEpoch != null) b.append("  FF takeoff event (EDM clock): ").append(Instant.ofEpochSecond(engineEventEpoch)).append('\n');
            if (g5EventEpoch != null) b.append("  G5 roll start: ").append(Instant.ofEpochSecond(g5EventEpoch)).append('\n');
            if (g5TakeoffEpoch != null) b.append("  G5 IAS takeoff: ").append(Instant.ofEpochSecond(g5TakeoffEpoch)).append('\n');
            b.append("  Clock offset applied: ").append(offsetSec).append("s (EDM ").append(offsetSec >= 0 ? "slow" : "fast").append(")\n");
            if (ok) b.append("  Output span: ").append(Instant.ofEpochSecond(outStart)).append(" -> ").append(Instant.ofEpochSecond(outEnd))
                    .append(" (").append((outEnd - outStart) / 60).append(" min)\n");
            for (String n : notes) b.append("  NOTE: ").append(n).append('\n');
            return b.toString();
        }
    }

    private final Options opt;

    public FlightAligner(Options opt) { this.opt = opt; }

    public Result align(JpiFlight flight, List<G5Log.Segment> segments) {
        Result r = new Result();
        r.flight = flight;
        long eStart = flight.getStart().getEpochSecond();
        long eEnd = flight.getEnd().getEpochSecond();

        // 1. coarse segment match
        G5Log.Segment best = null;
        long bestOverlap = 0;
        for (G5Log.Segment s : segments) {
            long ov = Math.min(eEnd + opt.coarseWindowSec, s.end()) - Math.max(eStart - opt.coarseWindowSec, s.start());
            if (ov > bestOverlap) { bestOverlap = ov; best = s; }
        }
        r.segment = best;
        if (best == null) {
            r.notes.add("No G5 data overlaps this flight (+/- " + opt.coarseWindowSec / 60 + " min)");
            return r;
        }

        // 2. fine offset (events are always detected: the G5 takeoff time is also the duplicate-check key)
        r.engineEventEpoch = engineTakeoffEvent(flight);
        long[] g5 = g5TakeoffRoll(best);
        if (g5 != null) { r.g5EventEpoch = g5[0]; r.g5TakeoffEpoch = g5[1]; }
        if (opt.manualOffsetSec != null) {
            r.offsetSec = opt.manualOffsetSec;
            r.notes.add("Manual offset used");
        } else {
            if (r.engineEventEpoch == null || r.g5EventEpoch == null) {
                r.notes.add("Could not find takeoff in " + (r.engineEventEpoch == null ? "engine data" : "G5 data") + "; offset 0");
                r.offsetSec = 0;
            } else {
                r.offsetSec = r.g5EventEpoch - r.engineEventEpoch;
                if (Math.abs(r.offsetSec) > 15 * 60) r.notes.add("Large clock offset - check the EDM clock / time zone");
            }
        }

        // 3. bounds: aligned engine span widened by G5 movement within the segment
        long aStart = eStart + r.offsetSec, aEnd = eEnd + r.offsetSec;
        long firstMove = Long.MAX_VALUE, lastMove = Long.MIN_VALUE;
        for (G5Log.Row row : best.rows) {
            double gs = row.num("GndSpd");
            if (!Double.isNaN(gs) && gs > 3) {
                firstMove = Math.min(firstMove, row.epochSec);
                lastMove = Math.max(lastMove, row.epochSec);
            }
        }
        long start = aStart, end = aEnd;
        if (firstMove != Long.MAX_VALUE) {
            start = Math.min(start, Math.max(best.start(), firstMove - opt.padSec));
            if (firstMove < aStart) r.notes.add("G5 shows movement " + (aStart - firstMove) + "s before engine log starts");
            if (lastMove > aEnd) r.notes.add("G5 shows movement " + (lastMove - aEnd) + "s after engine log ends");
        }
        // Record-interval sanity check: the EDM interval is configuration and isn't in the download, so a wrong
        // setting would stretch/squash the engine log by a large factor relative to the G5 movement span.
        if (firstMove != Long.MAX_VALUE && lastMove - firstMove >= 5 * 60 && flight.size() > 10) {
            double move = lastMove - firstMove;
            r.movementRatio = move / flight.durationSec();
            if (r.movementRatio > 1.5 || r.movementRatio < 0.4) {
                int bestInterval = flight.getIntervalSec();
                double bestErr = Double.MAX_VALUE;
                for (int c : new int[]{1, 2, 3, 4, 5, 6, 8, 10, 12, 15, 20, 30}) {
                    double err = Math.abs(Math.log(move / ((double) flight.size() * c) / 0.85));
                    if (err < bestErr) { bestErr = err; bestInterval = c; }
                }
                if (bestInterval != flight.getIntervalSec()) r.suggestedIntervalSec = bestInterval;
                r.notes.add(String.format(java.util.Locale.US,
                        "Engine log is %d min at %ds/record but the G5 shows %d min of movement - check the EDM record interval%s",
                        flight.durationSec() / 60, flight.getIntervalSec(), (long) move / 60,
                        r.suggestedIntervalSec == null ? "" : " (" + r.suggestedIntervalSec + "s fits better)"));
            }
        }

        // End a fixed buffer after the later of engine-log end / last movement. Rows past the G5 log are
        // filled by the writer with the last stationary state, so FlySto sees a full stop (brakes on / shutdown).
        if (lastMove != Long.MIN_VALUE) end = Math.max(end, lastMove);
        end += opt.stopBufferSec;
        r.outStart = start;
        r.outEnd = end;
        r.ok = true;
        return r;
    }

    /** Time (EDM clock) the fuel flow crosses midway between taxi FF and takeoff FF, interpolated. */
    static Long engineTakeoffEvent(JpiFlight f) {
        double max = f.maxFf();
        if (max < 12) return null;
        int peak = -1;
        for (int i = 0; i < f.size(); i++) if (f.ff(i) >= 0.8 * max) { peak = i; break; }
        if (peak <= 0) return null;
        // taxi FF: median of the samples before the jump
        List<Double> before = new ArrayList<>();
        for (int i = Math.max(0, peak - 20); i < peak; i++) before.add(f.ff(i));
        before.sort(null);
        double taxi = before.get(before.size() / 2);
        double level = (taxi + f.ff(peak)) / 2;
        int i = peak;
        while (i > 0 && f.ff(i - 1) >= level) i--;
        if (i == 0) return f.getStart().getEpochSecond();
        double lo = f.ff(i - 1), hi = f.ff(i);
        double frac = hi == lo ? 1 : (level - lo) / (hi - lo);
        double t = (i - 1 + frac) * f.getIntervalSec();
        return f.getStart().getEpochSecond() + Math.round(t);
    }

    /** [rollStart, iasTakeoff] epoch seconds for the first takeoff in the segment, or null. */
    long[] g5TakeoffRoll(G5Log.Segment s) {
        List<G5Log.Row> rows = s.rows;
        int to = -1;
        for (int i = 0; i < rows.size(); i++) {
            double ias = rows.get(i).num("IAS");
            if (!Double.isNaN(ias) && ias >= opt.takeoffIas && sustained(rows, i)) { to = i; break; }
        }
        if (to < 0) return null;
        // Walk back from takeoff speed while the airplane is still accelerating at takeoff rates (>= 1 kt/s,
        // smoothed over 2 s). The "knee" where acceleration drops to taxi rates is where power came in; this
        // works for rolling takeoffs (taxi onto the runway at ~10 kt) and standing starts alike.
        long limit = rows.get(to).epochSec - 120;   // a takeoff roll doesn't take > 2 min
        int i = to;
        while (i >= 2 && rows.get(i - 2).epochSec >= limit) {
            double now = gsOrIas(rows.get(i)), before = gsOrIas(rows.get(i - 2));
            long dt = rows.get(i).epochSec - rows.get(i - 2).epochSec;
            if (Double.isNaN(now) || Double.isNaN(before) || dt <= 0) break;
            if ((now - before) / dt < opt.rollAccelKtPerSec) break;
            i--;
        }
        return new long[]{rows.get(i).epochSec, rows.get(to).epochSec};
    }

    private static double gsOrIas(G5Log.Row r) {
        double gs = r.num("GndSpd");
        return Double.isNaN(gs) ? r.num("IAS") : gs;
    }

    private boolean sustained(List<G5Log.Row> rows, int i) {
        int n = 0, good = 0;
        for (int j = i; j < rows.size() && n < 30; j++, n++) {
            double ias = rows.get(j).num("IAS");
            if (!Double.isNaN(ias) && ias >= opt.takeoffIas - 10) good++;
        }
        return n > 0 && good >= n * 0.8;
    }
}
