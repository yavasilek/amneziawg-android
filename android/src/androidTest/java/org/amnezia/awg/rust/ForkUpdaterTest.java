package org.amnezia.awg.rust;

import org.junit.Test;
import static org.junit.Assert.*;
import org.json.JSONArray;
import org.json.JSONObject;
import java.net.URL;

public final class ForkUpdaterTest {
    private static JSONObject release(String tag,String url,String digest,long size) throws Exception{
        String name="AmneziaWG-Rust-"+tag.substring(1)+".apk";
        return new JSONObject().put("tag_name",tag).put("assets",new JSONArray().put(new JSONObject()
            .put("name",name).put("browser_download_url",url).put("digest",digest).put("size",size)));
    }
    @Test public void testSelectAndReject() throws Exception {
        String root="https://github.com/yavasilek/amneziawg-android/releases/download/";
        String hash="sha256:"+"a".repeat(64);
        JSONObject old=release("v3.1.6-rc.1",root+"v3.1.6-rc.1/AmneziaWG-Rust-3.1.6-rc.1.apk",hash,10);
        JSONObject valid=release("v3.1.8-rc.2",root+"v3.1.8-rc.2/AmneziaWG-Rust-3.1.8-rc.2.apk",hash,10);
        JSONObject fake=release("v9.1.0","https://example.com/a.apk",hash,10);
        JSONObject nohash=release("v8.1.0",root+"v8.1.0/AmneziaWG-Rust-8.1.0.apk","",10);
        JSONObject huge=release("v7.1.0",root+"v7.1.0/AmneziaWG-Rust-7.1.0.apk",hash,101L*1024*1024);
        assertEquals("v3.1.8-rc.2",ForkUpdater.choose(new JSONArray().put(old).put(fake).put(valid).put(nohash).put(huge),"3.1.7-rc.1").tag);
        assertNull(ForkUpdater.choose(new JSONArray().put(old).put(fake),"3.1.7-rc.1"));
        assertTrue(ForkUpdater.compare(ForkUpdater.version("v3.1.7"),ForkUpdater.version("v3.1.7-rc.9"))>0);
        assertNull(ForkUpdater.version("v3.1.07"));
    }
    @Test public void testResumeValidators(){
        assertTrue(ForkUpdater.validResume(10,20,"\"same\"","\"same\"","bytes 10-19/20"));
        assertFalse(ForkUpdater.validResume(10,20,"\"same\"","W/\"same\"","bytes 10-19/20"));
        assertFalse(ForkUpdater.validResume(10,20,"\"same\"","\"different\"","bytes 10-19/20"));
        assertFalse(ForkUpdater.validResume(10,20,"\"same\"","\"same\"","bytes 0-19/20"));
    }
    @Test public void testRedirects() throws Exception {
        assertTrue(ForkUpdater.trusted(new URL("https://release-assets.githubusercontent.com/file"),true));
        assertFalse(ForkUpdater.trusted(new URL("https://release-assets.githubusercontent.com.evil.example/file"),true));
        assertFalse(ForkUpdater.trusted(new URL("http://release-assets.githubusercontent.com/file"),true));
        assertFalse(ForkUpdater.trusted(new URL("https://release-assets.githubusercontent.com:444/file"),true));
    }
}
