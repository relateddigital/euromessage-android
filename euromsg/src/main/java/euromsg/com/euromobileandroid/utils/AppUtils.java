package euromsg.com.euromobileandroid.utils;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.res.Resources;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.StrictMode;
import android.telephony.TelephonyManager;
import android.util.Log;

import androidx.core.content.PermissionChecker;
import androidx.fragment.app.Fragment;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.RandomAccessFile;

import java.net.HttpURLConnection;
import java.net.URL;

import java.net.URLConnection;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;
import java.util.TimeZone;
import java.util.UUID;

import euromsg.com.euromobileandroid.Constants;
import euromsg.com.euromobileandroid.model.Message;

public final class AppUtils {

    private static String sID = null;
    private static final String INSTALLATION = "INSTALLATION";

    /**
     * Returns the installation id of the device.
     * <p>
     * New installations get a random id which is stored in the app's private files directory only.
     * Nothing is written to the shared external storage anymore. For installations that already have
     * the legacy {@code Download/Euromessage} file (and still have the storage permission) the id in
     * that file is used so existing users keep their id; it is also copied to the private file so it
     * survives if the permission is revoked later.
     */
    public synchronized static String id(Context context) {
        if (sID == null) {
            String legacyId = null;
            try {
                legacyId = readLegacyIdFromExternalStorage(context);
            } catch (Exception e) {
                e.printStackTrace();
            }

            File installation = new File(context.getFilesDir(), INSTALLATION);
            try {
                if (legacyId != null) {
                    try {
                        if (!installation.exists() || !legacyId.equals(readInstallationFile(context, installation))) {
                            writeInstallationFile(installation, legacyId);
                        }
                    } catch (Exception e) {
                        // Copying is best effort, the legacy id is still used.
                        e.printStackTrace();
                    }
                    sID = legacyId;
                } else {
                    if (!installation.exists()) {
                        writeInstallationFile(installation);
                    }
                    sID = readInstallationFile(context, installation);
                }
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }
        return sID;
    }

    private static String readInstallationFile(Context context, File installation) throws IOException {
        RandomAccessFile f = null;
        try {
            f = new RandomAccessFile(installation, "r");
            byte[] bytes = new byte[(int) f.length()];
            f.readFully(bytes);
            return new String(bytes);
        } finally {
            if (f != null) {
                try {
                    f.close();
                } catch (IOException e) {
                    Log.e("Error", e.toString());
                }
            }
        }
    }

    private static void writeInstallationFile(File installation)
            throws IOException {
        writeInstallationFile(installation, UUID.randomUUID().toString());
    }

    private static void writeInstallationFile(File installation, String id)
            throws IOException {
        FileOutputStream out = new FileOutputStream(installation);
        try {
            out.write(id.getBytes());
        } finally {
            out.close();
        }
    }

    public static String appVersion(Context context) {
        try {
            PackageInfo pInfo = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            return pInfo.versionName;
        } catch (Exception e) {
            EuroLogger.debugLog("Version Name Error : " + e.toString());

        }
        return null;
    }

    @SuppressLint("WrongConstant")
    private static boolean hasReadPhoneStatePermission(Context context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            return PermissionChecker.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED;
        }
        return true;
    }

