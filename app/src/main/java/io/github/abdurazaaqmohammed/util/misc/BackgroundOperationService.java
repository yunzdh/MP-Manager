package io.github.abdurazaaqmohammed.util.misc;

import io.github.abdurazaaqmohammed.util.io.ProgressManager;


import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

import io.github.abdurazaaqmohammed.MPManager.R;

/** Keeps hidden file-operation workers eligible to run when the UI goes into the background. */
public final class BackgroundOperationService extends Service {
    private static final int ID = 990;
    private static final String CHANNEL = "background_operations";

    // Start and stop requests can race the service lifecycle. A stop that
    // arrives before startForeground() must not call stopService(): the
    // system still expects the foreground call and kills the process with
    // ForegroundServiceDidNotStartInTimeException when it never comes.
    // Record the stop instead and let the service stop itself right after
    // it enters the foreground.
    private static volatile boolean foreground;
    private static volatile boolean stopRequested;
    private static volatile BackgroundOperationService active;

    private PowerManager.WakeLock wakeLock;

    public static void start(Context context) {
        stopRequested = false;
        ContextCompat.startForegroundService(context.getApplicationContext(),
                new Intent(context, BackgroundOperationService.class));
    }

    public static void requestStop(Context context) {
        if (!foreground) {
            stopRequested = true;
            return;
        }
        context.getApplicationContext().stopService(
                new Intent(context, BackgroundOperationService.class));
    }

    /**
     * Stops the service once no background work remains. Stopping through the
     * live instance (instead of stopService) keeps the foreground promotion
     * in onCreate ahead of any idle shutdown; a stop that races ahead of that
     * promotion is recorded and honoured right after it.
     */
    public static void stopIfIdle() {
        if (ProgressManager.hasBackgroundWork()) return;
        BackgroundOperationService service = active;
        if (service == null || !foreground) {
            stopRequested = true;
            return;
        }
        service.stopSelf();
    }

    @Override public void onCreate() {
        super.onCreate();
        active = this;
        // Enter the foreground at creation, the earliest point, so a quick
        // start and stop pair cannot outrun the system deadline.
        enterForeground();
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        enterForeground();
        if (stopRequested || !ProgressManager.hasBackgroundWork()) stopSelfResult(startId);
        return START_NOT_STICKY; // Process death cannot safely replay file operations.
    }

    private void enterForeground() {
        try {
            enterForegroundOrThrow();
        } catch (RuntimeException failed) {
            // A refused foreground start must not crash the process here.
            // Stop cleanly; the next operation can try again.
            foreground = false;
            stopSelf();
        }
    }

    private void enterForegroundOrThrow() {
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (Build.VERSION.SDK_INT >= 26 && manager != null)
            manager.createNotificationChannel(new NotificationChannel(CHANNEL,
                    getString(R.string.notif_channel_progress), NotificationManager.IMPORTANCE_LOW));
        Intent restore = new Intent().setClassName(this, "io.github.abdurazaaqmohammed.ui.main.MainActivity")
                .putExtra("restore_progress", true)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
        PendingIntent pending = PendingIntent.getActivity(this, ID, restore,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification notification = new NotificationCompat.Builder(this, CHANNEL)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle(getString(R.string.background_operations))
                .setContentText(getString(R.string.background_operations_message))
                .setContentIntent(pending).setOnlyAlertOnce(true).setOngoing(true).build();
        foreground = ForegroundServices.start(this, ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        if (!foreground) { stopSelf(); return; }
        if (wakeLock == null) {
            PowerManager power = getSystemService(PowerManager.class);
            if (power != null) {
                wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, getPackageName() + ":file-operations");
                wakeLock.setReferenceCounted(false);
                // Same upper bound as Android's data-sync service quota. The
                // lock is released as soon as the last hidden operation ends.
                wakeLock.acquire(6L * 60 * 60 * 1000);
            }
        }
    }

    @Override public void onTimeout(int startId, int foregroundServiceType) {
        ProgressManager.cancelAll();
        stopSelf();
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public void onDestroy() {
        foreground = false;
        stopRequested = false;
        if (active == this) active = null;
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        super.onDestroy();
    }
}
