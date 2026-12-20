package com.zerotreedelta.merge.jpi;

import com.zerotreedelta.merge.Samples;
import org.junit.Test;

import java.io.File;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class JpiFileTest {

    @Test
    public void decodesHeaderAndFlights() throws Exception {
        JpiFile f = JpiFile.parse(Samples.jpi("2026-12-03_164106.JPI").toPath(), ZoneOffset.UTC, null);
        assertEquals("N5503D", f.getTailNumber());
        assertEquals(700, f.getModel());
        assertEquals(Integer.valueOf(54), f.getFuelCapacityGal());
        assertEquals(java.time.LocalDateTime.of(2026, 12, 3, 22, 42), f.getDownloadClock());
        assertEquals(1970.9, f.getDownloadEngineHours(), 0.001);
        List<JpiFlight> fl = f.getFlights();
        assertEquals(4, fl.size());
        assertEquals(1969.2, fl.get(1).getEngineHoursStart(), 0.001);   // 2657
        assertEquals(1970.1, fl.get(1).getEngineHoursEnd(), 0.001);     // = 2658 start
        assertEquals(1970.9, fl.get(3).getEngineHoursEnd(), 0.001);     // last flight ends at the $T value
        assertEquals(2657, fl.get(1).getNumber());
        assertEquals(Instant.parse("2026-12-03T19:12:10Z"), fl.get(1).getStart());
        assertEquals(558, fl.get(1).size());
        assertEquals(24.5, fl.get(1).maxFf(), 0.01);
        assertTrue(fl.get(1).looksLikeFlight());
        assertFalse("1-record stub", fl.get(0).looksLikeFlight());
        assertFalse("post-shutdown stub", fl.get(3).looksLikeFlight());
        // fuel used is cumulative across flights since the EDM reset
        assertEquals(10.3, fl.get(2).fuelUsed(0), 0.01);
        assertEquals(20.7, fl.get(2).fuelUsed(fl.get(2).size() - 1), 0.01);
    }

    /** Regression: high-byte fields share the low field's sign; before the fix EGT4-6 read ~1700F at idle. */
    @Test
    public void egtHighByteUsesLowFieldSign() throws Exception {
        File[] files = new File(Samples.dir(), "jpi").listFiles((d, n) -> n.endsWith(".JPI"));
        int flights = 0;
        for (File file : files) {
            if (file.length() == 0) continue;
            for (JpiFlight f : JpiFile.parse(file.toPath(), ZoneOffset.UTC, null).getFlights()) {
                if (!f.looksLikeFlight()) continue;
                flights++;
                for (int i = 0; i < f.size(); i++) {
                    for (int c = 0; c < 6; c++) {
                        int egt = f.egt(i, c);
                        assertTrue(file.getName() + " #" + f.getNumber() + " rec " + i + " EGT" + (c + 1) + "=" + egt, egt > 0 && egt < 1700);
                    }
                }
            }
        }
        assertTrue(flights >= 20);
    }

    @Test
    public void oilProbeNotFittedIsConstant() throws Exception {
        JpiFlight f = JpiFile.parse(Samples.jpi("2026-12-03_164106.JPI").toPath(), ZoneOffset.UTC, null).getFlights().get(1);
        assertFalse(f.varies(JpiFlight.OIL));
        assertTrue(f.varies(JpiFlight.FF));
    }
}
