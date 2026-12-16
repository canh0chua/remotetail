package com.remotetail.remoteserver;
import android.content.Intent;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;
import androidx.annotation.RequiresApi;
import com.remotetail.R;
@RequiresApi(api = Build.VERSION_CODES.N)
public class RemoteQuickTileService extends TileService {
    @Override public void onStartListening() { super.onStartListening(); updateTile(); }
    @Override public void onStopListening() { super.onStopListening(); }
    @Override public void onClick() {
        super.onClick();
        if (RemoteServerService.isListening() || RemoteServerService.isRunning()) {
            RemoteEventLog.post("tile: stop server");
            RemoteServerService.stop(this);
        } else {
            RemoteEventLog.post("tile: start server");
            if (RemoteConfig.hasToken(this)) RemoteServerService.start(this);
            else RemoteEventLog.post("tile: no token, not starting");
        }
        updateTile();
    }
    private void updateTile() {
        Tile tile = getQsTile(); if (tile == null) return;
        boolean on = RemoteServerService.isListening();
        tile.setLabel(getString(R.string.remotetail_tile_label));
        tile.setIcon(Icon.createWithResource(this, R.drawable.ic_remotetail));
        tile.setState(on ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.setSubtitle(on ? "On \u00b7 " + RemoteServer.scopeName(RemoteConfig.scope(this)) : "Off");
        }
        tile.updateTile();
    }
}
