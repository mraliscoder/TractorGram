package network.zov.messenger;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.os.Build;

import androidx.core.content.FileProvider;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.ui.Components.AlertsCreator;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URL;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;

import javax.net.ssl.HttpsURLConnection;

public final class TractorUpdateDownload {
    private static final String APK_MIME = "application/vnd.android.package-archive";
    private static Job active;
    private static TractorRelease readyRelease;
    private static File readyFile;
    private static int failedCode;

    private TractorUpdateDownload() {
    }

    public static TractorRelease release() {
        return active == null ? readyRelease : active.release;
    }

    public static int progress() {
        return active == null ? -1 : active.progress;
    }

    public static boolean isCancelling() {
        return active != null && active.cancelled;
    }

    public static boolean isReady(TractorRelease release) {
        return readyRelease == release && readyFile != null && readyFile.length() == release.apkSize;
    }

    public static boolean hasFailed(TractorRelease release) {
        return failedCode == release.versionCode;
    }

    public static void start(TractorRelease release) {
        if (active != null || isReady(release)) {
            return;
        }
        readyRelease = null;
        readyFile = null;
        failedCode = 0;
        Job job = new Job(release);
        active = job;
        TractorUpdates.notifyChanged();
        new Thread(job::run, "TractorGramApkDownload").start();
    }

    public static void close(TractorRelease release) {
        if (active != null) {
            active.cancelled = true;
            TractorUpdates.notifyChanged();
            return;
        }
        readyRelease = null;
        readyFile = null;
        failedCode = 0;
        TractorUpdates.defer(release);
    }

