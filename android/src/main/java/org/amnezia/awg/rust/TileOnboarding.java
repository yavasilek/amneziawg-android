package org.amnezia.awg.rust;

import android.content.Context;
import android.content.SharedPreferences;

/** A persisted, single opportunity; only foreground UI calls claim before requesting. */
final class TileOnboarding {
    static final String PREFS = "tile_onboarding";
    static final String OFFERED = "offered";
    private TileOnboarding(){}
    static synchronized boolean claim(Context context) {
        SharedPreferences p=context.getSharedPreferences(PREFS,Context.MODE_PRIVATE);
        if(p.getBoolean(OFFERED,false))return false;
        return p.edit().putBoolean(OFFERED,true).commit();
    }
    static synchronized void markAdded(Context context) { claim(context); }
}
