package com.kilocode.planprobe;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.Base64;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.OvershootInterpolator;
import android.widget.BaseAdapter;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import com.kilocode.planprobe.ui.ProbeLogoView;
import com.kilocode.planprobe.ui.Sheet;
import com.kilocode.planprobe.ui.Ui;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class ScannerActivity extends Activity {
    private static final String BILLING_PERMISSION = "com.android.vending.BILLING";
    private static final String BRIDGE_TAG = "PlanProbeBridge";
    private static final String CACHE_PREFS = "scan-cache";
    private static final int QUERY_LIMIT = 100;
    private static WeakReference<ScannerActivity> activeActivity = new WeakReference<>(null);

    private enum FilterMode { BILLING, ALL, SAVED }

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final List<AppRecord> allRecords = new ArrayList<>();
    private final List<AppRecord> visibleRecords = new ArrayList<>();
    private final Map<String, Integer> savedCounts = new HashMap<>();

    private LogStore logs;
    private ProbeLogoView logo;
    private TextView savedButton;
    private TextView refreshButton;
    private TextView rootValue;
    private TextView fridaValue;
    private TextView deviceValue;
    private TextView appsValue;
    private TextView fridaDetail;
    private TextView statusLine;
    private View rootDot;
    private View fridaDot;
    private View diagnosticsCard;
    private ProgressLineView appsProgress;
    private EditText searchInput;
    private TextView chipBilling;
    private TextView chipAll;
    private TextView chipSaved;
    private ListView listView;
    private AppAdapter adapter;
    private Sheet activeSheet;

    private volatile boolean scanning;
    private boolean resumed;
    private FilterMode filterMode = FilterMode.BILLING;
    private DeviceDiagnostics.Report diagnostics;
    private int totalApps;
    private int billingApps;
    private String lastDisplayedRequestId = "";

    private final Runnable statusTick = new Runnable() {
        @Override public void run() {
            if (!resumed) return;
            worker.execute(new Runnable() {
                @Override public void run() {
                    final DeviceDiagnostics.Report quick = DeviceDiagnostics.quickFridaReport();
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (isFinishing() || isDestroyed() || diagnostics == null) return;
                            diagnostics.frida = quick.frida;
                            diagnostics.fridaPort = quick.fridaPort;
                            diagnostics.fridaDetail = quick.fridaDetail;
                            diagnostics.fridaPath = quick.fridaPath;
                            applyDiagnostics();
                        }
                    });
                }
            });
            ui.postDelayed(this, 5000);
        }
    };

    private static final class AppRecord {
        ApplicationInfo appInfo;
        String label = "";
        String packageName = "";
        String version = "";
        long versionCode;
        boolean hasBilling;
        boolean launchable;
        boolean animated;
        boolean iconRequested;
        Drawable icon;
        BillingScanner.Result scan;

        Drawable loadIcon(PackageManager pm) {
            if (icon == null && appInfo != null) {
                try {
                    icon = appInfo.loadIcon(pm);
                } catch (RuntimeException ignored) {
                }
            }
            return icon;
        }
    }

    private static final class RowHolder {
        LinearLayout root;
        ImageView icon;
        TextView label;
        TextView sub;
        TextView meta;
        TextView badge;
        TextView chevron;
    }

    private final class AppAdapter extends BaseAdapter {
        @Override public int getCount() { return visibleRecords.size(); }
        @Override public AppRecord getItem(int position) { return visibleRecords.get(position); }
        @Override public long getItemId(int position) { return position; }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            RowHolder holder;
            if (convertView instanceof LinearLayout && convertView.getTag() instanceof RowHolder) {
                holder = (RowHolder) convertView.getTag();
            } else {
                holder = createRow();
                convertView = holder.root;
                convertView.setTag(holder);
            }
            bindRow(holder, getItem(position));
            return convertView;
        }

        private RowHolder createRow() {
            RowHolder h = new RowHolder();
            h.root = Ui.row(ScannerActivity.this);
            h.root.setPadding(Ui.dp(ScannerActivity.this, 12), Ui.dp(ScannerActivity.this, 11),
                    Ui.dp(ScannerActivity.this, 12), Ui.dp(ScannerActivity.this, 11));
            h.root.setBackground(Ui.ripple(Ui.card(ScannerActivity.this, 17)));
            h.root.setElevation(Ui.dp(ScannerActivity.this, 1));

            FrameLayout iconFrame = new FrameLayout(ScannerActivity.this);
            iconFrame.setBackground(Ui.solidCard(ScannerActivity.this, 0xFF0A1523, 13, Ui.STROKE));
            h.icon = new ImageView(ScannerActivity.this);
            h.icon.setScaleType(ImageView.ScaleType.CENTER_CROP);
            h.icon.setClipToOutline(true);
            h.icon.setOutlineProvider(new ViewOutlineProvider() {
                @Override public void getOutline(View view, Outline outline) {
                    outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(),
                            Ui.dp(ScannerActivity.this, 11));
                }
            });
            int pad = Ui.dp(ScannerActivity.this, 4);
            iconFrame.addView(h.icon, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            iconFrame.setPadding(pad, pad, pad, pad);
            LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(
                    Ui.dp(ScannerActivity.this, 46), Ui.dp(ScannerActivity.this, 46));
            iconLp.rightMargin = Ui.dp(ScannerActivity.this, 12);
            h.root.addView(iconFrame, iconLp);

            LinearLayout texts = Ui.column(ScannerActivity.this);
            h.label = Ui.title(ScannerActivity.this, "", 15f, Ui.TEXT);
            Ui.singleLine(h.label);
            texts.addView(h.label);
            h.sub = Ui.text(ScannerActivity.this, "", 11.5f, Ui.MUTED);
            Ui.singleLine(h.sub);
            h.sub.setPadding(0, Ui.dp(ScannerActivity.this, 3), 0, 0);
            texts.addView(h.sub);
            h.badge = Ui.text(ScannerActivity.this, "", 10f, Ui.GREEN);
            h.badge.setTypeface(Ui.medium(ScannerActivity.this));
            h.badge.setPadding(0, Ui.dp(ScannerActivity.this, 4), 0, 0);
            texts.addView(h.badge);
            h.root.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            LinearLayout right = Ui.column(ScannerActivity.this);
            right.setGravity(Gravity.END);
            h.meta = Ui.text(ScannerActivity.this, "", 11f, Ui.DIM);
            right.addView(h.meta);
            h.chevron = Ui.text(ScannerActivity.this, "›", 20f, Ui.DIM);
            h.chevron.setGravity(Gravity.CENTER);
            right.addView(h.chevron);
            h.root.addView(right);

            return h;
        }

        private void bindRow(RowHolder h, AppRecord item) {
            h.label.setText(item.label);
            h.sub.setText(item.packageName);
            h.meta.setText(item.version);
            Drawable icon = item.icon;
            if (icon != null) {
                h.icon.setImageDrawable(icon);
            } else {
                h.icon.setImageDrawable(null);
                if (!item.iconRequested) {
                    item.iconRequested = true;
                    final AppRecord target = item;
                    worker.execute(new Runnable() {
                        @Override public void run() {
                            target.loadIcon(getPackageManager());
                            ui.post(new Runnable() {
                                @Override public void run() {
                                    if (adapter != null) adapter.notifyDataSetChanged();
                                }
                            });
                        }
                    });
                }
            }

            Integer count = savedCounts.get(item.packageName);
            boolean billing = item.hasBilling;
            StringBuilder badge = new StringBuilder();
            if (billing) badge.append("BILLING");
            if (count != null && count > 0) {
                if (badge.length() > 0) badge.append("  ·  ");
                badge.append(count).append(" PLANO(S) SALVO(S)");
                h.badge.setTextColor(Ui.GREEN);
            } else if (billing) {
                h.badge.setTextColor(Ui.ACCENT);
            } else {
                h.badge.setTextColor(Ui.DIM);
            }
            h.badge.setText(badge.toString());

            h.root.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    selectApp(item);
                }
            });
            h.root.setOnLongClickListener(new View.OnLongClickListener() {
                @Override public boolean onLongClick(View v) {
                    copyToClipboard("Plan Probe package", item.packageName);
                    logs.info("copiado pacote " + item.packageName);
                    return true;
                }
            });

            if (!item.animated) {
                item.animated = true;
                h.root.setAlpha(0f);
                h.root.setTranslationY(Ui.dp(ScannerActivity.this, 14));
                h.root.animate().alpha(1f).translationY(0f)
                        .setDuration(260).setStartDelay(0)
                        .setInterpolator(new DecelerateInterpolator(1.4f)).start();
            } else {
                h.root.setAlpha(1f);
                h.root.setTranslationY(0f);
            }
        }
    }

    private static final class ProgressLineView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private float ratio;
        private float target;
        private ValueAnimator animator;

        ProgressLineView(Context context) {
            super(context);
        }

        void setRatio(float value, boolean animate) {
            target = Math.max(0f, Math.min(1f, value));
            if (animator != null) animator.cancel();
            if (!animate) {
                ratio = target;
                invalidate();
                return;
            }
            animator = ValueAnimator.ofFloat(ratio, target);
            animator.setDuration(620);
            animator.setInterpolator(new DecelerateInterpolator(1.6f));
            animator.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
                @Override public void onAnimationUpdate(ValueAnimator animation) {
                    ratio = (float) animation.getAnimatedValue();
                    invalidate();
                }
            });
            animator.start();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float h = getHeight();
            float w = getWidth();
            float radius = h / 2f;
            rect.set(0, 0, w, h);
            paint.setColor(0xFF142335);
            canvas.drawRoundRect(rect, radius, radius, paint);
            if (ratio <= 0f) return;
            rect.set(0, 0, Math.max(h, w * ratio), h);
            paint.setColor(Ui.ACCENT);
            canvas.drawRoundRect(rect, radius, radius, paint);
            paint.setColor(Ui.alpha(Ui.ACCENT, 0x66));
            canvas.drawCircle(rect.right, h / 2f, h * 1.4f, paint);
        }
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        logs = LogStore.get(this);
        logs.info("app iniciado; android=" + Build.VERSION.RELEASE + " sdk=" + Build.VERSION.SDK_INT
                + " device=" + Build.MANUFACTURER + " " + Build.MODEL);
        configureWindow();
        buildUi();
        refreshSavedCounts();
        scanInstalledApps();
        runDiagnostics();
    }

    private void configureWindow() {
        getWindow().setStatusBarColor(Ui.BG_TOP);
        getWindow().setNavigationBarColor(Ui.BG_TOP);
        if (Build.VERSION.SDK_INT >= 29) {
            getWindow().setStatusBarContrastEnforced(false);
            getWindow().setNavigationBarContrastEnforced(false);
        }
    }

    private void buildUi() {
        FrameLayout shell = new FrameLayout(this);
        shell.setBackground(Ui.screenBackground(this));

        LinearLayout root = Ui.column(this);
        root.setClipChildren(false);

        LinearLayout header = Ui.column(this);
        header.setPadding(Ui.dp(this, 18), Ui.dp(this, 16), Ui.dp(this, 18), Ui.dp(this, 8));

        LinearLayout brandRow = Ui.row(this);
        logo = new ProbeLogoView(this);
        LinearLayout.LayoutParams logoLp = new LinearLayout.LayoutParams(Ui.dp(this, 46), Ui.dp(this, 46));
        logoLp.rightMargin = Ui.dp(this, 12);
        brandRow.addView(logo, logoLp);

        LinearLayout brandText = Ui.column(this);
        TextView plan = Ui.text(this, "PLAN", 20f, Ui.TEXT);
        plan.setTypeface(Ui.light(this));
        plan.setLetterSpacing(0.30f);
        brandText.addView(plan);
        TextView probe = Ui.text(this, "PROBE", 20f, Ui.ACCENT);
        probe.setTypeface(Ui.medium(this));
        probe.setLetterSpacing(0.30f);
        brandText.addView(probe);
        brandRow.addView(brandText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        savedButton = Ui.button(this, "Salvos", 1);
        savedButton.setTextSize(11.5f);
        savedButton.setPadding(Ui.dp(this, 12), Ui.dp(this, 8), Ui.dp(this, 12), Ui.dp(this, 9));
        savedButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                showSavedSheet();
            }
        });
        LinearLayout.LayoutParams savedLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        savedLp.rightMargin = Ui.dp(this, 8);
        brandRow.addView(savedButton, savedLp);

        refreshButton = Ui.button(this, "Atualizar", 0);
        refreshButton.setTextSize(11.5f);
        refreshButton.setPadding(Ui.dp(this, 12), Ui.dp(this, 8), Ui.dp(this, 12), Ui.dp(this, 9));
        refreshButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                refreshButton.animate().rotationBy(360f).setDuration(620)
                        .setInterpolator(new DecelerateInterpolator()).start();
                scanInstalledApps();
            }
        });
        brandRow.addView(refreshButton);
        header.addView(brandRow);

        TextView section = Ui.label(this, "Diagnóstico do sistema");
        LinearLayout.LayoutParams sectionLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sectionLp.topMargin = Ui.dp(this, 20);
        sectionLp.bottomMargin = Ui.dp(this, 8);
        header.addView(section, sectionLp);

        diagnosticsCard = buildDiagnosticsCard();
        header.addView(diagnosticsCard, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        searchInput = new EditText(this);
        searchInput.setSingleLine(true);
        searchInput.setTextSize(14f);
        searchInput.setTextColor(Ui.TEXT);
        searchInput.setHintTextColor(Ui.DIM);
        searchInput.setHint("Filtrar app ou pacote…");
        searchInput.setBackground(Ui.solidCard(this, 0xFF0B1624, 14, Ui.STROKE));
        searchInput.setPadding(Ui.dp(this, 14), Ui.dp(this, 11), Ui.dp(this, 14), Ui.dp(this, 11));
        searchInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { applyFilter(); }
            @Override public void afterTextChanged(Editable s) { }
        });
        LinearLayout.LayoutParams searchLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        searchLp.topMargin = Ui.dp(this, 16);
        header.addView(searchInput, searchLp);

        LinearLayout chips = Ui.row(this);
        chips.setPadding(0, Ui.dp(this, 10), 0, 0);
        chipBilling = Ui.chip(this, "Billing", true, Ui.ACCENT);
        chipAll = Ui.chip(this, "Todos", false, Ui.ACCENT);
        chipSaved = Ui.chip(this, "Salvos", false, Ui.GREEN);
        LinearLayout.LayoutParams chipLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        chipLp.rightMargin = Ui.dp(this, 8);
        chips.addView(chipBilling, chipLp);
        chips.addView(chipAll, chipLp);
        chips.addView(chipSaved, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        chipBilling.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { setFilter(FilterMode.BILLING); }
        });
        chipAll.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { setFilter(FilterMode.ALL); }
        });
        chipSaved.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { setFilter(FilterMode.SAVED); }
        });
        header.addView(chips);

        statusLine = Ui.text(this, "Preparando varredura…", 11f, Ui.DIM);
        statusLine.setPadding(Ui.dp(this, 2), Ui.dp(this, 10), 0, Ui.dp(this, 2));
        header.addView(statusLine);

        root.addView(header);

        listView = new ListView(this);
        listView.setBackgroundColor(Color.TRANSPARENT);
        listView.setDivider(null);
        listView.setDividerHeight(Ui.dp(this, 7));
        listView.setPadding(Ui.dp(this, 14), 0, Ui.dp(this, 14), Ui.dp(this, 20));
        listView.setClipToPadding(false);
        listView.setSelector(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
        listView.setVerticalScrollBarEnabled(false);
        listView.setFastScrollEnabled(false);
        adapter = new AppAdapter();
        listView.setAdapter(adapter);
        root.addView(listView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        int screenWidth = getResources().getDisplayMetrics().widthPixels;
        int panelWidth = Math.min(screenWidth, Ui.dp(this, 620));
        FrameLayout.LayoutParams panelLp = new FrameLayout.LayoutParams(
                panelWidth, ViewGroup.LayoutParams.MATCH_PARENT);
        panelLp.gravity = Gravity.CENTER_HORIZONTAL;
        shell.addView(root, panelLp);
        setContentView(shell);
    }

    private View buildDiagnosticsCard() {
        LinearLayout card = Ui.column(this);
        card.setPadding(Ui.dp(this, 15), Ui.dp(this, 14), Ui.dp(this, 15), Ui.dp(this, 14));
        card.setBackground(Ui.ripple(Ui.card(this, 20)));
        card.setElevation(Ui.dp(this, 4));
        card.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                showDiagnosticsSheet();
            }
        });

        LinearLayout titleRow = Ui.row(this);
        TextView title = Ui.title(this, "Root & Frida", 16f, Ui.TEXT);
        titleRow.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView state = Ui.label(this, "ao vivo");
        state.setTextColor(Ui.ACCENT);
        titleRow.addView(state);
        TextView chevron = Ui.text(this, "  ›", 17f, Ui.DIM);
        titleRow.addView(chevron);
        card.addView(titleRow);

        LinearLayout rootRow = statusRow("Root", Ui.MUTED);
        rootDot = rootRow.getChildAt(0);
        rootValue = (TextView) rootRow.getChildAt(2);
        card.addView(rootRow);

        LinearLayout fridaRow = statusRow("Frida", Ui.MUTED);
        fridaDot = fridaRow.getChildAt(0);
        fridaValue = (TextView) fridaRow.getChildAt(2);
        card.addView(fridaRow);
        fridaDetail = Ui.text(this, "", 10.5f, Ui.DIM);
        fridaDetail.setPadding(Ui.dp(this, 18), 0, 0, Ui.dp(this, 4));
        card.addView(fridaDetail);

        LinearLayout deviceRow = statusRow("Dispositivo", Ui.MUTED);
        deviceValue = (TextView) deviceRow.getChildAt(2);
        card.addView(deviceRow);

        LinearLayout appsRow = Ui.row(this);
        appsRow.setPadding(0, Ui.dp(this, 9), 0, 0);
        TextView appsLabel = Ui.label(this, "Apps carregados");
        appsRow.addView(appsLabel, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        appsValue = Ui.text(this, "0", 12f, Ui.TEXT_SOFT);
        appsValue.setTypeface(Ui.medium(this));
        appsRow.addView(appsValue);
        card.addView(appsRow);

        appsProgress = new ProgressLineView(this);
        LinearLayout.LayoutParams progressLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 4));
        progressLp.topMargin = Ui.dp(this, 7);
        card.addView(appsProgress, progressLp);

        return card;
    }

    private LinearLayout statusRow(String label, int labelColor) {
        LinearLayout row = Ui.row(this);
        row.setPadding(0, Ui.dp(this, 6), 0, Ui.dp(this, 6));
        View dot = new View(this);
        dot.setBackground(Ui.dot(this, Ui.MUTED, 7));
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(Ui.dp(this, 7), Ui.dp(this, 7));
        dotLp.rightMargin = Ui.dp(this, 8);
        row.addView(dot, dotLp);
        TextView labelView = Ui.label(this, label);
        labelView.setTextColor(labelColor);
        labelView.setMinWidth(Ui.dp(this, 76));
        row.addView(labelView);
        TextView value = Ui.text(this, "…", 13f, Ui.TEXT);
        value.setTypeface(Ui.medium(this));
        value.setGravity(Gravity.END);
        row.addView(value, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        return row;
    }

    private void setFilter(FilterMode mode) {
        filterMode = mode;
        styleChips();
        applyFilter();
    }

    private void styleChips() {
        styleChip(chipBilling, filterMode == FilterMode.BILLING, Ui.ACCENT);
        styleChip(chipAll, filterMode == FilterMode.ALL, Ui.ACCENT);
        styleChip(chipSaved, filterMode == FilterMode.SAVED, Ui.GREEN);
    }

    private void styleChip(TextView chip, boolean selected, int accent) {
        chip.setTextColor(selected ? 0xFF061019 : Ui.TEXT_SOFT);
        chip.setBackground(Ui.ripple(Ui.pill(this, selected ? accent : 0xFF0E1928, selected ? accent : Ui.STROKE)));
    }

    private void refreshSavedCounts() {
        savedCounts.clear();
        SharedPreferences prefs = getSharedPreferences(LiveResultReceiver.PREFS, MODE_PRIVATE);
        for (Map.Entry<String, ?> entry : prefs.getAll().entrySet()) {
            String key = entry.getKey();
            if (!key.startsWith(LiveResultReceiver.DUMP_PREFIX) || !(entry.getValue() instanceof String)) continue;
            String pkg = key.substring(LiveResultReceiver.DUMP_PREFIX.length());
            try {
                JSONObject obj = new JSONObject((String) entry.getValue());
                JSONArray products = obj.optJSONArray("products");
                savedCounts.put(pkg, products == null ? 0 : products.length());
            } catch (JSONException ignored) {
            }
        }
        if (savedButton != null) {
            savedButton.setText(savedCounts.isEmpty() ? "Salvos" : "Salvos (" + savedCounts.size() + ")");
        }
        if (adapter != null) adapter.notifyDataSetChanged();
    }

    private void scanInstalledApps() {
        if (scanning) return;
        scanning = true;
        refreshButton.setEnabled(false);
        statusLine.setText("Lendo pacotes instalados…");
        logs.info("varredura de pacotes iniciada");
        worker.execute(new Runnable() {
            @Override public void run() {
                final List<AppRecord> found = findInstalledApps();
                final int billing = countBilling(found);
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (isFinishing() || isDestroyed()) return;
                        allRecords.clear();
                        allRecords.addAll(found);
                        totalApps = found.size();
                        billingApps = billing;
                        scanning = false;
                        refreshButton.setEnabled(true);
                        applyFilter();
                        applyDiagnostics();
                        logs.info("varredura concluída: " + totalApps + " apps, " + billingApps + " com billing");
                    }
                });
            }
        });
    }

    private int countBilling(List<AppRecord> records) {
        int count = 0;
        for (AppRecord record : records) if (record.hasBilling) count++;
        return count;
    }

    private AppRecord findRecord(String packageName) {
        if (packageName == null) return null;
        for (AppRecord record : allRecords) {
            if (packageName.equals(record.packageName)) return record;
        }
        return null;
    }

    private List<AppRecord> findInstalledApps() {
        List<AppRecord> found = new ArrayList<>();
        PackageManager pm = getPackageManager();
        try {
            for (PackageInfo info : pm.getInstalledPackages(PackageManager.GET_PERMISSIONS)) {
                if (info.applicationInfo == null) continue;
                boolean hasBilling = hasBillingPermission(info.requestedPermissions);
                boolean launchable = pm.getLaunchIntentForPackage(info.packageName) != null;
                if (!hasBilling && !launchable) continue;
                AppRecord record = new AppRecord();
                record.appInfo = info.applicationInfo;
                record.packageName = info.packageName;
                record.label = String.valueOf(info.applicationInfo.loadLabel(pm));
                record.version = info.versionName == null ? "" : info.versionName;
                record.versionCode = Build.VERSION.SDK_INT >= 28
                        ? info.getLongVersionCode() : info.versionCode;
                record.hasBilling = hasBilling;
                record.launchable = launchable;
                found.add(record);
            }
        } catch (RuntimeException e) {
            AppRecord error = new AppRecord();
            error.label = "Erro ao enumerar pacotes";
            error.packageName = String.valueOf(e.getMessage());
            found.add(error);
            logs.error("falha ao enumerar pacotes: " + e);
        }
        Collections.sort(found, new Comparator<AppRecord>() {
            @Override public int compare(AppRecord a, AppRecord b) {
                return a.label.compareToIgnoreCase(b.label);
            }
        });
        return found;
    }

    private boolean hasBillingPermission(String[] permissions) {
        if (permissions == null) return false;
        for (String permission : permissions) if (BILLING_PERMISSION.equals(permission)) return true;
        return false;
    }

    private void applyFilter() {
        String query = searchInput == null ? "" : searchInput.getText().toString().trim().toLowerCase(Locale.ROOT);
        visibleRecords.clear();
        for (AppRecord record : allRecords) {
            if (filterMode == FilterMode.BILLING && !record.hasBilling) continue;
            if (filterMode == FilterMode.ALL && !(record.launchable || record.hasBilling)) continue;
            if (filterMode == FilterMode.SAVED && !savedCounts.containsKey(record.packageName)) continue;
            if (!query.isEmpty()
                    && !record.label.toLowerCase(Locale.ROOT).contains(query)
                    && !record.packageName.toLowerCase(Locale.ROOT).contains(query)) continue;
            visibleRecords.add(record);
        }
        adapter.notifyDataSetChanged();
        if (statusLine != null) {
            statusLine.setText(visibleRecords.size() + " apps exibidos · " + billingApps + " com billing · "
                    + savedCounts.size() + " com dump salvo");
        }
    }

    private void selectApp(final AppRecord record) {
        if (record.appInfo == null) return;
        if (record.scan != null) {
            showAppSheet(record);
            return;
        }
        statusLine.setText("Analisando APK de " + record.label + "…");
        worker.execute(new Runnable() {
            @Override public void run() {
                BillingScanner.Result result = loadCachedScan(record);
                boolean cached = result != null;
                if (result == null) {
                    result = BillingScanner.scan(record.appInfo);
                    BillingScanner.addKnownHints(record.packageName, result);
                    saveCachedScan(record, result);
                }
                record.scan = result;
                final BillingScanner.Result scanResult = result;
                final boolean fromCache = cached;
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (isFinishing() || isDestroyed()) return;
                        statusLine.setText(visibleRecords.size() + " apps exibidos · " + billingApps
                                + " com billing · " + savedCounts.size() + " com dump salvo");
                        logs.info("scan " + record.packageName + ": "
                                + scanResult.topHints(3) + (fromCache ? " (cache)" : ""));
                        showAppSheet(record);
                    }
                });
            }
        });
    }

    private BillingScanner.Result loadCachedScan(AppRecord record) {
        String raw = getSharedPreferences(CACHE_PREFS, MODE_PRIVATE)
                .getString(record.packageName + "@" + record.versionCode, null);
        return raw == null ? null : BillingScanner.Result.fromJson(raw);
    }

    private void saveCachedScan(AppRecord record, BillingScanner.Result result) {
        getSharedPreferences(CACHE_PREFS, MODE_PRIVATE).edit()
                .putString(record.packageName + "@" + record.versionCode, result.toJson())
                .apply();
    }

    private void showAppSheet(final AppRecord record) {
        dismissSheet();
        final BillingScanner.Result scan = record.scan;
        String signal = scan == null ? "sem leitura"
                : scan.billingClientReference ? "BillingClient"
                : scan.legacyBillingReference ? "Billing legado" : "sem referência DEX";
        int hints = scan == null ? 0 : scan.topHints(BillingScanner.MAX_HINTS).size();

        Sheet sheet = new Sheet(this, record.label, record.packageName
                + (record.version.isEmpty() ? "" : "  ·  v" + record.version));
        activeSheet = sheet;

        LinearLayout metaRow = Ui.row(this);
        TextView signalChip = Ui.chip(this, signal, false, Ui.ACCENT);
        signalChip.setTextSize(10.5f);
        metaRow.addView(signalChip);
        TextView countChip = Ui.chip(this, hints + " ids", false, Ui.GREEN);
        countChip.setTextSize(10.5f);
        LinearLayout.LayoutParams countLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        countLp.leftMargin = Ui.dp(this, 7);
        metaRow.addView(countChip, countLp);
        sheet.addView(metaRow);

        TextView idsLabel = Ui.label(this, "Ids estáticos (editável)");
        LinearLayout.LayoutParams labelLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        labelLp.topMargin = Ui.dp(this, 18);
        labelLp.bottomMargin = Ui.dp(this, 7);
        sheet.body().addView(idsLabel, labelLp);

        final EditText idsInput = new EditText(this);
        idsInput.setTextSize(12.5f);
        idsInput.setTextColor(Ui.TEXT_SOFT);
        idsInput.setHintTextColor(Ui.DIM);
        idsInput.setHint("Opcional quando a captura passiva está ativa");
        idsInput.setBackground(Ui.solidCard(this, 0xFF08121E, 12, Ui.STROKE));
        idsInput.setPadding(Ui.dp(this, 12), Ui.dp(this, 10), Ui.dp(this, 12), Ui.dp(this, 10));
        idsInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        idsInput.setMinLines(3);
        idsInput.setMaxLines(8);
        idsInput.setText(scan == null ? "" : joinLines(scan.topHints(BillingScanner.MAX_HINTS)));
        sheet.addView(idsInput);

        final CheckBox inappCheck = checkboxRow(sheet, "Incluir compras únicas (inapp)", true);
        final CheckBox passiveCheck = checkboxRow(sheet, "Captura passiva em runtime", true);

        if (scan != null && scan.incomplete) {
            sheet.addView(warningBanner(scan.error == null ? "Leitura parcial do APK" : scan.error, Ui.AMBER));
        }
        if (record.hasBilling) {
            TextView note = Ui.text(this, "O app declara a permissão com.android.vending.BILLING.", 10.5f, Ui.DIM);
            note.setPadding(0, Ui.dp(this, 8), 0, 0);
            sheet.addView(note);
        }

        final String savedJson = getSharedPreferences(LiveResultReceiver.PREFS, MODE_PRIVATE)
                .getString(LiveResultReceiver.DUMP_PREFIX + record.packageName, null);
        if (savedJson != null) {
            TextView link = link("Ver último dump salvo");
            link.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    dismissSheet();
                    showResultSheet(savedJson);
                }
            });
            LinearLayout.LayoutParams linkLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            linkLp.topMargin = Ui.dp(this, 12);
            sheet.body().addView(link, linkLp);
        }

        sheet.addAction("Consultar ao vivo", true, new Sheet.Action() {
            @Override public void onClick(Sheet s) {
                List<String> ids = parseProductIds(idsInput.getText().toString());
                dismissSheet();
                startLiveQuery(record, ids, inappCheck.isChecked(), passiveCheck.isChecked());
            }
        });
        sheet.show();
    }

    private CheckBox checkboxRow(Sheet sheet, String text, boolean checked) {
        CheckBox box = new CheckBox(this);
        box.setText(text);
        box.setTextSize(13f);
        box.setTextColor(Ui.TEXT_SOFT);
        box.setChecked(checked);
        box.setButtonTintList(ColorStateList.valueOf(Ui.ACCENT));
        box.setPadding(0, Ui.dp(this, 9), 0, Ui.dp(this, 9));
        sheet.addView(box);
        return box;
    }

    private TextView warningBanner(String text, int color) {
        TextView view = Ui.text(this, text, 11f, color);
        view.setPadding(Ui.dp(this, 11), Ui.dp(this, 9), Ui.dp(this, 11), Ui.dp(this, 9));
        view.setBackground(Ui.solidCard(this, Ui.alpha(color, 0x16), 10, Ui.alpha(color, 0x55)));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = Ui.dp(this, 10);
        view.setLayoutParams(lp);
        return view;
    }

    private TextView link(String text) {
        TextView view = Ui.text(this, text, 12f, Ui.ACCENT);
        view.setTypeface(Ui.medium(this));
        view.setPadding(0, Ui.dp(this, 4), 0, Ui.dp(this, 4));
        return view;
    }

    private void startLiveQuery(AppRecord record, List<String> ids, boolean queryInapp, boolean passiveCapture) {
        if (ids.isEmpty() && !passiveCapture) {
            toast("Informe ao menos um ID ou ative a captura passiva.");
            return;
        }
        Intent target = getPackageManager().getLaunchIntentForPackage(record.packageName);
        if (target == null) {
            toast("Pacote sem Activity de launcher.");
            return;
        }
        final String requestId = UUID.randomUUID().toString();
        try {
            JSONObject request = new JSONObject();
            request.put("mode", "query");
            request.put("requestId", requestId);
            request.put("packageName", record.packageName);
            request.put("queryInapp", queryInapp);
            request.put("passiveCapture", passiveCapture);
            JSONArray products = new JSONArray();
            for (String id : ids) products.put(id);
            request.put("productIds", products);
            sendBridgeRequest(request, requestId, record.label, target, true);
            logs.info("consulta enviada para " + record.packageName + " ids=" + ids.size()
                    + " passive=" + passiveCapture + " inapp=" + queryInapp);
        } catch (JSONException e) {
            toast("Erro ao montar requisição: " + e.getMessage());
        }
    }

    private void startBillingLaunch(String packageName, String productId, String productType,
                                    String basePlanId, String offerId) {
        Intent target = getPackageManager().getLaunchIntentForPackage(packageName);
        if (target == null) {
            toast("Pacote sem Activity de launcher.");
            return;
        }
        final String requestId = UUID.randomUUID().toString();
        try {
            JSONObject request = new JSONObject();
            request.put("mode", "launch");
            request.put("requestId", requestId);
            request.put("packageName", packageName);
            request.put("targetProduct", productId);
            request.put("targetType", productType);
            request.put("targetBasePlan", basePlanId);
            request.put("targetOfferId", offerId);
            request.put("productIds", new JSONArray().put(productId));
            sendBridgeRequest(request, requestId, packageName, target, false);
            logs.info("checkout solicitado " + productId + " offer=" + offerId);
            toast("Abrindo checkout no Google Play…");
        } catch (JSONException e) {
            toast("Erro ao preparar checkout: " + e.getMessage());
        }
    }

    private void sendBridgeRequest(JSONObject request, String requestId, String label,
                                   Intent target, boolean trackPendingResult) {
        String encoded = Base64.encodeToString(request.toString().getBytes(StandardCharsets.UTF_8),
                Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
        if (trackPendingResult) {
            getSharedPreferences(LiveResultReceiver.PREFS, MODE_PRIVATE).edit()
                    .putString(LiveResultReceiver.KEY_PENDING_REQUEST_ID, requestId)
                    .remove(LiveResultReceiver.KEY_LAST_JSON)
                    .remove(LiveResultReceiver.KEY_LAST_REQUEST_ID)
                    .apply();
            lastDisplayedRequestId = "";
        }
        target.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        statusLine.setText("Requisição enviada para " + label + " via bridge…");
        Log.i(BRIDGE_TAG, "REQUEST:" + encoded);
        startActivity(target);
    }

    private List<String> parseProductIds(String raw) {
        Set<String> unique = new LinkedHashSet<>();
        for (String part : raw.split("[,\\s]+")) {
            String id = part.trim();
            if (id.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,99}")) unique.add(id);
            if (unique.size() >= QUERY_LIMIT) break;
        }
        return new ArrayList<>(unique);
    }

    private String joinLines(List<String> ids) {
        StringBuilder sb = new StringBuilder();
        for (String id : ids) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(id);
        }
        return sb.toString();
    }

    static void deliverLiveResult(final String json) {
        final ScannerActivity activity = activeActivity.get();
        if (activity == null || activity.isFinishing()) return;
        activity.runOnUiThread(new Runnable() {
            @Override public void run() {
                activity.refreshSavedCounts();
                activity.showResultSheet(json);
            }
        });
    }

    private void showSavedResultIfAny(boolean forceOpen) {
        refreshSavedCounts();
        SharedPreferences prefs = getSharedPreferences(LiveResultReceiver.PREFS, MODE_PRIVATE);
        String previous = prefs.getString(LiveResultReceiver.KEY_LAST_JSON, null);
        String pendingId = prefs.getString(LiveResultReceiver.KEY_PENDING_REQUEST_ID, "");
        String lastId = prefs.getString(LiveResultReceiver.KEY_LAST_REQUEST_ID, "");
        if (previous == null) return;
        if (forceOpen || ((pendingId.isEmpty() || pendingId.equals(lastId)) && !lastId.equals(lastDisplayedRequestId))) {
            showResultSheet(previous);
        }
    }

    private void showResultSheet(String json) {
        dismissSheet();
        final StringBuilder plain = new StringBuilder();
        int productCount = 0;
        int trialCount = 0;
        String packageName = "Resultado";
        int responseCode = -1;
        String error = null;
        JSONArray batchErrors = null;
        JSONArray products = null;
        JSONArray captured = null;
        JSONArray missing = null;

        try {
            JSONObject result = new JSONObject(json);
            if (!result.optString("requestId", "").isEmpty()) {
                lastDisplayedRequestId = result.optString("requestId");
            }
            packageName = result.optString("packageName", "desconhecido");
            responseCode = result.optInt("responseCode", -1);
            products = result.optJSONArray("products");
            batchErrors = result.optJSONArray("batchErrors");
            captured = result.optJSONArray("capturedIds");
            missing = result.optJSONArray("unreturnedIds");
            error = result.optString("error", null);
            productCount = products == null ? 0 : products.length();
            if (products != null) {
                for (int i = 0; i < products.length(); i++) {
                    JSONObject product = products.optJSONObject(i);
                    JSONArray offers = product == null ? null : product.optJSONArray("offers");
                    if (offers == null) continue;
                    for (int j = 0; j < offers.length(); j++) {
                        if (offers.optJSONObject(j) != null && offers.optJSONObject(j).optBoolean("trial")) trialCount++;
                    }
                }
            }
            logs.info("resultado " + packageName + ": " + productCount + " produto(s), "
                    + trialCount + " trial(s), code=" + responseCode);
        } catch (JSONException e) {
            error = "JSON inválido: " + e.getMessage();
        }

        Sheet sheet = new Sheet(this, "Planos", packageName + "  ·  code " + responseCode);
        activeSheet = sheet;

        LinearLayout hero = Ui.row(this);
        TextView number = Ui.text(this, String.valueOf(productCount), 34f, Ui.ACCENT);
        number.setTypeface(Ui.light(this));
        hero.addView(number);
        LinearLayout heroText = Ui.column(this);
        heroText.setPadding(Ui.dp(this, 9), 0, 0, 0);
        heroText.addView(Ui.text(this, "produto(s)", 12f, Ui.TEXT_SOFT));
        heroText.addView(Ui.text(this, trialCount + " trial(s) detectado(s)", 10.5f,
                trialCount > 0 ? Ui.GREEN : Ui.DIM));
        hero.addView(heroText);
        sheet.addView(hero);

        if (error != null && !error.isEmpty()) {
            sheet.addView(warningBanner(error, Ui.RED));
            plain.append("ERRO: ").append(error).append('\n');
        }
        if (batchErrors != null) {
            for (int i = 0; i < batchErrors.length(); i++) {
                sheet.addView(warningBanner("Lote: " + batchErrors.optString(i), Ui.AMBER));
            }
        }

        LinearLayout copyRow = Ui.row(this);
        TextView copySummary = Ui.chip(this, "copiar resumo", false, Ui.ACCENT);
        copySummary.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                copyToClipboard("Plan Probe resumo", plain.toString());
            }
        });
        TextView copyJson = Ui.chip(this, "copiar json", false, Ui.ACCENT);
        copyJson.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                copyToClipboard("Plan Probe JSON", json);
            }
        });
        LinearLayout.LayoutParams copyLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        copyLp.rightMargin = Ui.dp(this, 7);
        copyRow.addView(copySummary, copyLp);
        copyRow.addView(copyJson);
        LinearLayout.LayoutParams copyRowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        copyRowLp.topMargin = Ui.dp(this, 12);
        sheet.body().addView(copyRow, copyRowLp);

        plain.append(packageName).append(" | code=").append(responseCode).append('\n');

        if (products == null || products.length() == 0) {
            LinearLayout empty = Ui.column(this);
            empty.setPadding(Ui.dp(this, 14), Ui.dp(this, 16), Ui.dp(this, 14), Ui.dp(this, 16));
            empty.setBackground(Ui.solidCard(this, 0xFF08121E, 14, Ui.STROKE));
            LinearLayout.LayoutParams emptyLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            emptyLp.topMargin = Ui.dp(this, 12);
            empty.setLayoutParams(emptyLp);
            empty.addView(Ui.title(this, "Nenhum ProductDetails retornado.", 13f, Ui.TEXT_SOFT));
            TextView hint = Ui.text(this,
                    "Tente a captura passiva, adicione IDs manualmente ou abra o app alvo uma vez para que ele consulte o catálogo.",
                    11f, Ui.MUTED);
            hint.setPadding(0, Ui.dp(this, 6), 0, 0);
            empty.addView(hint);
            sheet.addView(empty);
        } else {
            for (int i = 0; i < products.length(); i++) {
                JSONObject product = products.optJSONObject(i);
                if (product != null) addProductCard(sheet, packageName, product, plain);
            }
        }

        if ((captured != null && captured.length() > 0) || (missing != null && missing.length() > 0)) {
            final TextView details = link("Detalhes técnicos · "
                    + (captured == null ? 0 : captured.length()) + " capturados, "
                    + (missing == null ? 0 : missing.length()) + " sem retorno");
            details.setTextColor(Ui.MUTED);
            details.setTextSize(10.5f);
            final JSONArray fCaptured = captured;
            final JSONArray fMissing = missing;
            details.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    StringBuilder sb = new StringBuilder();
                    if (fCaptured != null && fCaptured.length() > 0) {
                        sb.append("Capturados:\n").append(joinJsonArray(fCaptured));
                    }
                    if (fMissing != null && fMissing.length() > 0) {
                        if (sb.length() > 0) sb.append("\n\n");
                        sb.append("Sem retorno:\n").append(joinJsonArray(fMissing));
                    }
                    details.setText(sb.toString());
                    details.setTextIsSelectable(true);
                    details.setTextColor(Ui.TEXT_SOFT);
                }
            });
            LinearLayout.LayoutParams detailLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            detailLp.topMargin = Ui.dp(this, 10);
            sheet.body().addView(details, detailLp);
        }

        final String resultPackage = packageName;
        if (captured != null && captured.length() > 0 && findRecord(resultPackage) != null) {
            final JSONArray capturedForQuery = captured;
            sheet.addAction("Consultar capturados", true, new Sheet.Action() {
                @Override public void onClick(Sheet s) {
                    List<String> ids = new ArrayList<>();
                    for (int i = 0; i < capturedForQuery.length(); i++) {
                        String id = capturedForQuery.optString(i, "");
                        if (!id.isEmpty()) ids.add(id);
                    }
                    AppRecord record = findRecord(resultPackage);
                    if (record == null || ids.isEmpty()) {
                        toast("Nada para consultar.");
                        return;
                    }
                    dismissSheet();
                    startLiveQuery(record, ids, true, true);
                }
            });
        }

        sheet.show();
    }

    private void addProductCard(Sheet sheet, final String packageName, JSONObject product,
                                StringBuilder plain) {
        LinearLayout card = Ui.column(this);
        card.setPadding(Ui.dp(this, 13), Ui.dp(this, 12), Ui.dp(this, 13), Ui.dp(this, 11));
        card.setBackground(Ui.solidCard(this, 0xFF081322, 15, Ui.STROKE));
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cardLp.topMargin = Ui.dp(this, 12);
        card.setLayoutParams(cardLp);

        final String productType = product.optString("productType", "subs");
        final String productId = product.optString("productId");
        String title = product.optString("title");
        String description = product.optString("description");

        LinearLayout head = Ui.row(this);
        TextView name = Ui.title(this, title.isEmpty() ? productId : title, 14f, Ui.TEXT);
        name.setTextIsSelectable(true);
        head.addView(name, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView type = Ui.chip(this, productType.toUpperCase(Locale.ROOT), false, Ui.PURPLE);
        type.setTextSize(9.5f);
        type.setPadding(Ui.dp(this, 9), Ui.dp(this, 4), Ui.dp(this, 9), Ui.dp(this, 5));
        head.addView(type);
        card.addView(head);

        TextView id = Ui.text(this, productId, 10.5f, Ui.MUTED);
        id.setTextIsSelectable(true);
        id.setPadding(0, Ui.dp(this, 3), 0, 0);
        card.addView(id);

        if (!description.isEmpty()) {
            TextView desc = Ui.text(this, description, 10.5f, Ui.DIM);
            desc.setMaxLines(3);
            desc.setEllipsize(TextUtils.TruncateAt.END);
            desc.setPadding(0, Ui.dp(this, 5), 0, 0);
            card.addView(desc);
        }

        plain.append("\n[").append(productType).append("] ").append(productId);
        if (!title.isEmpty()) plain.append(" — ").append(title);
        plain.append('\n');

        JSONObject oneTime = product.optJSONObject("oneTimeOffer");
        if (oneTime != null) {
            String price = oneTime.optString("price");
            addOfferRow(card, packageName, productId, productType, "", "",
                    "Compra única", price, false, "");
            plain.append("  • compra única -> ").append(price).append('\n');
        }

        JSONArray offers = product.optJSONArray("offers");
        if (offers != null) {
            for (int i = 0; i < offers.length(); i++) {
                JSONObject offer = offers.optJSONObject(i);
                if (offer == null) continue;
                String basePlan = offer.optString("basePlanId", "");
                String offerId = offer.optString("offerId", "");
                boolean trial = offer.optBoolean("trial");
                String label = (offerId.isEmpty() ? "Padrão" : offerId)
                        + (basePlan.isEmpty() ? "" : "  ·  " + basePlan);
                String price = formatOfferSummary(offer);
                JSONArray tags = offer.optJSONArray("tags");
                String tagText = (tags != null && tags.length() > 0) ? joinJsonArray(tags) : "";
                addOfferRow(card, packageName, productId, productType, basePlan, offerId,
                        label, price, trial, tagText);
                plain.append("  • ").append(label).append(" -> ").append(price).append('\n');
            }
        }
        sheet.addView(card);
    }

    private void addOfferRow(LinearLayout card, final String packageName, final String productId,
                             final String productType, final String basePlanId, final String offerId,
                             String label, String price, boolean trial, String tags) {
        LinearLayout row = Ui.row(this);
        row.setPadding(Ui.dp(this, 10), Ui.dp(this, 9), Ui.dp(this, 10), Ui.dp(this, 9));
        row.setBackground(Ui.solidCard(this, trial ? 0xFF0B2A22 : 0xFF0B1726, 11,
                trial ? Ui.alpha(Ui.GREEN, 0x66) : Ui.STROKE));
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.topMargin = Ui.dp(this, 8);
        row.setLayoutParams(rowLp);

        LinearLayout left = Ui.column(this);
        LinearLayout labelRow = Ui.row(this);
        TextView name = Ui.text(this, label, 12f, trial ? Ui.GREEN : Ui.TEXT_SOFT);
        name.setTypeface(Ui.medium(this));
        labelRow.addView(name);
        if (trial) {
            TextView badge = Ui.chip(this, "TRIAL", false, Ui.GREEN);
            badge.setTextSize(8.5f);
            badge.setPadding(Ui.dp(this, 7), Ui.dp(this, 2), Ui.dp(this, 7), Ui.dp(this, 3));
            LinearLayout.LayoutParams badgeLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            badgeLp.leftMargin = Ui.dp(this, 7);
            labelRow.addView(badge, badgeLp);
        }
        left.addView(labelRow);
        if (price != null && !price.isEmpty()) {
            TextView priceView = Ui.text(this, price, 11f, trial ? 0xFF8FF0C9 : Ui.MUTED);
            priceView.setPadding(0, Ui.dp(this, 3), 0, 0);
            left.addView(priceView);
        }
        if (!tags.isEmpty()) {
            TextView tagView = Ui.text(this, tags, 9.5f, Ui.DIM);
            tagView.setPadding(0, Ui.dp(this, 2), 0, 0);
            left.addView(tagView);
        }
        row.addView(left, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView open = Ui.button(this, "Abrir", 0);
        open.setTextSize(11f);
        open.setPadding(Ui.dp(this, 13), Ui.dp(this, 7), Ui.dp(this, 13), Ui.dp(this, 8));
        open.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                dismissSheet();
                startBillingLaunch(packageName, productId, productType, basePlanId, offerId);
            }
        });
        row.addView(open);
        card.addView(row);
    }

    private String formatOfferSummary(JSONObject offer) {
        JSONArray phases = offer.optJSONArray("phases");
        if (phases == null || phases.length() == 0) return "";
        if (offer.optBoolean("trial")) {
            String period = formatPeriod(offer.optString("trialPeriod"));
            String after = offer.optString("afterTrialPrice");
            String recurrence = phases.length() > 1
                    ? formatPeriod(phases.optJSONObject(1).optString("period")) : "";
            return "GRÁTIS por " + period + " · depois " + after
                    + (recurrence.isEmpty() ? "" : " / " + recurrence);
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < phases.length(); i++) {
            JSONObject phase = phases.optJSONObject(i);
            if (phase == null) continue;
            if (i > 0) sb.append("  →  ");
            int cycles = phase.optInt("cycleCount", 0);
            sb.append(phase.optString("price")).append(" / ").append(formatPeriod(phase.optString("period")));
            if (cycles > 0 && phases.length() > 1) sb.append(" (").append(cycles).append("x)");
        }
        return sb.toString();
    }

    private String formatPeriod(String iso) {
        if (iso == null) return "";
        switch (iso) {
            case "P1D": return "1 dia";
            case "P1W": return "1 semana";
            case "P1M": return "1 mês";
            case "P3M": return "3 meses";
            case "P6M": return "6 meses";
            case "P1Y": return "1 ano";
            default: return iso;
        }
    }

    private String joinJsonArray(JSONArray array) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < array.length(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(array.optString(i));
        }
        return sb.toString();
    }

    private void runDiagnostics() {
        worker.execute(new Runnable() {
            @Override public void run() {
                final DeviceDiagnostics.Report report = DeviceDiagnostics.inspect(ScannerActivity.this);
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (isFinishing() || isDestroyed()) return;
                        diagnostics = report;
                        applyDiagnostics();
                        logs.info("diagnóstico: root=" + report.root.label + " frida=" + report.frida.label
                                + " device=" + report.deviceLine());
                    }
                });
            }
        });
    }

    private void applyDiagnostics() {
        if (diagnostics == null) return;
        if (rootValue != null) {
            rootValue.setText(diagnostics.root.label);
            rootValue.setTextColor(diagnostics.root.color);
            rootDot.setBackground(Ui.dot(this, diagnostics.root.color, 7));
        }
        if (fridaValue != null) {
            fridaValue.setText(diagnostics.frida.label);
            fridaValue.setTextColor(diagnostics.frida.color);
            fridaDot.setBackground(Ui.dot(this, diagnostics.frida.color, 7));
        }
        if (fridaDetail != null) {
            String detail = diagnostics.fridaDetail;
            if (diagnostics.fridaPort > 0 && !detail.contains("porta")) {
                detail += " · :" + diagnostics.fridaPort;
            }
            fridaDetail.setText(detail);
            fridaDetail.setTextColor(diagnostics.frida == DeviceDiagnostics.FridaState.RUNNING
                    ? Ui.alpha(Ui.GREEN, 0xBB) : Ui.DIM);
        }
        if (deviceValue != null) {
            deviceValue.setText(diagnostics.model + (diagnostics.emulator ? " · emulador" : " · físico"));
        }
        if (appsValue != null) appsValue.setText(String.valueOf(billingApps));
        if (appsProgress != null) {
            appsProgress.setRatio(totalApps == 0 ? 0f : billingApps / (float) totalApps, true);
        }
        if (logo != null) {
            int color = Ui.RED;
            if (diagnostics.root == DeviceDiagnostics.RootState.GRANTED
                    && diagnostics.frida == DeviceDiagnostics.FridaState.RUNNING) color = Ui.GREEN;
            else if (diagnostics.root == DeviceDiagnostics.RootState.GRANTED
                    || diagnostics.frida == DeviceDiagnostics.FridaState.RUNNING) color = Ui.ACCENT;
            else if (diagnostics.root == DeviceDiagnostics.RootState.SU_PRESENT
                    || diagnostics.frida == DeviceDiagnostics.FridaState.INSTALLED) color = Ui.AMBER;
            logo.setAccent(color);
        }
    }

    private void showDiagnosticsSheet() {
        dismissSheet();
        if (diagnostics == null) {
            toast("Diagnóstico ainda não concluído.");
            return;
        }
        final DeviceDiagnostics.Report report = diagnostics;
        Sheet sheet = new Sheet(this, "Diagnóstico", report.deviceLine());
        activeSheet = sheet;

        LinearLayout status = Ui.row(this);
        status.setPadding(Ui.dp(this, 12), Ui.dp(this, 11), Ui.dp(this, 12), Ui.dp(this, 11));
        status.setBackground(Ui.solidCard(this, 0xFF081322, 13, Ui.STROKE));
        View dot = new View(this);
        boolean rootReady = report.root == DeviceDiagnostics.RootState.GRANTED;
        int color = rootReady && report.frida == DeviceDiagnostics.FridaState.RUNNING ? Ui.GREEN
                : report.root == DeviceDiagnostics.RootState.ABSENT ? Ui.RED : Ui.AMBER;
        String headline;
        if (color == Ui.GREEN) {
            headline = "Pronto para injetar";
        } else if (report.root == DeviceDiagnostics.RootState.ABSENT) {
            headline = "Root necessário";
        } else if (report.frida == DeviceDiagnostics.FridaState.RUNNING) {
            headline = "Frida online, root pendente";
        } else if (rootReady) {
            headline = "Root ok, Frida parada";
        } else {
            headline = "Atenção necessária";
        }
        dot.setBackground(Ui.dot(this, color, 9));
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(Ui.dp(this, 9), Ui.dp(this, 9));
        dotLp.rightMargin = Ui.dp(this, 9);
        status.addView(dot, dotLp);
        status.addView(Ui.title(this, headline, 13f, Ui.TEXT_SOFT),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        sheet.addView(status);

        if (report.root == DeviceDiagnostics.RootState.ABSENT && !report.rootManager.isEmpty()) {
            TextView note = Ui.text(this, "Conceda root ao Plan Probe no " + report.rootManager
                    + " e toque em “Testar root”.", 11f, Ui.AMBER);
            note.setPadding(0, Ui.dp(this, 9), 0, 0);
            sheet.addView(note);
        }

        addInfoRow(sheet, "Root", report.root.label, report.rootDetail, report.root.color);
        addInfoRow(sheet, "Frida", report.frida.label, report.fridaDetail, report.frida.color);
        addInfoRow(sheet, "Dispositivo", (report.manufacturer + " " + report.model).trim(),
                report.android + " · API " + report.sdk + " · " + report.abi, Ui.TEXT_SOFT);
        if (!report.rootManager.isEmpty()) {
            addInfoRow(sheet, "Root manager", report.rootManager, report.suPath, Ui.TEXT_SOFT);
        }
        if (!report.fridaPath.isEmpty()) {
            addInfoRow(sheet, "Frida path", report.fridaPath, "", Ui.TEXT_SOFT);
        }

        LinearLayout tools = Ui.row(this);
        TextView logsLink = Ui.chip(this, "histórico de logs", false, Ui.ACCENT);
        logsLink.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                dismissSheet();
                showLogsSheet();
            }
        });
        TextView copy = Ui.chip(this, "copiar relatório", false, Ui.GREEN);
        copy.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                copyToClipboard("Plan Probe diagnóstico", report.toShareText() + "\n"
                        + LogStore.get(ScannerActivity.this).exportText());
            }
        });
        LinearLayout.LayoutParams toolsLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        toolsLp.rightMargin = Ui.dp(this, 7);
        tools.addView(logsLink, toolsLp);
        tools.addView(copy);
        LinearLayout.LayoutParams toolsRowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        toolsRowLp.topMargin = Ui.dp(this, 14);
        sheet.body().addView(tools, toolsRowLp);

        boolean canStartFrida = report.frida != DeviceDiagnostics.FridaState.RUNNING
                && (rootReady || report.root == DeviceDiagnostics.RootState.SU_PRESENT);
        if (!rootReady) {
            sheet.addAction("Testar root", !canStartFrida, new Sheet.Action() {
                @Override public void onClick(Sheet s) {
                    s.dismiss();
                    toast("Solicitando root…");
                    worker.execute(new Runnable() {
                        @Override public void run() {
                            final DeviceDiagnostics.Report fresh = DeviceDiagnostics.inspect(ScannerActivity.this);
                            ui.post(new Runnable() {
                                @Override public void run() {
                                    if (isFinishing() || isDestroyed()) return;
                                    diagnostics = fresh;
                                    applyDiagnostics();
                                    logs.info("teste de root: " + fresh.root.label + " · " + fresh.rootDetail);
                                    showDiagnosticsSheet();
                                }
                            });
                        }
                    });
                }
            });
        }

        if (canStartFrida) {
            sheet.addAction("Iniciar Frida", true, new Sheet.Action() {
                @Override public void onClick(Sheet s) {
                    s.dismiss();
                    toast("Subindo frida-server com root…");
                    worker.execute(new Runnable() {
                        @Override public void run() {
                            final boolean ok = DeviceDiagnostics.startFrida(report);
                            final DeviceDiagnostics.Report fresh = DeviceDiagnostics.inspect(ScannerActivity.this);
                            ui.post(new Runnable() {
                                @Override public void run() {
                                    if (isFinishing() || isDestroyed()) return;
                                    diagnostics = fresh;
                                    applyDiagnostics();
                                    logs.info("iniciar frida: " + (ok ? "ok" : "falhou")
                                            + " · " + report.fridaDetail);
                                    toast(ok ? "frida-server online." : "Não foi possível iniciar o frida-server.");
                                    showDiagnosticsSheet();
                                }
                            });
                        }
                    });
                }
            });
        }
        sheet.show();
    }

    private void addInfoRow(Sheet sheet, String label, String value, String detail, int color) {
        LinearLayout row = Ui.column(this);
        row.setPadding(0, Ui.dp(this, 11), 0, Ui.dp(this, 11));
        LinearLayout top = Ui.row(this);
        TextView name = Ui.label(this, label);
        top.addView(name);
        TextView val = Ui.text(this, value == null ? "" : value, 12f, color);
        val.setTypeface(Ui.medium(this));
        val.setGravity(Gravity.END);
        top.addView(val, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(top);
        if (detail != null && !detail.isEmpty()) {
            TextView sub = Ui.text(this, detail, 10.5f, Ui.DIM);
            sub.setTextIsSelectable(true);
            sub.setPadding(0, Ui.dp(this, 3), 0, 0);
            row.addView(sub);
        }
        sheet.addView(row);
        sheet.addView(Ui.divider(this, Ui.STROKE, 0));
    }

    private void showLogsSheet() {
        dismissSheet();
        String text = logs.tailText(400);
        Sheet sheet = new Sheet(this, "Histórico", "eventos desta instalação");
        activeSheet = sheet;
        TextView view = Ui.text(this, text.isEmpty() ? "Nenhum evento registrado." : text, 10f, Ui.TEXT_SOFT);
        view.setTypeface(Typeface.MONOSPACE);
        view.setTextIsSelectable(true);
        view.setPadding(Ui.dp(this, 11), Ui.dp(this, 11), Ui.dp(this, 11), Ui.dp(this, 11));
        view.setBackground(Ui.solidCard(this, 0xFF08121E, 12, Ui.STROKE));
        sheet.addView(view);
        sheet.addAction("Copiar", false, new Sheet.Action() {
            @Override public void onClick(Sheet s) {
                copyToClipboard("Plan Probe logs", logs.exportText());
            }
        });
        sheet.addAction("Limpar", false, new Sheet.Action() {
            @Override public void onClick(Sheet s) {
                logs.clear();
                logs.info("histórico limpo");
                dismissSheet();
                showLogsSheet();
            }
        });
        sheet.show();
    }

    private void showSavedSheet() {
        dismissSheet();
        refreshSavedCounts();
        Sheet sheet = new Sheet(this, "Dumps salvos", savedCounts.size() + " pacote(s) com resultado");
        activeSheet = sheet;
        final SharedPreferences prefs = getSharedPreferences(LiveResultReceiver.PREFS, MODE_PRIVATE);
        final List<String> packages = new ArrayList<>(savedCounts.keySet());
        Collections.sort(packages, String.CASE_INSENSITIVE_ORDER);

        if (packages.isEmpty()) {
            TextView empty = Ui.text(this, "Nenhum dump salvo ainda.", 12f, Ui.MUTED);
            empty.setPadding(0, Ui.dp(this, 8), 0, Ui.dp(this, 8));
            sheet.addView(empty);
        } else {
            for (final String pkg : packages) {
                Integer count = savedCounts.get(pkg);
                LinearLayout row = Ui.row(this);
                row.setPadding(Ui.dp(this, 12), Ui.dp(this, 11), Ui.dp(this, 12), Ui.dp(this, 11));
                row.setBackground(Ui.ripple(Ui.solidCard(this, 0xFF081322, 12, Ui.STROKE)));
                LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                rowLp.topMargin = Ui.dp(this, 7);
                row.setLayoutParams(rowLp);
                LinearLayout text = Ui.column(this);
                text.addView(Ui.title(this, pkg, 12f, Ui.TEXT_SOFT));
                text.addView(Ui.text(this, (count == null ? 0 : count) + " produto(s)", 10f, Ui.MUTED));
                row.addView(text, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                row.addView(Ui.text(this, "›", 18f, Ui.DIM));
                row.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        String json = prefs.getString(LiveResultReceiver.DUMP_PREFIX + pkg, null);
                        dismissSheet();
                        if (json != null) showResultSheet(json);
                    }
                });
                sheet.addView(row);
            }
            sheet.addAction("Limpar tudo", false, new Sheet.Action() {
                @Override public void onClick(Sheet s) {
                    SharedPreferences.Editor editor = prefs.edit();
                    for (String pkg : packages) editor.remove(LiveResultReceiver.DUMP_PREFIX + pkg);
                    editor.remove(LiveResultReceiver.KEY_LAST_JSON);
                    editor.remove(LiveResultReceiver.KEY_LAST_REQUEST_ID);
                    editor.apply();
                    refreshSavedCounts();
                    dismissSheet();
                    toast("Dumps removidos.");
                }
            });
        }
        sheet.show();
    }

    private void copyToClipboard(String label, String text) {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText(label, text));
            toast("Copiado.");
        }
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }

    private void dismissSheet() {
        if (activeSheet != null) {
            activeSheet.dismiss();
            activeSheet = null;
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        activeActivity = new WeakReference<>(this);
        resumed = true;
        showSavedResultIfAny(false);
        runDiagnostics();
        ui.removeCallbacks(statusTick);
        ui.postDelayed(statusTick, 5000);
    }

    @Override
    protected void onPause() {
        resumed = false;
        ui.removeCallbacks(statusTick);
        if (activeActivity.get() == this) activeActivity = new WeakReference<>(null);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        dismissSheet();
        ui.removeCallbacks(statusTick);
        if (logo != null) logo.stop();
        worker.shutdownNow();
        super.onDestroy();
    }
}
