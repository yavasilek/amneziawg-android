package org.amnezia.awg.rust;

import android.content.Intent;
import android.content.Context;
import android.content.pm.PackageManager;
import android.service.quicksettings.TileService;
import androidx.test.platform.app.InstrumentationRegistry;
import org.junit.Test;
import static org.junit.Assert.*;

public final class TileOnboardingTest {
    @Test public void onceAcrossRelaunchAndUpgradeDefaults() {
        Context c=InstrumentationRegistry.getInstrumentation().getTargetContext();
        var p=c.getSharedPreferences(TileOnboarding.PREFS,Context.MODE_PRIVATE);
        // Isolated instrumentation test package; simulates an installed older build
        // with existing application settings but without the new onboarding marker.
        p.edit().clear().commit();
        assertTrue(TileOnboarding.claim(c));
        assertFalse(TileOnboarding.claim(c));
        p.edit().clear().commit();
        TileOnboarding.markAdded(c);
        assertFalse(TileOnboarding.claim(c));
    }
    @Test public void longPressEntryIsSystemProtected(){
        Context c=InstrumentationRegistry.getInstrumentation().getTargetContext();
        Intent i=new Intent(TileService.ACTION_QS_TILE_PREFERENCES).setPackage(c.getPackageName());
        var r=c.getPackageManager().resolveActivity(i,PackageManager.MATCH_DEFAULT_ONLY);
        assertNotNull(r);
        assertEquals(TileListActivity.class.getName(),r.activityInfo.name);
        assertTrue(r.activityInfo.exported);
        assertEquals("android.permission.BIND_QUICK_SETTINGS_TILE",r.activityInfo.permission);
    }
}
