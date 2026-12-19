package com.zerotreedelta.jpi.upload;

import android.content.ContentResolver;
import android.content.Context;
import android.net.Uri;

import androidx.documentfile.provider.DocumentFile;

import com.zerotreedelta.merge.g5.G5Log;

import java.io.IOException;
import java.io.InputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * The G5's SD card through the Storage Access Framework (scoped storage blocks reading USB card files by path).
 * The user picks the card root or its Garmin folder once; the app keeps a persisted read/write grant.
 */
final class G5Card {

    static final String LIVE_LOG = "DATA_LOG.CSV";

    private final Context ctx;
    private final Uri tree;

    G5Card(Context ctx, Uri tree) {
        this.ctx = ctx.getApplicationContext();
        this.tree = tree;
    }

    /** The folder holding DATA_LOG*.CSV, or null when the card isn't mounted / readable / chosen. */
    DocumentFile logFolder() {
        if (tree == null) return null;
        try {
            DocumentFile root = DocumentFile.fromTreeUri(ctx, tree);
            if (root == null || !root.exists() || !root.canRead()) return null;
            DocumentFile garmin = root.findFile("Garmin");
            DocumentFile dir = garmin != null && garmin.isDirectory() ? garmin : root;
            return dir.findFile(LIVE_LOG) != null || !logs(dir).isEmpty() ? dir : null;
        } catch (RuntimeException e) {
            // SecurityException / IllegalArgumentException when the volume is gone or the grant was revoked
            return null;
        }
    }

    boolean available() { return logFolder() != null; }

    /** DATA_LOG.CSV first (the live file), then older/renamed DATA_LOG*.CSV newest-name first. */
    List<G5Log.Source> sources() {
        DocumentFile dir = logFolder();
        List<G5Log.Source> out = new ArrayList<>();
        if (dir == null) return out;
        List<DocumentFile> files = logs(dir);
        files.sort((a, b) -> {
            boolean la = LIVE_LOG.equalsIgnoreCase(a.getName()), lb = LIVE_LOG.equalsIgnoreCase(b.getName());
            if (la != lb) return la ? -1 : 1;
            return String.valueOf(b.getName()).compareTo(String.valueOf(a.getName()));
        });
        final ContentResolver cr = ctx.getContentResolver();
        for (final DocumentFile f : files) {
            out.add(new G5Log.Source() {
                @Override public String name() { return f.getName(); }
                @Override public InputStream open() throws IOException {
                    InputStream in = cr.openInputStream(f.getUri());
                    if (in == null) throw new IOException("can't open " + f.getName());
                    return in;
                }
            });
        }
        return out;
    }

    /** Renames the live log so the G5 starts a new one; returns the new name, or null if not possible. */
    String renameLiveLog() {
        DocumentFile dir = logFolder();
        if (dir == null) return null;
        DocumentFile live = dir.findFile(LIVE_LOG);
        if (live == null) return null;
        String name = "DATA_LOG_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date()) + ".CSV";
        return live.renameTo(name) ? name : null;
    }

    private static List<DocumentFile> logs(DocumentFile dir) {
        List<DocumentFile> out = new ArrayList<>();
        for (DocumentFile f : dir.listFiles()) {
            String n = f.getName();
            if (f.isFile() && n != null && n.toUpperCase(Locale.ROOT).startsWith("DATA_LOG") && n.toUpperCase(Locale.ROOT).endsWith(".CSV")
                    && !n.startsWith(".") && !n.startsWith("_")) {
                out.add(f);
            }
        }
        return out;
    }
}
