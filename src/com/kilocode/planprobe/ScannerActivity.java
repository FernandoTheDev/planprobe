package com.kilocode.planprobe;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.Base64;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

public final class ScannerActivity extends Activity {
    private static final String BILLING_PERMISSION = "com.android.vending.BILLING";
    private static final String BRIDGE_TAG = "PlanProbeBridge";
    private static WeakReference<ScannerActivity> activeActivity = new WeakReference<>(null);
    private static final int MAX_DEX_BYTES = 64 * 1024 * 1024;
    private static final int MAX_ASSET_BYTES = 512 * 1024;
    private static final int MAX_HINTS = 80;

    private static final Pattern PRODUCT_ID = Pattern.compile("[a-z0-9][a-z0-9._-]{1,98}[a-z0-9]");
    private static final Pattern ASSET_PRODUCT_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{1,98}[A-Za-z0-9]");
    private static final Pattern VERSION_LIKE = Pattern.compile("[vV]?[0-9]+(\\.[0-9]+){1,}([._-][A-Za-z0-9]+)*");
    private static final Pattern CONTEXT_KV = Pattern.compile(
            "(?:product[_-]?id|sku|plan[_-]?id|subscription[_-]?id|offer[_-]?id|base[_-]?plan)[\"']?\\s*[:=]\\s*[\"']([A-Za-z0-9][A-Za-z0-9._-]{1,98}[A-Za-z0-9])[\"']",
            Pattern.CASE_INSENSITIVE
    );

    private static final Set<String> PRODUCT_TERMS = new HashSet<>(Arrays.asList(
            "sub", "subs", "plan", "plans", "trial", "intro", "introductory",
            "premium", "pro", "vip", "basic", "starter", "standard", "ultra",
            "annual", "annually", "yearly", "monthly", "weekly", "lifetime",
            "student", "gold", "silver", "diamond", "pass", "tier", "coin",
            "coins", "gem", "gems", "adfree", "noads", "no_ads", "sku"
    ));

    private static final Set<String> NON_PRODUCT_TERMS = new HashSet<>(Arrays.asList(
            "action", "activity", "auth", "billing", "button", "callback", "class", "client",
            "constant", "debug", "default", "dialog", "error", "event", "extra", "feature",
            "file", "google", "gms", "intent", "key", "length", "license", "limit", "logger",
            "max", "method", "message", "min", "navigation", "notification", "object", "package",
            "permission", "position", "release", "request", "resource", "response", "result",
            "screen", "service", "setting", "settings", "size", "status", "timeout", "timestamp",
            "type", "uri", "url", "version", "asset", "autoplay", "color", "enabled", "filters",
            "font", "indicator", "media", "menu", "page", "schema", "section", "selected",
            "show", "video", "width", "height", "layout", "string", "drawable", "mipmap",
            "androidx", "firebase", "crashlytics", "analytics", "achievement", "acknowledge"
    ));

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final List<AppRecord> allRecords = new ArrayList<>();
    private final List<AppRecord> visibleRecords = new ArrayList<>();
    private final Map<String, Integer> savedCounts = new HashMap<>();

    private EditText filterInput;
    private CheckBox showAllCheck;
    private TextView statusText;
    private Button refreshButton;
    private Button savedDumpsButton;
    private ListView listView;
    private AppListAdapter adapter;
    private AlertDialog activeDialog;
    private volatile boolean scanning;
    private String lastDisplayedRequestId = "";

    private static final class AppRecord {
        ApplicationInfo appInfo;
        String label;
        String packageName;
        String version;
        boolean scanned;
        boolean billingClientReference;
        boolean legacyBillingReference;
        boolean scanIncomplete;
        String scanError;
        final Map<String, Integer> scoredHints = new HashMap<>();
        final Set<String> assetHints = new LinkedHashSet<>();
    }

    private final class AppListAdapter extends BaseAdapter {
        @Override public int getCount() { return visibleRecords.size(); }
        @Override public AppRecord getItem(int position) { return visibleRecords.get(position); }
        @Override public long getItemId(int position) { return position; }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            LinearLayout row;
            TextView titleView;
            TextView versionView;
            TextView pkgView;

