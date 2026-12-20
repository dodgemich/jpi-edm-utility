package com.zerotreedelta.jpi.upload;

import android.app.Application;
import android.app.PendingIntent;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbManager;
import android.net.Uri;
import android.os.Environment;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;
import android.provider.MediaStore;

import androidx.annotation.NonNull;
import androidx.lifecycle.AndroidViewModel;
import androidx.lifecycle.LiveData;
import androidx.lifecycle.MutableLiveData;

import com.hoho.android.usbserial.driver.UsbSerialDriver;
import com.hoho.android.usbserial.driver.UsbSerialPort;
import com.hoho.android.usbserial.driver.UsbSerialProber;
import com.hoho.android.usbserial.util.SerialInputOutputManager;
import com.zerotreedelta.merge.flysto.FlyStoClient;
import com.zerotreedelta.merge.g5.G5Log;
import com.zerotreedelta.merge.jpi.JpiFile;
import com.zerotreedelta.merge.pipeline.FlightOutcome;
import com.zerotreedelta.merge.pipeline.FlightProcessor;
import com.zerotreedelta.merge.savvy.SavvyClient;
import com.zerotreedelta.merge.tz.ZoneLookup;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The whole run, kept across rotation: serial download -> Savvy (if set up) -> wait for the G5 SD card ->
 * merge + FlySto (if set up). All network and file work happens on {@link #worker}; the serial read loop on
 * {@link #serialThread}.
 */
public class DownloadViewModel extends AndroidViewModel {

    enum Stage {
        IDLE("Ready"), LISTENING("Waiting for the EDM - press STEP on the EDM"), RECEIVING("Receiving data"),
        SAVVY("Uploading to Savvy"), WAIT_SD("Waiting for the G5 SD card"), MERGING("Merging and uploading to FlySto"),
        DONE("Done");

        final String label;

        Stage(String label) { this.label = label; }

        boolean busy() { return this != IDLE && this != DONE; }
    }

    private static final String ACTION_USB_PERMISSION = "com.zerotreedelta.jpi.upload.GRANT_USB";

    private final StatusLog log = new StatusLog();
    private final MutableLiveData<Stage> stage = new MutableLiveData<>(Stage.IDLE);
    private final MutableLiveData<CardPick> cardPick = new MutableLiveData<>();
    private final ExecutorService serialThread = Executors.newSingleThreadExecutor();
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final AppSettings settings;
    private final StorageManager storage;
    private final StorageManager.StorageVolumeCallback volumeCallback;

    private volatile SerialInputOutputManager serial;
    private volatile UsbSerialPort port;
    private volatile File jpiFile;
    /** Phone time when the EDM's data started arriving (for the clock check against its $T stamp). */
    private volatile java.time.Instant transferStartUtc;
    private volatile SavvyClient savvy;
    private volatile FlightProcessor processor;
    /** Authoritative stage for worker threads (LiveData's postValue lands later). */
    private volatile Stage current = Stage.IDLE;
    private volatile boolean skipRequested;
    private volatile boolean savvyFailed;
    /** Volumes already offered in the picker this run, so a remount doesn't re-prompt endlessly. */
    private final java.util.Set<String> promptedVolumes = new java.util.HashSet<>();

    /** A request for the activity to open the folder picker; {@code volume} null = plain picker. */
    static final class CardPick {
        final StorageVolume volume;

        CardPick(StorageVolume volume) { this.volume = volume; }
    }

    public DownloadViewModel(@NonNull Application app) {
        super(app);
        settings = new AppSettings(app);
        storage = app.getSystemService(StorageManager.class);
        volumeCallback = new StorageManager.StorageVolumeCallback() {
            @Override
            public void onStateChanged(@NonNull StorageVolume volume) {
                if (current != Stage.WAIT_SD || volume.isPrimary()) return;
                log.line("Storage \"" + volume.getDescription(getApplication()) + "\": " + volume.getState());
                if (Environment.MEDIA_MOUNTED.equals(volume.getState())) worker.execute(() -> tryCard(false));
            }
        };
        storage.registerStorageVolumeCallback(worker, volumeCallback);
    }

    LiveData<List<String>> lines() { return log.lines(); }

    LiveData<Stage> stage() { return stage; }

    /** Set when the user must pick a card folder (first run, or a card the app hasn't seen). */
    LiveData<CardPick> cardPick() { return cardPick; }

    void cardPickHandled() { cardPick.setValue(null); }

    @Override
    protected void onCleared() {
        storage.unregisterStorageVolumeCallback(volumeCallback);
        stopSerial();
        if (savvy != null) savvy.cancel();
        if (processor != null) processor.cancel();
        serialThread.shutdownNow();
        worker.shutdownNow();
    }

    // ---------------------------------------------------------------- buttons

    /** START (idle/done), STOP (busy), RESUME (waiting for the SD card). */
    void mainButton() {
        Stage s = current;
        if (s == Stage.IDLE || s == Stage.DONE) start();
        else if (s == Stage.WAIT_SD) worker.execute(() -> tryCard(true));
        else stop();
    }

    /** Skip the current upload step (Savvy, or the SD card / FlySto step). */
    void skip() {
        Stage s = current;
        if (s == Stage.SAVVY) {
            skipRequested = true;
            if (savvy != null) savvy.cancel();
            log.line("Savvy skipped");
        } else if (s == Stage.WAIT_SD) {
            log.line("FlySto skipped");
            finish();
        }
    }

    void folderPicked(Uri uri) {
        if (uri == null) {
            log.line("No folder picked - press RESUME to try again, or SKIP.");
            return;
        }
        G5Card.remember(getApplication(), uri);
        boolean ok = new G5Card(getApplication(), uri).available();
        log.line("Card folder remembered: " + G5Card.describe(uri)
                + (ok ? "" : " - but no DATA_LOG*.CSV there (pick the card root or its Garmin folder)"));
        if (current == Stage.WAIT_SD) worker.execute(() -> tryCard(true));
    }

    private void stop() {
        Stage s = current;
        log.line("");
        log.line("Stopped.");
        if (s == Stage.LISTENING || s == Stage.RECEIVING) stopSerial();
        if (savvy != null) savvy.cancel();
        if (processor != null) processor.cancel();
        setStage(Stage.IDLE);
    }

    private void setStage(Stage s) {
        current = s;
        stage.postValue(s);
    }

    // ---------------------------------------------------------------- 1. serial download

    private void start() {
        log.clear();
        skipRequested = false;
        savvyFailed = false;
        Context ctx = getApplication();
        int baud = settings.baud();
        log.line("Using " + baud + " baud - the EDM must be set to Fast?=" + (settings.fastBaud() ? "Y" : "N"));

        UsbManager manager = (UsbManager) ctx.getSystemService(Context.USB_SERVICE);
        List<UsbSerialDriver> drivers = UsbSerialProber.getDefaultProber().findAllDrivers(manager);
        if (drivers == null || drivers.isEmpty()) {
            log.line("No compatible USB-serial adapter connected.");
            return;
        }
        UsbSerialDriver driver = drivers.get(0);
        log.line("Adapter: " + driver.getDevice().getManufacturerName() + " " + driver.getDevice().getProductName());
        if (!manager.hasPermission(driver.getDevice())) {
            Intent intent = new Intent(ACTION_USB_PERMISSION).setPackage(ctx.getPackageName());
            PendingIntent pi = PendingIntent.getBroadcast(ctx, 0, intent, PendingIntent.FLAG_MUTABLE);
            manager.requestPermission(driver.getDevice(), pi);
            log.line("Allow USB access, then press START again.");
            return;
        }
        UsbDeviceConnection connection = manager.openDevice(driver.getDevice());
        if (connection == null) {
            log.line("Could not open the adapter.");
            return;
        }
        try {
            port = driver.getPorts().get(0);
            port.open(connection);
            port.setParameters(baud, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE);
            String name = new SimpleDateFormat("yyyy-MM-dd_HHmmss", Locale.US).format(new Date()) + ".JPI";
            File dir = new File(ctx.getExternalFilesDir(null), "jpi");
            if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("can't create " + dir);
            jpiFile = new File(dir, name);
            transferStartUtc = null;
            serial = new SerialInputOutputManager(port, serialListener, new FileOutputStream(jpiFile));
            serialThread.submit(serial);
            setStage(Stage.LISTENING);
            log.line("Listening - press STEP on the EDM to begin the transfer");
        } catch (IOException e) {
            log.line("Connection error: " + e.getMessage());
            closePort();
        }
    }

    private final SerialInputOutputManager.Listener serialListener = new SerialInputOutputManager.Listener() {
        @Override
        public void onStatusMessage(String message) {
            if (message.contains("Transfer started")) {
                transferStartUtc = java.time.Instant.now();
                setStage(Stage.RECEIVING);
            }
            log.append(message);
        }

        @Override
        public void onCompletion() {
            closePort();
            serial = null;
            worker.execute(DownloadViewModel.this::afterDownload);
        }

        @Override
        public void onRunError(Exception e) {
            log.line("");
            log.line("Serial error: " + e.getMessage());
            closePort();
            serial = null;
            setStage(Stage.IDLE);
        }
    };

    private void stopSerial() {
        SerialInputOutputManager s = serial;
        if (s != null) s.stop();
        serial = null;
        closePort();
    }

    private void closePort() {
        UsbSerialPort p = port;
        port = null;
        if (p != null) {
            try {
                p.close();
            } catch (IOException ignored) {
                // already closed / unplugged
            }
        }
    }

    // ---------------------------------------------------------------- 2. Savvy

    private void afterDownload() {
        File f = jpiFile;
        log.line("Saved " + f.getName() + " (" + f.length() / 1024 + " KB)");
        copyToDownloads(f);
        byte[] data;
        JpiFile parsed = null;
        try {
            data = Files.readAllBytes(f.toPath());
            parsed = JpiFile.parse(data, ZoneOffset.UTC, settings.recordIntervalSec());
            log.line(parsed.getFlights().size() + " flight(s) in the download, tail " + parsed.getTailNumber());
        } catch (Exception e) {
            data = null;
            log.line("Could not read the download: " + e.getMessage());
        }

        if (settings.savvyReady() && data != null) {
            setStage(Stage.SAVVY);
            uploadToSavvy(f.getName(), data);
            if (current == Stage.IDLE) return; // stopped
        } else if (settings.savvyEnabled()) {
            log.line("Savvy not set up (token/aircraft in Settings) - skipped");
        }

        if (settings.flystoEnabled() && parsed != null && settings.flystoToken() != null) {
            log.line("");
            log.line(">>> Remove the USB serial cable and insert the G5 SD card reader <<<");
            setStage(Stage.WAIT_SD);
            promptedVolumes.clear();
            tryCard(false);
        } else {
            if (settings.flystoEnabled() && settings.flystoToken() == null) log.line("FlySto token not set - skipped");
            finish();
        }
    }

    private void uploadToSavvy(String name, byte[] data) {
        savvy = new SavvyClient(settings.savvyToken());
        log.line("Savvy: uploading " + name);
        try {
            String status = savvy.upload(settings.savvyAircraftId(), name, data,
                    pct -> log.line("  Savvy upload " + pct + "%"),
                    st -> log.line("  Savvy: " + st));
            if ("duplication".equals(status)) log.line("Savvy already has this file");
            else log.line("Savvy finished: " + status);
        } catch (InterruptedIOException e) {
            if (!skipRequested) log.line("Savvy upload cancelled");
        } catch (Exception e) {
            savvyFailed = true;
            log.line("Savvy upload failed: " + e.getMessage() + " (file kept in Downloads to retry on the web)");
        } finally {
            savvy = null;
            skipRequested = false;
        }
    }

    // ---------------------------------------------------------------- 3. SD card + FlySto

    /**
     * Called on the worker when a volume mounts, on RESUME, and after a pick. Uses any remembered card that's
     * mounted; otherwise offers the picker opened on the inserted card (one tap on "Use this folder").
     */
    private void tryCard(boolean userAsked) {
        if (current != Stage.WAIT_SD) return;
        List<StorageVolume> removable = mountedRemovable();
        // a freshly mounted card can take a moment before its files are visible to the documents provider
        int attempts = removable.isEmpty() ? 1 : 3;
        G5Card card = null;
        for (int i = 0; i < attempts; i++) {
            card = new G5Card(getApplication());
            if (card.available() || current != Stage.WAIT_SD) break;
            if (i < attempts - 1) {
                try {
                    Thread.sleep(1500);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
        if (current != Stage.WAIT_SD) return;
        if (card != null && card.available()) {
            setStage(Stage.MERGING);
            mergeAndUpload(card);
            return;
        }
        if (removable.isEmpty()) {
            if (userAsked) log.line("No SD card found. Insert the G5 card reader - it's picked up automatically, or press RESUME.");
            return;
        }
        for (StorageVolume v : removable) {
            String id = v.getUuid() != null ? v.getUuid() : String.valueOf(v.getDescription(getApplication()));
            if (!userAsked && promptedVolumes.contains(id)) continue;
            promptedVolumes.add(id);
            log.line("New card \"" + v.getDescription(getApplication()) + "\": allow access - tap \"Use this folder\""
                    + " (or open Garmin first if the card root can't be used).");
            cardPick.postValue(new CardPick(v));
            return;
        }
        if (userAsked) log.line("No G5 log found on the inserted card(s). Press RESUME to retry, or SKIP.");
    }

    private List<StorageVolume> mountedRemovable() {
        List<StorageVolume> out = new java.util.ArrayList<>();
        for (StorageVolume v : storage.getStorageVolumes()) {
            if (!v.isPrimary() && v.isRemovable() && Environment.MEDIA_MOUNTED.equals(v.getState())) out.add(v);
        }
        return out;
    }

    private void mergeAndUpload(G5Card card) {
        List<G5Log.Source> sources = card.sources();
        StringBuilder names = new StringBuilder();
        for (G5Log.Source s : sources) names.append(names.length() == 0 ? "" : ", ").append(s.name());
        log.line("G5 card found: " + names);

        FlightProcessor.Config cfg = new FlightProcessor.Config();
        cfg.intervalSec = settings.recordIntervalSec();
        cfg.tailNumber = settings.flystoTail();
        cfg.downloadStartedUtc = transferStartUtc;
        File outDir = new File(getApplication().getExternalFilesDir(null), "merged");
        //noinspection ResultOfMethodCallIgnored
        outDir.mkdirs();
        processor = new FlightProcessor(cfg, new ZoneLookup(ZoneId.systemDefault()), new FlyStoClient(settings.flystoToken()),
                log::line, (name, csv, report) -> {
                    Files.write(new File(outDir, name).toPath(), csv);
                    Files.write(new File(outDir, name.replace(".csv", ".report.txt")).toPath(), report.getBytes("UTF-8"));
                });
        try {
            JpiFile jpi = JpiFile.parse(Files.readAllBytes(jpiFile.toPath()), ZoneOffset.UTC, cfg.intervalSec);
            List<FlightOutcome> results = processor.process(jpiFile.getName(), jpi, sources);
            log.line("");
            log.line("Summary:");
            boolean allDone = !results.isEmpty();
            for (FlightOutcome r : results) {
                log.line("  " + r.summary());
                if (!r.done() && r.status != FlightOutcome.Status.NO_G5_MATCH) allDone = false;
            }
            if (allDone && settings.renameG5AfterUpload()) {
                String renamed = card.renameLiveLog();
                log.line(renamed != null ? "G5 log renamed to " + renamed : "Could not rename the G5 log");
            }
            finish();
        } catch (InterruptedIOException e) {
            log.line("Cancelled");
        } catch (Exception e) {
            log.line("Merge failed: " + e);
            log.line("Press RESUME to retry, or SKIP.");
            setStage(Stage.WAIT_SD);
        } finally {
            processor = null;
        }
    }

    private void finish() {
        if (current == Stage.IDLE) return; // stopped meanwhile
        log.line("");
        log.line(savvyFailed ? "Finished (Savvy upload failed - see above)." : "Finished.");
        setStage(Stage.DONE);
    }

    // ---------------------------------------------------------------- helpers

    /** Public copy in Downloads (the working copy stays in app storage). */
    private void copyToDownloads(File f) {
        ContentResolver cr = getApplication().getContentResolver();
        ContentValues v = new ContentValues();
        v.put(MediaStore.Downloads.DISPLAY_NAME, f.getName());
        v.put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream");
        try {
            Uri uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
            if (uri == null) throw new IOException("MediaStore insert failed");
            try (OutputStream out = cr.openOutputStream(uri)) {
                if (out == null) throw new IOException("can't open " + uri);
                Files.copy(f.toPath(), out);
            }
            log.line("Copied to Downloads/" + f.getName());
        } catch (Exception e) {
            log.line("Could not copy to Downloads: " + e.getMessage());
        }
    }
}
