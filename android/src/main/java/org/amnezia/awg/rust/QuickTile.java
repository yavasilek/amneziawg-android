package org.amnezia.awg.rust;

import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.net.VpnService;
import android.os.Build;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

/** Toggle the last successful connection. Never expose profile names on the lock screen. */
public final class QuickTile extends TileService {
    public static void refresh(Context context) {
        try { requestListeningState(context, new ComponentName(context, QuickTile.class)); }
        catch (RuntimeException ignored) { /* Tile may not be installed. */ }
    }

    @Override public void onTileAdded() {
        super.onTileAdded();
        TileOnboarding.markAdded(this);
    }

    @Override public void onStartListening() {
        super.onStartListening();
        render();
    }

    private void render() {
        Tile tile = getQsTile();
        if (tile == null) return;
        boolean active = AwgService.active != null;
        boolean starting = AwgService.pending != null;
        tile.setLabel("AmneziaWG Rust");
        tile.setState(active || starting ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
        if (Build.VERSION.SDK_INT >= 29) {
            tile.setSubtitle(active ? "Включено" : starting ? "Подключение…" : "Выключено");
        }
        tile.updateTile();
    }

    @Override public void onClick() {
        super.onClick();
        if (isLocked()) {
            // Unlock opens the app for review, never a deferred connection.
            unlockAndRun(this::openApp);
            return;
        }
        if (AwgService.active != null || AwgService.pending != null) {
            AwgService.disconnect(this);
        } else {
            String name = getSharedPreferences("vpn", Context.MODE_PRIVATE).getString("last", null);
            if (name == null || name.isEmpty() || VpnService.prepare(this) != null) {
                openApp();
                return;
            }
            AwgService.connect(this, name);
        }
        render();
        if (AwgService.error != null) openApp();
    }

    @SuppressWarnings("deprecation")
    private void openApp() {
        Intent intent = new Intent(this, MainActivity.class).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE));
        } else {
            startActivityAndCollapse(intent);
        }
    }
}
