package local.tvnudge;

import android.content.Context;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;

/** The three things drawn over other apps: a message banner, a small countdown timer and the lock screen. */
final class Overlays {
    private static final String TAG = "TvNudge";

    private final Context context;
    private final WindowManager wm;
    private final Handler main;
    private final float density;

    private View banner;
    private TextView timer;
    private View block;
    private final Runnable hideBannerLater = this::hideBanner;

    Overlays(Context context, Handler main) {
        this.context = context;
        this.wm = context.getSystemService(WindowManager.class);
        this.main = main;
        this.density = context.getResources().getDisplayMetrics().density;
    }

    /** Shows a message at the top of the screen for the given time. Returns false if it could not be drawn. */
    boolean banner(String text, int seconds) {
        hideBanner();
        TextView view = new TextView(context);
        view.setText(text);
        view.setTextColor(Color.WHITE);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 26);
        view.setTypeface(Typeface.DEFAULT_BOLD);
        view.setGravity(Gravity.CENTER);
        view.setMaxWidth(dp(700));
        view.setPadding(dp(32), dp(18), dp(32), dp(18));
        view.setBackground(panel(dp(18)));

        WindowManager.LayoutParams lp = passive();
        lp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        lp.y = dp(36);
        if (!add(view, lp)) return false;
        banner = view;
        view.setAlpha(0f);
        view.animate().alpha(1f).setDuration(250);
        main.postDelayed(hideBannerLater, seconds * 1000L);
        return true;
    }

    void hideBanner() {
        main.removeCallbacks(hideBannerLater);
        remove(banner);
        banner = null;
    }

    /** Shows or updates the small timer in the top right corner. */
    void timer(String text) {
        if (timer == null) {
            TextView view = new TextView(context);
            view.setTextColor(Color.WHITE);
            view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24);
            view.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
            view.setPadding(dp(20), dp(10), dp(20), dp(10));
            view.setBackground(panel(dp(28)));
            WindowManager.LayoutParams lp = passive();
            lp.gravity = Gravity.TOP | Gravity.END;
            lp.x = dp(32);
            lp.y = dp(32);
            if (!add(view, lp)) return;
            timer = view;
        }
        timer.setText(text);
    }

    void hideTimer() {
        remove(timer);
        timer = null;
    }

    /** Covers the whole screen and swallows remote-control keys. Returns false if it could not be drawn. */
    boolean block(String text) {
        hideBlock();
        FrameLayout root = new FrameLayout(context) {
            @Override
            public boolean dispatchKeyEvent(KeyEvent event) {
                return true;
            }
        };
        root.setBackgroundColor(Color.BLACK);
        root.setFocusable(true);
        root.setFocusableInTouchMode(true);

        TextView message = new TextView(context);
        message.setText(text);
        message.setTextColor(Color.WHITE);
        message.setTextSize(TypedValue.COMPLEX_UNIT_SP, 44);
        message.setTypeface(Typeface.DEFAULT_BOLD);
        message.setGravity(Gravity.CENTER);
        message.setPadding(dp(64), dp(64), dp(64), dp(64));
        root.addView(message, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.OPAQUE);
        if (!add(root, lp)) return false;
        block = root;
        root.requestFocus();
        return true;
    }

    void hideBlock() {
        remove(block);
        block = null;
    }

    void hideAll() {
        hideBanner();
        hideTimer();
        hideBlock();
    }

    private WindowManager.LayoutParams passive() {
        return new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
    }

    private GradientDrawable panel(int radius) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xF0161616);
        bg.setCornerRadius(radius);
        bg.setStroke(dp(2), 0x66FFFFFF);
        return bg;
    }

    private boolean add(View view, WindowManager.LayoutParams lp) {
        try {
            wm.addView(view, lp);
            return true;
        } catch (RuntimeException e) {
            // Usually the "display over other apps" permission has not been granted.
            Log.w(TAG, "could not draw overlay", e);
            return false;
        }
    }

    private void remove(View view) {
        if (view == null) return;
        try {
            wm.removeViewImmediate(view);
        } catch (RuntimeException e) {
            Log.w(TAG, "could not remove overlay", e);
        }
    }

    private int dp(int value) {
        return Math.round(value * density);
    }
}
