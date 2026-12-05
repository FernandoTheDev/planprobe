package com.kilocode.planprobe;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;

public final class LiveResultReceiver extends BroadcastReceiver {
    private static final String ACTION = "com.kilocode.planprobe.LIVE_RESULT";
    static final String PREFS = "live-results";
    static final String KEY_LAST_JSON = "last_json";
    static final String KEY_LAST_REQUEST_ID = "last_request_id";
    static final String KEY_PENDING_REQUEST_ID = "pending_request_id";
    static final String DUMP_PREFIX = "dump_";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !ACTION.equals(intent.getAction())) return;
        String json = intent.getStringExtra("result_json");
        if (json == null) {
            String encoded = intent.getStringExtra("result_b64");
            if (encoded != null) {
                try {
                    json = new String(Base64.decode(encoded, Base64.DEFAULT), StandardCharsets.UTF_8);
                } catch (IllegalArgumentException ignored) {
                    return;
                }
            }
        }
        if (json == null || json.length() > 2_000_000) return;

        String incomingId;
        String packageName;
        int productCount = 0;
        try {
            JSONObject obj = new JSONObject(json);
            incomingId = obj.optString("requestId", "");
            packageName = obj.optString("packageName", "");
            JSONArray products = obj.optJSONArray("products");
            if (products != null) productCount = products.length();
        } catch (JSONException ignored) {
            return;
        }

        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String pendingId = prefs.getString(KEY_PENDING_REQUEST_ID, "");
        if (!pendingId.isEmpty() && !incomingId.isEmpty() && !pendingId.equals(incomingId)) {
            return;
        }

        SharedPreferences.Editor editor = prefs.edit()
                .putString(KEY_LAST_JSON, json)
                .putString(KEY_LAST_REQUEST_ID, incomingId);
        if (!packageName.isEmpty() && (productCount > 0 || !prefs.contains(DUMP_PREFIX + packageName))) {
            editor.putString(DUMP_PREFIX + packageName, json);
        }
        editor.apply();
        ScannerActivity.deliverLiveResult(json);
    }
}
