package euromsg.com.euromobileandroid.utils;

import android.app.usage.UsageStatsManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.PowerManager;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.net.MalformedURLException;
import java.net.UnknownServiceException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLPeerUnverifiedException;

import euromsg.com.euromobileandroid.EuroMobileManager;
import euromsg.com.euromobileandroid.connection.EuroApiService;
import euromsg.com.euromobileandroid.connection.GraylogApiClient;
import euromsg.com.euromobileandroid.model.GraylogModel;
import retrofit2.Response;

/**
 * Reports push images that could not be shown on the device.
 * <p>
 * Every failure is persisted before it is sent and removed only after Graylog accepts it,
 * so failures caused by a dead network are delivered on a later push or app start.
 * <p>
 * Messages are single-line {@code key=value} pairs so they can be split with a Graylog extractor:
 * {@code [PUSH_IMAGE] category=NETWORK pushId=... reason="..." url=... error=java.net.SocketTimeoutException ...}
 */
public final class PushImageLogger {

    /** The image or its URL is the problem (invalid URL, 4xx, unsupported or corrupt file). */
    public static final String CONTENT = "CONTENT";
    /** The image host answered with an error (5xx, certificate). */
    public static final String SERVER = "SERVER";
    /** The device could not reach the image host (offline, timeout, DNS). */
    public static final String NETWORK = "NETWORK";
    /** The image was downloaded but the SDK or the device could not use it. */
    public static final String SDK_DEVICE = "SDK_DEVICE";
    public static final String UNKNOWN = "UNKNOWN";

    private static final String LOG_TAG = "PushImageLogger";
    private static final String PREFIX = "[PUSH_IMAGE]";
    private static final String PREFS_NAME = "euromsg_push_image_logs";
    private static final String PENDING_KEY = "pending";
    private static final int MAX_PENDING = 50;
    private static final long MAX_PENDING_AGE_MS = 7L * 24 * 60 * 60 * 1000;

    private static final Object LOCK = new Object();
    // A single thread keeps flushes ordered and keeps a log from being sent twice in parallel.
    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor();

    private PushImageLogger() {
    }

    public static void report(Context context, String category, String reason, String url,
                              String pushId, Map<String, String> details) {
        try {
            Context appContext = context.getApplicationContext() != null ? context.getApplicationContext() : context;
            String logId = UUID.randomUUID().toString();

            Map<String, String> fields = new LinkedHashMap<>();
            fields.put("category", category);
            fields.put("pushId", pushId == null ? "nil" : pushId);
            fields.put("reason", reason);
            fields.put("url", url == null ? "nil" : url);
            if (details != null) {
                fields.putAll(details);
            }
            fields.putAll(deviceState(appContext));
            fields.put("occurredAt", isoNow());
            fields.put("logId", logId);

            StringBuilder message = new StringBuilder(PREFIX);
            for (Map.Entry<String, String> field : fields.entrySet()) {
                message.append(' ').append(format(field.getKey(), field.getValue()));
            }
            Log.e(LOG_TAG, message.toString());

            StackTraceElement element = new Throwable().getStackTrace()[1];
            JSONObject entry = new JSONObject();
            entry.put("id", logId);
            entry.put("message", message.toString());
            entry.put("place", element.getClassName() + "/" + element.getMethodName() + "/" + element.getLineNumber());
            entry.put("createdAt", System.currentTimeMillis());

            synchronized (LOCK) {
                JSONArray pending = loadPending(appContext);
                pending.put(entry);
                while (pending.length() > MAX_PENDING) {
                    pending.remove(0);
                }
                savePending(appContext, pending);
            }

            flushPending(appContext);
        } catch (Exception e) {
            Log.e(LOG_TAG, "Push image failure could not be reported: " + e.getMessage());
        }
    }

    /**
     * Sends failures that could not be delivered before. Safe to call often:
     * it does nothing when there is nothing pending.
     */
    public static void flushPending(Context context) {
        if (context == null) {
            return;
        }
        final Context appContext = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        EXECUTOR.execute(() -> {
            try {
                flush(appContext);
            } catch (Exception e) {
                Log.e(LOG_TAG, "Pending push image logs could not be sent: " + e.getMessage());
            }
        });
    }

