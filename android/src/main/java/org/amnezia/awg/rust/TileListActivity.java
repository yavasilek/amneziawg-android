package org.amnezia.awg.rust;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.service.quicksettings.TileService;

/** System-only long-press entry. Does not connect or disconnect any profile. */
public final class TileListActivity extends Activity {
    static final String ACTION_OPEN_LIST="org.amnezia.awg.rust.OPEN_TILE_LIST";
    @Override protected void onCreate(Bundle state){
        super.onCreate(state);
        if(TileService.ACTION_QS_TILE_PREFERENCES.equals(getIntent().getAction())){
            TileOnboarding.markAdded(this);
            Intent i=new Intent(this,MainActivity.class).setAction(ACTION_OPEN_LIST)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP|Intent.FLAG_ACTIVITY_SINGLE_TOP);
            startActivity(i);
        }
        finish();
    }
}
