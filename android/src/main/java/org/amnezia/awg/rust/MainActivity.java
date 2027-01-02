package org.amnezia.awg.rust;

import android.app.*;
import android.content.*;
import android.content.res.Configuration;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.net.VpnService;
import android.os.*;
import android.text.InputType;
import android.view.*;
import android.widget.*;
import org.json.*;
import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Android lifecycle, native widget rendering and system dialogs for the Rust app. */
@SuppressWarnings("deprecation")
public final class MainActivity extends Activity {
    static { System.loadLibrary("awg"); }
    static native String dispatch(String request, byte[] data);
    static native byte[] exportZip();

    static void initStorage(String dir) {
        dispatch("{\"op\":\"init\",\"dir\":" + JSONObject.quote(dir) + "}",null);
    }

    private static final int VPN = 1, AUTH = 2;
    private static final ExecutorService WORK = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Documents documents = new Documents(this);
    private final NativeViews views = new NativeViews(this);
    private FrameLayout root;
    private String selected = "", pendingVpn, authName, authAction;
    private String session = "";
    private int availableWidth = -1;
    private int listY, detailY;
    private String shownProfile = "";
    private long revision;
    private boolean notified;
    private AlertDialog editor;
    private boolean tilePending, resumed;
    private final Runnable offerTile = () -> {
        if (!resumed || !hasWindowFocus() || isFinishing() || isDestroyed() || tilePending) return;
        if (TileOnboarding.claim(this)) addTile(false);
    };
    private final ForkUpdater updater = new ForkUpdater(this);
    private final Runnable poll = new Runnable() {
        @Override public void run() {
            if (!session.equals(state())) refresh();
            if (views.traffic != null) views.traffic.setText(AwgService.stats());
            String error = AwgService.error;
            if (error != null) {
                AwgService.error = null;
                message(error);
            }
            main.postDelayed(this,1000);
        }
    };

