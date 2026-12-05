package com.kilocode.planprobe.ui;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Central place for the dark visual language used by every screen. */
public final class Ui {
    public static final int BG_TOP = 0xFF05080F;
    public static final int BG_BOTTOM = 0xFF08111E;
    public static final int CARD = 0xFF0C1725;
    public static final int CARD_HI = 0xFF112034;
    public static final int STROKE = 0xFF1B2C42;
    public static final int STROKE_HI = 0xFF27425F;
    public static final int TEXT = 0xFFE9F2FF;
    public static final int TEXT_SOFT = 0xFFB4C4D8;
    public static final int MUTED = 0xFF7C90AC;
    public static final int DIM = 0xFF4C5F78;
    public static final int ACCENT = 0xFF39D2F5;
    public static final int ACCENT_DEEP = 0xFF147A93;
    public static final int GREEN = 0xFF3DE0A0;
    public static final int GREEN_DEEP = 0xFF0C5A42;
    public static final int AMBER = 0xFFF5B84A;
    public static final int RED = 0xFFFF6B6B;
    public static final int PURPLE = 0xFF9B8CFF;

    private static Typeface regular;
    private static Typeface medium;
    private static Typeface bold;
    private static Typeface light;

    private Ui() {
    }

    public static int dp(Context context, float value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }

    public static float sp(Context context, float value) {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, value,
                context.getResources().getDisplayMetrics());
    }

    public static int alpha(int color, int alpha) {
        return (color & 0x00FFFFFF) | ((alpha & 0xFF) << 24);
    }

    public static Typeface regular(Context context) {
        if (regular == null) regular = Typeface.create("sans-serif", Typeface.NORMAL);
        return regular;
    }

    public static Typeface medium(Context context) {
        if (medium == null) medium = Typeface.create("sans-serif-medium", Typeface.NORMAL);
        return medium;
    }

    public static Typeface bold(Context context) {
        if (bold == null) bold = Typeface.create("sans-serif", Typeface.BOLD);
        return bold;
    }

    public static Typeface light(Context context) {
        if (light == null) light = Typeface.create("sans-serif-light", Typeface.NORMAL);
        return light;
    }

    public static Drawable screenBackground(Context context) {
        return new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{BG_TOP, 0xFF060C16, BG_BOTTOM});
    }

    public static GradientDrawable card(Context context, float radiusDp) {
        GradientDrawable drawable = new GradientDrawable(
                GradientDrawable.Orientation.TL_BR, new int[]{0xFF0E1A2B, 0xFF0A1421});
        drawable.setCornerRadius(dp(context, radiusDp));
        drawable.setStroke(Math.max(1, dp(context, 0.7f)), STROKE);
        return drawable;
    }

    public static GradientDrawable solidCard(Context context, int color, float radiusDp, int strokeColor) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(dp(context, radiusDp));
        if (strokeColor != 0) drawable.setStroke(Math.max(1, dp(context, 0.7f)), strokeColor);
        return drawable;
    }

    public static GradientDrawable rounded(Context context, int color, float radiusDp) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(dp(context, radiusDp));
        return drawable;
    }

    public static GradientDrawable pill(Context context, int color, int strokeColor) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(dp(context, 999));
        if (strokeColor != 0) drawable.setStroke(Math.max(1, dp(context, 0.8f)), strokeColor);
        return drawable;
    }

    public static Drawable ripple(Drawable content) {
        return new RippleDrawable(ColorStateList.valueOf(0x22FFFFFF), content, null);
    }

    public static Drawable dot(Context context, int color, float sizeDp) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setShape(GradientDrawable.OVAL);
        drawable.setColor(color);
        int size = dp(context, sizeDp);
        drawable.setSize(size, size);
        drawable.setStroke(Math.max(1, dp(context, 0.5f)), alpha(Color.WHITE, 0x22));
        return drawable;
    }

    public static TextView text(Context context, CharSequence value, float sizeSp, int color) {
        TextView view = new TextView(context);
        view.setText(value);
        view.setTextSize(sizeSp);
        view.setTextColor(color);
        view.setTypeface(regular(context));
        view.setIncludeFontPadding(false);
        return view;
    }

    public static TextView title(Context context, CharSequence value, float sizeSp, int color) {
        TextView view = text(context, value, sizeSp, color);
        view.setTypeface(medium(context));
        return view;
    }

    public static TextView label(Context context, CharSequence value) {
        TextView view = text(context, value, 10.5f, MUTED);
        view.setTypeface(medium(context));
        view.setLetterSpacing(0.18f);
        view.setAllCaps(true);
        return view;
    }

    public static TextView chip(Context context, String value, boolean selected, int accent) {
        TextView view = text(context, value, 12f, selected ? 0xFF061019 : TEXT_SOFT);
        view.setTypeface(medium(context));
        view.setGravity(Gravity.CENTER);
        view.setPadding(dp(context, 14), dp(context, 7), dp(context, 14), dp(context, 8));
        GradientDrawable bg = pill(context, selected ? accent : 0xFF0E1928, selected ? accent : STROKE);
        view.setBackground(ripple(bg));
        view.setClickable(true);
        view.setFocusable(true);
        return view;
    }

    public static TextView button(Context context, String value, int style) {
        TextView view = text(context, value, 13f, style == 0 ? 0xFF04121A : TEXT);
        view.setTypeface(medium(context));
        view.setGravity(Gravity.CENTER);
        view.setPadding(dp(context, 16), dp(context, 10), dp(context, 16), dp(context, 11));
        GradientDrawable bg = style == 0
                ? pill(context, ACCENT, 0)
                : pill(context, 0x14FFFFFF, STROKE_HI);
        view.setBackground(ripple(bg));
        view.setClickable(true);
        view.setFocusable(true);
        return view;
    }

    public static View spacer(Context context, float dpHeight) {
        View view = new View(context);
        view.setLayoutParams(new LinearLayout.LayoutParams(1, dp(context, dpHeight)));
        return view;
    }

    public static View flexSpacer(Context context) {
        View view = new View(context);
        view.setLayoutParams(new LinearLayout.LayoutParams(0, 1, 1f));
        return view;
    }

    public static LinearLayout row(Context context) {
        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        return row;
    }

    public static LinearLayout column(Context context) {
        LinearLayout column = new LinearLayout(context);
        column.setOrientation(LinearLayout.VERTICAL);
        return column;
    }

    public static View divider(Context context, int color, float insetDp) {
        View view = new View(context);
        view.setBackgroundColor(color);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(context, 0.7f)));
        lp.leftMargin = dp(context, insetDp);
        lp.rightMargin = dp(context, insetDp);
        view.setLayoutParams(lp);
        return view;
    }

    public static void singleLine(TextView view) {
        view.setSingleLine(true);
        view.setEllipsize(TextUtils.TruncateAt.END);
    }
}
