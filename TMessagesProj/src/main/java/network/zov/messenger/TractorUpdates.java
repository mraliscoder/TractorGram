package network.zov.messenger;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.os.Build;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONException;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.NotificationCenter;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;

import javax.net.ssl.HttpsURLConnection;

public final class TractorUpdates {
    private static final String API = "https://api.github.com/repos/mraliscoder/TractorGram/releases?per_page=20";
    private static final long RETRY_MILLIS = 60 * 60 * 1000L;
    private static final long CHECK_INTERVAL_MILLIS = 24 * RETRY_MILLIS;
    private static final long MANUAL_INTERVAL_MILLIS = 30_000;
    private static final int TIMEOUT_MILLIS = 8_000;
    private static final String AUTO = "automatic";
    private static final String NEXT_CHECK = "nextCheck";
    private static final String DEFERRED_CODE = "deferredCode";
    private static final String DEFERRED_AT = "deferredAt";
    private static final String OFFER_TAG = "offerTag";
    private static final String OFFER_NOTES = "offerNotes";
    private static final String OFFER_DIGEST = "offerDigest";
    private static final String OFFER_SIZE = "offerSize";

    // Check and UI state are confined to the main thread. The worker only handles the request.
    private static boolean checking;
    private static long lastRequestElapsed = -MANUAL_INTERVAL_MILLIS;
    private static boolean lastCheckFailed;
    private static Callback waitingManualCheck;
    private static TractorRelease latest;
    private static boolean loadedOffer;
    private static TractorRelease manualOffer;

    private TractorUpdates() {
    }

    public interface Callback {
        void completed(TractorRelease release, boolean failed);
    }

    public static boolean isEnabled() {
        ApplicationLoader app = ApplicationLoader.applicationLoaderInstance;
        return app != null && app.usesTractorGramUpdates();
    }

    private static SharedPreferences preferences() {
        return ApplicationLoader.applicationContext.getSharedPreferences("tractorgram_updates", Context.MODE_PRIVATE);
    }

    public static boolean isAutomatic() {
        return preferences().getBoolean(AUTO, true);
    }

    public static void setAutomatic(boolean enabled) {
        preferences().edit().putBoolean(AUTO, enabled).apply();
        notifyChanged();
    }

    public static TractorRelease offer() {
        if (manualOffer != null) {
            return manualOffer;
        }
        if (!isAutomatic()) {
            return null;
        }
        loadOffer();
        SharedPreferences prefs = preferences();
        return latest != null && TractorRelease.offerAutomatically(latest.versionCode, prefs.getInt(DEFERRED_CODE, 0),
                prefs.getLong(DEFERRED_AT, 0), System.currentTimeMillis()) ? latest : null;
    }

    public static void showManually(TractorRelease release) {
        manualOffer = release;
        notifyChanged();
    }

    public static void defer(TractorRelease release) {
        long now = System.currentTimeMillis();
        manualOffer = null;
        preferences().edit().putInt(DEFERRED_CODE, release.versionCode).putLong(DEFERRED_AT, now).apply();
        notifyChanged();
    }

