package com.zerotreedelta.merge.pipeline;

import com.zerotreedelta.merge.align.FlightAligner;
import com.zerotreedelta.merge.flysto.FlyStoClient;
import com.zerotreedelta.merge.g5.G5Log;
import com.zerotreedelta.merge.jpi.JpiFile;
import com.zerotreedelta.merge.jpi.JpiFlight;
import com.zerotreedelta.merge.tz.ZoneLookup;
import com.zerotreedelta.merge.txi.TxiWriter;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Engine download + G5 card -> one Garmin CSV per flight -> (optional) FlySto with duplicate check and tags.
 * Shared by the Android app and the desktop harness. Blocking; run it off the UI thread. Status goes to a
 * {@link StatusLog} line by line.
 */
public class FlightProcessor {

    public interface StatusLog {
        void line(String text);
    }

    /** Where merged CSVs (and their alignment report) go: a folder on the desktop, app storage on Android. */
    public interface CsvSink {
        void save(String fileName, byte[] csv, String report) throws IOException;
    }

    public static class Config {
        public ZoneId edmClockZone = ZoneOffset.UTC;
        public int intervalSec = 6;
        public Integer manualOffsetSec;
        public Integer onlyFlight;
        /** Tail to tag/match in FlySto; null = the tail in the JPI header. */
        public String tailNumber;
        /** Upload even if FlySto seems to have the flight already. */
        public boolean force;
        public long duplicateToleranceSec = 5 * 60;
        public int processingPolls = 18;
        public long processingPollMs = 10_000;
        /**
         * Phone (UTC) time when the EDM download started: when data began arriving in the app, or the time in
         * the .JPI file name (START press) as an approximation. Null = skip the clock check.
         */
        public Instant downloadStartedUtc;
        /** Warn when the aligned offset is this far outside what the download time stamp allows. */
        public long clockCheckToleranceSec = 120;
    }

    /**
     * Offset range (true UTC - EDM clock, seconds) implied by the download: the EDM stamps its clock ($T) at
     * download with minute resolution, so offset is in (phone - stamp - 60, phone - stamp].
     */
    static final class ClockWindow {
        final long low;
        final long high;

        ClockWindow(long low, long high) {
            this.low = low;
            this.high = high;
        }

        /** Seconds the offset lies outside the window (0 inside). */
        long miss(long offset) { return offset < low ? low - offset : offset > high ? offset - high : 0; }

        static ClockWindow of(JpiFile jpi, Instant phoneUtc, ZoneId edmZone) {
            if (jpi.getDownloadClock() == null || phoneUtc == null) return null;
            long stamp = jpi.getDownloadClock().atZone(edmZone).toEpochSecond();
            long d = phoneUtc.getEpochSecond() - stamp;
            return new ClockWindow(d - 59, d);
        }
    }

    private final Config cfg;
    private final ZoneLookup zones;
    private final FlyStoClient flysto;
    private final StatusLog log;
    private final CsvSink sink;
    private final Set<Integer> seen = new HashSet<>();
    private volatile boolean cancelled;

    /** @param flysto null to merge without uploading */
    public FlightProcessor(Config cfg, ZoneLookup zones, FlyStoClient flysto, StatusLog log, CsvSink sink) {
        this.cfg = cfg;
        this.zones = zones;
        this.flysto = flysto;
        this.log = log;
        this.sink = sink;
    }

    /** Stop after the current step; aborts an upload or poll in flight. */
    public void cancel() {
        cancelled = true;
        if (flysto != null) flysto.cancel();
    }

    /** Flight numbers already handled in this run (later downloads repeat earlier flights). */
    public Set<Integer> getSeen() { return seen; }

    /** Real flights in a download, minus stubs/ground runs and flights already handled. */
    public List<JpiFlight> flightsToProcess(JpiFile jpi) {
        List<JpiFlight> out = new ArrayList<>();
        for (JpiFlight f : jpi.getFlights()) {
            boolean wanted = cfg.onlyFlight != null ? f.getNumber() == cfg.onlyFlight : f.looksLikeFlight();
            if (!wanted) continue;
            if (seen.contains(f.getNumber())) {
                log.line("Flight #" + f.getNumber() + " already processed from an earlier download");
                continue;
            }
            out.add(f);
        }
        return out;
    }

