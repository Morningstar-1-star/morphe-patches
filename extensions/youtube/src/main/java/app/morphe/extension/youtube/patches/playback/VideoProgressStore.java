package app.morphe.extension.youtube.patches.playback;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;

import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.Utils;
import app.morphe.extension.shared.innertube.utils.AuthUtils;
import app.morphe.extension.youtube.patches.FeedVideoActionsPatch;
import app.morphe.extension.youtube.patches.SaveToWatchLaterPatch;
import app.morphe.extension.youtube.patches.VideoInformation;
import app.morphe.extension.youtube.patches.utils.requests.EditPlaylistRequest;
import app.morphe.extension.youtube.patches.utils.requests.GetPlaylistItemsRequest;
import app.morphe.extension.youtube.settings.Settings;
import app.morphe.extension.youtube.shared.ShortsPlayerState;
import app.morphe.extension.youtube.shared.VideoState;

/**
 * Lightweight, battery-friendly watched progress tracker (80% / 90% / 100%).
 * <p>
 * Throttles checks to 10s intervals and only writes to disk when a video crosses
 * a threshold bucket (80, 90, or 100), keeping CPU and flash I/O near zero.
 * Automatically removes completed videos from Watch Later (plus any redirect or
 * user-configured playlist IDs).
 */
public final class VideoProgressStore {

    private static final String PREFS_NAME = "morphe_watched_progress";
    private static final String KEY_ITEMS = "items_json";
    private static final int MAX_TRACKED_VIDEOS = 1500;
    private static final long MIN_RECORD_INTERVAL_MS = 10_000L;
    private static final long MIN_VALID_DURATION_MS = 25_000L;

