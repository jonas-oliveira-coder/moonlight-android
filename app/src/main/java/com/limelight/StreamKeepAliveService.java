package com.limelight;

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

public class StreamKeepAliveService extends Service {
    public static final String ACTION_DISCONNECT = "com.limelight.ACTION_STREAM_DISCONNECT";
    private static final String CHANNEL_ID = "moonlight_stream_keepalive";
    private static final int NOTIFICATION_ID = 48016;

    /**
     * Coordinates start/stop transitions so stopService() is never called before
     * startForeground() has executed (which would trigger RemoteServiceException).
     */
    static final class LifecycleCoordinator {
        private boolean startRequested = false;
        private boolean foregrounded = false;
        private boolean pendingStop = false;

        synchronized void onStartRequested() {
            startRequested = true;
            pendingStop = false;
        }

        synchronized void onStartFailed() {
            startRequested = false;
            foregrounded = false;
            pendingStop = false;
        }

        synchronized boolean onServiceForegrounded() {
            foregrounded = true;
            if (pendingStop) {
                pendingStop = false;
                startRequested = false;
                return true;
            }
            return false;
        }

        synchronized boolean onStopRequested() {
            if (!startRequested && !foregrounded) {
                return false;
            }
            if (!foregrounded) {
                pendingStop = true;
                return false;
            }
            startRequested = false;
            pendingStop = false;
            return true;
        }

        synchronized void onServiceDestroyed() {
            startRequested = false;
            foregrounded = false;
            pendingStop = false;
        }
    }

    private static final LifecycleCoordinator coordinator = new LifecycleCoordinator();
    private static volatile StreamKeepAliveService activeInstance;

    public static void start(Context context) {
        if (context == null) {
            return;
        }
        coordinator.onStartRequested();
        Intent keepAliveIntent = new Intent(context, StreamKeepAliveService.class);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(keepAliveIntent);
            } else {
                context.startService(keepAliveIntent);
            }
        } catch (IllegalStateException | SecurityException e) {
            coordinator.onStartFailed();
            LimeLog.warning("StreamKeepAliveService: failed to start foreground service: " + e.getMessage());
        }
    }

    public static void stop(Context context) {
        if (!coordinator.onStopRequested()) {
            return;
        }
        StreamKeepAliveService instance = activeInstance;
        if (instance != null) {
            instance.stopForegroundAndSelf();
        } else if (context != null) {
            try {
                context.stopService(new Intent(context, StreamKeepAliveService.class));
            } catch (Exception ignored) {}
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        activeInstance = this;
        handleForegroundPromotion();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        activeInstance = this;
        handleForegroundPromotion();
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        coordinator.onServiceDestroyed();
        if (activeInstance == this) {
            activeInstance = null;
        }
        super.onDestroy();
    }

    private void handleForegroundPromotion() {
        try {
            promoteToForeground();
        } catch (Exception e) {
            LimeLog.warning("StreamKeepAliveService: promoteToForeground failed: " + e.getMessage());
        }
        if (coordinator.onServiceForegrounded()) {
            stopForegroundAndSelf();
        }
    }

    private void stopForegroundAndSelf() {
        try {
            stopForeground(true);
        } catch (Exception ignored) {}
        stopSelf();
    }

    private void promoteToForeground() {
        createNotificationChannel();

        Intent returnIntent = new Intent(this, Game.class);
        returnIntent.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        PendingIntent contentPendingIntent = PendingIntent.getActivity(this, 0, returnIntent, pendingFlags);

        Intent disconnectIntent = new Intent(ACTION_DISCONNECT);
        disconnectIntent.setPackage(getPackageName());
        PendingIntent disconnectPendingIntent = PendingIntent.getBroadcast(this, 1, disconnectIntent, pendingFlags);

        Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);

        Notification notification = builder
                .setContentTitle(getString(R.string.notif_stream_active_title))
                .setContentText(getString(R.string.notif_stream_active_text))
                .setSmallIcon(R.mipmap.ic_launcher)
                .setOngoing(true)
                .setContentIntent(contentPendingIntent)
                .addAction(new Notification.Action.Builder(
                        0,
                        getString(R.string.notif_stream_disconnect),
                        disconnectPendingIntent).build())
                .build();

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager manager = getSystemService(NotificationManager.class);
            if (manager != null && manager.getNotificationChannel(CHANNEL_ID) == null) {
                NotificationChannel channel = new NotificationChannel(
                        CHANNEL_ID,
                        getString(R.string.notif_stream_active_title),
                        NotificationManager.IMPORTANCE_LOW
                );
                manager.createNotificationChannel(channel);
            }
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
