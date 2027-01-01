package org.amnezia.awg.rust;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.net.VpnService;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Android owns VPN consent, the foreground notification and the TUN descriptor until detachFd(). */
public final class AwgService extends VpnService {
    static { System.loadLibrary("awg"); }

    public static volatile String active, pending, error;

    private static final String CHANNEL = "awg_vpn";
    private static final String STOP = "org.amnezia.awg.rust.STOP";
    private static final String TICKET = "ticket";
    private static final int NOTIFICATION_ID = 7;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    // Serialize teardown and startup, including replacement of tunnels using the same listen port.
    private static final ExecutorService WORK = Executors.newSingleThreadExecutor();
    private static volatile long generation;
    private long ticket;

    private native String startNative(String name, long id);
    private static native void stopNative();
    public static native String stats();

    public static void connect(Context context, String name) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            MAIN.post(() -> connect(context, name));
            return;
        }
        if (name == null || name.isEmpty()) return;
        error = null;
        pending = name;
        active = null;
        QuickTile.refresh(context);
        Intent intent = new Intent(context, AwgService.class).putExtra(TICKET, ++generation);
        try {
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent);
            else context.startService(intent);
        } catch (RuntimeException e) {
            error = "Android не разрешил запустить VPN. Откройте приложение и повторите попытку.";
            disconnect(context);
        }
    }

    public static void disconnect(Context context) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            MAIN.post(() -> disconnect(context));
            return;
        }
        clearTunnel();
        context.getSharedPreferences("vpn",MODE_PRIVATE).edit().putBoolean("running",false).apply();
        QuickTile.refresh(context);
        context.stopService(new Intent(context, AwgService.class));
    }

    private static void clearTunnel() {
        generation++;
        pending = null;
        active = null;
        WORK.execute(AwgService::stopNative);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && STOP.equals(intent.getAction())) {
            disconnect(this);
            return START_NOT_STICKY;
        }
        final long id = intent == null ? -1 : intent.getLongExtra(TICKET, -1);
        final String name = pending;
        if (id != generation || name == null) {
            if (name == null && active == null) stopSelfResult(startId);
            return START_NOT_STICKY;
        }
        ticket = id;
        try {
            startForeground(NOTIFICATION_ID, notification("Подключение…"));
        } catch (RuntimeException e) {
            error = "Android не разрешил работу службы VPN.";
            disconnect(this);
            return START_NOT_STICKY;
        }
        WORK.execute(() -> {
            stopNative();
            if (generation != id) return;
            String failure = startNative(name, id);
            if (generation != id) {
                stopNative();
                return;
            }
            MAIN.post(() -> {
                if (generation != id) return;
                if (failure != null) {
                    error = failure;
                    disconnect(this);
                    return;
                }
                active = name;
                pending = null;
                getSharedPreferences("vpn",MODE_PRIVATE).edit().putString("last",name).putBoolean("running",true).apply();
                QuickTile.refresh(this);
                try {
                    startForeground(NOTIFICATION_ID, notification("Туннель включён"));
                } catch (RuntimeException e) {
                    error = "Android остановил службу VPN.";
                    disconnect(this);
                    return;
                }
                MAIN.postDelayed(() -> checkRunning(id), 2000);
            });
        });
        return START_NOT_STICKY;
    }

    private void checkRunning(long id) {
        if (generation != id) return;
        if (stats() == null) {
            error = "Туннель остановлен. Проверьте сеть и подключитесь снова.";
            disconnect(this);
            return;
        }
        MAIN.postDelayed(() -> checkRunning(id), 2000);
    }

    @Override public void onRevoke() {
        MAIN.post(() -> {
            if (ticket == generation) {
                error = "Android отозвал разрешение на VPN.";
                disconnect(this);
            }
        });
    }

    @Override public void onDestroy() {
        if (ticket == generation) { clearTunnel(); QuickTile.refresh(this); }
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }

    private PendingIntent openApp() {
        Intent open = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        return PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE);
    }

    private Notification notification(String state) {
        Notification.Builder builder;
        if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager.class).createNotificationChannel(
                    new NotificationChannel(CHANNEL, "VPN", NotificationManager.IMPORTANCE_LOW));
            builder = new Notification.Builder(this, CHANNEL);
        } else {
            builder = new Notification.Builder(this);
        }
        PendingIntent stop = PendingIntent.getService(this, 1,
                new Intent(this, AwgService.class).setAction(STOP), PendingIntent.FLAG_IMMUTABLE);
        return builder.setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(getApplicationInfo().loadLabel(getPackageManager()))
                .setContentText(state)
                .setContentIntent(openApp())
                .setOngoing(true).setOnlyAlertOnce(true)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .addAction(new Notification.Action.Builder(
                        android.R.drawable.ic_menu_close_clear_cancel, "Отключить", stop).build())
                .build();
    }

    // Called by Rust after transport preparation. No key material crosses this boundary.
    private int establishTun(String settings, long id) {
        if (generation != id) return -1;
        try {
            JSONObject plan = new JSONObject(settings);
            Builder vpn = new Builder().setSession("AmneziaWG")
                    .setConfigureIntent(openApp()).setBlocking(false).setMtu(plan.getInt("mtu"));
            if (Build.VERSION.SDK_INT >= 29) vpn.setMetered(false);
            JSONArray addresses = plan.getJSONArray("addresses");
            for (int i = 0; i < addresses.length(); ++i) {
                JSONArray addr = addresses.getJSONArray(i);
                vpn.addAddress(addr.getString(0), addr.getInt(1));
            }
            JSONArray routes = plan.getJSONArray("routes");
            for (int i = 0; i < routes.length(); ++i) {
                JSONArray route = routes.getJSONArray(i);
                vpn.addRoute(route.getString(0), route.getInt(1));
            }
            JSONArray dns = plan.getJSONArray("dns");
            for (int i = 0; i < dns.length(); ++i) vpn.addDnsServer(dns.getString(i));
            JSONArray search = plan.getJSONArray("search");
            for (int i = 0; i < search.length(); ++i) vpn.addSearchDomain(search.getString(i));
            JSONArray included = plan.getJSONArray("included");
            for (int i = 0; i < included.length(); ++i) vpn.addAllowedApplication(included.getString(i));
            JSONArray excluded = plan.getJSONArray("excluded");
            for (int i = 0; i < excluded.length(); ++i) vpn.addDisallowedApplication(excluded.getString(i));
            if (generation != id || VpnService.prepare(this) != null) return -1;
            try (ParcelFileDescriptor tun = vpn.establish()) {
                return tun == null || generation != id ? -1 : tun.detachFd();
            }
        } catch (Exception e) {
            // Fail closed if any route or per-app restriction is invalid or unavailable.
            return -1;
        }
    }
}
