package com.zerotreedelta.merge.pipeline;

import com.zerotreedelta.merge.align.FlightAligner;
import com.zerotreedelta.merge.jpi.JpiFlight;

import java.time.Instant;

/** What happened to one EDM flight in a run (one summary row). */
public class FlightOutcome {

    public enum Status {
        NO_G5_MATCH("no G5 data"),
        WRITTEN("merged"),
        NOT_UPLOADED("not uploaded"),
        ALREADY_IN_FLYSTO("already in FlySto"),
        IDENTICAL_FILE("identical file in FlySto"),
        UPLOADED("uploaded"),
        FAILED("FAILED");

        public final String label;

        Status(String label) { this.label = label; }
    }

    public String file;
    public int flightNumber;
    public Instant edmStart;
    public Long offsetSec;
    public Long takeoffUtc;
    public Status status;
    public String url;
    public String message;
    public String csvName;
    /** EDM engine-hours counter at the start / end of the flight (end null if unknown). */
    public double engineHoursStart;
    public Double engineHoursEnd;
    /** Set when the aligned clock offset disagrees with the download time stamp (see FlightProcessor.Config). */
    public String clockWarning;

    static FlightOutcome of(String file, JpiFlight f, FlightAligner.Result a, Status status, String url, String message) {
        FlightOutcome o = new FlightOutcome();
        o.file = file;
        o.flightNumber = f.getNumber();
        o.edmStart = f.getStart();
        o.engineHoursStart = f.getEngineHoursStart();
        o.engineHoursEnd = f.getEngineHoursEnd();
        if (a != null) {
            o.offsetSec = a.offsetSec;
            o.takeoffUtc = a.takeoffUtc();
        }
        o.status = status;
        o.url = url;
        o.message = message;
        return o;
    }

    FlightOutcome with(Status s, String url, String message) {
        this.status = s;
        this.url = url;
        this.message = message;
        return this;
    }

    /** Uploaded, or FlySto already had it: nothing left to do for this flight. */
    public boolean done() {
        return status == Status.UPLOADED || status == Status.ALREADY_IN_FLYSTO || status == Status.IDENTICAL_FILE;
    }

    public String summary() {
        return "#" + flightNumber + (clockWarning != null ? " [CLOCK CHECK]" : "") + " " + status.label + (url != null ? " " + url : "") + (message != null && url == null ? " (" + message + ")" : "");
    }
}