            if (convertView instanceof LinearLayout) {
                row = (LinearLayout) convertView;
                LinearLayout top = (LinearLayout) row.getChildAt(0);
                titleView = (TextView) top.getChildAt(0);
                versionView = (TextView) top.getChildAt(1);
                pkgView = (TextView) row.getChildAt(1);
            } else {
                row = new LinearLayout(ScannerActivity.this);
                row.setOrientation(LinearLayout.VERTICAL);
                row.setPadding(dp(14), dp(10), dp(14), dp(10));

                LinearLayout top = new LinearLayout(ScannerActivity.this);
                top.setOrientation(LinearLayout.HORIZONTAL);
                top.setGravity(Gravity.CENTER_VERTICAL);

                titleView = new TextView(ScannerActivity.this);
                titleView.setTextSize(15);
                titleView.setTypeface(Typeface.DEFAULT_BOLD);
                titleView.setTextColor(0xFF1A1C1E);
                titleView.setSingleLine(true);
                titleView.setEllipsize(TextUtils.TruncateAt.END);
                top.addView(titleView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                versionView = new TextView(ScannerActivity.this);
                versionView.setTextSize(12);
                versionView.setTextColor(0xFF6B7280);
                versionView.setPadding(dp(8), 0, 0, 0);
                top.addView(versionView);

                pkgView = new TextView(ScannerActivity.this);
                pkgView.setTextSize(12);
                pkgView.setSingleLine(true);
                pkgView.setEllipsize(TextUtils.TruncateAt.END);
                pkgView.setPadding(0, dp(2), 0, 0);

                row.addView(top);
                row.addView(pkgView);
            }

            AppRecord item = getItem(position);
            titleView.setText(item.label);
            versionView.setText(item.version);
            Integer count = savedCounts.get(item.packageName);
            if (count != null && count > 0) {
                pkgView.setText(item.packageName + "  ·  " + count + " plano(s) salvo(s)");
                pkgView.setTextColor(0xFF047857);
            } else {
                pkgView.setText(item.packageName);
                pkgView.setTextColor(0xFF5F6368);
            }
            return row;
        }
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        setTitle("Plan Probe");

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFFF8F9FA);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.VERTICAL);
        header.setBackgroundColor(Color.WHITE);
        header.setPadding(dp(14), dp(12), dp(14), dp(10));
        header.setElevation(dp(2));

        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView title = new TextView(this);
        title.setText("Plan Probe");
        title.setTextSize(20);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(0xFF111827);
        titleRow.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        savedDumpsButton = new Button(this);
        savedDumpsButton.setText("Dumps salvos");
        savedDumpsButton.setAllCaps(false);
        savedDumpsButton.setTextSize(12);
        savedDumpsButton.setVisibility(View.GONE);
        savedDumpsButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showSavedDumpsListDialog(); }
        });
        titleRow.addView(savedDumpsButton);

        refreshButton = new Button(this);
        refreshButton.setText("Atualizar");
        refreshButton.setAllCaps(false);
        refreshButton.setTextSize(12);
        refreshButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { scanInstalledApps(); }
        });
        titleRow.addView(refreshButton);
        header.addView(titleRow);

        filterInput = new EditText(this);
        filterInput.setSingleLine(true);
        filterInput.setHint("Filtrar app ou pacote");
        filterInput.setTextSize(14);
        filterInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { applyFilter(); }
            @Override public void afterTextChanged(Editable s) { }
        });
        header.addView(filterInput);

        showAllCheck = new CheckBox(this);
        showAllCheck.setText("Mostrar todos os apps (sem filtro BILLING)");
        showAllCheck.setTextSize(12);
        showAllCheck.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { scanInstalledApps(); }
        });
        header.addView(showAllCheck);

        statusText = new TextView(this);
        statusText.setTextSize(12);
        statusText.setTextColor(0xFF6B7280);
        statusText.setPadding(dp(2), dp(2), dp(2), 0);
        header.addView(statusText);

        root.addView(header);

        listView = new ListView(this);
        listView.setDividerHeight(1);
        adapter = new AppListAdapter();
        listView.setAdapter(adapter);
        listView.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            @Override public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
                selectApp(adapter.getItem(position));
            }
        });
        root.addView(listView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);
        refreshSavedCounts();
        scanInstalledApps();
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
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
                JSONArray prods = obj.optJSONArray("products");
                savedCounts.put(pkg, prods == null ? 0 : prods.length());
            } catch (JSONException ignored) { }
        }
        if (savedDumpsButton != null) {
            savedDumpsButton.setVisibility(savedCounts.isEmpty() ? View.GONE : View.VISIBLE);
            if (!savedCounts.isEmpty()) {
                savedDumpsButton.setText("Salvos (" + savedCounts.size() + ")");
            }
        }
        if (adapter != null) adapter.notifyDataSetChanged();
    }

    private void showSavedDumpsListDialog() {
        dismissActiveDialog();
        final SharedPreferences prefs = getSharedPreferences(LiveResultReceiver.PREFS, MODE_PRIVATE);
        final List<String> packages = new ArrayList<>();
        final List<String> labels = new ArrayList<>();
        for (Map.Entry<String, Integer> entry : savedCounts.entrySet()) {
            packages.add(entry.getKey());
        }
        Collections.sort(packages, String.CASE_INSENSITIVE_ORDER);
        for (String pkg : packages) {
            Integer cnt = savedCounts.get(pkg);
            labels.add(pkg + " (" + (cnt == null ? 0 : cnt) + " produto(s))");
        }
        if (packages.isEmpty()) {
            Toast.makeText(this, "Nenhum dump salvo.", Toast.LENGTH_SHORT).show();
            return;
        }
        activeDialog = new AlertDialog.Builder(this)
                .setTitle("Dumps salvos")
                .setItems(labels.toArray(new String[0]), new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dialog, int which) {
                        String json = prefs.getString(LiveResultReceiver.DUMP_PREFIX + packages.get(which), null);
                        if (json != null) showResultDialog(json);
                    }
                })
                .setNeutralButton("Limpar tudo", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dialog, int which) {
                        SharedPreferences.Editor ed = prefs.edit();
                        for (String pkg : packages) ed.remove(LiveResultReceiver.DUMP_PREFIX + pkg);
                        ed.remove(LiveResultReceiver.KEY_LAST_JSON);
                        ed.apply();
                        refreshSavedCounts();
                        Toast.makeText(ScannerActivity.this, "Dumps removidos.", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("Fechar", null)
                .show();
    }

    private void scanInstalledApps() {
        if (scanning) return;
        scanning = true;
        refreshButton.setEnabled(false);
        final boolean includeAll = showAllCheck != null && showAllCheck.isChecked();
        statusText.setText(includeAll ? "Listando todos os apps…" : "Listando apps com Billing…");
        worker.execute(new Runnable() {
            @Override public void run() {
                final List<AppRecord> found = findBillingApps(includeAll);
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        if (isFinishing() || isDestroyed()) return;
                        allRecords.clear();
                        allRecords.addAll(found);
                        scanning = false;
                        refreshButton.setEnabled(true);
                        applyFilter();
                    }
                });
            }
        });
    }

    private List<AppRecord> findBillingApps(boolean includeAll) {
        List<AppRecord> found = new ArrayList<>();
        PackageManager pm = getPackageManager();
        try {
            for (PackageInfo info : pm.getInstalledPackages(PackageManager.GET_PERMISSIONS)) {
                if (info.applicationInfo == null) continue;
                boolean hasBilling = hasBillingPermission(info.requestedPermissions);
                if (!hasBilling) {
                    if (!includeAll) continue;
                    if (pm.getLaunchIntentForPackage(info.packageName) == null) continue;
                }
                AppRecord record = new AppRecord();
                record.appInfo = info.applicationInfo;
                record.packageName = info.packageName;
                record.label = String.valueOf(info.applicationInfo.loadLabel(pm));
                record.version = info.versionName == null ? "" : info.versionName;
                if ("com.google.android.apps.subscriptions.red".equals(record.packageName)) {
                    for (String id : Arrays.asList(
                            "g1.play.ai.pro", "g1.play.20tb", "g1.play.2tb.ai", "g1.2tb.ai.subs_variant",
                            "g1.ai.pro", "g1.30tb", "g1.2tb.ai")) {
                        addHint(record, id, 5, false);
                    }
                }
                found.add(record);
            }
        } catch (RuntimeException e) {
            AppRecord error = new AppRecord();
            error.label = "Erro ao enumerar pacotes";
            error.packageName = e.getMessage() == null ? "" : e.getMessage();
            error.version = "";
            found.add(error);
        }
        Collections.sort(found, new Comparator<AppRecord>() {
            @Override public int compare(AppRecord a, AppRecord b) {
                return a.label.compareToIgnoreCase(b.label);
            }
        });
        return found;
    }

    private void applyFilter() {
        String query = filterInput.getText().toString().trim().toLowerCase(Locale.ROOT);
        visibleRecords.clear();
        for (AppRecord record : allRecords) {
            if (query.isEmpty()
                    || record.label.toLowerCase(Locale.ROOT).contains(query)
                    || record.packageName.toLowerCase(Locale.ROOT).contains(query)) {
                visibleRecords.add(record);
            }
        }
        adapter.notifyDataSetChanged();
        statusText.setText(visibleRecords.size() + " app(s) exibido(s)");
    }

    private boolean hasBillingPermission(String[] permissions) {
        if (permissions == null) return false;
        for (String permission : permissions) if (BILLING_PERMISSION.equals(permission)) return true;
        return false;
    }

    private void selectApp(final AppRecord record) {
        if (record.appInfo == null) return;
        if (record.scanned) {
            showAppDialog(record);
            return;
        }
        statusText.setText("Analisando APK de " + record.label + "…");
        worker.execute(new Runnable() {
            @Override public void run() {
                scanPackageApks(record.appInfo, record);
                record.scanned = true;
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        if (isFinishing() || isDestroyed()) return;
                        statusText.setText(visibleRecords.size() + " app(s) exibido(s)");
                        showAppDialog(record);
                    }
                });
            }
        });
    }

    private void showAppDialog(final AppRecord record) {
        dismissActiveDialog();

        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setPadding(dp(18), dp(10), dp(18), dp(4));

        TextView meta = new TextView(this);
        meta.setTextSize(12);
        meta.setTextColor(0xFF5F6368);
        String sig = record.billingClientReference ? "BillingClient"
                : (record.legacyBillingReference ? "Billing legado" : "Sem ref DEX");
        meta.setText(record.packageName + (record.version.isEmpty() ? "" : " · v" + record.version) + "\nSinal: " + sig);
        container.addView(meta);

        List<String> hints = topHints(record);
        TextView idsLabel = new TextView(this);
        idsLabel.setText("IDs estáticos (" + hints.size() + ")");
        idsLabel.setTextSize(13);
        idsLabel.setTypeface(Typeface.DEFAULT_BOLD);
        idsLabel.setTextColor(0xFF1F2937);
        idsLabel.setPadding(0, dp(10), 0, dp(4));
        container.addView(idsLabel);

        final EditText idsInput = new EditText(this);
        idsInput.setSingleLine(false);
        idsInput.setMinLines(2);
        idsInput.setMaxLines(6);
        idsInput.setTextSize(13);
        idsInput.setText(joinLines(hints));
        idsInput.setHint("Opcional com captura passiva");
        container.addView(idsInput);

        final CheckBox inappCheck = new CheckBox(this);
        inappCheck.setText("Incluir compras únicas (inapp)");
        inappCheck.setChecked(true);
        inappCheck.setTextSize(13);
        container.addView(inappCheck);

        final CheckBox passiveCheck = new CheckBox(this);
        passiveCheck.setText("Captura passiva (hookar Play Billing em runtime)");
        passiveCheck.setChecked(true);
        passiveCheck.setTextSize(13);
        container.addView(passiveCheck);

        if (record.scanError != null) {
            TextView warn = new TextView(this);
            warn.setText("Aviso DEX: " + record.scanError);
            warn.setTextSize(11);
            warn.setTextColor(0xFFB91C1C);
            warn.setPadding(0, dp(6), 0, 0);
            container.addView(warn);
        }

        ScrollView scroll = new ScrollView(this);
        scroll.addView(container);

        final String savedJson = getSharedPreferences(LiveResultReceiver.PREFS, MODE_PRIVATE)
                .getString(LiveResultReceiver.DUMP_PREFIX + record.packageName, null);

        AlertDialog.Builder builder = new AlertDialog.Builder(this)
                .setTitle(record.label)
                .setView(scroll)
                .setPositiveButton("Consultar ao vivo", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dialog, int which) {
                        List<String> ids = parseProductIds(idsInput.getText().toString());
                        startLiveQuery(record, ids, inappCheck.isChecked(), passiveCheck.isChecked());
                    }
                })
                .setNegativeButton("Fechar", null);

        if (savedJson != null) {
            builder.setNeutralButton("Ver dump salvo", new DialogInterface.OnClickListener() {
                @Override public void onClick(DialogInterface dialog, int which) {
                    showResultDialog(savedJson);
                }
            });
        }
        activeDialog = builder.show();
    }

    private void scanPackageApks(ApplicationInfo app, AppRecord record) {
        List<String> paths = new ArrayList<>();
        if (app.sourceDir != null) paths.add(app.sourceDir);
        if (app.splitSourceDirs != null) Collections.addAll(paths, app.splitSourceDirs);
        boolean foundDex = false;
        for (String path : paths) {
            try (ZipFile apk = new ZipFile(path)) {
                Enumeration<? extends ZipEntry> entries = apk.entries();
                while (entries.hasMoreElements()) {
                    ZipEntry entry = entries.nextElement();
                    String name = entry.getName();
                    if (name.matches("classes([0-9]+)?\\.dex")) {
                        foundDex = true;
                        byte[] bytes;
                        try (InputStream in = apk.getInputStream(entry)) { bytes = readLimited(in, MAX_DEX_BYTES); }
                        if (entry.getSize() > MAX_DEX_BYTES) record.scanIncomplete = true;
                        inspectDex(bytes, record);
                    } else if ("assets/bin/Data/Managed/Metadata/global-metadata.dat".equals(name)) {
                        byte[] bytes;
                        try (InputStream in = apk.getInputStream(entry)) { bytes = readLimited(in, MAX_DEX_BYTES); }
                        inspectUnityMetadata(bytes, record);
                    } else if (isScannableAsset(name) && entry.getSize() <= MAX_ASSET_BYTES) {
                        byte[] bytes;
                        try (InputStream in = apk.getInputStream(entry)) { bytes = readLimited(in, MAX_ASSET_BYTES); }
                        inspectTextAsset(new String(bytes, StandardCharsets.UTF_8), record);
                    }
                }
            } catch (IOException | RuntimeException e) {
                record.scanIncomplete = true;
                record.scanError = e.getClass().getSimpleName() + " ao ler APK";
            }
        }
        if (!foundDex) record.scanIncomplete = true;
    }

    private boolean isScannableAsset(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.startsWith("assets/") || lower.startsWith("res/raw/")) {
            return lower.endsWith(".json") || lower.endsWith(".xml") || lower.endsWith(".txt")
                    || lower.endsWith(".properties") || lower.endsWith(".cfg") || lower.endsWith(".conf")
                    || (lower.startsWith("res/raw/") && !lower.contains("."));
        }
        return false;
    }

    private void inspectTextAsset(String text, AppRecord record) {
        Matcher kv = CONTEXT_KV.matcher(text);
        while (kv.find()) {
            String candidate = kv.group(1);
            if (candidate != null && scoreProductId(candidate, true) > 0) {
                addHint(record, candidate, 5, true);
            }
        }
    }

    private byte[] readLimited(InputStream in, int limit) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(limit, 1024 * 1024));
        byte[] buffer = new byte[16 * 1024];
        int total = 0;
        int count;
        while ((count = in.read(buffer)) != -1) {
            int keep = Math.min(count, limit - total);
            if (keep > 0) out.write(buffer, 0, keep);
            total += keep;
            if (total >= limit) break;
        }
        return out.toByteArray();
    }

    private void inspectDex(byte[] bytes, AppRecord record) {
        if (bytes.length < 112 || bytes[0] != 'd' || bytes[1] != 'e' || bytes[2] != 'x' || bytes[3] != '\n') {
            record.scanIncomplete = true;
            return;
        }
        ByteBuffer dex = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        long count = unsignedInt(dex, 56);
        long offset = unsignedInt(dex, 60);
        if (count > 1_000_000 || offset > bytes.length || count * 4 > bytes.length - offset) {
            record.scanIncomplete = true;
            return;
        }
        for (int i = 0; i < (int) count; i++) {
            long stringOffset = unsignedInt(dex, (int) offset + i * 4);
            if (stringOffset >= bytes.length) { record.scanIncomplete = true; continue; }
            String value = readDexString(bytes, (int) stringOffset);
            if (value == null || value.isEmpty()) continue;
            String lower = value.toLowerCase(Locale.ROOT);
            if (value.contains("Lcom/android/billingclient/api/BillingClient;")) record.billingClientReference = true;
            if (lower.contains("com/android/vending/billing/iinappbillingservice")) record.legacyBillingReference = true;
            int score = scoreProductId(value, false);
            if (score > 0) addHint(record, value, score, false);
        }
    }

    private void inspectUnityMetadata(byte[] bytes, AppRecord record) {
        if (bytes.length < 32) return;
        ByteBuffer buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        if (buf.getInt(0) != 0xFAB11BAF) return;
        long stringOffset = unsignedInt(buf, 24);
        long stringSize = unsignedInt(buf, 28);
        if (stringOffset >= bytes.length || stringSize == 0 || stringOffset + stringSize > bytes.length) return;

        int end = (int) (stringOffset + stringSize);
        int cursor = (int) stringOffset;
        while (cursor < end) {
            int zero = cursor;
            while (zero < end && bytes[zero] != 0) zero++;
            int len = zero - cursor;
            if (len >= 4 && len <= 80) {
                String value = new String(bytes, cursor, len, StandardCharsets.UTF_8);
                int score = scoreProductId(value, false);
                if (score >= 3) addHint(record, value, score, false);
            }
            cursor = zero + 1;
        }
    }

    private void addHint(AppRecord record, String id, int score, boolean fromAsset) {
        if (fromAsset) record.assetHints.add(id);
        Integer current = record.scoredHints.get(id);
        if (current != null) {
            if (score > current) record.scoredHints.put(id, score);
            return;
        }
        if (record.scoredHints.size() < MAX_HINTS * 2) {
            record.scoredHints.put(id, score);
        }
    }

    private long unsignedInt(ByteBuffer buffer, int offset) {
        if (offset < 0 || offset + 4 > buffer.limit()) return Long.MAX_VALUE;
        return buffer.getInt(offset) & 0xffffffffL;
    }

    private String readDexString(byte[] bytes, int offset) {
        int[] cursor = {offset};
        if (readUleb128(bytes, cursor) < 0) return null;
        int start = cursor[0];
        while (cursor[0] < bytes.length && bytes[cursor[0]] != 0) cursor[0]++;
        int length = cursor[0] - start;
        if (cursor[0] == bytes.length || length == 0 || length > 4096) return null;
        return new String(bytes, start, length, StandardCharsets.UTF_8);
    }

    private int readUleb128(byte[] bytes, int[] cursor) {
        int result = 0;
        for (int shift = 0; shift < 35 && cursor[0] < bytes.length; shift += 7) {
            int value = bytes[cursor[0]++] & 0xff;
            result |= (value & 0x7f) << shift;
            if ((value & 0x80) == 0) return result;
        }
        return -1;
    }

    private int scoreProductId(String value, boolean fromAsset) {
        if (value.length() < 3 || value.length() > 100) return 0;
        if (fromAsset ? !ASSET_PRODUCT_ID.matcher(value).matches() : !PRODUCT_ID.matcher(value).matches()) return 0;
        if (VERSION_LIKE.matcher(value).matches()) return 0;

        boolean hasLetter = false;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c >= 'a' && c <= 'z') { hasLetter = true; break; }
        }
        if (!hasLetter && !fromAsset) return 0;

        String lower = value.toLowerCase(Locale.ROOT);
        if (lower.startsWith("com.android.") || lower.startsWith("com.google.android.")
                || lower.startsWith("org.") || lower.startsWith("android.")
                || lower.startsWith("androidx.") || lower.startsWith("java.")
                || lower.startsWith("kotlin.")) return 0;

        int score = 0;
        boolean hasSeparator = lower.indexOf('_') >= 0 || lower.indexOf('.') >= 0 || lower.indexOf('-') >= 0;
        if (hasSeparator) score += 1;

        boolean productTerm = false;
        boolean numericToken = false;
        for (String part : lower.split("[._-]+")) {
            if (NON_PRODUCT_TERMS.contains(part)) return 0;
            if (PRODUCT_TERMS.contains(part)) productTerm = true;
            if (part.matches("[0-9]{1,6}") || part.matches("[0-9]{1,3}[dmyw]")) numericToken = true;
        }
        if (productTerm) score += 2;
        if (numericToken) score += 1;
        if (fromAsset) score += 3;

        return (productTerm || (hasSeparator && numericToken) || fromAsset) ? score : 0;
    }

    private List<String> topHints(AppRecord record) {
        List<Map.Entry<String, Integer>> entries = new ArrayList<>(record.scoredHints.entrySet());
        Collections.sort(entries, new Comparator<Map.Entry<String, Integer>>() {
            @Override public int compare(Map.Entry<String, Integer> a, Map.Entry<String, Integer> b) {
                int cmp = Integer.compare(b.getValue(), a.getValue());
                return cmp != 0 ? cmp : a.getKey().compareToIgnoreCase(b.getKey());
            }
        });
        List<String> out = new ArrayList<>();
        for (int i = 0; i < Math.min(entries.size(), MAX_HINTS); i++) {
            out.add(entries.get(i).getKey());
        }
        return out;
    }

    private String joinLines(List<String> ids) {
        StringBuilder value = new StringBuilder();
        for (String id : ids) {
            if (value.length() > 0) value.append('\n');
            value.append(id);
        }
        return value.toString();
    }

    private void startLiveQuery(AppRecord record, List<String> ids, boolean queryInapp, boolean passiveCapture) {
        if (ids.isEmpty() && !passiveCapture) {
            Toast.makeText(this, "Informe ao menos um ID ou ative a captura passiva.", Toast.LENGTH_SHORT).show();
            return;
        }
        Intent target = getPackageManager().getLaunchIntentForPackage(record.packageName);
        if (target == null) {
            Toast.makeText(this, "Pacote sem Activity de launcher.", Toast.LENGTH_SHORT).show();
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
        } catch (JSONException e) {
            Toast.makeText(this, "Erro ao montar requisição: " + e.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    private void startBillingLaunch(String packageName, String productId, String productType,
                                    String basePlanId, String offerId) {
        Intent target = getPackageManager().getLaunchIntentForPackage(packageName);
        if (target == null) {
            Toast.makeText(this, "Pacote sem Activity de launcher.", Toast.LENGTH_SHORT).show();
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
            Toast.makeText(this, "Abrindo pagamento no Google Play…", Toast.LENGTH_SHORT).show();
        } catch (JSONException e) {
            Toast.makeText(this, "Erro ao preparar pagamento: " + e.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    private void sendBridgeRequest(JSONObject request, String requestId, String label,
                                   Intent target, boolean trackPendingResult) {
        String encoded = Base64.encodeToString(request.toString().getBytes(StandardCharsets.UTF_8),
                Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
        if (trackPendingResult) {
            SharedPreferences prefs = getSharedPreferences(LiveResultReceiver.PREFS, MODE_PRIVATE);
            prefs.edit()
                    .putString(LiveResultReceiver.KEY_PENDING_REQUEST_ID, requestId)
                    .remove(LiveResultReceiver.KEY_LAST_JSON)
                    .remove(LiveResultReceiver.KEY_LAST_REQUEST_ID)
                    .apply();
            lastDisplayedRequestId = "";
        }
        target.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        statusText.setText("Enviado para " + label + " via Frida…");
        Log.i(BRIDGE_TAG, "REQUEST:" + encoded);
        startActivity(target);
    }

    private List<String> parseProductIds(String raw) {
        Set<String> unique = new LinkedHashSet<>();
        for (String part : raw.split("[,\\s]+")) {
            String id = part.trim();
            if (id.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,99}")) unique.add(id);
            if (unique.size() >= 100) break;
        }
        return new ArrayList<>(unique);
    }

    static void deliverLiveResult(String json) {
        ScannerActivity activity = activeActivity.get();
        if (activity != null && !activity.isFinishing()) {
            activity.runOnUiThread(new Runnable() {
                @Override public void run() {
                    activity.refreshSavedCounts();
                    activity.showResultDialog(json);
                }
            });
        }
    }

    private void showSavedResultIfAny(boolean forceOpen) {
        refreshSavedCounts();
        SharedPreferences prefs = getSharedPreferences(LiveResultReceiver.PREFS, MODE_PRIVATE);
        String previous = prefs.getString(LiveResultReceiver.KEY_LAST_JSON, null);
        String pendingId = prefs.getString(LiveResultReceiver.KEY_PENDING_REQUEST_ID, "");
        String lastId = prefs.getString(LiveResultReceiver.KEY_LAST_REQUEST_ID, "");
        if (previous == null) return;
        if (forceOpen || ((pendingId.isEmpty() || pendingId.equals(lastId)) && !lastId.equals(lastDisplayedRequestId))) {
            showResultDialog(previous);
        }
    }

    private void showResultDialog(final String json) {
        dismissActiveDialog();

        ScrollView scroll = new ScrollView(this);
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(14), dp(10), dp(14), dp(10));
        scroll.addView(body);

        final StringBuilder plainDump = new StringBuilder();
        String dialogTitle = "Planos";

        try {
            JSONObject result = new JSONObject(json);
            String reqId = result.optString("requestId", "");
            if (!reqId.isEmpty()) lastDisplayedRequestId = reqId;
            final String packageName = result.optString("packageName", "desconhecido");
            int responseCode = result.optInt("responseCode", -1);
            JSONArray products = result.optJSONArray("products");
            int productCount = products == null ? 0 : products.length();

            dialogTitle = packageName;
            statusText.setText(packageName + ": " + productCount + " produto(s)");

            TextView summary = new TextView(this);
            summary.setText(productCount + " produto(s) encontrado(s) · toque em Pagar para abrir o checkout do Play");
            summary.setTextSize(12);
            summary.setTextColor(0xFF4B5563);
            summary.setPadding(0, 0, 0, dp(8));
            body.addView(summary);
            plainDump.append(packageName).append(" | code=").append(responseCode).append('\n');

            if (result.has("error") && !result.optString("error").isEmpty()) {
                addBanner(body, "Erro: " + result.optString("error"), 0xFFFEE2E2, 0xFF991B1B);
                plainDump.append("ERRO: ").append(result.optString("error")).append('\n');
            }

            JSONArray batchErrors = result.optJSONArray("batchErrors");
            if (batchErrors != null && batchErrors.length() > 0) {
                for (int i = 0; i < batchErrors.length(); i++) {
                    addBanner(body, "Lote: " + batchErrors.optString(i), 0xFFFEF3C7, 0xFF92400E);
                }
            }

            if (products == null || products.length() == 0) {
                TextView empty = new TextView(this);
                empty.setText("Nenhum ProductDetails retornado.");
                empty.setTextSize(13);
                empty.setTextColor(0xFF6B7280);
                body.addView(empty);
            } else {
                for (int i = 0; i < products.length(); i++) {
                    addProductCard(body, packageName, products.getJSONObject(i), plainDump);
                }
            }

            final JSONArray captured = result.optJSONArray("capturedIds");
            final JSONArray missing = result.optJSONArray("unreturnedIds");
            int extraCount = (missing != null ? missing.length() : 0);
            if (extraCount > 0 || (captured != null && captured.length() > 0)) {
                final TextView debugToggle = new TextView(this);
                debugToggle.setText("Detalhes técnicos ("
                        + (captured == null ? 0 : captured.length()) + " capturados, "
                        + extraCount + " sem retorno) · tocar para expandir");
                debugToggle.setTextSize(11);
                debugToggle.setTextColor(0xFF6B7280);
                debugToggle.setPadding(0, dp(6), 0, dp(4));
                debugToggle.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        StringBuilder details = new StringBuilder();
                        if (captured != null && captured.length() > 0) {
                            details.append("Capturados: ").append(joinJsonArray(captured)).append("\n\n");
                        }
                        if (missing != null && missing.length() > 0) {
                            details.append("Sem retorno: ").append(joinJsonArray(missing));
                        }
                        debugToggle.setText(details.toString());
                        debugToggle.setTextIsSelectable(true);
                    }
                });
                body.addView(debugToggle);
            }
        } catch (JSONException e) {
            addBanner(body, "JSON inválido: " + e.getMessage(), 0xFFFEE2E2, 0xFF991B1B);
        }

        activeDialog = new AlertDialog.Builder(this)
                .setTitle(dialogTitle)
                .setView(scroll)
                .setPositiveButton("Fechar", null)
                .setNeutralButton("Copiar JSON", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dialog, int which) {
                        copyToClipboard("PlanProbe JSON", json);
                    }
                })
                .setNegativeButton("Copiar resumo", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dialog, int which) {
                        copyToClipboard("PlanProbe Resumo", plainDump.toString());
                    }
                })
                .show();
    }

    private void addProductCard(LinearLayout parent, final String packageName, JSONObject product,
                                StringBuilder plainDump) throws JSONException {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(12), dp(10), dp(12), dp(8));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFFF3F4F6);
        bg.setCornerRadius(dp(8));
        bg.setStroke(1, 0xFFE5E7EB);
        card.setBackground(bg);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, dp(10));
        card.setLayoutParams(lp);

        final String pType = product.optString("productType", "subs");
        final String pid = product.optString("productId");
        String title = product.optString("title");

        TextView head = new TextView(this);
        head.setText(title.isEmpty() ? pid : title);
        head.setTextSize(14);
        head.setTypeface(Typeface.DEFAULT_BOLD);
        head.setTextColor(0xFF111827);
        head.setTextIsSelectable(true);
        card.addView(head);

        TextView sub = new TextView(this);
        sub.setText(pid + " · " + pType);
        sub.setTextSize(11);
        sub.setTextColor(0xFF6B7280);
        sub.setPadding(0, dp(1), 0, dp(8));
        sub.setTextIsSelectable(true);
        card.addView(sub);

        plainDump.append("\n[").append(pType).append("] ").append(pid);
        if (!title.isEmpty()) plainDump.append(" — ").append(title);
        plainDump.append('\n');

        JSONObject oneTime = product.optJSONObject("oneTimeOffer");
        if (oneTime != null) {
            String summary = "Compra única: " + oneTime.optString("price");
            addOfferRow(card, packageName, pid, pType, "", "", summary, "", false, null);
            plainDump.append("  ").append(summary).append('\n');
        }

        JSONArray offers = product.optJSONArray("offers");
        if (offers != null) {
            for (int j = 0; j < offers.length(); j++) {
                JSONObject offer = offers.getJSONObject(j);
                String basePlan = offer.optString("basePlanId", "");
                String offerId = offer.optString("offerId", "");
                boolean isTrial = offer.optBoolean("trial");
                String label = (offerId.isEmpty() ? "Padrão" : offerId)
                        + (basePlan.isEmpty() ? "" : " (" + basePlan + ")");
                String priceSummary = formatOfferSummary(offer);
                JSONArray tags = offer.optJSONArray("tags");
                String tagStr = (tags != null && tags.length() > 0) ? joinJsonArray(tags) : "";
                addOfferRow(card, packageName, pid, pType, basePlan, offerId, label, priceSummary, isTrial, tagStr);
                plainDump.append("  • ").append(label).append(" -> ").append(priceSummary).append('\n');
            }
        }

        parent.addView(card);
    }

    private void addOfferRow(LinearLayout card, final String packageName, final String productId,
                             final String productType, final String basePlanId, final String offerId,
                             String titleText, String priceText, boolean isTrial, String tags) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(8), dp(6), dp(8), dp(6));

        GradientDrawable rowBg = new GradientDrawable();
        rowBg.setColor(isTrial ? 0xFFECFDF5 : Color.WHITE);
        rowBg.setCornerRadius(dp(6));
        rowBg.setStroke(1, isTrial ? 0xFFA7F3D0 : 0xFFE5E7EB);
        row.setBackground(rowBg);

        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.setMargins(0, 0, 0, dp(6));
        row.setLayoutParams(rlp);

        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);

        TextView t1 = new TextView(this);
        t1.setText(titleText);
        t1.setTextSize(12);
        t1.setTypeface(Typeface.DEFAULT_BOLD);
        t1.setTextColor(isTrial ? 0xFF065F46 : 0xFF1F2937);
        left.addView(t1);

        if (priceText != null && !priceText.isEmpty()) {
            TextView t2 = new TextView(this);
            t2.setText(priceText);
            t2.setTextSize(12);
            t2.setTextColor(isTrial ? 0xFF047857 : 0xFF374151);
            left.addView(t2);
        }

        if (tags != null && !tags.isEmpty()) {
            TextView t3 = new TextView(this);
            t3.setText("tags: " + tags);
            t3.setTextSize(10);
            t3.setTextColor(0xFF6B7280);
            left.addView(t3);
        }

        row.addView(left, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Button payBtn = new Button(this);
        payBtn.setText("Pagar");
        payBtn.setAllCaps(false);
        payBtn.setTextSize(12);
        payBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                dismissActiveDialog();
                startBillingLaunch(packageName, productId, productType, basePlanId, offerId);
            }
        });
        row.addView(payBtn);

        card.addView(row);
    }

    private String formatOfferSummary(JSONObject offer) {
        JSONArray phases = offer.optJSONArray("phases");
        if (phases == null || phases.length() == 0) return "";
        if (offer.optBoolean("trial")) {
            return "GRÁTIS por " + formatPeriod(offer.optString("trialPeriod"))
                    + " · depois " + offer.optString("afterTrialPrice")
                    + (phases.length() > 1 ? " / " + formatPeriod(phases.optJSONObject(1).optString("period")) : "");
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < phases.length(); i++) {
            JSONObject ph = phases.optJSONObject(i);
            if (ph == null) continue;
            if (i > 0) sb.append(" -> ");
            int cycles = ph.optInt("cycleCount", 0);
            sb.append(ph.optString("price")).append(" / ").append(formatPeriod(ph.optString("period")));
            if (cycles > 0 && phases.length() > 1) {
                sb.append(" (").append(cycles).append("x)");
            }
        }
        return sb.toString();
    }

    private String formatPeriod(String iso) {
        if ("P1D".equals(iso)) return "1 dia";
        if ("P1W".equals(iso)) return "1 sem";
        if ("P1M".equals(iso)) return "1 mês";
        if ("P3M".equals(iso)) return "3 meses";
        if ("P6M".equals(iso)) return "6 meses";
        if ("P1Y".equals(iso)) return "1 ano";
        return iso == null ? "" : iso;
    }

    private void addBanner(LinearLayout parent, String text, int bgColor, int fgColor) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(12);
        tv.setTextColor(fgColor);
        tv.setTextIsSelectable(true);
        tv.setPadding(dp(10), dp(8), dp(10), dp(8));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(bgColor);
        bg.setCornerRadius(dp(6));
        tv.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, dp(8));
        tv.setLayoutParams(lp);
        parent.addView(tv);
    }

    private String joinJsonArray(JSONArray array) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < array.length(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(array.optString(i));
        }
        return sb.toString();
    }

    private void copyToClipboard(String label, String text) {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText(label, text));
            Toast.makeText(this, "Copiado.", Toast.LENGTH_SHORT).show();
        }
    }

    private void dismissActiveDialog() {
        if (activeDialog != null && activeDialog.isShowing()) {
            activeDialog.dismiss();
        }
        activeDialog = null;
    }

    @Override
    protected void onResume() {
        super.onResume();
        activeActivity = new WeakReference<>(this);
        showSavedResultIfAny(false);
    }

    @Override
    protected void onPause() {
        if (activeActivity.get() == this) activeActivity = new WeakReference<>(null);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        dismissActiveDialog();
        worker.shutdownNow();
        super.onDestroy();
    }
}
