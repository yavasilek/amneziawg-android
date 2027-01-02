package org.amnezia.awg.rust;

import android.app.AlertDialog;
import android.app.ProgressDialog;
import java.util.concurrent.atomic.AtomicBoolean;
import android.content.Intent;
import android.content.ClipData;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.*;
import java.net.*;
import javax.net.ssl.SSLException;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.regex.Pattern;

/** Explicit, user-initiated updates only from the fork; no silent installs. */
final class ForkUpdater {
    private static final String ROOT = "https://github.com/yavasilek/amneziawg-android/releases/download/";
    private static final String API = "https://api.github.com/repos/yavasilek/amneziawg-android/releases?per_page=30";
    private static final long MAX_APK = 100L * 1024 * 1024;
    private static final Pattern TAG = Pattern.compile("v(0|[1-9][0-9]{0,4})\\.(0|[1-9][0-9]{0,4})\\.(0|[1-9][0-9]{0,4})(?:-rc\\.([1-9][0-9]{0,4}))?");
    private static final ExecutorService IO = Executors.newSingleThreadExecutor();
    private final MainActivity host;
    private boolean busy;
    private final AtomicBoolean cancelled=new AtomicBoolean();
    ForkUpdater(MainActivity host) { this.host = host; }
    private boolean live() { return !host.isFinishing() && !host.isDestroyed(); }