    /**
     * Process one EDM download. G5 sources are tried in order: the first (the live DATA_LOG.CSV) alone, then all of
     * them for any flight still unmatched, so renamed older logs only get read when needed.
     */
    public List<FlightOutcome> process(String fileName, JpiFile jpi, List<G5Log.Source> g5Sources) throws IOException {
        List<FlightOutcome> outcomes = new ArrayList<>();
        List<JpiFlight> flights = flightsToProcess(jpi);
        if (flights.isEmpty()) {
            log.line("No new flights in " + fileName);
            return outcomes;
        }
        Instant from = flights.get(0).getStart().minusSeconds(6 * 3600);
        Instant to = flights.get(flights.size() - 1).getEnd().plusSeconds(6 * 3600);

        FlightAligner.Options ao = new FlightAligner.Options();
        ao.manualOffsetSec = cfg.manualOffsetSec;
        FlightAligner aligner = new FlightAligner(ao);

        G5Log g5 = null;
        List<FlightAligner.Result> aligned = new ArrayList<>();
        List<JpiFlight> pending = flights;
        // live DATA_LOG.CSV alone first; all logs only if some flight is still unmatched. The last G5Log read
        // is a superset of the earlier one, so it serves every aligned flight when writing.
        int[] steps = g5Sources.size() > 1 ? new int[]{1, g5Sources.size()} : new int[]{g5Sources.size()};
        for (int n : steps) {
            if (pending.isEmpty()) break;
            List<G5Log.Source> use = g5Sources.subList(0, n);
            log.line("Reading G5 log" + (n > 1 ? "s " : " ") + names(use) + "...");
            g5 = G5Log.readSources(use, from, to);
            List<G5Log.Segment> segments = g5.segments(60);
            log.line("  " + g5.size() + " G5 rows, " + segments.size() + " power-on segment(s) near the engine data");
            List<JpiFlight> stillPending = new ArrayList<>();
            for (JpiFlight f : pending) {
                FlightAligner.Result a = aligner.align(f, segments);
                if (a.ok) aligned.add(a);
                else stillPending.add(f);
            }
            pending = stillPending;
        }
        for (JpiFlight f : pending) {
            seen.add(f.getNumber());
            log.line("Flight #" + f.getNumber() + " (" + f.getStart() + "): no G5 data for this flight - skipped");
            outcomes.add(FlightOutcome.of(fileName, f, null, FlightOutcome.Status.NO_G5_MATCH, null, "no G5 data"));
        }
        aligned.sort((x, y) -> x.flight.getStart().compareTo(y.flight.getStart()));

        String tail = cfg.tailNumber != null ? cfg.tailNumber : (jpi.getTailNumber().isEmpty() ? "UNKNOWN" : jpi.getTailNumber());
        for (FlightAligner.Result a : aligned) {
            if (cancelled) throw new InterruptedIOException("cancelled");
            seen.add(a.flight.getNumber());
            outcomes.add(processFlight(fileName, tail, a, g5, jpi.getFuelCapacityGal(),
                    ClockWindow.of(jpi, cfg.downloadStartedUtc, cfg.edmClockZone)));
        }
        return outcomes;
    }

