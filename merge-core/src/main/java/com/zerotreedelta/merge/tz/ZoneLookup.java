package com.zerotreedelta.merge.tz;

import com.zerotreedelta.merge.net.Http;
import com.zerotreedelta.merge.net.Json;

import java.time.ZoneId;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Time zone for a position, used for the Garmin CSV's local date/time columns (FlySto converts back to UTC with
 * UTCOfst, so this never affects alignment or dedup). Online lookup via timeapi.io (free, no key) with the
 * position rounded to 0.01 deg; falls back to the given zone when offline or on any error. Results are cached.
 */
public class ZoneLookup {

    public interface Resolver {
        ZoneId zoneAt(double lat, double lon) throws Exception;
    }

    private final ZoneId fallback;
    private final Resolver resolver;
    private final Map<String, ZoneId> cache = new HashMap<>();
    private String lastError;

    /** Online lookup with a fallback zone. */
    public ZoneLookup(ZoneId fallback) {
        this(fallback, new TimeApiResolver());
    }

    public ZoneLookup(ZoneId fallback, Resolver resolver) {
        this.fallback = fallback;
        this.resolver = resolver;
    }

    /** Fixed zone, no network (e.g. tests, or when the lookup is turned off). */
    public static ZoneLookup fixed(ZoneId zone) {
        return new ZoneLookup(zone, null);
    }

    public ZoneId zoneAt(double lat, double lon) {
        lastError = null;
        if (resolver == null || Double.isNaN(lat) || Double.isNaN(lon)) return fallback;
        String key = String.format(Locale.US, "%.2f,%.2f", lat, lon);
        ZoneId z = cache.get(key);
        if (z != null) return z;
        try {
            z = resolver.zoneAt(Math.round(lat * 100) / 100.0, Math.round(lon * 100) / 100.0);
        } catch (Exception e) {
            lastError = e.getMessage();
            return fallback;
        }
        if (z == null) return fallback;
        cache.put(key, z);
        return z;
    }

    public ZoneId getFallback() { return fallback; }

    /** Why the last lookup fell back, or null. */
    public String getLastError() { return lastError; }

    static class TimeApiResolver implements Resolver {
        private final Http http = new Http();

        @Override
        public ZoneId zoneAt(double lat, double lon) throws Exception {
            String url = String.format(Locale.US, "https://timeapi.io/api/timezone/coordinate?latitude=%.2f&longitude=%.2f", lat, lon);
            Http.Response r = http.get(url, null);
            if (!r.ok()) throw new java.io.IOException("time zone lookup HTTP " + r.code);
            String tz = Json.str(Json.obj(Json.parse(r.body)).get("timeZone"));
            return tz == null ? null : ZoneId.of(tz);
        }
    }
}