    public static void install(Activity activity, TractorRelease release) {
        if (!isReady(release)) {
            start(release);
            return;
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !activity.getPackageManager().canRequestPackageInstalls()) {
                AlertsCreator.createApkRestrictedDialog(activity, null).show();
                return;
            }
            Intent intent = new Intent(Intent.ACTION_VIEW)
                    .setDataAndType(FileProvider.getUriForFile(activity, activity.getPackageName() + ".provider", readyFile), APK_MIME)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            activity.startActivity(intent);
            return;
        } catch (RuntimeException ignored) {
        }
        readyRelease = null;
        readyFile = null;
        failedCode = release.versionCode;
        TractorUpdates.notifyChanged();
    }

    static void copyAndVerify(InputStream input, OutputStream output, TractorRelease release,
                              BooleanSupplier cancelled, IntConsumer onProgress) throws IOException, NoSuchAlgorithmException {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        long total = 0;
        int lastProgress = 0;
        byte[] buffer = new byte[64 * 1024];
        int count;
        while (!cancelled.getAsBoolean() && (count = input.read(buffer)) != -1) {
            total += count;
            if (total > release.apkSize) {
                throw new IOException("Update APK exceeded the release size");
            }
            output.write(buffer, 0, count);
            digest.update(buffer, 0, count);
            int percent = (int) (100.0 * total / release.apkSize);
            if (percent > lastProgress) {
                lastProgress = percent;
                onProgress.accept(percent);
            }
        }
        if (cancelled.getAsBoolean() || total != release.apkSize || !release.apkSha256.equals(TractorRelease.hex(digest.digest()))) {
            throw new IOException("Update APK did not match the release");
        }
    }

    private static final class Job {
        final TractorRelease release;
        volatile boolean cancelled;
        int progress;

        Job(TractorRelease release) {
            this.release = release;
        }

        private void run() {
            Context context = ApplicationLoader.applicationContext;
            File directory = new File(context.getCacheDir(), "tractorgram-updates");
            File pending = new File(directory, "pending.apk");
            File result = null;
            try {
                if (!directory.isDirectory() && !directory.mkdirs()) {
                    throw new IOException("Could not create update cache");
                }
                download(pending);
                verifyPackage(context, pending);
                if (!cancelled) {
                    File target = new File(directory, release.filename());
                    if ((target.exists() && !target.delete()) || !pending.renameTo(target)) {
                        throw new IOException("Could not save an update APK");
                    }
                    File[] olderFiles = directory.listFiles((dir, name) -> name.startsWith("TractorGram-")
                            && name.endsWith(".apk") && !name.equals(target.getName()));
                    if (olderFiles != null) {
                        for (File older : olderFiles) {
                            older.delete();
                        }
                    }
                    result = target;
                }
            } catch (IOException | NoSuchAlgorithmException | PackageManager.NameNotFoundException | RuntimeException ignored) {
            } finally {
                pending.delete();
            }
            File downloaded = result;
            AndroidUtilities.runOnUIThread(() -> {
                active = null;
                if (cancelled) {
                    if (downloaded != null) {
                        downloaded.delete();
                    }
                } else if (downloaded != null) {
                    readyRelease = release;
                    readyFile = downloaded;
                } else {
                    failedCode = release.versionCode;
                }
                TractorUpdates.notifyChanged();
            });
        }

        private void download(File pending) throws IOException, NoSuchAlgorithmException {
            URL url = new URL(release.apkUrl);
            for (int redirects = 0; redirects <= 2 && !cancelled; redirects++) {
                HttpsURLConnection connection = (HttpsURLConnection) url.openConnection();
                try {
                    connection.setInstanceFollowRedirects(false);
                    connection.setConnectTimeout(10_000);
                    connection.setReadTimeout(15_000);
                    connection.setRequestProperty("User-Agent", "TractorGram");
                    connection.setRequestProperty("Accept-Encoding", "identity");
                    int status = connection.getResponseCode();
                    if (TractorUpdates.isRedirect(status)) {
                        url = TractorUpdates.assetRedirect(url, connection.getHeaderField("Location"));
                        if (url == null) {
                            break;
                        }
                    } else if (status == 200) {
                        copyAndVerify(connection, pending);
                        return;
                    } else {
                        break;
                    }
                } finally {
                    connection.disconnect();
                }
            }
            throw new IOException("Update APK unavailable");
        }

        private void copyAndVerify(HttpsURLConnection connection, File pending) throws IOException, NoSuchAlgorithmException {
            try (InputStream input = connection.getInputStream(); FileOutputStream output = new FileOutputStream(pending)) {
                TractorUpdateDownload.copyAndVerify(input, output, release, () -> cancelled, percent -> AndroidUtilities.runOnUIThread(() -> {
                    if (!cancelled) {
                        progress = percent;
                        TractorUpdates.notifyChanged();
                    }
                }));
            }
        }

        @SuppressWarnings("deprecation")
        private void verifyPackage(Context context, File apk) throws IOException, PackageManager.NameNotFoundException {
            PackageManager packages = context.getPackageManager();
            int flags = TractorUpdates.signingFlags();
            PackageInfo installed = packages.getPackageInfo(context.getPackageName(), flags);
            PackageInfo update = packages.getPackageArchiveInfo(apk.getAbsolutePath(), flags);
            if (update == null || !installed.packageName.equals(update.packageName)
                    || !release.versionName.equals(update.versionName) || versionCode(update) != release.versionCode
                    || versionCode(update) <= versionCode(installed)) {
                throw new IOException("Update APK package or version did not match the release");
            }
            Signature[] installedSigners = TractorUpdates.signers(installed);
            Signature[] updateSigners = TractorUpdates.signers(update);
            if (installedSigners == null || updateSigners == null || installedSigners.length != 1
                    || updateSigners.length != 1 || !installedSigners[0].equals(updateSigners[0])) {
                throw new IOException("Update APK signing certificate did not match");
            }
        }

        @SuppressWarnings("deprecation")
        private long versionCode(PackageInfo info) {
            return Build.VERSION.SDK_INT >= Build.VERSION_CODES.P ? info.getLongVersionCode() : info.versionCode;
        }
    }
}
