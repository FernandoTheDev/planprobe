package com.kilocode.planprobe;

import android.content.pm.ApplicationInfo;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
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
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Extracts candidate Play Billing product IDs from an installed APK.
 *
 * <p>Play Billing has no client-side "list every product" API, so the scanner
 * collects plausible SKUs from DEX strings, Unity metadata and small text
 * assets. The bridge then asks Play about those candidates. The heuristics are
 * deliberately conservative: false positives cost a failed batch, false
 * negatives cost a missed plan.</p>
 */
public final class BillingScanner {
    public static final int MAX_HINTS = 80;
    private static final int MAX_DEX_BYTES = 64 * 1024 * 1024;
    private static final int MAX_ASSET_BYTES = 512 * 1024;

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
            "androidx", "firebase", "crashlytics", "analytics", "achievement", "acknowledge",
            "confirmation", "execution", "picker", "styling", "modifier", "current",
            "buffer", "dismiss", "transition", "animation", "delegate", "provider", "manager"
    ));

    /** Known IDs used by Google One, which builds its catalogue outside the APK. */
    private static final String[] GOOGLE_ONE_HINTS = {
            "g1.play.ai.pro", "g1.play.20tb", "g1.play.2tb.ai", "g1.2tb.ai.subs_variant",
            "g1.ai.pro", "g1.30tb", "g1.2tb.ai"
    };

    private BillingScanner() {
    }

    public static final class Result {
        public boolean billingClientReference;
        public boolean legacyBillingReference;
        public boolean incomplete;
        public String error;
        public final Map<String, Integer> hints = new HashMap<>();
        public final Set<String> assetHints = new LinkedHashSet<>();

        public List<String> topHints(int max) {
            List<Map.Entry<String, Integer>> entries = new ArrayList<>(hints.entrySet());
            Collections.sort(entries, new Comparator<Map.Entry<String, Integer>>() {
                @Override public int compare(Map.Entry<String, Integer> a, Map.Entry<String, Integer> b) {
                    int cmp = Integer.compare(b.getValue(), a.getValue());
                    return cmp != 0 ? cmp : a.getKey().compareToIgnoreCase(b.getKey());
                }
            });
            List<String> out = new ArrayList<>();
            for (int i = 0; i < Math.min(entries.size(), max); i++) out.add(entries.get(i).getKey());
            return out;
        }

        public String toJson() {
            JSONObject obj = new JSONObject();
            try {
                obj.put("billingClient", billingClientReference);
                obj.put("legacyBilling", legacyBillingReference);
                obj.put("incomplete", incomplete);
                if (error != null) obj.put("error", error);
                JSONObject hintsObj = new JSONObject();
                for (Map.Entry<String, Integer> entry : hints.entrySet()) {
                    hintsObj.put(entry.getKey(), entry.getValue());
                }
                obj.put("hints", hintsObj);
                JSONArray assets = new JSONArray();
                for (String id : assetHints) assets.put(id);
                obj.put("assets", assets);
            } catch (JSONException ignored) {
            }
            return obj.toString();
        }

        public static Result fromJson(String json) {
            Result result = new Result();
            try {
                JSONObject obj = new JSONObject(json);
                result.billingClientReference = obj.optBoolean("billingClient");
                result.legacyBillingReference = obj.optBoolean("legacyBilling");
                result.incomplete = obj.optBoolean("incomplete");
                result.error = obj.optString("error", null);
                JSONObject hintsObj = obj.optJSONObject("hints");
                if (hintsObj != null) {
                    java.util.Iterator<String> keys = hintsObj.keys();
                    while (keys.hasNext()) {
                        String key = keys.next();
                        result.hints.put(key, hintsObj.optInt(key, 1));
                    }
                }
                JSONArray assets = obj.optJSONArray("assets");
                if (assets != null) {
                    for (int i = 0; i < assets.length(); i++) result.assetHints.add(assets.optString(i));
                }
            } catch (JSONException ignored) {
                return null;
            }
            return result;
        }
    }

    public static Result scan(ApplicationInfo app) {
        Result result = new Result();
        List<String> paths = new ArrayList<>();
        if (app.sourceDir != null) paths.add(app.sourceDir);
        if (app.splitSourceDirs != null) Collections.addAll(paths, app.splitSourceDirs);
        if (paths.isEmpty()) {
            result.incomplete = true;
            result.error = "APK sem caminho de origem";
            return result;
        }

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
                        try (InputStream in = apk.getInputStream(entry)) {
                            bytes = readLimited(in, MAX_DEX_BYTES);
                        }
                        if (entry.getSize() > MAX_DEX_BYTES) result.incomplete = true;
                        inspectDex(bytes, result);
                    } else if ("assets/bin/Data/Managed/Metadata/global-metadata.dat".equals(name)) {
                        byte[] bytes;
                        try (InputStream in = apk.getInputStream(entry)) {
                            bytes = readLimited(in, MAX_DEX_BYTES);
                        }
                        inspectUnityMetadata(bytes, result);
                    } else if (isScannableAsset(name) && entry.getSize() <= MAX_ASSET_BYTES) {
                        byte[] bytes;
                        try (InputStream in = apk.getInputStream(entry)) {
                            bytes = readLimited(in, MAX_ASSET_BYTES);
                        }
                        inspectTextAsset(new String(bytes, StandardCharsets.UTF_8), result);
                    }
                }
            } catch (IOException | RuntimeException e) {
                result.incomplete = true;
                result.error = e.getClass().getSimpleName() + " ao ler APK";
            }
        }
        if (!foundDex) result.incomplete = true;
        return result;
    }

    /** Adds the known Google One IDs when the package asks for them. */
    public static void addKnownHints(String packageName, Result result) {
        if (!"com.google.android.apps.subscriptions.red".equals(packageName)) return;
        for (String id : GOOGLE_ONE_HINTS) addHint(result, id, 5, false);
    }

    private static boolean isScannableAsset(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.startsWith("assets/") || lower.startsWith("res/raw/")) {
            return lower.endsWith(".json") || lower.endsWith(".xml") || lower.endsWith(".txt")
                    || lower.endsWith(".properties") || lower.endsWith(".cfg") || lower.endsWith(".conf")
                    || (lower.startsWith("res/raw/") && !lower.contains("."));
        }
        return false;
    }

    private static void inspectTextAsset(String text, Result result) {
        Matcher kv = CONTEXT_KV.matcher(text);
        while (kv.find()) {
            String candidate = kv.group(1);
            if (candidate != null && scoreProductId(candidate, true) > 0) {
                addHint(result, candidate, 5, true);
            }
        }
    }

    private static byte[] readLimited(InputStream in, int limit) throws IOException {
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

    private static void inspectDex(byte[] bytes, Result result) {
        if (bytes.length < 112 || bytes[0] != 'd' || bytes[1] != 'e' || bytes[2] != 'x' || bytes[3] != '\n') {
            result.incomplete = true;
            return;
        }
        ByteBuffer dex = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        long count = unsignedInt(dex, 56);
        long offset = unsignedInt(dex, 60);
        if (count > 1_000_000 || offset > bytes.length || count * 4 > bytes.length - offset) {
            result.incomplete = true;
            return;
        }
        for (int i = 0; i < (int) count; i++) {
            long stringOffset = unsignedInt(dex, (int) offset + i * 4);
            if (stringOffset >= bytes.length) {
                result.incomplete = true;
                continue;
            }
            String value = readDexString(bytes, (int) stringOffset);
            if (value == null || value.isEmpty()) continue;
            String lower = value.toLowerCase(Locale.ROOT);
            if (value.contains("Lcom/android/billingclient/api/BillingClient;")
                    || value.contains("Lcom/android/billingclient/api/BillingClientImpl;")
                    || value.contains("com/android/billingclient/api/")) result.billingClientReference = true;
            if (lower.contains("com/android/vending/billing/iinappbillingservice")) result.legacyBillingReference = true;
            int score = scoreProductId(value, false);
            if (score > 0) addHint(result, value, score, false);
        }
    }

    private static void inspectUnityMetadata(byte[] bytes, Result result) {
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
                if (score >= 3) addHint(result, value, score, false);
            }
            cursor = zero + 1;
        }
    }

    private static void addHint(Result result, String id, int score, boolean fromAsset) {
        if (fromAsset) result.assetHints.add(id);
        Integer current = result.hints.get(id);
        if (current != null) {
            if (score > current) result.hints.put(id, score);
            return;
        }
        if (result.hints.size() < MAX_HINTS * 2) result.hints.put(id, score);
    }

    private static long unsignedInt(ByteBuffer buffer, int offset) {
        if (offset < 0 || offset + 4 > buffer.limit()) return Long.MAX_VALUE;
        return buffer.getInt(offset) & 0xffffffffL;
    }

    private static String readDexString(byte[] bytes, int offset) {
        int[] cursor = {offset};
        if (readUleb128(bytes, cursor) < 0) return null;
        int start = cursor[0];
        while (cursor[0] < bytes.length && bytes[cursor[0]] != 0) cursor[0]++;
        int length = cursor[0] - start;
        if (cursor[0] == bytes.length || length == 0 || length > 4096) return null;
        return new String(bytes, start, length, StandardCharsets.UTF_8);
    }

    private static int readUleb128(byte[] bytes, int[] cursor) {
        int result = 0;
        for (int shift = 0; shift < 35 && cursor[0] < bytes.length; shift += 7) {
            int value = bytes[cursor[0]++] & 0xff;
            result |= (value & 0x7f) << shift;
            if ((value & 0x80) == 0) return result;
        }
        return -1;
    }

    private static int scoreProductId(String value, boolean fromAsset) {
        if (value.length() < 3 || value.length() > 100) return 0;
        if (fromAsset ? !ASSET_PRODUCT_ID.matcher(value).matches() : !PRODUCT_ID.matcher(value).matches()) return 0;
        if (VERSION_LIKE.matcher(value).matches()) return 0;

        boolean hasLetter = false;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c >= 'a' && c <= 'z') {
                hasLetter = true;
                break;
            }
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
}
