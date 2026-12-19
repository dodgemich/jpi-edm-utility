package com.zerotreedelta.merge;

import com.zerotreedelta.merge.g5.G5Log;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assume.assumeTrue;

/** Sample flights live outside the repo (jpi-app/current/samples); tests needing them are skipped when absent. */
public final class Samples {

    private Samples() { }

    public static File dir() {
        File d = new File(System.getProperty("samples.dir", "../../samples"));
        assumeTrue("sample data not found at " + d.getAbsolutePath(), new File(d, "jpi").isDirectory());
        return d;
    }

    public static File jpi(String name) {
        File f = new File(new File(dir(), "jpi"), name);
        assumeTrue("missing sample " + f, f.length() > 0);
        return f;
    }

    /** DATA_LOG.CSV first (the live card file), then the older logs, as the app would order them. */
    public static List<G5Log.Source> g5() {
        List<G5Log.Source> out = new ArrayList<>();
        for (String n : new String[]{"DATA_LOG.CSV", "DATA_LOG1.CSV", "DATA_LOG2.CSV"}) {
            File f = new File(new File(dir(), "garmin-g5"), n);
            if (f.exists()) out.add(G5Log.fileSource(f.toPath()));
        }
        assumeTrue("no G5 samples", !out.isEmpty());
        return out;
    }
}
