package ir.miliconfig.app;

import android.app.Dialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.core.graphics.drawable.RoundedBitmapDrawable;
import androidx.core.graphics.drawable.RoundedBitmapDrawableFactory;

/**
 * Branded in-app update popup (RTL, dark theme).
 *
 * Layout: rounded dark card — launcher logo, big «به‌روزرسانی جدید رسید!»
 * title, lime version chip, release notes, size line, a full-width gradient
 * «دانلود و نصب» button and a ghost «بعداً» button. While downloading, the
 * buttons swap for a real progress bar + percent. Mandatory updates cannot
 * be dismissed.
 *
 * Pure view code (no XML layout) so the manual build pipeline needs no extra
 * resources. Colors follow the brand palette: bg #080F0B, card #17251A,
 * lime #B7E34A, border #263D1B.
 */
final class UpdatePopup {

    private static final int BG = 0xFF080F0B;
    private static final int CARD = 0xFF17251A;
    private static final int BORDER = 0xFF263D1B;
    private static final int LIME = 0xFFB7E34A;
    private static final int LIME_DARK = 0xFF9CC63A;
    private static final int TEXT = 0xFFF5F8F1;
    private static final int TEXT_2 = 0xFFA6B3A2;
    private static final int TRACK = 0xFF0F1C12;

    /** Listener for the «دانلود و نصب» action. */
    interface OnDownload {
        void onDownload();
    }

    private final Dialog dialog;
    private final TextView titleView;
    private final TextView chipView;
    private final TextView notesLabel;
    private final TextView notesView;
    private final TextView sizeView;
    private final LinearLayout buttonRow;
    private final TextView downloadBtn;
    private final TextView laterBtn;
    private final LinearLayout progressBox;
    private final ProgressBar bar;
    private final TextView progressLabel;

    /** @param mandatory true → cannot be dismissed until installed. */
    UpdatePopup(Context ctx, boolean mandatory) {
        int d = (int) ctx.getResources().getDisplayMetrics().density;

        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(20 * d, 24 * d, 20 * d, 20 * d);
        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(CARD);
        cardBg.setCornerRadius(24 * d);
        cardBg.setStroke(dp(1, d), BORDER);
        card.setBackground(cardBg);
        card.setElevation(12 * d);

        // logo + title row
        LinearLayout head = new LinearLayout(ctx);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        ImageView logo = new ImageView(ctx);
        RoundedBitmapDrawable round = RoundedBitmapDrawableFactory.create(
                ctx.getResources(), decodeIcon(ctx));
        round.setCircular(true);
        logo.setImageDrawable(round);
        logo.setScaleType(ImageView.ScaleType.FIT_CENTER);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(44 * d, 44 * d);
        lp.leftMargin = 12 * d;
        head.addView(logo, lp);

        titleView = new TextView(ctx);
        titleView.setText(R.string.update_title);
        titleView.setTextColor(TEXT);
        titleView.setTextSize(18);
        titleView.setTypeface(Typeface.DEFAULT_BOLD);
        head.addView(titleView, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        card.addView(head);

        // version chip
        chipView = new TextView(ctx);
        chipView.setTextColor(0xFF14210F);
        chipView.setTextSize(13);
        chipView.setTypeface(Typeface.DEFAULT_BOLD);
        chipView.setPadding(14 * d, 5 * d, 14 * d, 5 * d);
        GradientDrawable chipBg = new GradientDrawable();
        chipBg.setColor(LIME);
        chipBg.setCornerRadius(20 * d);
        chipView.setBackground(chipBg);
        LinearLayout.LayoutParams chipLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        chipLp.topMargin = 14 * d;
        card.addView(chipView, chipLp);

        // notes
        notesLabel = new TextView(ctx);
        notesLabel.setText(R.string.update_whats_new);
        notesLabel.setTextColor(LIME);
        notesLabel.setTextSize(13);
        notesLabel.setTypeface(Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams nlLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        nlLp.topMargin = 16 * d;
        card.addView(notesLabel, nlLp);

        notesView = new TextView(ctx);
        notesView.setTextColor(TEXT_2);
        notesView.setTextSize(13);
        notesView.setLineSpacing(4 * d, 1f);
        ScrollView notesScroll = new ScrollView(ctx);
        notesScroll.addView(notesView);
        LinearLayout.LayoutParams nsLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        nsLp.topMargin = 6 * d;
        card.addView(notesScroll, nsLp);

        // size line
        sizeView = new TextView(ctx);
        sizeView.setTextColor(TEXT_2);
        sizeView.setTextSize(12);
        LinearLayout.LayoutParams szLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        szLp.topMargin = 10 * d;
        card.addView(sizeView, szLp);

        // buttons
        buttonRow = new LinearLayout(ctx);
        buttonRow.setOrientation(LinearLayout.VERTICAL);
        downloadBtn = pillButton(ctx, ctx.getString(R.string.update_download),
                true);
        LinearLayout.LayoutParams dbLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(50, d));
        dbLp.topMargin = 18 * d;
        buttonRow.addView(downloadBtn, dbLp);

        laterBtn = pillButton(ctx, ctx.getString(R.string.update_later), false);
        LinearLayout.LayoutParams lbLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(46, d));
        lbLp.topMargin = 10 * d;
        buttonRow.addView(laterBtn, lbLp);
        card.addView(buttonRow);

        // progress box (hidden until download starts)
        progressBox = new LinearLayout(ctx);
        progressBox.setOrientation(LinearLayout.VERTICAL);
        bar = new ProgressBar(ctx, null, android.R.attr.progressBarStyleHorizontal);
        bar.setProgressTintList(android.content.res.ColorStateList.valueOf(LIME));
        bar.setProgressBackgroundTintList(android.content.res.ColorStateList.valueOf(TRACK));
        bar.setMax(100);
        progressBox.addView(bar, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        progressLabel = new TextView(ctx);
        progressLabel.setTextColor(TEXT_2);
        progressLabel.setTextSize(13);
        progressLabel.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams plLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        plLp.topMargin = 10 * d;
        progressBox.addView(progressLabel, plLp);
        progressBox.setVisibility(View.GONE);
        card.addView(progressBox);

        // wrap the card in a padded frame → dialog fills, card floats
        LinearLayout frame = new LinearLayout(ctx);
        frame.setOrientation(LinearLayout.VERTICAL);
        frame.setPadding(22 * d, 0, 22 * d, 0);
        frame.addView(card, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        dialog = new Dialog(ctx);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setContentView(frame);
        Window w = dialog.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(0x99000000));
            w.setLayout(android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT);
            w.setDimAmount(0.5f);
        }
        dialog.setCancelable(!mandatory);
        dialog.setCanceledOnTouchOutside(!mandatory);
    }