    private String state() { return AwgService.active + "\n" + AwgService.pending; }

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        if (saved != null) {
            selected = saved.getString("selection","");
            pendingVpn = saved.getString("request");
            notified = saved.getBoolean("notified");
        }
        if (TileListActivity.ACTION_OPEN_LIST.equals(getIntent().getAction())) selected = "";
        root = new FrameLayout(this);
        if (Build.VERSION.SDK_INT >= 30) getWindow().setDecorFitsSystemWindows(false);
        else getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN |
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        root.setOnApplyWindowInsetsListener((v,w) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                int types = WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout();
                Insets b = w.getInsetsIgnoringVisibility(types);
                Insets now = w.getInsets(types | WindowInsets.Type.ime() | WindowInsets.Type.mandatorySystemGestures());
                v.setPadding(Math.max(b.left,now.left),Math.max(b.top,now.top),
                        Math.max(b.right,now.right),Math.max(b.bottom,now.bottom));
            } else {
                v.setPadding(w.getSystemWindowInsetLeft(),w.getSystemWindowInsetTop(),
                        w.getSystemWindowInsetRight(),w.getSystemWindowInsetBottom());
            }
            sizeChanged();
            return w;
        });
        root.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob) -> sizeChanged());
        setContentView(root);
        if (Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,this::onBackPressed);
        }
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (TileListActivity.ACTION_OPEN_LIST.equals(intent.getAction())) {
            selected = ""; listY = 0; detailY = 0; refresh();
        }
    }

    private void sizeChanged() {
        int width = Math.round((root.getWidth()-root.getPaddingLeft()-root.getPaddingRight())
                /getResources().getDisplayMetrics().density);
        if (width > 0 && width != availableWidth) {
            availableWidth = width;
            refresh();
        }
    }

    @Override public void onConfigurationChanged(Configuration config) {
        super.onConfigurationChanged(config);
        availableWidth = -1;
        root.requestApplyInsets();
        root.post(this::sizeChanged);
    }
    @Override public void onBackPressed() {
        if (selected.isEmpty()) finish();
        else event("back","","",null);
    }
    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putString("selection",selected);
        out.putString("request",pendingVpn);
        out.putBoolean("notified",notified);
    }
    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        main.post(offerTile);
        refresh();
        main.post(poll);
    }
    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        main.removeCallbacks(offerTile);
        if (focused && resumed) main.post(offerTile);
    }
    @Override protected void onPause() {
        resumed = false;
        main.removeCallbacks(offerTile);
        main.removeCallbacks(poll);
        super.onPause();
    }
    @Override protected void onDestroy() {
        main.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    void message(String text) {
        Toast.makeText(this,text,Toast.LENGTH_LONG).show();
    }

    private void refresh() {
        session = state();
        if (availableWidth > 0) event("screen","","",null);
    }

    void event(String op,String name,String text,byte[] data) {
        send(op,name,"",text,data);
    }

    private void send(String op,String name,String next,String text,byte[] data) {
        boolean layout = "screen".equals(op);
        long frame = layout ? ++revision : 0;
        JSONObject request = new JSONObject();
        try {
            request.put("op",op).put("name",name).put("text",text).put("new",next)
                .put("active",AwgService.active).put("pending",AwgService.pending)
                .put("width",availableWidth).put("selected",selected);
            request.put("restore",getSharedPreferences("vpn",MODE_PRIVATE).getBoolean("restore",false));
            if (layout) request.put("traffic",AwgService.stats());
        } catch (JSONException e) { message("Не удалось подготовить запрос."); return; }
        WORK.execute(() -> {
            String raw = dispatch(request.toString(),data);
            if (data != null) Arrays.fill(data,(byte)0);
            main.post(() -> {
                if (isFinishing() || isDestroyed() || (layout && frame != revision)) return;
                try {
                    JSONObject result = new JSONObject(raw);
                    if ("save".equals(op) && editor != null) {
                        if (!"error".equals(result.getString("type"))) editor.dismiss();
                        else editor.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(true);
                    }
                    if (!"error".equals(result.optString("type")) && ("save".equals(op) || "delete".equals(op))) {
                        SharedPreferences prefs = getSharedPreferences("vpn",MODE_PRIVATE);
                        if (name.equals(prefs.getString("last",null))) {
                            prefs.edit().putString("last","save".equals(op) ? next.trim() : null).apply();
                            QuickTile.refresh(this);
                        }
                    }
                    handle(result);
                } catch (JSONException | RuntimeException e) {
                    message("Не удалось выполнить действие.");
                }
            });
        });
    }

    private void handle(JSONObject result) throws JSONException {
        String type = result.getString("type"), name = result.optString("name");
        String action = result.optString("action"), text = result.optString("text");
        switch (type) {
            case "error": message(text); break;
            case "screen":
                if (views.listScroll != null) listY = views.listScroll.getScrollY();
                if (views.detailScroll != null) detailY = views.detailScroll.getScrollY();
                if (!shownProfile.equals(result.optString("selected"))) detailY = 0;
                shownProfile = result.optString("selected");
                views.listScroll = views.detailScroll = null;
                views.traffic = null;
                selected = result.optString("selected");
                View content = views.inflate(result);
                root.removeAllViews();
                root.addView(content,-1,-1);
                ScrollView list = views.listScroll, detail = views.detailScroll;
                if (list != null && listY > 0) list.post(() -> list.scrollTo(0,listY));
                if (detail != null && detailY > 0) detail.post(() -> detail.scrollTo(0,detailY));
                break;
            case "select": selected = name; refresh(); break;
            case "refresh":
                if (result.has("message")) message(result.getString("message"));
                refresh(); break;
            case "menu":
                JSONArray items = result.getJSONArray("items");
                String[] labels = new String[items.length()], actions = new String[items.length()];
                for (int i=0; i<labels.length; ++i) {
                    labels[i]=items.getJSONArray(i).getString(0);
                    actions[i]=items.getJSONArray(i).getString(1);
                }
                new AlertDialog.Builder(this).setTitle(result.getString("title"))
                        .setItems(labels,(dialog,i)->event(actions[i],"","",null)).show();
                break;
            case "confirm":
                new AlertDialog.Builder(this).setTitle(result.getString("title")).setMessage(text)
                    .setNegativeButton("Отмена",null)
                    .setPositiveButton("Продолжить",(d,w)->event(action,name,"",null)).show();
                break;
            case "auth":
                KeyguardManager keyguard = getSystemService(KeyguardManager.class);
                Intent auth = keyguard.createConfirmDeviceCredentialIntent("AmneziaWG Rust","Доступ к закрытым ключам");
                if (auth == null && !keyguard.isDeviceSecure()) event(action,name,"",null);
                else if (auth != null) {
                    authAction = action;
                    authName = name;
                    startActivityForResult(auth,AUTH);
                } else message("Не удалось подтвердить личность.");
                break;
            case "editor": edit(name,text); break;
            case "export": case "file": case "scan": case "image": documents.open(type); break;
            case "connect":
                pendingVpn = name;
                Intent consent = VpnService.prepare(this);
                if (consent == null) startVpn();
                else startActivityForResult(consent,VPN);
                break;
            case "stop": AwgService.disconnect(this); refresh(); break;
            case "restore":
                getSharedPreferences("vpn",MODE_PRIVATE).edit().putBoolean("restore",result.getBoolean("enabled")).apply();
                message(text); break;
            case "add-tile": TileOnboarding.claim(this); addTile(true); break;
            case "check-update": updater.check(); break;
            case "about":
                new AlertDialog.Builder(this).setTitle("AmneziaWG Rust " + BuildConfig.VERSION_NAME)
                    .setMessage("Неофициальная сборка • yavasilek\nRust · awgtun 0.12.0\nAndroid " + Build.VERSION.RELEASE)
                    .setPositiveButton("Закрыть",null).setNeutralButton("Лицензия",(d,w)->license()).show();
                break;
        }
    }

    private void manualTile() {
        new AlertDialog.Builder(this).setTitle("Добавить плитку")
            .setMessage("Дважды проведите вниз от верхнего края экрана, нажмите «Изменить» (карандаш), найдите «AmneziaWG Rust» и добавьте плитку в быстрые настройки. Если плитка уже добавлена, ничего делать не нужно.")
            .setPositiveButton("Понятно",null).show();
    }

    private void addTile(boolean explicit) {
        if (tilePending) return;
        if (Build.VERSION.SDK_INT < 33) { manualTile(); return; }
        StatusBarManager manager = getSystemService(StatusBarManager.class);
        if (manager == null) { manualTile(); return; }
        tilePending = true;
        try {
            manager.requestAddTileService(new ComponentName(this, QuickTile.class),
                "AmneziaWG Rust", android.graphics.drawable.Icon.createWithResource(this,R.drawable.ic_notification),
                getMainExecutor(), result -> {
                    tilePending = false;
                    if (isFinishing() || isDestroyed()) return;
                    if (result == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED) message("Плитка добавлена.");
                    else if (result == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED) { if (explicit) message("Плитка уже добавлена."); }
                    else if (result == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED) { if (explicit) message("Плитка не добавлена."); }
                    else manualTile();
                });
        } catch (RuntimeException e) { tilePending = false; manualTile(); }
    }

    private void license() {
        try (java.io.InputStream in = getAssets().open("awgtun.txt");
             java.util.Scanner s = new java.util.Scanner(in,"UTF-8").useDelimiter("\\A")) {
            new AlertDialog.Builder(this).setTitle("awgtun").setMessage(s.next())
                    .setPositiveButton("Закрыть",null).show();
        } catch (Exception e) { message("Не удалось открыть текст лицензии."); }
    }

    private void startVpn() {
        if (pendingVpn == null) return;
        AwgService.connect(this,pendingVpn);
        pendingVpn = null;
        refresh();
        if (Build.VERSION.SDK_INT >= 33 && !notified &&
                checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != 0) {
            notified = true;
            requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS},3);
        }
    }

    @Override protected void onActivityResult(int code,int result,Intent data) {
        super.onActivityResult(code,result,data);
        if (documents.result(code,result,data)) return;
        if (code == VPN) {
            if (result == RESULT_OK) startVpn();
            else { pendingVpn = null; refresh(); }
        } else if (code == AUTH) {
            if (result == RESULT_OK && authAction != null) event(authAction,authName,"",null);
            authAction = authName = null;
        }
    }

    private void edit(String old,String source) {
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        int padding = views.dp(18);
        form.setPadding(padding,0,padding,0);
        EditText label = new EditText(this);
        label.setHint("Название профиля");
        label.setSingleLine(true);
        label.setText(old);
        label.setSaveEnabled(false);
        EditText body = new EditText(this);
        body.setTypeface(Typeface.MONOSPACE);
        body.setTextSize(14);
        body.setGravity(Gravity.TOP | Gravity.START);
        body.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE |
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        body.setImeOptions(android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING | android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        body.setSaveEnabled(false);
        if (Build.VERSION.SDK_INT >= 26) body.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        body.setText(source);
        body.setSelection(0);
        form.addView(label,-1,-2);
        form.addView(body,new LinearLayout.LayoutParams(-1,0,1));
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle(old.isEmpty() ? "Новый профиль" : "Изменить профиль")
            .setView(form).setNegativeButton("Отмена",null).setPositiveButton("Сохранить",null).create();
        editor = dialog;
        Window window = dialog.getWindow();
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        dialog.setOnDismissListener(d -> { body.setText(""); editor = null; });
        dialog.show();
        window.setLayout(WindowManager.LayoutParams.MATCH_PARENT,WindowManager.LayoutParams.MATCH_PARENT);
        Button save = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        save.setOnClickListener(v -> {
            save.setEnabled(false);
            send("save",old,label.getText().toString(),body.getText().toString(),null);
        });
    }
}
