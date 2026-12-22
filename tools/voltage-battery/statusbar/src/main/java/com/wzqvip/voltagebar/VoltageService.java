package com.wzqvip.voltagebar;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.Icon;
import android.os.BatteryManager;
import android.os.IBinder;

import java.util.Locale;

/**
 * 常驻通知：下拉看电量、电压、电流、温度；状态栏图标就是电压数字。
 *
 * 只在系统发电池广播时更新，不定时唤醒。电量模块每 30 秒会催内核发一次。
 */
public class VoltageService extends Service {
    private static final String CHANNEL = "voltage";
    private static final String STOP = "stop";
    private static final int ID = 1;

    private BroadcastReceiver receiver;

    static boolean isEnabled(Context c) {
        return c.getSharedPreferences("s", MODE_PRIVATE).getBoolean("on", false);
    }

    static void setEnabled(Context c, boolean on) {
        c.getSharedPreferences("s", MODE_PRIVATE).edit().putBoolean("on", on).commit();
    }

    static void start(Context c) {
        c.startForegroundService(new Intent(c, VoltageService.class));
    }

    @Override
    public void onCreate() {
        NotificationChannel ch = new NotificationChannel(CHANNEL, "电池电压", NotificationManager.IMPORTANCE_LOW);
        ch.setShowBadge(false);
        getSystemService(NotificationManager.class).createNotificationChannel(ch);
        receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent i) {
                getSystemService(NotificationManager.class).notify(ID, build(i));
            }
        };
        // 粘性广播：注册时立刻拿到当前值
        Intent now = registerReceiver(receiver, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        startForeground(ID, build(now != null ? now : new Intent()), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
    }

    @Override
    public int onStartCommand(Intent i, int flags, int id) {
        if (i != null && STOP.equals(i.getAction())) {
            setEnabled(this, false);
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        unregisterReceiver(receiver);
    }

    @Override
    public IBinder onBind(Intent i) {
        return null;
    }

    private Notification build(Intent b) {
        int scale = Math.max(1, b.getIntExtra(BatteryManager.EXTRA_SCALE, 100));
        int level = b.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) * 100 / scale;
        float volt = b.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) / 1000f;
        float temp = b.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10f;
        // 高通内核：放电为负，单位微安
        float amp = getSystemService(BatteryManager.class)
                .getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW) / 1e6f;
        PendingIntent stop = PendingIntent.getService(this, 0,
                new Intent(this, VoltageService.class).setAction(STOP), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(icon(String.format(Locale.US, "%.2f", volt)))
                .setContentTitle(String.format(Locale.US, "%d%%  ·  %.2f V", level, volt))
                .setContentText(String.format(Locale.US, "%s %.2f A  ·  %.1f °C", amp < 0 ? "放电" : "充电", Math.abs(amp), temp))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
                .addAction(new Notification.Action.Builder(null, "关闭", stop).build())
                .build();
    }

    /** 状态栏图标只看透明度，把数字横向撑满即可。 */
    private Icon icon(String s) {
        int size = Math.round(24 * getResources().getDisplayMetrics().density);
        Bitmap bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(Color.WHITE);
        p.setTypeface(Typeface.create("sans-serif-condensed", Typeface.BOLD));
        p.setTextSize(100);
        Rect r = new Rect();
        p.getTextBounds(s, 0, s.length(), r);
        p.setTextSize(100f * size / r.width());
        p.getTextBounds(s, 0, s.length(), r);
        new Canvas(bmp).drawText(s, (size - r.width()) / 2f - r.left, (size - r.height()) / 2f - r.top, p);
        return Icon.createWithBitmap(bmp);
    }
}