    static void notifyChanged() {
        NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.tractorUpdateStateChanged);
    }

    private static void loadOffer() {
        if (loadedOffer) {
            return;
        }
        loadedOffer = true;
        Context context = ApplicationLoader.applicationContext;
        SharedPreferences prefs = preferences();
        try {
            int installedCode = context.getPackageManager().getPackageInfo(context.getPackageName(), 0).versionCode;
            latest = TractorRelease.restore(prefs.getString(OFFER_TAG, ""), prefs.getString(OFFER_NOTES, ""),
                    prefs.getString(OFFER_DIGEST, ""), prefs.getLong(OFFER_SIZE, 0), installedCode);
        } catch (PackageManager.NameNotFoundException ignored) {
        }
    }

    private static void storeOffer(TractorRelease release) {
        latest = release;
        loadedOffer = true;
        if (manualOffer != null) {
            manualOffer = release;
        }
        SharedPreferences.Editor editor = preferences().edit().putLong(NEXT_CHECK, System.currentTimeMillis() + CHECK_INTERVAL_MILLIS);
        if (release == null) {
            editor.remove(OFFER_TAG).remove(OFFER_NOTES).remove(OFFER_DIGEST).remove(OFFER_SIZE);
        } else {
            editor.putString(OFFER_TAG, release.pageUrl.substring(release.pageUrl.lastIndexOf('/') + 1))
                    .putString(OFFER_NOTES, release.notes).putString(OFFER_DIGEST, release.apkSha256)
                    .putLong(OFFER_SIZE, release.apkSize);
        }
        editor.apply();
        notifyChanged();
    }

    public static void check(boolean manual, Callback callback) {
        if (!isEnabled()) {
            return;
        }
        long now = System.currentTimeMillis();
        long next = preferences().getLong(NEXT_CHECK, 0);
        if (!manual && !automaticCheckDue(isAutomatic(), next, now)) {
            return;
        }
        long elapsedNow = SystemClock.elapsedRealtime();
        if (checking) {
            if (manual) {
                waitingManualCheck = callback;
            }
            return;
        }
        if (elapsedNow - lastRequestElapsed < MANUAL_INTERVAL_MILLIS) {
            if (manual) {
                callback.completed(lastCheckFailed ? null : latest, lastCheckFailed);
            }
            return;
        }

        checking = true;
        lastRequestElapsed = elapsedNow;
        preferences().edit().putLong(NEXT_CHECK, now + RETRY_MILLIS).apply();
        new Thread(() -> {
            TractorRelease release = null;
            boolean failed = false;
            try {
                release = findRelease();
            } catch (IOException | JSONException | PackageManager.NameNotFoundException e) {
                failed = true;
            }
            TractorRelease result = release;
            boolean error = failed;
            AndroidUtilities.runOnUIThread(() -> {
                checking = false;
                lastCheckFailed = error;
                if (!error) {
                    storeOffer(result);
                }
                Callback queued = waitingManualCheck;
                waitingManualCheck = null;
                if (queued != null) {
                    queued.completed(result, error);
                }
                if (callback != null) {
                    callback.completed(result, error);
                }
            });
        }, "TractorGramReleaseCheck").start();
    }

    static boolean automaticCheckDue(boolean enabled, long next, long now) {
        return enabled && (next <= now || next - now > CHECK_INTERVAL_MILLIS);
    }

    @SuppressWarnings("deprecation")
    private static TractorRelease findRelease() throws IOException, JSONException, PackageManager.NameNotFoundException {
        Context context = ApplicationLoader.applicationContext;
        PackageInfo installed = context.getPackageManager().getPackageInfo(context.getPackageName(), signingFlags());
        Signature[] signers = signers(installed);
        if (signers == null || signers.length != 1) {
            return null;
        }
        long deadline = SystemClock.elapsedRealtime() + 20_000;
        byte[] body = fetch(new URL(API), 2 * 1024 * 1024, false, deadline);
        JSONArray releases = new JSONArray(new String(body, StandardCharsets.UTF_8));
        return TractorRelease.find(releases, context.getPackageName(), installed.versionCode, Build.VERSION.SDK_INT,
                Build.SUPPORTED_ABIS, TractorRelease.sha256(signers[0].toByteArray()),
                url -> fetch(new URL(url), 16 * 1024, true, deadline));
    }

    @SuppressWarnings("deprecation")
    static int signingFlags() {
        return Build.VERSION.SDK_INT >= 28 ? PackageManager.GET_SIGNING_CERTIFICATES : PackageManager.GET_SIGNATURES;
    }

    @SuppressWarnings("deprecation")
    static Signature[] signers(PackageInfo info) {
        if (Build.VERSION.SDK_INT >= 28) {
            return info.signingInfo == null ? null : info.signingInfo.getApkContentsSigners();
        }
        return info.signatures;
    }

    private static byte[] fetch(URL url, int limit, boolean asset, long deadline) throws IOException {
        for (int redirects = 0; redirects <= 2; redirects++) {
            int timeout = requestTimeout(deadline);
            HttpsURLConnection connection = (HttpsURLConnection) url.openConnection();
            try {
                connection.setInstanceFollowRedirects(false);
                connection.setConnectTimeout(timeout);
                connection.setReadTimeout(timeout);
                connection.setRequestProperty("User-Agent", "TractorGram");
                if (!asset) {
                    connection.setRequestProperty("Accept", "application/vnd.github+json");
                }
                int status = connection.getResponseCode();
                if (asset && isRedirect(status)) {
                    url = assetRedirect(url, connection.getHeaderField("Location"));
                    if (url == null) {
                        return null;
                    }
                    continue;
                }
                if (asset && (status == 404 || status == 410)) {
                    return null;
                }
                if (status != 200) {
                    throw new IOException("Release check HTTP " + status);
                }
                if (connection.getContentLength() > limit) {
                    throw new IOException("Release response too large");
                }
                connection.setReadTimeout(requestTimeout(deadline));
                try (InputStream input = connection.getInputStream()) {
                    ByteArrayOutputStream output = new ByteArrayOutputStream();
                    byte[] buffer = new byte[4096];
                    int length;
                    while ((length = input.read(buffer)) != -1) {
                        if (output.size() + length > limit || SystemClock.elapsedRealtime() >= deadline) {
                            throw new IOException("Release response exceeded limits");
                        }
                        output.write(buffer, 0, length);
                    }
                    return output.toByteArray();
                }
            } finally {
                connection.disconnect();
            }
        }
        return null;
    }

    static boolean isRedirect(int status) {
        return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
    }

    static URL assetRedirect(URL base, String location) throws IOException {
        if (location == null) {
            return null;
        }
        URL url = new URL(base, location);
        String host = url.getHost();
        if (!"https".equals(url.getProtocol()) || url.getUserInfo() != null || url.getPort() != -1 ||
                !("release-assets.githubusercontent.com".equals(host) || "objects.githubusercontent.com".equals(host))) {
            return null;
        }
        return url;
    }

    private static int requestTimeout(long deadline) throws IOException {
        int timeout = (int) Math.min(TIMEOUT_MILLIS, deadline - SystemClock.elapsedRealtime());
        if (timeout <= 0) {
            throw new IOException("Release check timed out");
        }
        return timeout;
    }
}