    private FlightOutcome processFlight(String fileName, String tail, FlightAligner.Result a, G5Log g5, Integer fuelCapacityGal,
                                        ClockWindow clock) throws IOException {
        JpiFlight f = a.flight;
        log.line("");
        log.line("Flight #" + f.getNumber() + ": EDM clock " + f.getStart() + ", offset " + signed(a.offsetSec) + "s");
        for (String n : a.notes) log.line("  note: " + n);
        String clockLine = null, clockWarning = null;
        if (clock != null) {
            clockLine = "Clock check: download time stamp allows offset " + signed(clock.low) + ".." + signed(clock.high) + "s";
            long miss = clock.miss(a.offsetSec);
            if (miss > cfg.clockCheckToleranceSec) {
                clockWarning = "aligned offset " + signed(a.offsetSec) + "s is " + miss + "s outside the download time stamp's "
                        + signed(clock.low) + ".." + signed(clock.high) + "s - check the alignment (or the EDM clock was changed)";
                log.line("  WARNING: " + clockWarning);
            }
        }

        // one fixed offset per file, from the zone at the takeoff position and time (like a Garmin unit)
        long when = a.takeoffUtc() != null ? a.takeoffUtc() : a.outStart;
        double[] pos = position(g5, a, when);
        ZoneId zone = zones.zoneAt(pos[0], pos[1]);
        if (zones.getLastError() != null) log.line("  time zone lookup failed (" + zones.getLastError() + "), using " + zone);
        ZoneOffset offset = zone.getRules().getOffset(Instant.ofEpochSecond(when));

        TxiWriter.Options wo = new TxiWriter.Options();
        wo.utcOffset = offset;
        wo.airframeName = tail;
        if (!g5.getSerialNumber().isEmpty()) wo.systemId = g5.getSerialNumber();
        // fuel remaining = EDM full-fuel capacity - fuel used since the EDM counter was reset (at a fill)
        wo.startFuelGal = fuelCapacityGal == null ? null : fuelCapacityGal.doubleValue();
        ByteArrayOutputStream csv = new ByteArrayOutputStream();
        int rows;
        try (Writer w = new OutputStreamWriter(csv, StandardCharsets.UTF_8)) {
            rows = new TxiWriter(wo).write(a, g5, w);
        }
        String name = "log_" + DateTimeFormatter.ofPattern("yyMMdd_HHmmss").format(Instant.ofEpochSecond(a.outStart).atOffset(offset))
                + "_" + tail + "_edm" + f.getNumber() + ".csv";
        String report = a.describe() + "  Local time: " + zone + " (UTC" + offset + ")\n"
                + "  EDM engine hours: " + f.getEngineHoursStart() + " -> "
                + (f.getEngineHoursEnd() == null ? "?" : f.getEngineHoursEnd()) + "\n"
                + (clockLine == null ? "" : "  " + clockLine + (clockWarning == null ? " (OK)" : "\n  WARNING: " + clockWarning) + "\n");
        if (sink != null) sink.save(name, csv.toByteArray(), report);
        log.line("  merged " + rows + " rows (" + (a.outEnd - a.outStart) / 60 + " min), local time " + zone.getId() + " " + offset);

        FlightOutcome out = FlightOutcome.of(fileName, f, a, FlightOutcome.Status.WRITTEN, null, null);
        out.csvName = name;
        out.clockWarning = clockWarning;
        if (flysto == null) return out;

        String tag = FlyStoClient.edmTag(f.getNumber());
        try {
            if (!cfg.force) {
                FlyStoClient.Match byTag = flysto.findByTag(tail, tag);
                if (byTag != null) {
                    tagFlight(byTag.logId, tag, a);
                    log.line("  already in FlySto (" + tag + "): " + FlyStoClient.logUrl(byTag.logId));
                    return out.with(FlightOutcome.Status.ALREADY_IN_FLYSTO, FlyStoClient.logUrl(byTag.logId), "tag match");
                }
                Long tk = a.takeoffUtc();
                if (tk == null) {
                    log.line("  not uploaded: no takeoff found to check FlySto for duplicates");
                    return out.with(FlightOutcome.Status.NOT_UPLOADED, null, "no takeoff found");
                }
                FlyStoClient.Match m = flysto.findExisting(tail, Instant.ofEpochSecond(tk), cfg.duplicateToleranceSec);
                if (m != null) {
                    tagFlight(m.logId, tag, a);
                    log.line("  already in FlySto (takeoff " + m.deltaSec + "s from ours): " + FlyStoClient.logUrl(m.logId));
                    return out.with(FlightOutcome.Status.ALREADY_IN_FLYSTO, FlyStoClient.logUrl(m.logId), "takeoff match");
                }
            }
            log.line("  uploading to FlySto...");
            FlyStoClient.UploadResult u = flysto.upload(name, csv.toByteArray(), pct -> log.line("  upload " + pct + "%"));
            if (u.duplicate) log.line("  FlySto already has this exact file");
            if (u.fileId == null) return out.with(FlightOutcome.Status.FAILED, null, "no file id from FlySto");
            log.line("  waiting for FlySto to process...");
            FlyStoClient.ProcessingState st = flysto.waitProcessed(u.fileId, cfg.processingPolls, cfg.processingPollMs,
                    n -> log.line("  still processing (" + n + ")"));
            if (st == null || !st.processed) {
                return out.with(FlightOutcome.Status.UPLOADED, null, "still processing; file " + u.fileId);
            }
            if (st.error != null) {
                log.line("  FlySto: " + st.error);
                return out.with(FlightOutcome.Status.FAILED, null, st.error);
            }
            String url = st.logIds.isEmpty() ? null : FlyStoClient.logUrl(st.logIds.get(0));
            for (String id : st.logIds) tagFlight(id, tag, a);
            log.line("  uploaded: " + (url == null ? "(no log created)" : url));
            return out.with(u.duplicate ? FlightOutcome.Status.IDENTICAL_FILE : FlightOutcome.Status.UPLOADED, url, null);
        } catch (InterruptedIOException e) {
            throw e;
        } catch (IOException e) {
            log.line("  FlySto error: " + e.getMessage());
            return out.with(FlightOutcome.Status.FAILED, null, e.getMessage());
        }
    }

    private void tagFlight(String logId, String edmTag, FlightAligner.Result a) throws IOException {
        List<String> tags = new ArrayList<>(Arrays.asList(edmTag, FlyStoClient.offsetTag(a.offsetSec)));
        if (a.flight.getEngineHoursEnd() != null) tags.add(FlyStoClient.hoursTag(a.flight.getEngineHoursEnd()));
        if (flysto.updateTags(logId, tags, FlyStoClient.OFFSET_TAG_PREFIX, FlyStoClient.HOURS_TAG_PREFIX)) {
            log.line("  tags: " + String.join(", ", tags));
        }
    }

    /** Lat/lon at (or nearest after) the given time within the output span, NaN if no fix. */
    private static double[] position(G5Log g5, FlightAligner.Result a, long when) {
        for (long t = Math.max(a.outStart, when - 60); t <= a.outEnd; t++) {
            G5Log.Row r = g5.at(t);
            if (r == null) continue;
            double lat = r.num("Latitude"), lon = r.num("Longitude");
            if (!Double.isNaN(lat) && !Double.isNaN(lon)) return new double[]{lat, lon};
        }
        return new double[]{Double.NaN, Double.NaN};
    }

    private static String names(List<G5Log.Source> s) {
        StringBuilder b = new StringBuilder();
        for (G5Log.Source x : s) b.append(b.length() == 0 ? "" : ", ").append(x.name());
        return b.toString();
    }

    static String signed(long v) { return (v >= 0 ? "+" : "") + v; }
}
