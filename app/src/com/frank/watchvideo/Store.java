package com.frank.watchvideo;

import android.content.Context;
import android.content.SharedPreferences;

/** Small persistent state: last video, resume positions, cached durations, zoom mode. */
final class Store {
    static final int ZOOM_FIT = 0;
    static final int ZOOM_FILL = 1;

    private final SharedPreferences prefs;

    Store(Context context) {
        prefs = context.getSharedPreferences("state", Context.MODE_PRIVATE);
    }

    long lastId() {
        return prefs.getLong("last", -1L);
    }

    void setLastId(long id) {
        prefs.edit().putLong("last", id).apply();
    }

    long position(long id) {
        return prefs.getLong("pos_" + id, 0L);
    }

    void setPosition(long id, long ms) {
        prefs.edit().putLong("pos_" + id, ms).apply();
    }

    long duration(long id) {
        return prefs.getLong("dur_" + id, 0L);
    }

    void setDuration(long id, long ms) {
        if (ms > 0 && duration(id) != ms) prefs.edit().putLong("dur_" + id, ms).apply();
    }

    int zoom() {
        return prefs.getInt("zoom", ZOOM_FIT);
    }

    void setZoom(int mode) {
        prefs.edit().putInt("zoom", mode).apply();
    }
}