    private static final Map<String, Integer> PROGRESS_CACHE =
            Collections.synchronizedMap(new LinkedHashMap<>(256, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Integer> eldest) {
                    return size() > MAX_TRACKED_VIDEOS;
                }
            });

    private static final Set<String> CLEANED_THIS_SESSION =
            Collections.newSetFromMap(new ConcurrentHashMap<>());
    private static final Set<String> IN_FLIGHT_CLEANUPS =
            Collections.newSetFromMap(new ConcurrentHashMap<>());

    private static volatile boolean loaded;
    private static volatile long lastRecordTickMs;
    @Nullable
    private static volatile String lastTickVideoId;

    static {
        VideoState.getOnChange().addObserver(state -> {
            if (state == VideoState.ENDED) {
                onVideoEnded(
                        VideoInformation.getVideoId(),
                        VideoInformation.getVideoLength()
                );
            }
        });
    }

    private VideoProgressStore() {
    }

    public static int computePercent(long positionMs, long durationMs, boolean ended) {
        if (ended) {
            return 100;
        }
        if (durationMs < MIN_VALID_DURATION_MS || positionMs <= 0L) {
            return 0;
        }
        int pct = (int) Math.min(100L, (positionMs * 100L) / durationMs);
        // Video streams often end 0.5-1.5s before metadata length; treat >=97% as 100%.
        return pct >= 97 ? 100 : pct;
    }

    private static int toBucket(int pct) {
        if (pct >= 100) return 100;
        if (pct >= 90) return 90;
        if (pct >= 80) return 80;
        return 0;
    }

    public static boolean hasReachedThreshold(int observedPercent, int thresholdPercent) {
        return observedPercent >= clampThreshold(thresholdPercent);
    }

    public static int clampThreshold(int rawThreshold) {
        if (rawThreshold <= 80) return 80;
        if (rawThreshold <= 90) return 90;
        return 100;
    }

    public static int parseThreshold(@Nullable String raw, int fallback) {
        if (raw == null || raw.isEmpty()) return fallback;
        try {
            return clampThreshold(Integer.parseInt(raw.trim()));
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    public static void onPlaybackProgress(@Nullable String videoId, long positionMs, long durationMs) {
        onProgressInternal(videoId, positionMs, durationMs, false);
    }

    public static void onVideoEnded(@Nullable String videoId, long durationMs) {
        onProgressInternal(videoId, durationMs, durationMs, true);
    }

    private static void onProgressInternal(@Nullable String videoId, long positionMs, long durationMs, boolean ended) {
        if (videoId == null || videoId.isEmpty() || ShortsPlayerState.isOpen()) {
            return;
        }
        if (!Settings.WATCHED_CLEANUP_WATCH_LATER.get()) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (!ended && videoId.equals(lastTickVideoId) && (now - lastRecordTickMs) < MIN_RECORD_INTERVAL_MS) {
            return;
        }
        lastTickVideoId = videoId;
        lastRecordTickMs = now;

        int bucket = toBucket(computePercent(positionMs, durationMs, ended));
        if (bucket < 80) {
            return;
        }

        ensureLoaded();
        Integer prev = PROGRESS_CACHE.get(videoId);
        if (prev == null || bucket > prev) {
            PROGRESS_CACHE.put(videoId, bucket);
            persistAsync();
        }

        int cleanupThreshold = parseThreshold(Settings.WATCHED_CLEANUP_THRESHOLD.get(), 90);
        if (hasReachedThreshold(bucket, cleanupThreshold)) {
            maybeAutoCleanupPlaylists(videoId);
        }
    }

    public static int getMaxPercentWatched(@Nullable String videoId) {
        if (videoId == null || videoId.isEmpty()) {
            return 0;
        }
        ensureLoaded();
        Integer pct = PROGRESS_CACHE.get(videoId);
        return pct != null ? pct : 0;
    }

    private static void maybeAutoCleanupPlaylists(String videoId) {
        if (AuthUtils.isNotLoggedIn()) {
            return;
        }
        if (CLEANED_THIS_SESSION.contains(videoId) || !IN_FLIGHT_CLEANUPS.add(videoId)) {
            return;
        }

        List<String> targetPlaylists = new ArrayList<>();
        targetPlaylists.add(SaveToWatchLaterPatch.WATCH_LATER_PLAYLIST_ID);
        String redirectId = Settings.SAVE_TO_WATCH_LATER_REDIRECT_PLAYLIST_ID.get();
        if (redirectId != null && !redirectId.trim().isEmpty()) {
            String cleanRedirect = stripVlPrefix(redirectId.trim());
            if (!cleanRedirect.isEmpty() && !targetPlaylists.contains(cleanRedirect)) {
                targetPlaylists.add(cleanRedirect);
            }
        }
        String extra = Settings.WATCHED_CLEANUP_PLAYLIST_IDS.get();
        if (extra != null && !extra.trim().isEmpty()) {
            for (String raw : extra.split(",")) {
                String clean = stripVlPrefix(raw.trim());
                if (!clean.isEmpty() && !targetPlaylists.contains(clean)) {
                    targetPlaylists.add(clean);
                }
            }
        }

        final Map<String, String> headers = AuthUtils.getRequestHeader();
        Utils.runOnBackgroundThread(() -> {
            boolean allChecked = true;
            try {
                for (String playlistId : targetPlaylists) {
                    Map<String, String> idToSetId = GetPlaylistItemsRequest.fetchVideoIds(playlistId, headers);
                    if (idToSetId == null) {
                        allChecked = false;
                        continue;
                    }
                    if (!idToSetId.containsKey(videoId)) {
                        continue;
                    }
                    String setVideoId = idToSetId.get(videoId);
                    boolean removed = (setVideoId != null && !setVideoId.isEmpty())
                            ? EditPlaylistRequest.batchRemove(playlistId, Collections.singletonList(setVideoId), null, headers)
                            : EditPlaylistRequest.batchRemove(playlistId, null, Collections.singletonList(videoId), headers);
                    if (removed) {
                        FeedVideoActionsPatch.onVideoRemovedFromPlaylist(playlistId, videoId);
                        Logger.printDebug(() -> "Auto-removed watched video " + videoId + " from " + playlistId);
                    } else {
                        allChecked = false;
                    }
                }
            } catch (Exception ex) {
                allChecked = false;
                Logger.printDebug(() -> "Auto-cleanup failed for " + videoId + ": " + ex.getMessage());
            } finally {
                IN_FLIGHT_CLEANUPS.remove(videoId);
                if (allChecked) {
                    CLEANED_THIS_SESSION.add(videoId);
                }
            }
        });
    }

    private static String stripVlPrefix(String id) {
        return (id.startsWith("VL") && id.length() > 2) ? id.substring(2) : id;
    }

    private static void ensureLoaded() {
        if (loaded) return;
        synchronized (VideoProgressStore.class) {
            if (loaded) return;
            try {
                Context ctx = Utils.getContext();
                if (ctx == null) return;
                SharedPreferences prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
                String raw = prefs.getString(KEY_ITEMS, "");
                if (raw != null && !raw.isEmpty()) {
                    JSONArray arr = new JSONArray(raw);
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject o = arr.optJSONObject(i);
                        if (o == null) continue;
                        String id = o.optString("id");
                        int pct = toBucket(o.optInt("p", 0));
                        if (!id.isEmpty() && pct >= 80) {
                            PROGRESS_CACHE.put(id, pct);
                        }
                    }
                }
                loaded = true;
            } catch (Exception ex) {
                Logger.printException(() -> "VideoProgressStore load failed", ex);
                loaded = true;
            }
        }
    }

    private static void persistAsync() {
        Utils.runOnBackgroundThread(() -> {
            try {
                Context ctx = Utils.getContext();
                if (ctx == null) return;
                JSONArray arr = new JSONArray();
                synchronized (PROGRESS_CACHE) {
                    for (Map.Entry<String, Integer> entry : PROGRESS_CACHE.entrySet()) {
                        JSONObject o = new JSONObject();
                        o.put("id", entry.getKey());
                        o.put("p", entry.getValue());
                        arr.put(o);
                    }
                }
                ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                        .edit()
                        .putString(KEY_ITEMS, arr.toString())
                        .apply();
            } catch (Exception ex) {
                Logger.printException(() -> "VideoProgressStore persist failed", ex);
            }
        });
    }
}