    private static TextView pillButton(Context ctx, String label, boolean primary) {
        int d = (int) ctx.getResources().getDisplayMetrics().density;
        TextView t = new TextView(ctx);
        t.setText(label);
        t.setTextSize(14.5f);
        t.setGravity(Gravity.CENTER);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setStateListAnimator(null);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(16 * d);
        if (primary) {
            bg.setColors(new int[]{LIME, LIME_DARK});
            bg.setOrientation(GradientDrawable.Orientation.TL_BR);
            t.setTextColor(0xFF14210F);
        } else {
            bg.setColor(Color.TRANSPARENT);
            bg.setStroke(dp(1, d), BORDER);
            t.setTextColor(TEXT_2);
        }
        RippleDrawable ripple = new RippleDrawable(
                android.content.res.ColorStateList.valueOf(primary ? 0x33000000 : 0x22B7E34A),
                bg, null);
        t.setBackground(ripple);
        return t;
    }

    private static int dp(int v, int d) {
        return v * d;
    }

    private static android.graphics.Bitmap decodeIcon(Context ctx) {
        try {
            return android.graphics.BitmapFactory.decodeResource(
                    ctx.getResources(), R.mipmap.ic_launcher);
        } catch (Exception e) {
            return android.graphics.Bitmap.createBitmap(1, 1, android.graphics.Bitmap.Config.ARGB_8888);
        }
    }

    // ---- population + states ----

    void showOffer(String version, String notes, long sizeBytes, boolean mandatory,
                   View.OnClickListener onDownload, View.OnClickListener onLater) {
        chipView.setText(chipLabel(version));
        if (TextUtils.isEmpty(notes)) {
            notesLabel.setVisibility(View.GONE);
            notesView.setText("بهبود عملکرد و رفع اشکال‌ها.");
        } else {
            notesLabel.setVisibility(View.VISIBLE);
            notesView.setText(notes);
        }
        if (sizeBytes > 0) {
            sizeView.setText(sizeLabel(sizeBytes));
            sizeView.setVisibility(View.VISIBLE);
        } else {
            sizeView.setVisibility(View.GONE);
        }
        downloadBtn.setOnClickListener(onDownload);
        laterBtn.setOnClickListener(onLater);
        laterBtn.setVisibility(mandatory ? View.GONE : View.VISIBLE);
        buttonRow.setVisibility(View.VISIBLE);
        progressBox.setVisibility(View.GONE);
        if (!dialog.isShowing()) dialog.show();
    }

    /** Switch the popup into download-progress mode (buttons hidden). */
    void showProgress(String label) {
        buttonRow.setVisibility(View.GONE);
        notesScrollLock();
        progressBox.setVisibility(View.VISIBLE);
        progressLabel.setText(label);
        bar.setProgress(0);
    }

    /** 0..100 percent; total < 0 → indeterminate hint. */
    void setProgress(int percent) {
        percent = Math.max(0, Math.min(100, percent));
        bar.setProgress(percent);
        progressLabel.setText(percent + "٪");
    }

    void setPreparing() {
        progressLabel.setText(R.string.update_preparing);
        bar.setIndeterminate(true);
    }

    void hide() {
        try {
            if (dialog.isShowing()) dialog.dismiss();
        } catch (Exception ignore) {
        }
    }

    boolean isShowing() {
        return dialog.isShowing();
    }

    private void notesScrollLock() {
        // keep the popup compact while downloading
        View p = (View) notesView.getParent();
        if (p != null && p.getLayoutParams() instanceof LinearLayout.LayoutParams) {
            LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) p.getLayoutParams();
            lp.height = 0;
            lp.weight = 1f;
            p.setLayoutParams(lp);
        }
    }

    private String chipLabel(String version) {
        Context c = dialog.getContext();
        return String.format(c.getString(R.string.update_version_chip), version);
    }

    private String sizeLabel(long bytes) {
        Context c = dialog.getContext();
        return c.getString(R.string.update_size_label) + ": "
                + String.format(java.util.Locale.US, "%.1f MB", bytes / 1048576.0);
    }
}
