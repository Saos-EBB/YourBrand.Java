package yb.mod.media;

import com.fasterxml.jackson.databind.JsonNode;
import yb.kernel.module.ModuleException;

/** Config-Block {@code config.media}. Alles optional, Werte sind > 0, Fehler sind Startfehler. */
record MediaConfig(long maxUploadBytes, long profileBudgetBytes, int profileAudioMaxMs, int profileVideoMaxMs,
                   int chatDailyUploads, int chatRetentionDays, int photoMaxPx, int photoQuality,
                   int videoBitrateKbps, int videoMaxHeight, int audioBitrateKbps, int processTimeoutSeconds,
                   int maxParallelTranscodes, long maxPixels, boolean autoApprove) {

    static final long MAX_UPLOAD_LIMIT = 4L << 30;

    static MediaConfig parse(JsonNode cfg) {
        MediaConfig c = new MediaConfig(
                number(cfg, "maxUploadBytes", 25L * 1024 * 1024),
                number(cfg, "profileBudgetBytes", 10L * 1024 * 1024),
                (int) intNumber(cfg, "profileAudioMaxMs", 60_000),
                (int) intNumber(cfg, "profileVideoMaxMs", 15_000),
                (int) intNumber(cfg, "chatDailyUploads", 20),
                (int) intNumber(cfg, "chatRetentionDays", 7),
                (int) intNumber(cfg, "photoMaxPx", 1600),
                (int) intNumber(cfg, "photoQuality", 80),
                (int) intNumber(cfg, "videoBitrateKbps", 1500),
                (int) intNumber(cfg, "videoMaxHeight", 720),
                (int) intNumber(cfg, "audioBitrateKbps", 64),
                (int) intNumber(cfg, "processTimeoutSeconds", 60),
                (int) intNumber(cfg, "maxParallelTranscodes", 2),
                number(cfg, "maxPixels", 50_000_000L),
                bool(cfg, "autoApprove"));
        limit("photoMaxPx", c.photoMaxPx, 16384);
        limit("photoQuality", c.photoQuality, 100);
        limit("videoBitrateKbps", c.videoBitrateKbps, 50_000);
        limit("videoMaxHeight", c.videoMaxHeight, 4320);
        limit("audioBitrateKbps", c.audioBitrateKbps, 512);
        limit("processTimeoutSeconds", c.processTimeoutSeconds, 3600);
        limit("maxParallelTranscodes", c.maxParallelTranscodes, 16);
        if (c.maxUploadBytes > MAX_UPLOAD_LIMIT) {
            throw new ModuleException("media.maxUploadBytes darf höchstens 4 GiB sein");
        }
        return c;
    }

    private static void limit(String key, long value, long max) {
        if (value > max) {
            throw new ModuleException("media." + key + " darf höchstens " + max + " sein");
        }
    }

    private static boolean bool(JsonNode cfg, String key) {
        JsonNode n = cfg.get(key);
        if (n == null || n.isNull()) {
            return false;
        }
        if (!n.isBoolean()) {
            throw new ModuleException("media." + key + " muss true oder false sein");
        }
        return n.asBoolean();
    }

    private static long number(JsonNode cfg, String key, long def) {
        JsonNode n = cfg.get(key);
        if (n == null || n.isNull()) {
            return def;
        }
        if (!n.isIntegralNumber() || !n.canConvertToLong() || n.asLong() <= 0) {
            throw new ModuleException("media." + key + " muss eine ganze Zahl > 0 sein");
        }
        return n.asLong();
    }

    private static long intNumber(JsonNode cfg, String key, int def) {
        long v = number(cfg, key, def);
        if (v > Integer.MAX_VALUE) {
            throw new ModuleException("media." + key + " ist zu groß");
        }
        return v;
    }
}
