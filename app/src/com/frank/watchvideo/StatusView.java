package com.frank.watchvideo;

import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Full-screen state page (no videos, permission needed). Shown instead of the player controls,
 * never on top of them. Content stays inside the round screen's inscribed square.
 */
final class StatusView extends LinearLayout {
    private final TextView title;
    private final TextView body;
    private final TextView action;
    private Runnable onAction;

    StatusView(Context context) {
        super(context);
        float dp = getResources().getDisplayMetrics().density;
        setOrientation(VERTICAL);
        setGravity(Gravity.CENTER);
        setBackgroundColor(0xFF000000);
        setClickable(true);

        ImageView icon = new ImageView(context);
        icon.setImageResource(R.drawable.ic_status_video);
        addView(icon, new LayoutParams(Math.round(48 * dp), Math.round(48 * dp)));

        title = new TextView(context);
        title.setTextColor(0xFFFFFFFF);
        title.setTextSize(16f);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        title.setGravity(Gravity.CENTER);
        LayoutParams titleLp = new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        titleLp.topMargin = Math.round(10 * dp);
        addView(title, titleLp);

        body = new TextView(context);
        body.setTextColor(0xB3FFFFFF);
        body.setTextSize(12.5f);
        body.setGravity(Gravity.CENTER);
        body.setLineSpacing(0f, 1.15f);
        body.setMaxWidth(Math.round(200 * dp));
        LayoutParams bodyLp = new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        bodyLp.topMargin = Math.round(4 * dp);
        addView(body, bodyLp);

        action = new TextView(context);
        action.setTextColor(0xFFFFFFFF);
        action.setTextSize(13.5f);
        action.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        action.setGravity(Gravity.CENTER);
        action.setMinWidth(Math.round(104 * dp));
        int hp = Math.round(20 * dp), vp = Math.round(9 * dp);
        action.setPadding(hp, vp, hp, vp);
        GradientDrawable pill = new GradientDrawable();
        pill.setColor(PlayerOverlay.ACCENT_DEEP);
        pill.setCornerRadius(24 * dp);
        action.setBackground(pill);
        action.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            if (onAction != null) onAction.run();
        });
        LayoutParams actionLp = new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        actionLp.topMargin = Math.round(14 * dp);
        addView(action, actionLp);
    }

    void show(String titleText, String bodyText, String actionText, Runnable onAction) {
        title.setText(titleText);
        body.setText(bodyText);
        action.setText(actionText);
        this.onAction = onAction;
        setVisibility(VISIBLE);
    }
}
