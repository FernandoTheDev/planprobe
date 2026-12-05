package com.kilocode.planprobe.ui;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** Bottom sheet built on the platform Dialog, so the app needs no AndroidX. */
public final class Sheet {
    public interface Action {
        void onClick(Sheet sheet);
    }

    private final Activity activity;
    private final Dialog dialog;
    private final FrameLayout windowRoot;
    private final LinearLayout card;
    private final LinearLayout body;
    private final LinearLayout actionRow;
    private final TextView titleView;
    private final TextView subtitleView;
    private Action onDismiss;
    private boolean closing;

    public Sheet(Activity activity, String title, String subtitle) {
        this.activity = activity;
        dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setCanceledOnTouchOutside(true);

        windowRoot = new FrameLayout(activity);
        int side = Ui.dp(activity, 9);
        windowRoot.setPadding(side, Ui.dp(activity, 44), side, side);

        card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF0B1522);
        float radius = Ui.dp(activity, 24);
        bg.setCornerRadii(new float[]{radius, radius, radius, radius, 0, 0, 0, 0});
        bg.setStroke(Math.max(1, Ui.dp(activity, 0.8f)), Ui.STROKE_HI);
        card.setBackground(bg);
        card.setElevation(Ui.dp(activity, 18));
        windowRoot.addView(card, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        View handle = new View(activity);
        handle.setBackground(Ui.rounded(activity, 0xFF2A3D57, 999));
        LinearLayout.LayoutParams handleLp = new LinearLayout.LayoutParams(Ui.dp(activity, 38), Ui.dp(activity, 4));
        handleLp.gravity = Gravity.CENTER_HORIZONTAL;
        handleLp.topMargin = Ui.dp(activity, 10);
        card.addView(handle, handleLp);

        LinearLayout header = Ui.row(activity);
        header.setPadding(Ui.dp(activity, 20), Ui.dp(activity, 12), Ui.dp(activity, 14), Ui.dp(activity, 4));

        LinearLayout titles = Ui.column(activity);
        titleView = Ui.title(activity, title == null ? "" : title, 19f, Ui.TEXT);
        titles.addView(titleView);
        subtitleView = Ui.text(activity, subtitle == null ? "" : subtitle, 12f, Ui.MUTED);
        subtitleView.setPadding(0, Ui.dp(activity, 3), 0, 0);
        titles.addView(subtitleView);
        header.addView(titles, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView close = Ui.text(activity, "✕", 16f, Ui.MUTED);
        close.setGravity(Gravity.CENTER);
        close.setPadding(Ui.dp(activity, 10), Ui.dp(activity, 6), Ui.dp(activity, 10), Ui.dp(activity, 6));
        close.setBackground(Ui.ripple(Ui.pill(activity, 0x0FFFFFFF, Ui.STROKE)));
        close.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                dismiss();
            }
        });
        header.addView(close);
        card.addView(header);

        if (subtitle == null || subtitle.isEmpty()) {
            subtitleView.setVisibility(View.GONE);
        }

        MaxHeightScrollView scroll = new MaxHeightScrollView(activity);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setClipToPadding(false);
        int height = activity.getResources().getDisplayMetrics().heightPixels;
        scroll.setMaxHeight((int) (height * 0.56f));
        body = Ui.column(activity);
        body.setPadding(Ui.dp(activity, 20), Ui.dp(activity, 6), Ui.dp(activity, 20), Ui.dp(activity, 8));
        scroll.addView(body, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        card.addView(scroll);

        actionRow = Ui.row(activity);
        actionRow.setGravity(Gravity.END);
        actionRow.setPadding(Ui.dp(activity, 20), Ui.dp(activity, 10), Ui.dp(activity, 20), Ui.dp(activity, 18));
        card.addView(actionRow);

        dialog.setContentView(windowRoot);
        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            int screenWidth = activity.getResources().getDisplayMetrics().widthPixels;
            int sheetWidth = Math.min(screenWidth, Ui.dp(activity, 620));
            window.setLayout(sheetWidth, ViewGroup.LayoutParams.WRAP_CONTENT);
            window.setGravity(Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            window.setDimAmount(0.64f);
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        }

        dialog.setOnShowListener(new android.content.DialogInterface.OnShowListener() {
            @Override public void onShow(android.content.DialogInterface d) {
                windowRoot.setTranslationY(Ui.dp(activity, 70));
                windowRoot.setAlpha(0f);
                windowRoot.animate().translationY(0f).alpha(1f)
                        .setDuration(240).setInterpolator(new DecelerateInterpolator(1.6f)).start();
            }
        });
        dialog.setOnDismissListener(new android.content.DialogInterface.OnDismissListener() {
            @Override public void onDismiss(android.content.DialogInterface d) {
                if (onDismiss != null) onDismiss.onClick(Sheet.this);
            }
        });
    }

    public Sheet subtitle(String text) {
        subtitleView.setText(text);
        subtitleView.setVisibility(text == null || text.isEmpty() ? View.GONE : View.VISIBLE);
        return this;
    }

    public Sheet title(String text) {
        titleView.setText(text);
        return this;
    }

    public LinearLayout body() {
        return body;
    }

    public Sheet addView(View view) {
        body.addView(view);
        return this;
    }

    public Sheet addAction(String label, boolean primary, final Action action) {
        TextView button = Ui.button(activity, label, primary ? 0 : 1);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        if (actionRow.getChildCount() > 0) lp.leftMargin = Ui.dp(activity, 8);
        button.setLayoutParams(lp);
        button.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (action != null) action.onClick(Sheet.this);
            }
        });
        actionRow.addView(button);
        return this;
    }

    public Sheet hideActions() {
        actionRow.setVisibility(View.GONE);
        return this;
    }

    public Sheet onDismiss(Action action) {
        this.onDismiss = action;
        return this;
    }

    public boolean isShowing() {
        return dialog.isShowing();
    }

    public void show() {
        if (!activity.isFinishing() && !dialog.isShowing()) dialog.show();
    }

    public void dismiss() {
        if (closing) return;
        closing = true;
        if (!dialog.isShowing()) return;
        windowRoot.animate().translationY(windowRoot.getHeight() * 0.6f).alpha(0f)
                .setDuration(160).setInterpolator(new DecelerateInterpolator())
                .withEndAction(new Runnable() {
                    @Override public void run() {
                        dialog.dismiss();
                    }
                }).start();
    }

    public Bundle state() {
        return null;
    }

    private static final class MaxHeightScrollView extends ScrollView {
        private int maxHeight;

        MaxHeightScrollView(Context context) {
            super(context);
        }

        void setMaxHeight(int maxHeight) {
            this.maxHeight = maxHeight;
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int capped = MeasureSpec.makeMeasureSpec(maxHeight, MeasureSpec.AT_MOST);
            super.onMeasure(widthMeasureSpec, capped);
        }
    }
}
