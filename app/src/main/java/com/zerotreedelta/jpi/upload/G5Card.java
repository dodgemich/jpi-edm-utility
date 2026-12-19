package com.zerotreedelta.jpi.upload;

import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.UriPermission;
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
 * Android ties a folder grant to the card's volume serial number (not its label), so each card (or the same
 * card after a reformat) is picked once. Every persisted grant is remembered and tried, newest pick first.
 */
final class G5Card {

    static final String LIVE_LOG = "DATA_LOG.CSV";

    private final Context ctx;
    private DocumentFile folder;

    /** Tries every remembered card folder; {@link #available()} says whether one is mounted now. */
    G5Card(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        for (Uri u : known(this.ctx)) {
            folder = logFolder(u);
            if (folder != null) break;
        }
    }

    /** Checks one folder only (used right after picking). */
    G5Card(Context ctx, Uri tree) {
        this.ctx = ctx.getApplicationContext();
        folder = logFolder(tree);
    }

    boolean available() { return folder != null; }

    /** Name of the folder in use, e.g. "1A2B-3C4D:Garmin". */
    String describe() { return folder == null ? "-" : describe(folder.getUri()); }

    // ------------------------------------------------------------ remembered folders

    /** Card folders the app holds a persisted grant for, most recently picked first. */
    static List<Uri> known(Context ctx) {
        List<UriPermission> perms = new ArrayList<>(ctx.getContentResolver().getPersistedUriPermissions());
        perms.sort((a, b) -> Long.compare(b.getPersistedTime(), a.getPersistedTime()));
        List<Uri> out = new ArrayList<>();
        for (UriPermission p : perms) if (p.isReadPermission()) out.add(p.getUri());
        return out;
    }

    /** Keep access to a picked folder across reboots and re-inserts (read+write so the log can be renamed). */
    static void remember(Context ctx, Uri uri) {
        ContentResolver cr = ctx.getContentResolver();
        try {
            cr.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        } catch (SecurityException e) {
            cr.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        }
    }

    /** Drop all remembered cards. */
    static void forgetAll(Context ctx) {
        ContentResolver cr = ctx.getContentResolver();
        for (UriPermission p : cr.getPersistedUriPermissions()) {
            cr.releasePersistableUriPermission(p.getUri(),
                    (p.isReadPermission() ? Intent.FLAG_GRANT_READ_URI_PERMISSION : 0)
                            | (p.isWritePermission() ? Intent.FLAG_GRANT_WRITE_URI_PERMISSION : 0));
        }
    }

    static String describe(Uri uri) {
        String id = Uri.decode(String.valueOf(uri.getLastPathSegment()));
        return id.isEmpty() ? uri.toString() : id;
    }

    // ------------------------------------------------------------ logs

    /** The folder holding DATA_LOG*.CSV under a picked tree, or null when that card isn't mounted / readable. */
    private DocumentFile logFolder(Uri tree) {
        if (tree == null) return null;
        try {
            DocumentFile root = DocumentFile.fromTreeUri(ctx, tree);
            if (root == null || !root.exists() || !root.canRead()) return null;
            DocumentFile garmin = root.findFile("Garmin");
            DocumentFile dir = garmin != null && garmin.isDirectory() ? garmin : root;
            return !logs(dir).isEmpty() ? dir : null;
        } catch (RuntimeException e) {
            // SecurityException / IllegalArgumentException when the volume is gone or the grant was revoked
            return null;
        }
    }

    /** DATA_LOG.CSV first (the live file), then older/renamed DATA_LOG*.CSV newest-name first. */
    List<G5Log.Source> sources() {
        List<G5Log.Source> out = new ArrayList<>();
        if (folder == null) return out;
        List<DocumentFile> files = logs(folder);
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
        if (folder == null) return null;
        DocumentFile live = folder.findFile(LIVE_LOG);
        if (live == null) return null;
        String name = "DATA_LOG_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date()) + ".CSV";
        return live.renameTo(name) ? name : null;
    }

    private static List<DocumentFile> logs(DocumentFile dir) {
        List<DocumentFile> out = new ArrayList<>();
        for (DocumentFile f : dir.listFiles()) {
            String n = f.getName();
            if (n == null || !f.isFile() || n.startsWith(".") || n.startsWith("_")) continue;
            String u = n.toUpperCase(Locale.ROOT);
            if (u.startsWith("DATA_LOG") && u.endsWith(".CSV")) out.add(f);
        }
        return out;
    }
}