    private static void flush(Context context) throws Exception {
        JSONArray pending;
        synchronized (LOCK) {
            pending = loadPending(context);
        }
        if (pending.length() == 0) {
            return;
        }

        if (!LogUtils.shouldSendLog(context)) {
            synchronized (LOCK) {
                savePending(context, new JSONArray());
            }
            return;
        }

        EuroMobileManager manager = EuroMobileManager.getInstance();
        if (manager == null) {
            manager = EuroMobileManager.init(context);
        }
        if (manager == null || GraylogApiClient.getClient() == null) {
            return;
        }
        EuroApiService apiService = GraylogApiClient.getClient().create(EuroApiService.class);

        long now = System.currentTimeMillis();
        for (int i = 0; i < pending.length(); i++) {
            JSONObject entry = pending.getJSONObject(i);
            String id = entry.getString("id");
            long createdAt = entry.optLong("createdAt", 0);
            boolean done;
            if (now - createdAt > MAX_PENDING_AGE_MS) {
                done = true;
            } else {
                String message = entry.getString("message");
                long delaySec = (now - createdAt) / 1000;
                if (delaySec > 60) {
                    message += " deliveredLateSec=" + delaySec;
                }
                GraylogModel model = manager.createGraylogModel("e", message, entry.optString("place"));
                try {
                    Response<Void> response = apiService.sendLogToGraylog(model).execute();
                    done = response.isSuccessful();
                } catch (IOException e) {
                    done = false;
                }
            }
            if (done) {
                synchronized (LOCK) {
                    JSONArray current = loadPending(context);
                    JSONArray remaining = new JSONArray();
                    for (int j = 0; j < current.length(); j++) {
                        JSONObject item = current.getJSONObject(j);
                        if (!id.equals(item.optString("id"))) {
                            remaining.put(item);
                        }
                    }
                    savePending(context, remaining);
                }
            }
        }
    }

    private static JSONArray loadPending(Context context) {
        String json = prefs(context).getString(PENDING_KEY, "[]");
        try {
            return new JSONArray(json);
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    private static void savePending(Context context, JSONArray pending) {
        prefs(context).edit().putString(PENDING_KEY, pending.toString()).commit();
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    private static String format(String key, String value) {
        if (value == null) {
            value = "nil";
        }
        if (value.isEmpty() || value.matches(".*[\\s\"].*")) {
            return key + "=\"" + value.replace('"', '\'') + "\"";
        }
        return key + "=" + value;
    }

    private static String isoNow() {
        SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
        format.setTimeZone(TimeZone.getTimeZone("UTC"));
        return format.format(new Date());
    }

    /**
     * Network type and the power states that block background network access
     * (Doze, Data Saver, restricted standby bucket).
     */
    private static Map<String, String> deviceState(Context context) {
        Map<String, String> state = new LinkedHashMap<>();
        try {
            ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            Network network = cm != null ? cm.getActiveNetwork() : null;
            NetworkCapabilities capabilities = network != null ? cm.getNetworkCapabilities(network) : null;
            String type = "none";
            if (capabilities != null) {
                if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                    type = "wifi";
                } else if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
                    type = "cellular";
                } else if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) {
                    type = "ethernet";
                } else if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                    type = "vpn";
                } else {
                    type = "other";
                }
                state.put("network", type);
                state.put("networkValidated", String.valueOf(
                        capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)));
                state.put("metered", String.valueOf(cm.isActiveNetworkMetered()));
            } else {
                state.put("network", type);
            }
            if (cm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                state.put("dataSaver", String.valueOf(
                        cm.getRestrictBackgroundStatus() == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED));
            }
        } catch (Exception e) {
            state.put("network", "unknown");
        }
        try {
            PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                state.put("deviceIdle", String.valueOf(pm.isDeviceIdleMode()));
                state.put("powerSave", String.valueOf(pm.isPowerSaveMode()));
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                UsageStatsManager usm = (UsageStatsManager) context.getSystemService(Context.USAGE_STATS_SERVICE);
                if (usm != null) {
                    state.put("standbyBucket", String.valueOf(usm.getAppStandbyBucket()));
                }
            }
        } catch (Exception ignored) {
        }
        return state;
    }

    public static String categoryForHttpStatus(int statusCode) {
        return statusCode >= 500 ? SERVER : CONTENT;
    }

    public static String categoryFor(Throwable t) {
        if (t instanceof MalformedURLException || t instanceof FileNotFoundException
                || t instanceof UnknownServiceException) {
            // UnknownServiceException: cleartext http blocked by the network security config.
            return CONTENT;
        }
        if (t instanceof SSLHandshakeException || t instanceof SSLPeerUnverifiedException) {
            return SERVER;
        }
        if (t instanceof OutOfMemoryError) {
            return SDK_DEVICE;
        }
        if (t instanceof IOException) {
            return NETWORK;
        }
        return UNKNOWN;
    }

    public static Map<String, String> errorDetails(Throwable t) {
        Map<String, String> details = new LinkedHashMap<>();
        details.put("error", t.getClass().getName());
        details.put("errorDescription", String.valueOf(t.getMessage()));
        return details;
    }
}
