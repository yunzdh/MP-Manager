package io.github.abdurazaaqmohammed.util.misc;

import android.app.Notification;
import android.app.Service;
import android.os.Build;

/**
 * Compatibility helper for starting foreground services with explicit service types
 * on Android 14+ (API 34+) and safe fallback on older builds.
 */
public final class ForegroundServices {

    private ForegroundServices() {
    }

    public static boolean start(Service service, int notificationId, Notification notification, int foregroundServiceType) {
        if (Build.VERSION.SDK_INT >= 34) {
            try {
                service.startForeground(notificationId, notification, foregroundServiceType);
                return true;
            } catch (Exception ignored) {
            }
        }
        try {
            service.startForeground(notificationId, notification);
            return true;
        } catch (Exception ignored) {
            // Typed start was rejected (e.g. specialUse permission not
            // granted on this device) and the untyped fallback defaults to
            // the manifest type, so it can throw the same SecurityException.
            // Caller must stopSelf: a service started via
            // startForegroundService that never goes foreground is
            // killed with a timeout crash.
            return false;
        }
    }
}
