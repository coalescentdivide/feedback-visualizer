package io.github.coalescentdivide.feedback;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.IBinder;

/** Android lets an app record what the phone plays only while a service like this one says so. */
public final class ClipSoundService extends Service {
    private static final String CHANNEL = "clip";

    private static Runnable whenRunning; // only touched on the main thread, like all of this

    static void start(Context context, Runnable then) {
        whenRunning = then;
        context.startForegroundService(new Intent(context, ClipSoundService.class));
    }

    static void stop(Context context) {
        // Android closes an app whose service ends before it has announced itself, so let it do that first.
        if (whenRunning != null) whenRunning = null;
        else context.stopService(new Intent(context, ClipSoundService.class));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int id) {
        getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel(CHANNEL, "Sound in clips", NotificationManager.IMPORTANCE_LOW));
        startForeground(1, new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.icon_mono)
                .setContentTitle("Clips get the phone's sound")
                .setContentText("Only while you record, until you leave Kaleidolon")
                .build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        Runnable then = whenRunning;
        whenRunning = null;
        if (then == null) stopSelf();
        else then.run();
        return START_NOT_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
