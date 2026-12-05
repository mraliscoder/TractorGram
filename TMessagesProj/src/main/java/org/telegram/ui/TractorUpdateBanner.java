package org.telegram.ui;

import static org.telegram.messenger.AndroidUtilities.dp;
import static org.telegram.messenger.LocaleController.formatString;
import static org.telegram.messenger.LocaleController.getString;

import android.app.Activity;
import android.content.res.ColorStateList;
import android.text.TextUtils;
import android.view.Gravity;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import network.zov.messenger.TractorRelease;
import network.zov.messenger.TractorUpdateDownload;
import network.zov.messenger.TractorUpdates;

import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.LayoutHelper;

final class TractorUpdateBanner extends FrameLayout implements NotificationCenter.NotificationCenterDelegate {
    private final LinearLayout action;
    private final ImageView icon;
    private final TextView title;
    private final TextView version;
    private final ImageView close;
    private final ProgressBar progressBar;
    private TractorRelease release;

    TractorUpdateBanner(Activity activity) {
        super(activity);
        setVisibility(GONE);

        LinearLayout row = new LinearLayout(activity);
        row.setGravity(Gravity.CENTER_VERTICAL);
        addView(row, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, UpdateLayoutWrapper.HEIGHT, Gravity.TOP));

        action = new LinearLayout(activity);
        action.setGravity(Gravity.CENTER_VERTICAL);
        action.setPaddingRelative(dp(16), 0, dp(8), 0);
        row.addView(action, new LinearLayout.LayoutParams(0, LayoutHelper.MATCH_PARENT, 1));
        action.setOnClickListener(v -> {
            if (release != null && TractorUpdateDownload.progress() < 0) {
                if (TractorUpdateDownload.isReady(release)) {
                    TractorUpdateDownload.install(activity, release);
                } else {
                    TractorUpdateDownload.start(release);
                }
            }
        });

        icon = new ImageView(activity);
        icon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        icon.setImageResource(R.drawable.msg_download);
        action.addView(icon, new LinearLayout.LayoutParams(dp(24), dp(24)));

        title = new TextView(activity);
        title.setTextSize(15);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams titleParams = new LinearLayout.LayoutParams(0, LayoutHelper.WRAP_CONTENT, 1);
        titleParams.setMarginStart(dp(10));
        action.addView(title, titleParams);

        version = new TextView(activity);
        version.setTextSize(13);
        version.setSingleLine(true);
        LinearLayout.LayoutParams versionParams = new LinearLayout.LayoutParams(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT);
        versionParams.setMarginStart(dp(8));
        action.addView(version, versionParams);

        close = new ImageView(activity);
        close.setScaleType(ImageView.ScaleType.CENTER);
        close.setImageResource(R.drawable.msg_close);
        close.setOnClickListener(v -> {
            if (release != null) {
                TractorUpdateDownload.close(release);
            }
        });
        row.addView(close, new LinearLayout.LayoutParams(dp(48), LayoutHelper.MATCH_PARENT));

        progressBar = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(100);
        progressBar.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        addView(progressBar, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 2, Gravity.TOP, 0,
                UpdateLayoutWrapper.HEIGHT - 2, 0, 0));
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        NotificationCenter.getGlobalInstance().addObserver(this, NotificationCenter.tractorUpdateStateChanged);
        NotificationCenter.getGlobalInstance().addObserver(this, NotificationCenter.didSetNewTheme);
        refresh();
    }

    @Override
    protected void onDetachedFromWindow() {
        NotificationCenter.getGlobalInstance().removeObserver(this, NotificationCenter.tractorUpdateStateChanged);
        NotificationCenter.getGlobalInstance().removeObserver(this, NotificationCenter.didSetNewTheme);
        super.onDetachedFromWindow();
    }

    @Override
    public void didReceivedNotification(int id, int account, Object... args) {
        refresh();
    }

    private void refresh() {
        release = TractorUpdateDownload.release();
        if (release == null) {
            release = TractorUpdates.offer();
        }
        setVisibility(release == null ? GONE : VISIBLE);
        if (release == null) {
            return;
        }

        int color = Theme.getColor(Theme.key_featuredStickers_buttonText);
        title.setTextColor(color);
        version.setTextColor(Theme.multAlpha(color, 0.82f));
        icon.setColorFilter(color);
        close.setColorFilter(color);
        progressBar.setProgressTintList(ColorStateList.valueOf(color));

        int progress = TractorUpdateDownload.progress();
        boolean downloading = progress >= 0;
        boolean cancelling = TractorUpdateDownload.isCancelling();
        progressBar.setVisibility(downloading ? VISIBLE : GONE);
        progressBar.setProgress(Math.max(0, progress));
        version.setVisibility(downloading ? GONE : VISIBLE);
        version.setText(release.versionName);
        action.setEnabled(!downloading);
        close.setEnabled(!cancelling);
        close.setContentDescription(getString(downloading ? R.string.AccActionCancelDownload : R.string.TractorUpdateLater));
        if (cancelling) {
            title.setText(getString(R.string.TractorUpdateCancelling));
        } else if (downloading) {
            title.setText(formatString(R.string.AppUpdateDownloading, progress));
        } else if (TractorUpdateDownload.isReady(release)) {
            title.setText(getString(R.string.TractorUpdateInstall));
        } else if (TractorUpdateDownload.hasFailed(release)) {
            title.setText(getString(R.string.TractorUpdateRetry));
        } else {
            title.setText(getString(R.string.TractorUpdateDownload));
        }
        CharSequence description = TractorUpdateDownload.hasFailed(release) ? getString(R.string.TractorUpdateDownloadFailed) : title.getText();
        action.setContentDescription(downloading ? description : description + " " + release.versionName);
    }
}