    // Stable versions sort after release candidates of the same numeric version.
    static int[] version(String s) {
        var m = TAG.matcher(s);
        if (!m.matches()) return null;
        return new int[]{Integer.parseInt(m.group(1)),Integer.parseInt(m.group(2)),
            Integer.parseInt(m.group(3)),m.group(4)==null ? Integer.MAX_VALUE : Integer.parseInt(m.group(4))};
    }
    static int compare(int[] a,int[] b) {
        for (int i=0;i<4;i++) if(a[i]!=b[i]) return Integer.compare(a[i],b[i]);
        return 0;
    }
    static boolean trusted(URL url, boolean assetRedirect) {
        if (!"https".equals(url.getProtocol()) || url.getUserInfo()!=null || (url.getPort()!=-1 && url.getPort()!=443)) return false;
        return assetRedirect && ("release-assets.githubusercontent.com".equals(url.getHost()) ||
            "objects.githubusercontent.com".equals(url.getHost()));
    }
    private static final class PermanentFailure extends IOException { PermanentFailure(String detail){super(detail);} }
    private static HttpURLConnection open(String source, boolean asset, long offset, String etag) throws Exception {
        URL url = new URL(source);
        if (asset ? !source.startsWith(ROOT) : !API.equals(source)) throw new PermanentFailure("source");
        for (int redirects=0;redirects<5;redirects++) {
            HttpURLConnection c = (HttpURLConnection)url.openConnection();
            c.setInstanceFollowRedirects(false); c.setConnectTimeout(15000); c.setReadTimeout(30000);
            c.setRequestProperty("User-Agent","AmneziaWG-Rust/"+BuildConfig.VERSION_NAME);
            c.setRequestProperty("Accept-Encoding","identity");
            if (!asset) c.setRequestProperty("Accept","application/vnd.github+json");
            if(asset&&offset>0&&etag!=null){c.setRequestProperty("Range","bytes="+offset+"-");c.setRequestProperty("If-Range",etag);}
            int status=c.getResponseCode();
            if(status==200 || (asset&&status==206)) return c;
            if(status==408||status==429||status>=500){c.disconnect();throw new IOException("temporary HTTP "+status);}
            String next=c.getHeaderField("Location"); c.disconnect();
            if(!asset || !Arrays.asList(301,302,303,307,308).contains(status) || next==null) throw new PermanentFailure("HTTP "+status);
            url=new URL(url,next);
            if(!trusted(url,true)) throw new PermanentFailure("redirect");
        }
        throw new PermanentFailure("redirect limit");
    }
    private static byte[] readBounded(InputStream in,int max) throws IOException {
        ByteArrayOutputStream out=new ByteArrayOutputStream();
        byte[] buf=new byte[8192]; int n;
        while((n=in.read(buf))!=-1){ if(out.size()+n>max) throw new IOException("size"); out.write(buf,0,n); }
        return out.toByteArray();
    }
    static final class Candidate {
        final String tag,name,url,digest; final long size; final int[] ver;
        Candidate(String tag,String name,String url,String digest,long size,int[] ver) {
            this.tag=tag;this.name=name;this.url=url;this.digest=digest;this.size=size;this.ver=ver;
        }
    }
    static Candidate choose(JSONArray releases,String current) throws Exception {
        int[] installed=version("v"+current);
        if(installed==null) throw new IOException("version");
        Candidate best=null;
        for(int i=0;i<releases.length();i++){
            JSONObject r=releases.getJSONObject(i);
            if(r.optBoolean("draft")) continue;
            String tag=r.optString("tag_name");int[] v=version(tag);
            if(v==null||compare(v,installed)<=0||(best!=null&&compare(v,best.ver)<=0))continue;
            String name="AmneziaWG-Rust-"+tag.substring(1)+".apk";
            JSONArray assets=r.optJSONArray("assets");
            if(assets==null)continue;
            for(int j=0;j<assets.length();j++){
                JSONObject a=assets.getJSONObject(j);
                String url=a.optString("browser_download_url"), digest=a.optString("digest");
                long size=a.optLong("size",-1);
                if(name.equals(a.optString("name")) && (ROOT+tag+"/"+name).equals(url) &&
                    digest.matches("sha256:[0-9a-f]{64}") && size>0&&size<=MAX_APK) {
                    best=new Candidate(tag,name,url,digest.substring(7),size,v);break;
                }
            }
        }
        return best;
    }
    void check(){
        if(busy)return;
        busy=true;host.message("Проверяю обновления…");
        IO.execute(()->{
            try {
                Candidate next=checkRelease();
                host.runOnUiThread(()->{
                    busy=false;if(!live())return;
                    if(next==null){host.message("Нет более новой проверяемой версии.");return;}
                    new AlertDialog.Builder(host).setTitle("Доступно обновление "+next.tag)
                        .setMessage(String.format(Locale.ROOT,"Скачать APK из вашего репозитория (%.1f МБ)? Подпись и контрольная сумма будут проверены перед установкой.",next.size/1048576.0))
                        .setNegativeButton("Отмена",null).setPositiveButton("Скачать",(d,w)->download(next)).show();
                });
            }catch(Exception e){fail("Не удалось проверить обновления.");}
        });
    }
    private Candidate checkRelease() throws Exception {
        for(int attempt=0;attempt<3;attempt++){
            try{
                HttpURLConnection c=open(API,false,0,null);
                try(InputStream in=c.getInputStream()){
                    return choose(new JSONArray(new String(readBounded(in,4*1024*1024),java.nio.charset.StandardCharsets.UTF_8)),BuildConfig.VERSION_NAME);
                }finally{c.disconnect();}
            }catch(IOException e){if(attempt==2||e instanceof PermanentFailure||e instanceof SSLException)throw e;Thread.sleep(700L*(attempt+1));}
        }
        throw new IOException("retry limit");
    }
    private void fail(String msg){host.runOnUiThread(()->{busy=false;if(live())host.message(msg);});}
    private static String hex(byte[] bytes){
        StringBuilder s=new StringBuilder();for(byte b:bytes)s.append(String.format(Locale.ROOT,"%02x",b&255));return s.toString();
    }
    @SuppressWarnings("deprecation")
    private static Signature[] signers(PackageInfo p) {
        return Build.VERSION.SDK_INT>=28 ? (p.signingInfo==null?null:p.signingInfo.getApkContentsSigners()) : p.signatures;
    }
    @SuppressWarnings("deprecation")
    private void verifyArchive(File file,Candidate item) throws Exception {
        PackageManager pm=host.getPackageManager();
        int flags=Build.VERSION.SDK_INT>=28?PackageManager.GET_SIGNING_CERTIFICATES:PackageManager.GET_SIGNATURES;
        PackageInfo installed=pm.getPackageInfo(host.getPackageName(),flags);
        PackageInfo apk=pm.getPackageArchiveInfo(file.getAbsolutePath(),flags);
        if(apk==null || !host.getPackageName().equals(apk.packageName) || !item.tag.substring(1).equals(apk.versionName))
            throw new SecurityException("package/version");
        long from=Build.VERSION.SDK_INT>=28?installed.getLongVersionCode():installed.versionCode;
        long to=Build.VERSION.SDK_INT>=28?apk.getLongVersionCode():apk.versionCode;
        Signature[] a=signers(installed),b=signers(apk);
        if(to<=from || a==null||b==null||a.length!=1||b.length!=1||!a[0].equals(b[0]))
            throw new SecurityException("version/signature");
    }
    private void download(Candidate item){
        if(busy)return;
        busy=true;cancelled.set(false);
        ProgressDialog progress=new ProgressDialog(host);
        progress.setTitle("Скачивание обновления");progress.setProgressStyle(ProgressDialog.STYLE_HORIZONTAL);
        progress.setMax(100);progress.setCancelable(false);
        progress.setButton(ProgressDialog.BUTTON_NEGATIVE,"Отмена",(d,w)->cancelled.set(true));
        progress.show();
        IO.execute(()->{
            File dir=new File(host.getCacheDir(),"fork-update"), temp=null, verified=null, meta=null;
            try {
                if(!dir.isDirectory()&&!dir.mkdirs())throw new IOException("directory");
                // Cache is app-private; names depend only on a validated SHA-256 digest.
                verified=new File(dir,"update-"+item.digest+".apk");
                temp=new File(dir,"partial-"+item.digest+".part");
                meta=new File(dir,"partial-"+item.digest+".etag");
                File[] old=dir.listFiles();if(old!=null)for(File f:old){if(f.getName().matches("(update-[0-9a-f]{64}\\.apk|partial-[0-9a-f]{64}\\.(part|etag))")&&!f.equals(verified)&&!f.equals(temp)&&!f.equals(meta)&&System.currentTimeMillis()-f.lastModified()>7L*86400000)f.delete();}
                if(verified.isFile()){
                    try{verifyDigest(verified,item);verifyArchive(verified,item);}
                    catch(Exception invalid){verified.delete();}
                }
                if(!verified.isFile()){
                    transfer(item,temp,meta,progress);
                    verifyDigest(temp,item);verifyArchive(temp,item);
                    if(cancelled.get())throw new InterruptedIOException();
                    if(!temp.renameTo(verified))throw new IOException("rename");
                    meta.delete();
                }
                File result=verified;
                host.runOnUiThread(()->{
                    busy=false;if(!live())return;progress.dismiss();
                    if(cancelled.get()){result.delete();return;}
                    new AlertDialog.Builder(host).setTitle("Обновление проверено")
                        .setMessage("APK соответствует установленному приложению и его подписи. Открыть системный установщик?")
                        .setNegativeButton("Отмена",(d,w)->result.delete())
                        .setOnCancelListener(d->result.delete())
                        .setPositiveButton("Установить",(d,w)->install(result)).show();
                });
            }catch(Exception e){
                if(cancelled.get()||e instanceof SecurityException||e instanceof PermanentFailure||e instanceof SSLException){if(temp!=null)temp.delete();if(meta!=null)meta.delete();}
                if(e instanceof SecurityException && verified!=null)verified.delete();
                host.runOnUiThread(()->{
                    busy=false;if(!live())return;progress.dismiss();
                    if(cancelled.get()){host.message("Загрузка отменена.");return;}
                    new AlertDialog.Builder(host).setTitle("Не удалось обновить")
                        .setMessage(e instanceof SecurityException?"Контрольная сумма, версия или подпись не совпала. Установка запрещена.":"Не удалось загрузить APK. Проверьте подключение и повторите попытку.")
                        .setNegativeButton("Закрыть",null)
                        .setPositiveButton("Повторить",(d,w)->download(item)).show();
                });
            }
        });
    }
    private void verifyDigest(File file,Candidate item) throws Exception{
        if(file.length()!=item.size)throw new SecurityException("size");
        MessageDigest digest=MessageDigest.getInstance("SHA-256");
        try(InputStream in=new FileInputStream(file)){
            byte[] buf=new byte[32768];int n;while((n=in.read(buf))!=-1){if(cancelled.get())throw new InterruptedIOException();digest.update(buf,0,n);}
        }
        if(!hex(digest.digest()).equals(item.digest))throw new SecurityException("digest");
    }
    static boolean strongEtag(String tag){return tag!=null&&!tag.startsWith("W/")&&tag.startsWith("\"")&&tag.endsWith("\"");}
    static boolean validResume(long offset,long size,String previous,String current,String range){
        return offset>0&&offset<size&&strongEtag(current)&&current.equals(previous)&&("bytes "+offset+"-"+(size-1)+"/"+size).equals(range);
    }
    // Resume within a bounded attempt series only with a strong ETag and an exact
    // Content-Range. Unknown/mismatched validators cause a clean restart.
    private void transfer(Candidate item,File partial,File meta,ProgressDialog progress) throws Exception{
        String validator=null;
        if(partial.isFile()&&partial.length()>0&&partial.length()<item.size&&meta.isFile()){
            try(InputStream in=new FileInputStream(meta)){
                String saved=new String(readBounded(in,4096),java.nio.charset.StandardCharsets.UTF_8);
                if(strongEtag(saved))validator=saved;
            }catch(IOException ignored){}
        }
        if(validator==null){meta.delete();if(partial.exists()&&!partial.delete())throw new IOException("partial");}
        for(int attempt=0;attempt<3;attempt++){
            if(cancelled.get())throw new InterruptedIOException();
            long offset=validator==null?0:partial.length();
            if(offset>=item.size) { validator=null;meta.delete();offset=0; }
            try{
                HttpURLConnection c=open(item.url,true,offset,validator);
                try{
                    String next=c.getHeaderField("ETag");
                    boolean strong=strongEtag(next);
                    if(c.getResponseCode()==206){
                        if(!validResume(offset,item.size,validator,next,c.getHeaderField("Content-Range"))){
                            validator=null;meta.delete();throw new IOException("range");
                        }
                    }else{offset=0;meta.delete();if(partial.exists()&&!partial.delete())throw new IOException("partial");}
                    validator=strong?next:null;
                    // Validator must describe the bytes written below. A truncated
                    // metadata file is rejected on the next attempt; hash still gates install.
                    if(validator!=null){
                        try(FileOutputStream m=new FileOutputStream(meta)){m.write(validator.getBytes(java.nio.charset.StandardCharsets.UTF_8));m.getFD().sync();}
                    }else meta.delete();
                    long total=offset;
                    try(InputStream in=c.getInputStream();FileOutputStream out=new FileOutputStream(partial,offset>0)){
                        byte[] buf=new byte[32768];int n;
                        while((n=in.read(buf))!=-1){
                            if(cancelled.get())throw new InterruptedIOException();
                            total+=n;if(total>item.size)throw new SecurityException("size");
                            out.write(buf,0,n);
                            final int pct=(int)(total*100/item.size);
                            host.runOnUiThread(()->{if(live())progress.setProgress(pct);});
                        }
                        out.getFD().sync();
                    }
                    if(total!=item.size)throw new IOException("incomplete");
                    return;
                }finally{c.disconnect();}
            }catch(IOException e){
                if(cancelled.get()||attempt==2||e instanceof PermanentFailure||e instanceof SSLException)throw e;
                Thread.sleep(700L*(attempt+1));
            }
        }
        throw new IOException("retry limit");
    }
    private void install(File apk){
        if(Build.VERSION.SDK_INT>=26&&!host.getPackageManager().canRequestPackageInstalls()){
            new AlertDialog.Builder(host).setTitle("Разрешение на установку")
                .setMessage("Разрешите установку из этого приложения в настройках Android, затем повторите проверку обновлений.")
                .setNegativeButton("Отмена",null).setPositiveButton("Настройки",(d,w)->{
                    try {host.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,Uri.parse("package:"+host.getPackageName())));}
                    catch(RuntimeException e){host.message("Откройте разрешения установки вручную.");}
                }).show();return;
        }
        Uri uri=Uri.parse("content://"+host.getPackageName()+".updates/"+apk.getName());
        Intent intent=new Intent(Intent.ACTION_VIEW).setDataAndType(uri,"application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        intent.setClipData(ClipData.newRawUri("APK",uri));
        try{host.startActivity(intent);}catch(RuntimeException e){apk.delete();host.message("Не удалось открыть установщик Android.");}
    }
}
