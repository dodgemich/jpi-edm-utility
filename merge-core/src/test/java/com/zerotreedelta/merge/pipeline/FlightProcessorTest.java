package com.zerotreedelta.merge.pipeline;

import com.zerotreedelta.merge.Samples;
import com.zerotreedelta.merge.align.FlightAligner;
import com.zerotreedelta.merge.g5.G5Log;
import com.zerotreedelta.merge.jpi.JpiFile;
import com.zerotreedelta.merge.jpi.JpiFlight;
import com.zerotreedelta.merge.tz.ZoneLookup;
import org.junit.BeforeClass;
import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** Whole-batch merge over the sample downloads, offline (no FlySto, fixed time zone). */
public class FlightProcessorTest {

    /** Offsets (s) from the verified Jul-Dec 2026 run; each was checked against FF-jump vs GS-ramp. */
    private static final Map<Integer, Integer> EXPECTED_OFFSET = new LinkedHashMap<>();

    static {
        int[][] v = {{2609, 415}, {2610, 414}, {2613, 27}, {2616, 17}, {2619, 15}, {2622, 9}, {2623, 14}, {2626, 49},
                {2627, 49}, {2630, -2}, {2633, -6}, {2636, -9}, {2637, -10}, {2640, -16}, {2641, -16}, {2644, -20},
                {2645, -33}, {2647, -34}, {2650, -5}, {2653, 9}, {2654, 8}, {2657, 4}, {2658, 7}};
        for (int[] e : v) EXPECTED_OFFSET.put(e[0], e[1]);
    }

    private static List<FlightOutcome> outcomes;
    private static final Map<String, byte[]> csvs = new HashMap<>();

    @BeforeClass
    public static void runBatch() throws Exception {
        File[] files = new File(Samples.dir(), "jpi").listFiles((d, n) -> n.endsWith(".JPI"));
        Arrays.sort(files);
        List<G5Log.Source> g5 = Samples.g5();
        FlightProcessor p = new FlightProcessor(new FlightProcessor.Config(), ZoneLookup.fixed(ZoneId.of("America/Chicago")),
                null, line -> { }, (name, csv, report) -> csvs.put(name, csv));
        outcomes = new ArrayList<>();
        for (File f : files) {
            if (f.length() == 0) continue;
            outcomes.addAll(p.process(f.getName(), JpiFile.parse(f.toPath(), ZoneOffset.UTC, 6), g5));
        }
    }

    @Test
    public void offsetsMatchVerifiedRunWithinOneSample() {
        Map<Integer, FlightOutcome> byFlight = new HashMap<>();
        for (FlightOutcome o : outcomes) byFlight.put(o.flightNumber, o);
        for (Map.Entry<Integer, Integer> e : EXPECTED_OFFSET.entrySet()) {
            FlightOutcome o = byFlight.get(e.getKey());
            assertNotNull("flight " + e.getKey() + " missing", o);
            assertEquals("flight " + e.getKey(), FlightOutcome.Status.WRITTEN, o.status);
            assertTrue("flight " + e.getKey() + " offset " + o.offsetSec + " vs " + e.getValue(),
                    Math.abs(o.offsetSec - e.getValue()) <= 6);
        }
    }

    @Test
    public void eachFlightOnceAndJuneHasNoG5() {
        int written = 0, noG5 = 0;
        List<Integer> seen = new ArrayList<>();
        for (FlightOutcome o : outcomes) {
            assertTrue("duplicate flight " + o.flightNumber, !seen.contains(o.flightNumber));
            seen.add(o.flightNumber);
            if (o.status == FlightOutcome.Status.WRITTEN) written++;
            if (o.status == FlightOutcome.Status.NO_G5_MATCH) {
                noG5++;
                assertTrue("only June flights lack G5 data: " + o.edmStart, o.edmStart.isBefore(Instant.parse("2026-06-30T00:00:00Z")));
            }
        }
        assertEquals(23, written);
        assertEquals(5, noG5);
    }

    @Test
    public void csvHasGarminHeaderFixedOffsetAndParkedBuffer() {
        byte[] csv = null;
        for (Map.Entry<String, byte[]> e : csvs.entrySet()) if (e.getKey().endsWith("_edm2657.csv")) csv = e.getValue();
        assertNotNull(csv);
        String[] lines = new String(csv, StandardCharsets.UTF_8).split("\n");
        assertTrue(lines[0].startsWith("#airframe_info"));
        assertTrue(lines[0].contains("airframe_name=\"N5503D\""));
        assertTrue(lines[2].startsWith("Lcl Date,Lcl Time,UTCOfst"));
        int cols = lines[2].split(",", -1).length;
        for (int i = 3; i < lines.length; i++) {
            String[] v = lines[i].split(",", -1);
            assertEquals("row " + i, cols, v.length);
            assertEquals("one fixed offset for the whole file", "-06:00", v[2]);
        }
        // landing stop at 20:07:58Z; master off a second later: the file ends with >= 30 s parked at GS 0
        List<String> header = Arrays.asList(lines[2].split(","));
        int gs = header.indexOf("GndSpd"), ias = header.indexOf("IAS"), lat = header.indexOf("Latitude");
        for (int i = lines.length - 30; i < lines.length; i++) {
            String[] v = lines[i].split(",", -1);
            assertEquals("0.0", v[gs]);
            assertEquals("0.0", v[ias]);
            assertTrue("position held", !v[lat].isEmpty());
        }
    }

