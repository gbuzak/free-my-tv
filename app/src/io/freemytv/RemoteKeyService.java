package io.freemytv;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.ComponentName;
import android.content.Intent;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityEvent;

/**
 * Sees the remote's keys before any app does, so the app buttons work from inside Netflix, Disney and the rest. The
 * system waits for it on every key (up to half a second), so it runs in a process of its own and does next to nothing.
 * On TCL it filters no keys (that stops a held volume key from repeating): it only gives the Home button back to our
 * home screen when the TV's own one (kept on for the remote's app buttons) comes up.
 */
public class RemoteKeyService extends AccessibilityService {
    private static final String STOCK_HOME = "com.google.android.apps.tv.launcherx";

    @Override protected void onServiceConnected() {
        if (RemoteKeys.keepsStockHome()) return;
        AccessibilityServiceInfo info = getServiceInfo();
        if (info == null) return;
        info.flags |= AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS;
        setServiceInfo(info);
    }

    @Override protected boolean onKeyEvent(KeyEvent event) {
        return RemoteKeys.onKey(this, event);
    }

    private final android.os.Handler handler = new android.os.Handler(android.os.Looper.getMainLooper());
    private volatile boolean stockOnTop;

    @Override public void onAccessibilityEvent(AccessibilityEvent event) {
        if (!RemoteKeys.keepsStockHome() || event.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return;
        CharSequence pkg = event.getPackageName(), cls = event.getClassName();
        if (pkg == null || cls == null) return;
        // Every window that comes up says who is on top: the stock home screen is taken back until something else is
        boolean stock = STOCK_HOME.contentEquals(pkg) && cls.toString().endsWith("HomeActivity");
        if (!STOCK_HOME.contentEquals(pkg) || stock) stockOnTop = stock;
        if (!stock) return;
        takeBack();
        // On waking from standby the stock home starts itself twice, a second apart: keep taking it back while it stays up
        for (int delay : new int[] {900, 2200, 4500}) {
            handler.postDelayed(new Runnable() {
                @Override public void run() {
                    if (stockOnTop) takeBack();
                }
            }, delay);
        }
    }

    private void takeBack() {
        startActivity(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                .setComponent(new ComponentName(this, HomeActivity.class))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT));
    }

    @Override public void onInterrupt() {}
}
