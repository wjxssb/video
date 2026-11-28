package com.frank.watchvideo;

import android.net.Uri;

final class VideoItem {
    final long id;
    final Uri uri;
    final String title;
    long durationMs;

    VideoItem(long id, Uri uri, String title, long durationMs) {
        this.id = id;
        this.uri = uri;
        this.title = title;
        this.durationMs = durationMs;
    }
}
