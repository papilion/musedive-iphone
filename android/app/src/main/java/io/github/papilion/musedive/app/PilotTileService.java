package io.github.papilion.musedive.app;

import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

import io.github.papilion.musedive.core.AppState;
import io.github.papilion.musedive.protocol.MuseBridge;

/**
 * Quick Settings tile: prepare-and-wait / stop, the Android stand-in for
 * upstream's widget and Live Activity. A tile tap is one of the user actions
 * Android allows to start a foreground service from the background.
 *
 * <p>If Muse is not paired yet the tile opens the app instead of arming a
 * service that could only sit there.
 */
public final class PilotTileService extends TileService {

    public static void requestUpdate(Context ctx) {
        try {
            TileService.requestListeningState(ctx, new ComponentName(ctx, PilotTileService.class));
        } catch (RuntimeException ignored) {
            // Tile not added to the panel; nothing to update.
        }
    }

    @Override public void onStartListening() {
        refresh();
    }

    @Override public void onClick() {
        if (AppState.isArmed() || PilotService.running()) {
            PilotService.stop(this);
            refresh();
            return;
        }
        MuseBridge bridge = PilotService.ensureBridge(this);
        if (!bridge.isPaired()) {
            openApp();
            return;
        }
        PilotService.start(this);
        refresh();
    }

    private void refresh() {
        Tile tile = getQsTile();
        if (tile == null) return;
        boolean armed = AppState.isArmed();
        tile.setLabel("MuseDive");
        if (Build.VERSION.SDK_INT >= 29) {
            tile.setSubtitle(armed ? "대기 중 · 누르면 정지" : "누르면 준비·대기");
        }
        tile.setState(armed ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
        tile.setIcon(PilotService.dotIcon(armed ? 0xFF31C66B : 0xFFFF5B14));
        tile.updateTile();
    }

    private void openApp() {
        Intent i = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        if (Build.VERSION.SDK_INT >= 34) {
            PendingIntent pi = PendingIntent.getActivity(this, 2, i,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            startActivityAndCollapse(pi);
        } else {
            // Deprecated in 34, still the only form below it.
            startActivityAndCollapse(i);
        }
    }
}