    private static void askForReadPhoneStatePermission(Fragment fragment, int requestCode) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            if (hasReadPhoneStatePermission(fragment.getContext())) {
                return;
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                fragment.requestPermissions(new String[]{Manifest.permission.READ_PHONE_STATE}, requestCode);
            }
        }
    }

    public static Bitmap getBitMapFromUri(Context context, String photoUrl) {
        return getBitMapFromUri(context, photoUrl, null);
    }

    public static Bitmap getBitMapFromUri(Context context, String photoUrl, String pushId) {
        if (photoUrl == null || photoUrl.trim().isEmpty()) {
            return null;
        }

        Bitmap image = null;
        String category = null;
        String reason = null;
        Map<String, String> details = new LinkedHashMap<>();
        long startTime = System.currentTimeMillis();
        URLConnection connection = null;
        try {
            AppUtils.setThreadPool();
            URL url = new URL(photoUrl);
            connection = url.openConnection();
            connection.setConnectTimeout(30000); // 30 sec
            connection.setReadTimeout(30000); // 30 sec

            int statusCode = -1;
            if (connection instanceof HttpURLConnection) {
                statusCode = ((HttpURLConnection) connection).getResponseCode();
            }
            details.put("httpStatus", String.valueOf(statusCode));
            details.put("contentType", String.valueOf(connection.getContentType()));
            details.put("bytes", String.valueOf(connection.getContentLength()));
            if (statusCode >= 400) {
                category = PushImageLogger.categoryForHttpStatus(statusCode);
                reason = "download returned HTTP " + statusCode;
            } else {
                image = BitmapFactory.decodeStream(connection.getInputStream());
                if (image == null) {
                    category = PushImageLogger.CONTENT;
                    reason = "downloaded data could not be decoded as an image";
                }
            }
        } catch (Throwable t) {
            image = null;
            category = PushImageLogger.categoryFor(t);
            reason = "download failed";
            details.putAll(PushImageLogger.errorDetails(t));
        } finally {
            if (connection instanceof HttpURLConnection) {
                ((HttpURLConnection) connection).disconnect();
            }
        }

        if (category != null) {
            details.put("elapsedMs", String.valueOf(System.currentTimeMillis() - startTime));
            PushImageLogger.report(context, category, reason, photoUrl, pushId, details);
        }
        return image;
    }

    public static String deviceUDID(Context context) {
        return id(context);
    }

    public static String osVersion() {
        return Build.VERSION.RELEASE;
    }

    public static String osType() {
        return "Android";
    }

    public static String deviceName() {
        String manufacturer = Build.MANUFACTURER;
        String model = Build.MODEL;
        if (model.startsWith(manufacturer)) {
            return model;
        } else {
            return manufacturer + " " + model;
        }
    }

    public static String carrier(Context context) {
        TelephonyManager manager = (TelephonyManager) context
                .getSystemService(Context.TELEPHONY_SERVICE);
        return manager.getNetworkOperator();
    }

    public static String local(Context context) {
        return context.getResources().getConfiguration().locale.getLanguage();
    }

    public static String deviceType() {
        return android.os.Build.MANUFACTURER + " : " + android.os.Build.MODEL;
    }

    public static String getAppLabel(Context pContext, String defaultText) {
        PackageManager lPackageManager = pContext.getPackageManager();
        ApplicationInfo lApplicationInfo = null;
        try {
            lApplicationInfo = lPackageManager.getApplicationInfo(pContext.getApplicationInfo().packageName, 0);
        } catch (final PackageManager.NameNotFoundException e) {
            e.printStackTrace();
        }
        return (String) (lApplicationInfo != null ? lPackageManager.getApplicationLabel(lApplicationInfo) : defaultText);
    }

    public static Intent getLaunchIntent(Context context, Message message) {

        PackageManager packageManager = context.getPackageManager();
        Intent intent = packageManager.getLaunchIntentForPackage(context.getPackageName());
        ComponentName componentName = intent.getComponent();
        Intent notificationIntent = Intent.makeRestartActivityTask(componentName);
        notificationIntent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        notificationIntent.putExtra("message", message);
        return notificationIntent;
    }

    public static String getApplicationName(Context context) {
        ApplicationInfo applicationInfo = context.getApplicationInfo();
        int stringId = applicationInfo.labelRes;
        return stringId == 0 ? applicationInfo.nonLocalizedLabel.toString() : context.getString(stringId);
    }

    public static void setThreadPool() {
        StrictMode.ThreadPolicy policy = new StrictMode.ThreadPolicy.Builder().permitAll().build();
        StrictMode.setThreadPolicy(policy);
    }

    public static Uri getSound(Context context, String sound) {
        int id = context.getResources().getIdentifier(sound, "raw", context.getPackageName());
        if (id != 0) {
            return Uri.parse(ContentResolver.SCHEME_ANDROID_RESOURCE + "://" + context.getPackageName() + "/" + id);
        } else {
            return RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION);
        }
    }

    public static String getCurrentDateString() {
        SimpleDateFormat dateFormat = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss");
        return dateFormat.format(new Date());
    }

    public static String getCurrentTurkeyDateString(Context context) {
        try {
            SimpleDateFormat dateFormat = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss");
            TimeZone tzTurkey = TimeZone.getTimeZone("Turkey");
            dateFormat.setTimeZone(tzTurkey);
            return dateFormat.format(new Date());
        } catch (Exception e) {
            EuroLogger.debugLog("Turkey timezone error : " + e.toString());
            return getCurrentDateString();
        }
    }

    /**
     * Legacy support only: reads the id that older SDK versions stored in Download/Euromessage.
     * This method never creates or modifies any file on the external storage.
     *
     * @return the legacy id, or null if there is none or the storage is not accessible
     */
    @SuppressWarnings("deprecation")
    private static String readLegacyIdFromExternalStorage(Context context) throws IOException {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (!Environment.isExternalStorageManager()) {
                return null;
            }
        } else {
            PackageManager pm = context.getPackageManager();
            if (pm.checkPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE, context.getPackageName())
                    != PackageManager.PERMISSION_GRANTED ||
                    pm.checkPermission(Manifest.permission.READ_EXTERNAL_STORAGE, context.getPackageName())
                            != PackageManager.PERMISSION_GRANTED) {
                return null;
            }
        }

        if (!Environment.MEDIA_MOUNTED.equals(Environment.getExternalStorageState())) {
            return null;
        }

        File file = new File(Environment.getExternalStorageDirectory().getAbsolutePath() + "/Download/", "Euromessage");
        if (!file.isFile() || !file.canRead()) {
            return null;
        }

        BufferedReader reader = null;
        try {
            reader = new BufferedReader(new InputStreamReader(new FileInputStream(file)));
            StringBuilder sb = new StringBuilder();
            String line = reader.readLine();
            while (line != null) {
                sb.append(line);
                line = reader.readLine();
            }
            String id = sb.toString().trim();
            return id.isEmpty() ? null : id;
        } finally {
            if (reader != null) {
                reader.close();
            }
        }
    }

    public static boolean isResourceAvailable(Context context, int resId) {
        if (context != null) {
            try {
                return context.getResources().getResourceName(resId) != null;
            } catch (Resources.NotFoundException ignore) {
                ignore.printStackTrace();
            }
        }
        return false;
    }

    public static boolean isDateDifferenceGreaterThan(String date1, String date2, int thresholdDay) {
        boolean result = true;
        SimpleDateFormat dateFormat = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss");
        try {
            Date dateRecent = dateFormat.parse(date1);
            Date dateFar = dateFormat.parse(date2);
            if((dateRecent.getTime() - dateFar.getTime()) <= thresholdDay*24*60*60*1000) {
                result = false;
            }
        } catch (Exception e) {
            e.printStackTrace();
            return true;
        }

        return result;
    }

    public static String getNotificationChannelId(Context context, boolean isNew) {
        String oldChannelId = SharedPreference.getString(context, Constants.NOTIFICATION_CHANNEL_ID_KEY);
        String newChannelId = oldChannelId;
        if(isNew) {
            while(newChannelId.equals(oldChannelId)) {
                newChannelId = String.valueOf(new Random().nextInt(100000));
            }
        }

        if(newChannelId.isEmpty()) {
            newChannelId = String.valueOf(new Random().nextInt(100000));
        }

        SharedPreference.saveString(context, Constants.NOTIFICATION_CHANNEL_ID_KEY, newChannelId);

        return newChannelId;
    }

    public static Intent getStartActivityIntent(Context context, Message pushMessage) {
        String intentStr = SharedPreference.getString(context, Constants.INTENT_NAME);

        Intent intent;
        if (!intentStr.isEmpty()) {
            try {
                intent = new Intent(context, Class.forName(intentStr));
                intent.putExtra("message", pushMessage);
            } catch (Exception e) {
                Log.e("PushClick : ", "The class could not be found!");
                intent = AppUtils.getLaunchIntent(context, pushMessage);
            }

        } else {
            intent = getLaunchIntent(context, pushMessage);
        }

        intent.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);

        return intent;
    }
}