    /** Fuel on board = EDM capacity (54, $F header) - fuel used; the return leg carries on from the first leg. */
    @Test
    public void fuelQuantityFromEdmCapacity() {
        double[] first = fuel("_edm2657.csv"), second = fuel("_edm2658.csv");
        assertEquals(54.0, first[0], 0.11);
        assertEquals(54.0 - 10.3, first[1], 0.11);
        assertEquals(first[1], second[0], 0.11);
        assertEquals(54.0 - 20.7, second[1], 0.11);
    }

    private static double[] fuel(String suffix) {
        byte[] csv = null;
        for (Map.Entry<String, byte[]> e : csvs.entrySet()) if (e.getKey().endsWith(suffix)) csv = e.getValue();
        assertNotNull(csv);
        String[] lines = new String(csv, StandardCharsets.UTF_8).split("\n");
        List<String> h = new ArrayList<>();
        for (String c : lines[2].split(",")) h.add(c.trim());
        int l = h.indexOf("FQtyL"), r = h.indexOf("FQtyR");
        Double firstQ = null, lastQ = null;
        for (int i = 3; i < lines.length; i++) {
            String[] v = lines[i].split(",", -1);
            if (v[l].trim().isEmpty()) continue;
            double q = Double.parseDouble(v[l]) + Double.parseDouble(v[r]);
            if (firstQ == null) firstQ = q;
            lastQ = q;
        }
        assertNotNull("no fuel quantity written", firstQ);
        return new double[]{firstQ, lastQ};
    }

    /** All sample downloads, with the phone time taken from the file name (START press, US Central). */
    @Test
    public void clockCheckQuietOnSamplesAndCatchesBigShift() throws Exception {
        File[] files = new File(Samples.dir(), "jpi").listFiles((d, n) -> n.endsWith(".JPI"));
        Arrays.sort(files);
        java.time.format.DateTimeFormatter fn = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd_HHmmss");
        for (long shift : new long[]{0, 600}) {
            FlightProcessor.Config cfg = new FlightProcessor.Config();
            FlightProcessor p = new FlightProcessor(cfg, ZoneLookup.fixed(ZoneId.of("America/Chicago")), null, line -> { }, null);
            int checked = 0, warned = 0;
            for (File f : files) {
                if (f.length() == 0) continue;
                cfg.downloadStartedUtc = java.time.LocalDateTime.parse(f.getName().substring(0, 17), fn)
                        .atZone(ZoneId.of("America/Chicago")).toInstant().plusSeconds(shift);
                for (FlightOutcome o : p.process(f.getName(), JpiFile.parse(f.toPath(), ZoneOffset.UTC, 6), Samples.g5())) {
                    if (o.offsetSec == null) continue;
                    checked++;
                    if (o.clockWarning != null) warned++;
                }
            }
            assertEquals(23, checked);
            if (shift == 0) assertEquals("false alarms", 0, warned);
            else assertEquals("a 10 min clock error must be flagged", 23, warned);
        }
    }

    @Test
    public void csvIsDeterministic() throws Exception {
        Map<String, byte[]> again = new HashMap<>();
        FlightProcessor p = new FlightProcessor(new FlightProcessor.Config(), ZoneLookup.fixed(ZoneId.of("America/Chicago")),
                null, line -> { }, (name, csv, report) -> again.put(name, csv));
        p.process("x", JpiFile.parse(Samples.jpi("2026-12-03_164106.JPI").toPath(), ZoneOffset.UTC, 6), Samples.g5());
        assertEquals(2, again.size());
        for (Map.Entry<String, byte[]> e : again.entrySet()) assertArrayEquals(e.getKey(), csvs.get(e.getKey()), e.getValue());
    }

    @Test
    public void wrongRecordIntervalIsFlagged() throws Exception {
        JpiFlight wrong = JpiFile.parse(Samples.jpi("2026-12-03_164106.JPI").toPath(), ZoneOffset.UTC, 1).getFlights().get(1);
        JpiFlight right = JpiFile.parse(Samples.jpi("2026-12-03_164106.JPI").toPath(), ZoneOffset.UTC, 6).getFlights().get(1);
        G5Log g5 = G5Log.readSources(Samples.g5().subList(0, 1), right.getStart().minusSeconds(3600), right.getEnd().plusSeconds(3600));
        FlightAligner al = new FlightAligner(new FlightAligner.Options());
        FlightAligner.Result ok = al.align(right, g5.segments(60));
        assertNull(ok.suggestedIntervalSec);
        assertTrue(ok.movementRatio > 0.6 && ok.movementRatio <= 1.1);
        FlightAligner.Result bad = al.align(wrong, g5.segments(60));
        assertEquals(Integer.valueOf(6), bad.suggestedIntervalSec);
    }
}
