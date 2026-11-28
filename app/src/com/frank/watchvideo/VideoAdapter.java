package com.frank.watchvideo;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.List;

/** Rows of the side panel: rounded thumbnail, two-line title, duration and watched progress. */
final class VideoAdapter extends BaseAdapter {
    private final Context context;
    private final List<VideoItem> items;
    private final Store store;
    private final ThumbLoader thumbs;
    private final float dp;
    private int current = -1;

    VideoAdapter(Context context, List<VideoItem> items, Store store, ThumbLoader thumbs) {
        this.context = context;
        this.items = items;
        this.store = store;
        this.thumbs = thumbs;
        this.dp = context.getResources().getDisplayMetrics().density;
    }

    void setCurrent(int index) {
        if (current != index) {
            current = index;
            notifyDataSetChanged();
        }
    }

    @Override
    public int getCount() {
        return items.size();
    }

    @Override
    public VideoItem getItem(int position) {
        return items.get(position);
    }

    @Override
    public long getItemId(int position) {
        return items.get(position).id;
    }

    @Override
    public boolean hasStableIds() {
        return true;
    }

    @Override
    public View getView(int position, View convertView, ViewGroup parent) {
        Row row = convertView != null ? (Row) convertView.getTag() : new Row();
        VideoItem item = items.get(position);
        boolean isCurrent = position == current;

        row.title.setText(item.title);
        long dur = item.durationMs;
        long pos = store.position(item.id);
        float watched = dur > 0 ? Math.min(1f, (float) pos / dur) : 0f;
        String meta = dur > 0 ? PlayerOverlay.format(dur) : "—";
        if (isCurrent) {
            row.meta.setText("正在播放 · " + meta);
            row.meta.setTextColor(PlayerOverlay.ACCENT);
        } else {
            row.meta.setText(watched > 0.02f ? meta + " · 已看 " + Math.round(watched * 100) + "%" : meta);
            row.meta.setTextColor(0xB3FFFFFF);
        }
        row.bar.setFraction(watched);
        row.bar.setVisibility(watched > 0.02f ? View.VISIBLE : View.GONE);
        row.card.setBackground(isCurrent ? row.currentBg : row.normalBg);
        thumbs.bind(item, row.thumb);
        return row.root;
    }

    private final class Row {
        final FrameLayout root = new FrameLayout(context);
        final LinearLayout card = new LinearLayout(context);
        final ImageView thumb = new ImageView(context);
        final TextView title = new TextView(context);
        final TextView meta = new TextView(context);
        final ProgressLine bar = new ProgressLine(context);
        final GradientDrawable normalBg = pill(0x1FFFFFFF, 0);
        final GradientDrawable currentBg = pill(0x55744DB2, PlayerOverlay.ACCENT);

        Row() {
            int pad = Math.round(7 * dp);
            root.setPadding(0, Math.round(3 * dp), 0, Math.round(3 * dp));
            card.setOrientation(LinearLayout.HORIZONTAL);
            card.setGravity(Gravity.CENTER_VERTICAL);
            card.setPadding(pad, pad, Math.round(12 * dp), pad);
            root.addView(card, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            int ts = Math.round(46 * dp);
            thumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
            thumb.setBackgroundColor(0x26FFFFFF);
            final float r = 12 * dp;
            thumb.setOutlineProvider(new ViewOutlineProvider() {
                @Override
                public void getOutline(View view, Outline outline) {
                    outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), r);
                }
            });
            thumb.setClipToOutline(true);
            card.addView(thumb, new LinearLayout.LayoutParams(ts, ts));

            LinearLayout col = new LinearLayout(context);
            col.setOrientation(LinearLayout.VERTICAL);
            LinearLayout.LayoutParams colLp = new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            colLp.leftMargin = Math.round(10 * dp);
            card.addView(col, colLp);

            title.setTextColor(0xFFFFFFFF);
            title.setTextSize(13f);
            title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            title.setMaxLines(2);
            title.setEllipsize(TextUtils.TruncateAt.END);
            title.setLineSpacing(0f, 1.05f);
            col.addView(title);

            meta.setTextSize(11f);
            meta.setSingleLine(true);
            LinearLayout.LayoutParams metaLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            metaLp.topMargin = Math.round(2 * dp);
            col.addView(meta, metaLp);

            LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, Math.round(3 * dp));
            barLp.topMargin = Math.round(5 * dp);
            col.addView(bar, barLp);

            root.setTag(this);
        }

        private GradientDrawable pill(int fill, int stroke) {
            GradientDrawable d = new GradientDrawable();
            d.setColor(fill);
            d.setCornerRadius(30 * dp);
            if (stroke != 0) d.setStroke(Math.round(1.5f * dp), stroke);
            return d;
        }
    }

    /** Thin rounded progress line. */
    static final class ProgressLine extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private float fraction;

        ProgressLine(Context context) {
            super(context);
        }

        void setFraction(float f) {
            if (f != fraction) {
                fraction = f;
                invalidate();
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float h = getHeight(), r = h / 2f;
            rect.set(0, 0, getWidth(), h);
            paint.setColor(0x33FFFFFF);
            canvas.drawRoundRect(rect, r, r, paint);
            rect.right = getWidth() * fraction;
            paint.setColor(PlayerOverlay.ACCENT);
            canvas.drawRoundRect(rect, r, r, paint);
        }
    }
}
