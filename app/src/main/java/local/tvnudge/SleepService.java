package local.tvnudge;

import android.accessibilityservice.AccessibilityService;
import android.content.Intent;
import android.view.accessibility.AccessibilityEvent;

/**
 * Android TV has no device-admin support, so an accessibility service is the only way for a normal
 * app to put the TV to sleep. This one handles no events and reads no window content.
 */
public class SleepService extends AccessibilityService {
    private static volatile SleepService instance;

    static boolean available() {
        return instance != null;
    }

    /** Puts the TV to sleep. Returns false when the service is not enabled. */
    static boolean sleep() {
        SleepService s = instance;
        return s != null && s.performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN);
    }

    @Override
    protected void onServiceConnected() {
        instance = this;
    }

    @Override
    public boolean onUnbind(Intent intent) {
        instance = null;
        return super.onUnbind(intent);
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
    }

    @Override
    public void onInterrupt() {
    }
}
