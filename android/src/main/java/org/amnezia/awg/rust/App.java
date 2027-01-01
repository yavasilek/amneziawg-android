package org.amnezia.awg.rust;

import android.app.Application;
import android.content.*;
import android.net.VpnService;

/** Initialize the private profile location even when Android starts a tile or receiver first. */
public final class App extends Application {
    @Override public void onCreate() {
        super.onCreate();
        MainActivity.initStorage(getNoBackupFilesDir().getAbsolutePath());
    }

    public static final class Boot extends BroadcastReceiver {
        @Override public void onReceive(Context context, Intent intent) {
            if (!Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) return;
            SharedPreferences prefs = context.getSharedPreferences("vpn",MODE_PRIVATE);
            if (!prefs.getBoolean("restore",false) || !prefs.getBoolean("running",false)) return;
            String name = prefs.getString("last",null);
            if (name != null && VpnService.prepare(context) == null) AwgService.connect(context,name);
        }
    }
}
