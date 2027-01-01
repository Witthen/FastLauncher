package com.fastlauncher.tv;

import android.app.Activity;
import android.app.ActivityManager;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.content.pm.PackageManager;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.media.tv.TvContract;
import android.media.tv.TvInputInfo;
import android.media.tv.TvInputManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.StatFs;
import android.provider.Settings;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.AnimationUtils;
import android.view.animation.LayoutAnimationController;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.dynamicanimation.animation.DynamicAnimation;
import androidx.dynamicanimation.animation.SpringAnimation;
import androidx.dynamicanimation.animation.SpringForce;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Home de FastLauncher: dock inferior, rejilla de apps y un borde de foco que sigue al mando.
 */
public class MainActivity extends Activity implements AppAdapter.TileListener {

    /** Tiles per row and dock slots (res/values/config.xml, columns). Set in onCreate. */
    static int COLUMNS = 4;
    private static final long MINUTE_MS = 60_000L;
    private static final long STATS_MS = 15_000L;
    private String liveTvPkg;
    private PopupWindow inputsPopup;

    private AppAdapter adapter;
    private DockDecoration dockDecoration;
    private boolean libraryMode, lite;
    private String searchQuery = "";
    private TextView libraryTitle, emptyHint;
    private MobileRemoteServer mobileRemote;
    private android.app.AlertDialog remotePairing;
    private final Runnable remoteExpiryTick = new Runnable() {
        @Override public void run() {
            if (mobileRemote == null) return;
            if (!mobileRemote.isRunning() || mobileRemote.isExpired()) stopRemote();
            else handler.postDelayed(this, 30_000L);
        }
    };
    private int focusGeneration;
    private android.content.BroadcastReceiver appChanges;
    private final java.util.concurrent.ExecutorService wallpaperWorker = java.util.concurrent.Executors.newSingleThreadExecutor();
    private SharedPreferences prefs() { return getSharedPreferences("launcher", MODE_PRIVATE); }

    private RecyclerView grid;
    private FrameLayout root;
    private GlassView glass;
    private View ambient;
    private TextView heroName;
    private GradientDrawable ambientGlow;
    private int ambientColor;
    private boolean heroShown;
    private boolean firstPaint = true;
    private TextView greeting;
    private TextView weatherView;
    private TextView memStatsView;
    private TextView nowPlayingView;
    private TextView btnWifi;
    private MediaSessionManager sessionMgr;
    private ComponentName sessionListener;
    private MediaController playingCtrl;
    private MediaController.Callback playingCb;
    private final MediaSessionManager.OnActiveSessionsChangedListener sessionsChanged = this::onSessions;
    private SpringAnimation springX, springY;
    private float glassTargetX, glassTargetY;
    private boolean glassShown;
    // Static so they survive the activity being destroyed while another app is open (low-memory TVs,
    // or Developer options → "Don't keep activities"); they only reset when the process dies.
    private static int lastFocused = 0;
    /** App of the last focused tile, so focus follows it when the app list changes. */
    private static String lastFocusedKey;
    private float density;

    private final Handler handler = new Handler(Looper.getMainLooper());
    /** Refreshes the network pill when the connection changes: at boot Wi-Fi often connects after Home is shown. */
    private final ConnectivityManager.NetworkCallback networkCallback = new ConnectivityManager.NetworkCallback() {
        @Override
        public void onAvailable(@NonNull Network network) {
            handler.post(MainActivity.this::updateWifiLabel);
        }

        @Override
        public void onLost(@NonNull Network network) {
            handler.post(MainActivity.this::updateWifiLabel);
        }
    };
    private final Runnable minuteTick = new Runnable() {
        @Override
        public void run() {
            updateGreeting();
            updateWifiLabel();
            showWeather();
            Weather.refresh(MainActivity.this, MainActivity.this::showWeather);
            handler.postDelayed(this, MINUTE_MS);
        }
    };
    private final Runnable statsTick = new Runnable() {
        @Override
        public void run() {
            updateMemStats();
            handler.postDelayed(this, STATS_MS);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        density = getResources().getDisplayMetrics().density;
        COLUMNS = Math.max(3, Math.min(6, prefs().getInt("columns", getResources().getInteger(R.integer.columns))));
        lite = prefs().getBoolean("lite", false);
        liveTvPkg = getString(R.string.live_tv_package).trim();
        if (liveTvPkg.isEmpty()) liveTvPkg = detectLiveTvPackage();

        root = findViewById(R.id.root);
        libraryTitle = findViewById(R.id.libraryTitle);
        emptyHint = findViewById(R.id.emptyHint);
        applyWallpaper();
        glass = findViewById(R.id.glass);
        ambient = findViewById(R.id.ambient);
        heroName = findViewById(R.id.heroName);
        ambientGlow = new GradientDrawable();
        ambientGlow.setGradientType(GradientDrawable.RADIAL_GRADIENT);
        ambientGlow.setGradientCenter(0.32f, 0.42f);
        ambient.setBackground(ambientGlow);
        ambient.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) ->
                ambientGlow.setGradientRadius((r - l) * 0.62f));
        greeting = findViewById(R.id.greeting);
        weatherView = findViewById(R.id.weather);
        memStatsView = findViewById(R.id.memStats);
        nowPlayingView = findViewById(R.id.nowPlaying);
        btnWifi = findViewById(R.id.btnWifi);
        sessionMgr = getSystemService(MediaSessionManager.class);
        sessionListener = new ComponentName(this, SessionListener.class);

        grid = findViewById(R.id.grid);
        grid.setLayoutManager(new GridLayoutManager(this, COLUMNS));
        grid.setHasFixedSize(true);
        grid.setItemAnimator(null);
        dockDecoration = new DockDecoration(COLUMNS, density);
        grid.addItemDecoration(dockDecoration);
        if (!lite) grid.setLayoutAnimation(new LayoutAnimationController(
                AnimationUtils.loadAnimation(this, R.anim.tile_enter), 0.06f));
        adapter = new AppAdapter(this, this, COLUMNS);
        grid.setAdapter(adapter);

        // El dock queda abajo; la rejilla queda fuera hasta pulsar Abajo.
        grid.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (r-l != or-ol) grid.post(this::updateEmpty);
            int h = b - t;
            int dockRow = (int) ((145 + 6 + 12) * density);   // item height plus DockDecoration offsets
            int want = libraryMode ? (int)(12*density) : Math.max(0, h - dockRow - (int) (30 * density));
            if (grid.getPaddingTop() != want) {
                grid.setPadding(grid.getPaddingLeft(), want, grid.getPaddingRight(), grid.getPaddingBottom());
            }
        });

        // Keep the glass glued to its tile while the grid scrolls.
        grid.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override
            public void onScrolled(@NonNull RecyclerView rv, int dx, int dy) {
                if (!glassShown) return;
                glassTargetY -= dy;
                if (springY.isRunning()) springY.animateToFinalPosition(glassTargetY);
                else glass.setTranslationY(glassTargetY);
            }
        });

        // Liquid feel: soft springs on the highlight's position.
        springX = new SpringAnimation(glass, DynamicAnimation.TRANSLATION_X);
        springY = new SpringAnimation(glass, DynamicAnimation.TRANSLATION_Y);
        for (SpringAnimation s : new SpringAnimation[]{springX, springY}) {
            s.setSpring(new SpringForce().setStiffness(260f).setDampingRatio(0.58f));
        }

        View btnInputs = findViewById(R.id.btnInputs);
        View btnTools = findViewById(R.id.btnTools);
        View btnSettings = findViewById(R.id.btnSettings);
        btnInputs.setOnClickListener(v -> showInputs());
        btnWifi.setOnClickListener(v -> open(new Intent(Settings.ACTION_WIFI_SETTINGS)));
        btnTools.setOnClickListener(v -> showTools());
        btnSettings.setOnClickListener(v -> showLauncherSettings());
        findViewById(R.id.btnLibrary).setOnClickListener(v -> { if (libraryMode) showHome(); else showLibrary(""); });
        findViewById(R.id.btnSearch).setOnClickListener(v -> askSearch());
        findViewById(R.id.btnLibrary).setOnLongClickListener(v -> { showCategories(); return true; });
        appChanges = new android.content.BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) { adapter.refresh(MainActivity.this::updateEmpty); }
        };
        android.content.IntentFilter packages = new android.content.IntentFilter(Intent.ACTION_PACKAGE_ADDED);
        packages.addAction(Intent.ACTION_PACKAGE_REMOVED);
        packages.addAction(Intent.ACTION_PACKAGE_CHANGED);
        packages.addDataScheme("package");
        registerReceiver(appChanges, packages);
        btnSettings.setOnLongClickListener(v -> {
            unhideAllApps();
            return true;
        });

        // Keep focus on the top bar at its ends and at the top: Android's focus finder would otherwise
        // jump to a tile far below when there is nothing in that direction.
        View.OnKeyListener pillKeys = (v, keyCode, event) -> {
            if (event.getAction() != KeyEvent.ACTION_DOWN) return false;
            if (keyCode == KeyEvent.KEYCODE_DPAD_UP) return true;
            if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT && v.getId() == R.id.btnInputs) return true;
            return keyCode == KeyEvent.KEYCODE_DPAD_RIGHT && v.getId() == R.id.btnSettings;
        };
        btnInputs.setOnKeyListener(pillKeys);
        btnWifi.setOnKeyListener(pillKeys);
        findViewById(R.id.btnLibrary).setOnKeyListener(pillKeys);
        findViewById(R.id.btnSearch).setOnKeyListener(pillKeys);
        btnTools.setOnKeyListener(pillKeys);
        btnSettings.setOnKeyListener(pillKeys);

        // Hide the glass when focus leaves the tiles.
        getWindow().getDecorView().getViewTreeObserver().addOnGlobalFocusChangeListener((oldF, newF) -> {
            boolean onTile = newF != null && newF.getId() == R.id.card;
            if (!onTile) hideGlass();
        });

        ConnectivityManager cm = getSystemService(ConnectivityManager.class);
        if (cm != null) cm.registerDefaultNetworkCallback(networkCallback);
    }

    @Override
    protected void onResume() {
        super.onResume();
        glassShown = false;
        glass.setAlpha(0f);
        heroShown = false;
        heroName.setAlpha(0f);
        ambient.setAlpha(0f);
        // Read these before reload(): rebinding can move focus to the first tile and overwrite them.
        final String returnKey = lastFocusedKey;
        final int returnSlot = lastFocused;
        adapter.refresh(() -> { updateEmpty(); int pos = adapter.positionOf(returnKey); focusTile(pos >= 0 ? pos : returnSlot); });
        if (firstPaint) {
            grid.scheduleLayoutAnimation();
            firstPaint = false;
        }
        updateGreeting();
        updateWifiLabel();
        showWeather();
        Weather.refresh(this, this::showWeather);
        watchNowPlaying(true);
        updateMemStats();
        handler.postDelayed(minuteTick, MINUTE_MS);
        handler.postDelayed(statsTick, STATS_MS);

        // Return to the app we left from, or the same slot if that app is gone. Always refocus: after
        // reload() the view that holds focus may no longer show the app it had.
        grid.post(() -> {
            int pos = adapter.positionOf(returnKey);
            focusTile(pos >= 0 ? pos : returnSlot);
        });
    }

    @Override
    protected void onPause() {
        super.onPause();
        // Preserve the explicitly paired LAN session while another app is open.
        // canControl rejects commands until FastLauncher is foreground again.
        if (mobileRemote != null && !mobileRemote.isPaired()) stopRemote();
        handler.removeCallbacks(minuteTick);
        handler.removeCallbacks(statsTick);
        watchNowPlaying(false);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        stopRemote();
        if (appChanges != null) unregisterReceiver(appChanges);
        if (adapter != null) adapter.close();
        wallpaperWorker.shutdownNow();
        ConnectivityManager cm = getSystemService(ConnectivityManager.class);
        if (cm != null) cm.unregisterNetworkCallback(networkCallback);
    }

    @Override
    public void onBackPressed() {
        if (libraryMode) showHome();
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            int code = event.getKeyCode();
            if (code == KeyEvent.KEYCODE_TV_INPUT || code == KeyEvent.KEYCODE_AVR_INPUT) {
                openOemInputs();
                return true;
            }
            if (code == KeyEvent.KEYCODE_TV) {
                openLiveTv();
                return true;
            }
            int hdmi = hdmiKeyIndex(code);
            if (hdmi >= 0) {
                List<TvInputInfo> hdmis = hdmiInputs();
                if (hdmi < hdmis.size()) {
                    switchInput(hdmis.get(hdmi).getId());
                } else {
                    showInputs();
                }
                return true;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    private void updateEmpty() {
        int count = adapter.getItemCount();
        int spans = libraryMode ? COLUMNS : Math.max(1,Math.min(COLUMNS,count));
        GridLayoutManager lm = (GridLayoutManager) grid.getLayoutManager();
        if (lm.getSpanCount() != spans) lm.setSpanCount(spans);
        int horizontal = libraryMode ? 0 : Math.max(0, grid.getWidth() * (COLUMNS-spans) / (2*COLUMNS));
        if (grid.getPaddingLeft() != horizontal || grid.getPaddingRight() != horizontal)
            grid.setPadding(horizontal,grid.getPaddingTop(),horizontal,grid.getPaddingBottom());
        emptyHint.setVisibility(adapter.getItemCount() == 0 ? View.VISIBLE : View.GONE);
        emptyHint.setText(libraryMode ? "No hay aplicaciones que coincidan" : "Añade favoritos desde Todas las apps (mantén OK)");
    }
    private void changeMode(boolean all, String query) {
        libraryMode = all; searchQuery = query == null ? "" : query;
        hideGlass(); hideHero(); ++focusGeneration;
        dockDecoration.setEnabled(!all);
        grid.invalidateItemDecorations();
        grid.setPadding(grid.getPaddingLeft(), all ? (int)(12*density) :
                Math.max(0, grid.getHeight() - (int)(193*density)), grid.getPaddingRight(), grid.getPaddingBottom());
        libraryTitle.setText(all ? (searchQuery.isEmpty() ? "Todas las apps" : "Buscar: " + searchQuery) : "Favoritos");
        libraryTitle.setVisibility(all ? View.GONE : View.VISIBLE);
        ((TextView)findViewById(R.id.btnLibrary)).setText(all ? "Inicio" : "Apps");
        findViewById(R.id.btnLibrary).setContentDescription(all ? "Volver al inicio" : "Todas las apps");
        ((TextView)findViewById(R.id.btnSearch)).setContentDescription(searchQuery.isEmpty() ? "Buscar" : "Buscar: " + searchQuery);
        adapter.setMode(all, searchQuery); updateEmpty();
        grid.scrollToPosition(0); grid.post(() -> focusTile(0));
    }
    private void showLibrary(String query) { changeMode(true, query); }
    private void showHome() { changeMode(false, ""); }
    private void showCategories() {
        String[] names = {"Todas las apps","Recientes","Juegos","Música y audio","Vídeo","Otras"};
        int[] types = {-10,-11,0,1,2,-12};
        new android.app.AlertDialog.Builder(this).setTitle("Biblioteca")
            .setItems(names,(d,i)-> {
                showLibrary("");
                adapter.setCategory(types[i]);
                updateEmpty(); grid.post(() -> focusTile(0));
                ((TextView)findViewById(R.id.btnLibrary)).setContentDescription("Inicio · " + names[i]);
            }).setNegativeButton("Cancelar",null).show();
    }
    private void askSearch() {
        android.widget.EditText field = new android.widget.EditText(this);
        field.setSingleLine(true); field.setText(searchQuery); field.setHint("Nombre de la app");
        new android.app.AlertDialog.Builder(this).setTitle("Buscar aplicaciones").setView(field)
            .setPositiveButton("Buscar", (d,w) -> showLibrary(field.getText().toString()))
            .setNegativeButton("Cancelar", null).show();
    }
    private void showLauncherSettings() {
        String[] options = {"Estilo Glass / modo ligero", "Columnas del dock y biblioteca",
            "Elegir fondo", "Restaurar fondo", "Tiempo (ciudad opcional)", "Mando móvil",
            "Mostrar apps ocultas", "Ajustes de Android", "Acceso a multimedia"};
        new android.app.AlertDialog.Builder(this).setTitle("FastLauncher · Ajustes")
            .setItems(options, (d,i) -> {
                if (i == 0) new android.app.AlertDialog.Builder(this).setTitle("Estilo")
                    .setSingleChoiceItems(new String[]{"Glass", "Ligero (sin paisaje ni animación de entrada)"}, lite ? 1 : 0,
                        (dialog,which) -> { prefs().edit().putBoolean("lite",which == 1).apply(); dialog.dismiss(); recreate(); }).show();
                else if (i == 1) new android.app.AlertDialog.Builder(this).setTitle("Columnas")
                    .setSingleChoiceItems(new String[]{"3","4","5","6"}, COLUMNS-3,
                        (dialog,which) -> { prefs().edit().putInt("columns",which+3).apply(); dialog.dismiss(); recreate(); }).show();
                else if (i == 2) {
                    Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("image/*").addCategory(Intent.CATEGORY_OPENABLE);
                    try { startActivityForResult(pick, 81); } catch (ActivityNotFoundException e) { Toast.makeText(this,"No hay selector de imágenes instalado",Toast.LENGTH_LONG).show(); }
                } else if (i == 3) { prefs().edit().remove("wallpaper").apply(); applyWallpaper(); }
                else if (i == 4) {
                    android.widget.EditText city = new android.widget.EditText(this);
                    city.setSingleLine(true); city.setHint("Ciudad (vacío = desactivado)");
                    city.setText(getSharedPreferences(Weather.PREFS, MODE_PRIVATE).getString("city",""));
                    new android.app.AlertDialog.Builder(this).setTitle("Tiempo · Open-Meteo")
                      .setMessage("Solo se consulta la ciudad que indiques. No se usa GPS.")
                      .setView(city).setPositiveButton("Guardar",(x,y)-> {
                        getSharedPreferences(Weather.PREFS,MODE_PRIVATE).edit().putString("city",city.getText().toString().trim()).remove("line").remove("at").apply();
                        showWeather(); Weather.refresh(this,this::showWeather);
                      }).setNegativeButton("Cancelar",null).show();
                } else if (i == 5) showRemote();
                else if (i == 6) unhideAllApps();
                else if (i == 7) open(new Intent(Settings.ACTION_SETTINGS));
                else if (i == 8) open(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS));
            }).setNegativeButton("Cerrar",null).show();
    }
    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request,result,data);
        if (request != 81 || result != RESULT_OK || data == null || data.getData() == null) return;
        try {
            getContentResolver().takePersistableUriPermission(data.getData(), Intent.FLAG_GRANT_READ_URI_PERMISSION);
            prefs().edit().putString("wallpaper",data.getData().toString()).apply(); applyWallpaper();
        } catch (Exception e) { Toast.makeText(this,"No se pudo guardar el permiso de imagen",Toast.LENGTH_LONG).show(); }
    }
    private void applyWallpaper() {
        ImageView wall = findViewById(R.id.wallpaper);
        wall.setImageResource(lite ? R.drawable.bg_home : R.drawable.bg_glass);
        String uri = prefs().getString("wallpaper","");
        if (lite || uri.isEmpty()) return;
        wallpaperWorker.execute(() -> {
            try {
                android.graphics.BitmapFactory.Options o = new android.graphics.BitmapFactory.Options();
                o.inJustDecodeBounds = true;
                try (java.io.InputStream in = getContentResolver().openInputStream(Uri.parse(uri))) { android.graphics.BitmapFactory.decodeStream(in,null,o); }
                o.inSampleSize = 1;
                while (o.outWidth / o.inSampleSize > 1920 || o.outHeight / o.inSampleSize > 1080) o.inSampleSize *= 2;
                o.inJustDecodeBounds = false;
                android.graphics.Bitmap image;
                try (java.io.InputStream in = getContentResolver().openInputStream(Uri.parse(uri))) { image = android.graphics.BitmapFactory.decodeStream(in,null,o); }
                handler.post(() -> { if (!isDestroyed() && uri.equals(prefs().getString("wallpaper","")) && image != null) wall.setImageBitmap(image); });
            } catch (Exception ignored) {}
        });
    }
    private void showNativeRemote() {
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setGravity(Gravity.CENTER_HORIZONTAL);
        int pad = (int)(16*density); panel.setPadding(pad,pad,pad,pad);
        TextView text = new TextView(this);
        text.setText("Abre Google TV o Google Home en tu iPhone o Android. Conecta el móvil a la misma Wi-Fi, elige esta TV e introduce el código que aparecerá en pantalla. El mando nativo controla también las aplicaciones y el teclado.\nEscanea el QR para ver la guía oficial.");
        text.setTextSize(16); text.setGravity(Gravity.CENTER); panel.addView(text);
        try {
            int side=256;
            com.google.zxing.common.BitMatrix m=new com.google.zxing.qrcode.QRCodeWriter().encode("https://support.google.com/googletv/answer/11136134?hl=es",com.google.zxing.BarcodeFormat.QR_CODE,side,side);
            int[] pixels=new int[side*side];
            for(int y=0;y<side;y++)for(int x=0;x<side;x++)pixels[y*side+x]=m.get(x,y)?Color.BLACK:Color.WHITE;
            ImageView qr=new ImageView(this);qr.setImageBitmap(android.graphics.Bitmap.createBitmap(pixels,side,side,android.graphics.Bitmap.Config.ARGB_8888));
            qr.setContentDescription("Guía oficial del mando Google TV");int size=(int)(156*density);panel.addView(qr,new LinearLayout.LayoutParams(size,size));
        } catch(Exception ignored) {}
        new android.app.AlertDialog.Builder(this).setTitle("Mando móvil completo").setView(panel).setPositiveButton("Listo",null).show();
    }
    private void showRemote() {
        if (mobileRemote != null && !mobileRemote.isRunning()) stopRemote();
        if (mobileRemote == null) {
            try {
                mobileRemote = MobileRemoteServer.start(this, new MobileRemoteServer.Listener() {
                    @Override public void onPaired() {
                        if (remotePairing != null) remotePairing.dismiss();
                    }
                    @Override public boolean canControl() { return mobileRemote != null && hasWindowFocus(); }
                    @Override public void onKey(String key) {
                        int code;
                        switch (key) {
                            case "UP": code = KeyEvent.KEYCODE_DPAD_UP; break;
                            case "DOWN": code = KeyEvent.KEYCODE_DPAD_DOWN; break;
                            case "LEFT": code = KeyEvent.KEYCODE_DPAD_LEFT; break;
                            case "RIGHT": code = KeyEvent.KEYCODE_DPAD_RIGHT; break;
                            case "OK": code = KeyEvent.KEYCODE_DPAD_CENTER; break;
                            case "BACK": onBackPressed(); return;
                            case "HOME": showHome(); return;
                            default: return;
                        }
                        long now = android.os.SystemClock.uptimeMillis();
                        dispatchKeyEvent(new KeyEvent(now,now,KeyEvent.ACTION_DOWN,code,0,0,-1,0,0,android.view.InputDevice.SOURCE_DPAD));
                        dispatchKeyEvent(new KeyEvent(now,android.os.SystemClock.uptimeMillis(),KeyEvent.ACTION_UP,code,0,0,-1,0,0,android.view.InputDevice.SOURCE_DPAD));
                    }
                    @Override public void onSearch(String query) {
                        if (mobileRemote != null && hasWindowFocus()) showLibrary(query);
                    }
                });
            } catch (java.io.IOException e) {
                Toast.makeText(this,"Conecta la TV y el móvil a la misma red local",Toast.LENGTH_LONG).show(); return;
            }
        }
        handler.removeCallbacks(remoteExpiryTick);
        handler.postDelayed(remoteExpiryTick, 30_000L);
        getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        LinearLayout pairing = new LinearLayout(this);
        pairing.setOrientation(LinearLayout.VERTICAL);
        pairing.setGravity(Gravity.CENTER_HORIZONTAL);
        int pad = (int)(16*density);
        pairing.setPadding(pad,pad,pad,pad);
        TextView instructions = new TextView(this);
        instructions.setText(mobileRemote.isPaired() ?
                "Mando web ya conectado. Vuelve a su pestaña en el móvil. Para emparejar otro, pulsa Renovar código." :
                "Escanea el QR con la cámara o abre en el navegador:\n" + mobileRemote.getUrl() +
                "\nPIN: " + mobileRemote.getPin() + "\nUsa solo una red privada de confianza. El diálogo se cerrará automáticamente al conectar.");
        instructions.setTextSize(16);
        instructions.setGravity(Gravity.CENTER);
        pairing.addView(instructions);
        try {
            int side = 256;
            com.google.zxing.common.BitMatrix matrix = new com.google.zxing.qrcode.QRCodeWriter().encode(
                mobileRemote.getUrl(), com.google.zxing.BarcodeFormat.QR_CODE, side, side);
            int[] pixels = new int[side*side];
            for (int y=0;y<side;y++) for (int x=0;x<side;x++) pixels[y*side+x] = matrix.get(x,y) ? Color.BLACK : Color.WHITE;
            ImageView qr = new ImageView(this);
            qr.setImageBitmap(android.graphics.Bitmap.createBitmap(pixels,side,side,android.graphics.Bitmap.Config.ARGB_8888));
            qr.setContentDescription("Código QR para abrir el mando móvil");
            int size = (int)(156*density);
            pairing.addView(qr,new LinearLayout.LayoutParams(size,size));
        } catch (Exception ignored) { /* URL visible as fallback */ }
        remotePairing = new android.app.AlertDialog.Builder(this).setTitle("Mando móvil").setView(pairing)
            .setPositiveButton("Listo",null).setNeutralButton("Renovar código",(d,w)->{stopRemote();showRemote();})
            .setNegativeButton("Detener",(d,w)->stopRemote()).show();
    }
    private void stopRemote() {
        handler.removeCallbacks(remoteExpiryTick);
        if (mobileRemote != null) { mobileRemote.close(); mobileRemote = null; }
        if (remotePairing != null) { remotePairing.dismiss(); remotePairing = null; }
        getWindow().clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    // ---- glass highlight -------------------------------------------------------------------------

    @Override
    public void onTileFocused(int position, View card) {
        lastFocused = position;
        lastFocusedKey = adapter.keyAt(position);
        // Tile rect in root coordinates, using layout positions (ignores the scale animation).
        Rect r = new Rect(0, 0, card.getWidth(), card.getHeight());
        root.offsetDescendantRectToMyCoords(card, r);
        float pad = 6f * density;        // matches GlassView's glow inset
        float w = card.getWidth() * AppAdapter.FOCUS_SCALE + 2 * pad;
        float h = card.getHeight() * AppAdapter.FOCUS_SCALE + 2 * pad;
        float x = r.exactCenterX() - w / 2f;
        float y = r.exactCenterY() - h / 2f;

        ViewGroup.LayoutParams lp = glass.getLayoutParams();
        if (lp.width != (int) w || lp.height != (int) h) {
            lp.width = (int) w;
            lp.height = (int) h;
            glass.setLayoutParams(lp);
            glass.setRadius(16f * density * AppAdapter.FOCUS_SCALE + pad);
        }
        glassTargetX = x;
        glassTargetY = y;
        if (!glassShown || lite) {
            springX.cancel();
            springY.cancel();
            glass.setTranslationX(x);
            glass.setTranslationY(y);
            glass.animate().alpha(1f).setDuration(lite ? 0 : 180).start();
            glassShown = true;
        } else {
            springX.animateToFinalPosition(x);
            springY.animateToFinalPosition(y);
        }
        View item = (View) card.getParent();
        if (!libraryMode) {
            // Dock: park it at the bottom of the screen and show the top shelf for this app.
            int decoratedTop = item.getTop() - (int) (6 * density);
            int dy = decoratedTop - grid.getPaddingTop();
            if (Math.abs(dy) > 1) grid.smoothScrollBy(0, dy);
            if (!lite) showHero(position, r.top - dy);
        } else {
            hideHero();
            // Scroll just enough so the whole glass (not only the tile) is visible.
            Rect want = new Rect(0, -(int) pad * 2, item.getWidth(), item.getHeight() + (int) pad);
            grid.requestChildRectangleOnScreen(item, want, false);
        }
    }

    // ---- top shelf -------------------------------------------------------------------------------

    private void showHero(int position, float dockTopInRoot) {
        String label = adapter.labelAt(position);
        int color = adapter.ambientColorAt(position);
        float y = dockTopInRoot - 14 * density - 26 * density - heroName.getHeight();
        boolean changed = !label.contentEquals(heroName.getText());

        if (!heroShown) {
            heroName.setText(label);
            heroName.setY(y);
            heroName.setTranslationX(0f);
            heroName.animate().alpha(1f).setDuration(260).start();
            setAmbient(color);
            ambient.animate().alpha(1f).setDuration(600).start();
            heroShown = true;
        } else if (changed) {
            heroName.animate().alpha(0f).translationX(-12 * density).setDuration(120).withEndAction(() -> {
                heroName.setText(label);
                heroName.setY(y);
                heroName.setTranslationX(12 * density);
                heroName.animate().alpha(1f).translationX(0f).setDuration(200).start();
            }).start();
            if (color != ambientColor) {
                ambient.animate().alpha(0.35f).setDuration(200).withEndAction(() -> {
                    setAmbient(color);
                    ambient.animate().alpha(1f).setDuration(500).start();
                }).start();
            }
        } else {
            heroName.setY(y);
        }
    }

    private void setAmbient(int color) {
        ambientColor = color;
        float[] hsv = new float[3];
        Color.colorToHSV(color, hsv);
        hsv[1] *= 0.40f;
        hsv[2] = Math.min(hsv[2], 0.52f);
        int c = Color.HSVToColor(hsv) & 0x00FFFFFF;
        ambientGlow.setColors(new int[]{0x3A000000 | c, 0x14000000 | c, 0x00000000});
    }

    private void hideHero() {
        if (!heroShown) return;
        heroShown = false;
        heroName.animate().alpha(0f).setDuration(160).start();
        ambient.animate().alpha(0f).setDuration(300).start();
    }

    private void hideGlass() {
        if (!glassShown) return;
        glassShown = false;
        glass.animate().alpha(0f).setDuration(160).start();
    }

    // ---- navigation ------------------------------------------------------------------------------

    @Override
    public boolean onTileVerticalKey(int position, int keyCode) {
        int count = adapter.getItemCount();
        if (!libraryMode && keyCode == KeyEvent.KEYCODE_DPAD_DOWN) { showLibrary(""); return true; }
        int target;
        if (keyCode == KeyEvent.KEYCODE_DPAD_UP) {
            if (position < COLUMNS) return false;          // dock row: let focus move to the top bar
            target = position - COLUMNS;
        } else {
            int lastRowStart = ((count - 1) / COLUMNS) * COLUMNS;
            if (position >= lastRowStart) return true;     // already on the last row: stay put
            target = Math.min(position + COLUMNS, count - 1);
        }
        focusTile(target);
        return true;
    }

    private void focusTile(int position) {
        if (adapter.getItemCount() == 0) { findViewById(R.id.btnLibrary).requestFocus(); return; }
        final int pos = Math.max(0, Math.min(position, adapter.getItemCount() - 1));
        RecyclerView.ViewHolder vh = grid.findViewHolderForAdapterPosition(pos);
        if (vh != null) {
            View card = vh.itemView.findViewById(R.id.card);
            // Already focused (e.g. back from an app): no focus change fires, so restore the glass by hand.
            if (card.isFocused()) onTileFocused(pos, card);
            else card.requestFocus();
            return;
        }
        int generation = ++focusGeneration;
        grid.scrollToPosition(pos);
        grid.post(() -> {
            if (generation != focusGeneration) return;
            RecyclerView.ViewHolder h = grid.findViewHolderForAdapterPosition(pos);
            if (h != null) h.itemView.findViewById(R.id.card).requestFocus();
        });
    }

    // ---- top bar ---------------------------------------------------------------------------------

    private void updateMemStats() {
        ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
        ActivityManager am = (ActivityManager) getSystemService(ACTIVITY_SERVICE);
        if (am != null) am.getMemoryInfo(mi);
        long diskFree = 0, diskTotal = 0;
        try {
            StatFs fs = new StatFs("/data");
            diskFree = fs.getAvailableBytes();
            diskTotal = fs.getTotalBytes();
        } catch (Exception ignored) {
        }
        memStatsView.setText(getString(R.string.mem_stats,
                humanSize(mi.availMem), humanSize(mi.totalMem),
                humanSize(diskFree), humanSize(diskTotal)));
    }

    private static String humanSize(long bytes) {
        if (bytes >= 1_000_000_000L) {
            return String.format(Locale.getDefault(), "%.1f GB", bytes / 1_000_000_000.0);
        }
        return String.format(Locale.getDefault(), "%.0f MB", bytes / 1_000_000.0);
    }

    private void showWeather() {
        String line = Weather.line(this);
        int want = line.isEmpty() ? View.GONE : View.VISIBLE;
        boolean changed = weatherView.getVisibility() != want
                || (want == View.VISIBLE && !line.contentEquals(weatherView.getText()));
        if (line.isEmpty()) {
            weatherView.setVisibility(View.GONE);
        } else {
            weatherView.setText(line);
            weatherView.setVisibility(View.VISIBLE);
        }
        if (changed) weatherView.post(this::rebindGlass);
    }

    private void rebindGlass() {
        RecyclerView.ViewHolder vh = grid.findViewHolderForAdapterPosition(lastFocused);
        if (vh == null) return;
        View card = vh.itemView.findViewById(R.id.card);
        if (card != null && card.isFocused()) onTileFocused(lastFocused, card);
    }

    private void watchNowPlaying(boolean on) {
        if (sessionMgr == null) return;
        if (!on) {
            detachPlaying();
            try {
                sessionMgr.removeOnActiveSessionsChangedListener(sessionsChanged);
            } catch (Exception ignored) {
            }
            return;
        }
        try {
            sessionMgr.addOnActiveSessionsChangedListener(sessionsChanged, sessionListener, handler);
            onSessions(sessionMgr.getActiveSessions(sessionListener));
        } catch (SecurityException e) {
            nowPlayingView.setVisibility(View.GONE);
        }
    }

    private void onSessions(List<MediaController> sessions) {
        detachPlaying();
        MediaController best = null;
        if (sessions != null) {
            for (MediaController c : sessions) {
                PlaybackState st = c.getPlaybackState();
                if (st != null && st.getState() == PlaybackState.STATE_PLAYING) {
                    best = c;
                    break;
                }
            }
        }
        if (best == null) {
            nowPlayingView.setVisibility(View.GONE);
            return;
        }
        playingCtrl = best;
        playingCb = new MediaController.Callback() {
            @Override
            public void onMetadataChanged(MediaMetadata metadata) {
                handler.post(() -> paintPlaying());
            }

            @Override
            public void onPlaybackStateChanged(PlaybackState state) {
                handler.post(() -> paintPlaying());
            }
        };
        best.registerCallback(playingCb, handler);
        paintPlaying();
    }

    private void paintPlaying() {
        if (playingCtrl == null) return;
        PlaybackState st = playingCtrl.getPlaybackState();
        if (st == null || st.getState() != PlaybackState.STATE_PLAYING) {
            nowPlayingView.setVisibility(View.GONE);
            return;
        }
        MediaMetadata md = playingCtrl.getMetadata();
        String title = md != null ? md.getString(MediaMetadata.METADATA_KEY_TITLE) : null;
        String artist = md != null ? md.getString(MediaMetadata.METADATA_KEY_ARTIST) : null;
        if (title == null || title.isEmpty()) {
            nowPlayingView.setVisibility(View.GONE);
            return;
        }
        String line = (artist != null && !artist.isEmpty()) ? title + "  ·  " + artist : title;
        nowPlayingView.setText(getString(R.string.now_playing, line));
        nowPlayingView.setVisibility(View.VISIBLE);
    }

    private void detachPlaying() {
        if (playingCtrl != null && playingCb != null) {
            try {
                playingCtrl.unregisterCallback(playingCb);
            } catch (Exception ignored) {
            }
        }
        playingCtrl = null;
        playingCb = null;
    }

    private void updateGreeting() {
        int hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY);
        int res;
        if (hour < 5) res = R.string.good_night;
        else if (hour < 12) res = R.string.good_morning;
        else if (hour < 17) res = R.string.good_afternoon;
        else if (hour < 22) res = R.string.good_evening;
        else res = R.string.good_night;
        greeting.setText(res);
    }

    /** Shows the Wi-Fi network name on the button when we can read it, otherwise the connection type. */
    private void updateWifiLabel() {
        String text = getString(R.string.wifi);
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            Network net = cm != null ? cm.getActiveNetwork() : null;
            NetworkCapabilities caps = net != null ? cm.getNetworkCapabilities(net) : null;
            if (caps == null) {
                text = getString(R.string.offline);
            } else if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) {
                text = getString(R.string.ethernet);
            } else if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                WifiInfo info = wm != null ? wm.getConnectionInfo() : null;
                String ssid = info != null ? info.getSSID() : null;
                if (ssid != null) {
                    ssid = ssid.replace("\"", "").trim();
                    if (!ssid.isEmpty() && !ssid.contains("unknown") && !ssid.equals("0x")) text = ssid;
                }
            }
            if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                    && !text.equals(getString(R.string.offline))) {
                text = getString(R.string.vpn_ssid, text);
            }
        } catch (Exception ignored) {
        }
        btnWifi.setText(text);
    }

    @Override
    public void onTileLongPress(int position, View card) {
        String pkg = adapter.pkgAt(position);
        if (pkg == null) return;
        View panel = getLayoutInflater().inflate(R.layout.popup_inputs, root, false);
        LinearLayout rows = panel.findViewById(R.id.rows);
        int width = Math.max((int) (220 * density), card.getWidth());
        final PopupWindow popup = new PopupWindow(panel, width, ViewGroup.LayoutParams.WRAP_CONTENT, true);
        popup.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        popup.setOutsideTouchable(true);
        popup.setAnimationStyle(0);
        List<String> dock = AppAdapter.loadDock(this, COLUMNS);
        int dockAt = dock.indexOf(pkg);
        if (dockAt >= 0) {
            if (dockAt > 0) {
                addMenuRow(rows, popup, getString(R.string.dock_left), () -> moveDock(pkg, -1));
            }
            if (dockAt < dock.size() - 1) {
                addMenuRow(rows, popup, getString(R.string.dock_right), () -> moveDock(pkg, 1));
            }
            addMenuRow(rows, popup, getString(R.string.dock_remove), () -> removeFromDock(pkg));
        } else {
            addMenuRow(rows, popup, getString(R.string.dock_add), () -> addToDock(pkg));
        }
        addMenuRow(rows, popup, getString(R.string.hide_app), () -> hideApp(pkg));
        addMenuRow(rows, popup, getString(R.string.app_info), () -> {
            Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + pkg));
            open(i);
        });
        popup.showAsDropDown(card, 0, (int) (8 * density));
        if (rows.getChildCount() > 0) rows.getChildAt(0).requestFocus();
    }

    private void addMenuRow(LinearLayout rows, PopupWindow popup, String title, Runnable action) {
        View row = getLayoutInflater().inflate(R.layout.item_input, rows, false);
        row.findViewById(R.id.icon).setVisibility(View.GONE);
        row.findViewById(R.id.dot).setVisibility(View.GONE);
        ((TextView) row.findViewById(R.id.title)).setText(title);
        ((TextView) row.findViewById(R.id.status)).setVisibility(View.GONE);
        row.setOnClickListener(v -> {
            action.run();
            popup.dismiss();
        });
        rows.addView(row);
    }

    private void addToDock(String pkg) {
        List<String> dock = AppAdapter.loadDock(this, COLUMNS);
        dock.remove(pkg);
        if (dock.size() >= COLUMNS) dock.remove(dock.size() - 1);
        dock.add(pkg);
        AppAdapter.saveDock(this, dock);
        adapter.reload();
        updateEmpty();
        grid.post(() -> focusTile(Math.max(0, dock.indexOf(pkg))));
    }

    private void removeFromDock(String pkg) {
        List<String> dock = AppAdapter.loadDock(this, COLUMNS);
        dock.remove(pkg);
        AppAdapter.saveDock(this, dock);
        adapter.reload();
        updateEmpty();
        grid.post(() -> focusTile(lastFocused));
    }

    private void moveDock(String pkg, int dir) {
        List<String> dock = AppAdapter.loadDock(this, COLUMNS);
        int i = dock.indexOf(pkg);
        int j = i + dir;
        if (i < 0 || j < 0 || j >= dock.size()) return;
        Collections.swap(dock, i, j);
        AppAdapter.saveDock(this, dock);
        adapter.reload();
        updateEmpty();
        grid.post(() -> focusTile(j));
    }

    private void hideApp(String pkg) {
        SharedPreferences p = getSharedPreferences("launcher", MODE_PRIVATE);
        Set<String> hidden = new HashSet<>(p.getStringSet("user_hidden", Collections.emptySet()));
        hidden.add(pkg);
        p.edit().putStringSet("user_hidden", hidden).apply();
        adapter.reload();
        updateEmpty();
        Toast.makeText(this, R.string.hidden_toast, Toast.LENGTH_LONG).show();
        grid.post(() -> focusTile(Math.min(lastFocused, Math.max(0, adapter.getItemCount() - 1))));
    }

    private void unhideAllApps() {
        getSharedPreferences("launcher", MODE_PRIVATE).edit().remove("user_hidden").apply();
        adapter.reload();
        updateEmpty();
        Toast.makeText(this, R.string.unhidden_toast, Toast.LENGTH_SHORT).show();
    }

    private void open(Intent i) {
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            startActivity(i);
        } catch (ActivityNotFoundException e) {
            Toast.makeText(this, R.string.not_available, Toast.LENGTH_SHORT).show();
        } catch (SecurityException e) {
            Toast.makeText(this, R.string.not_available, Toast.LENGTH_SHORT).show();
        }
    }

    private boolean tryOpen(Intent i) {
        return tryOpen(i, Intent.FLAG_ACTIVITY_NEW_TASK);
    }

    private boolean tryOpen(Intent i, int flags) {
        i.addFlags(flags);
        try {
            startActivity(i);
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    /**
     * MediaTek Live TV only switches HDMI if VIEW has the channel MIME type and a fresh task.
     * CLEAR_TOP/SINGLE_TOP reused a dead Turnkey activity, so the Home screen never left.
     */
    private void switchInput(String inputId) {
        Uri uri = TvContract.buildChannelUriForPassthroughInput(inputId);
        int flags = Intent.FLAG_ACTIVITY_NEW_TASK;
        if (!liveTvPkg.isEmpty()) {
            Intent named = new Intent(Intent.ACTION_VIEW);
            named.setDataAndType(uri, "vnd.android.cursor.item/channel");
            named.setClassName(liveTvPkg, "com.mediatek.wwtv.tvcenter.nav.TurnkeyUiMainActivity");
            named.addCategory(Intent.CATEGORY_DEFAULT);
            decorateInput(named, inputId);
            if (tryOpen(named, flags)) return;
            Intent pkg = new Intent(Intent.ACTION_VIEW);
            pkg.setDataAndType(uri, "vnd.android.cursor.item/channel");
            pkg.setPackage(liveTvPkg);
            pkg.addCategory(Intent.CATEGORY_DEFAULT);
            decorateInput(pkg, inputId);
            if (tryOpen(pkg, flags)) return;
        }
        Intent view = new Intent(Intent.ACTION_VIEW);
        view.setDataAndType(uri, "vnd.android.cursor.item/channel");
        view.addCategory(Intent.CATEGORY_DEFAULT);
        decorateInput(view, inputId);
        if (tryOpen(view, flags)) return;
        openOemInputs();
    }

    /** Stock Vestel/MediaTek Entradas overlay (the remote SOURCE button). */
    private void openOemInputs() {
        if (!liveTvPkg.isEmpty()) {
            Intent named = new Intent("com.android.tv.action.VIEW_INPUTS");
            named.setClassName(liveTvPkg, "com.mediatek.wwtv.tvcenter.nav.inputpanel.InputsPanelActivity");
            if (tryOpen(named)) return;
        }
        Intent action = new Intent("com.android.tv.action.VIEW_INPUTS");
        if (tryOpen(action)) return;
        showInputs();
    }

    private void decorateInput(Intent i, String inputId) {
        i.putExtra(TvInputInfo.EXTRA_INPUT_ID, inputId);
        i.putExtra("inputId", inputId);
        i.putExtra("input_id", inputId);
        i.putExtra("input", inputId);
    }

    private void openLiveTv() {
        if (!liveTvPkg.isEmpty()) {
            Intent named = new Intent(Intent.ACTION_MAIN);
            named.setClassName(liveTvPkg, "com.mediatek.wwtv.tvcenter.nav.TurnkeyUiMainActivity");
            if (tryOpen(named)) return;
            Intent leanback = getPackageManager().getLeanbackLaunchIntentForPackage(liveTvPkg);
            if (leanback != null && tryOpen(leanback)) return;
        }
        Toast.makeText(this, R.string.not_available, Toast.LENGTH_SHORT).show();
    }

    private String detectLiveTvPackage() {
        String[] prefer = {
                "com.mediatek.wwtv.tvcenter",
                "com.google.android.tv",
                "com.android.tv"
        };
        PackageManager pm = getPackageManager();
        for (String pkg : prefer) {
            if (pm.getLeanbackLaunchIntentForPackage(pkg) != null
                    || pm.getLaunchIntentForPackage(pkg) != null) {
                return pkg;
            }
        }
        return "";
    }

    private static int hdmiKeyIndex(int keyCode) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_TV_INPUT_HDMI_1: return 0;
            case KeyEvent.KEYCODE_TV_INPUT_HDMI_2: return 1;
            case KeyEvent.KEYCODE_TV_INPUT_HDMI_3: return 2;
            case KeyEvent.KEYCODE_TV_INPUT_HDMI_4: return 3;
            default: return -1;
        }
    }

    private List<TvInputInfo> hdmiInputs() {
        List<TvInputInfo> hdmis = new ArrayList<>();
        TvInputManager tim = (TvInputManager) getSystemService(TV_INPUT_SERVICE);
        if (tim == null) return hdmis;
        for (TvInputInfo info : tim.getTvInputList()) {
            if (isPhysicalHdmi(info)) hdmis.add(info);
        }
        Collections.sort(hdmis, (a, b) -> Integer.compare(portOrder(a), portOrder(b)));
        return hdmis;
    }

    private static boolean isPhysicalHdmi(TvInputInfo info) {
        return info.isPassthroughInput()
                && info.getType() == TvInputInfo.TYPE_HDMI
                && info.getParentId() == null;
    }

    private static int portOrder(TvInputInfo info) {
        String id = info.getId();
        int hw = id.lastIndexOf("/HW");
        if (hw >= 0) {
            int n = 0;
            boolean any = false;
            for (int i = hw + 3; i < id.length(); i++) {
                char c = id.charAt(i);
                if (c >= '0' && c <= '9') {
                    n = n * 10 + (c - '0');
                    any = true;
                } else break;
            }
            if (any) return n;
        }
        return 999;
    }

    private String cecDeviceName(List<TvInputInfo> all, String parentId) {
        for (TvInputInfo child : all) {
            if (parentId.equals(child.getParentId())) {
                CharSequence n = child.loadLabel(this);
                if (n != null && n.length() > 0) return n.toString().trim();
            }
        }
        return "";
    }

    /** Shortcuts a user launcher can actually run: RAM, Bluetooth, sound, screensaver. Reboot is attempted and explained if Android blocks it. */
    private void showTools() {
        View anchor = findViewById(R.id.btnTools);
        View panel = getLayoutInflater().inflate(R.layout.popup_inputs, root, false);
        LinearLayout rows = panel.findViewById(R.id.rows);
        int width = Math.max(anchor.getWidth(), (int) (220 * density));
        final PopupWindow popup = new PopupWindow(panel, width, ViewGroup.LayoutParams.WRAP_CONTENT, true);
        popup.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        popup.setOutsideTouchable(true);
        popup.setAnimationStyle(0);

        addMenuRow(rows, popup, "Mando móvil completo", this::showNativeRemote);
        addMenuRow(rows, popup, "Mando web (experimental)", this::showRemote);
        if (mobileRemote != null && mobileRemote.isRunning()) addMenuRow(rows, popup, "Detener mando", this::stopRemote);
        addMenuRow(rows, popup, "Buscar aplicaciones", this::askSearch);
        addMenuRow(rows, popup, "Biblioteca por categorías", this::showCategories);
        if (playingCtrl != null) {
            addMenuRow(rows, popup, getString(R.string.pause_media), () -> {
                try {
                    playingCtrl.getTransportControls().pause();
                } catch (Exception ignored) {
                }
            });
        }
        addMenuRow(rows, popup, getString(R.string.bluetooth),
                () -> open(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS)));
        addMenuRow(rows, popup, getString(R.string.sound),
                () -> open(new Intent(Settings.ACTION_SOUND_SETTINGS)));
        addMenuRow(rows, popup, getString(R.string.apps),
                () -> open(new Intent(Settings.ACTION_MANAGE_APPLICATIONS_SETTINGS)));
        addMenuRow(rows, popup, getString(R.string.screensaver), this::startDream);

        panel.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED);
        popup.setWidth(Math.max(width, panel.getMeasuredWidth()));
        panel.setAlpha(0f);
        panel.setPivotY(0f);
        panel.setScaleY(0.92f);
        panel.setTranslationY(-8 * density);
        popup.showAsDropDown(anchor, 0, (int) (10 * density), Gravity.START);
        panel.animate().alpha(1f).scaleY(1f).translationY(0f).setDuration(220)
                .setInterpolator(new android.view.animation.DecelerateInterpolator(1.6f)).start();
        if (rows.getChildCount() > 0) rows.getChildAt(0).requestFocus();
    }

    private long ramAvail() {
        ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
        ActivityManager am = (ActivityManager) getSystemService(ACTIVITY_SERVICE);
        if (am != null) am.getMemoryInfo(mi);
        return mi.availMem;
    }

    private void startDream() {
        open(new Intent(Settings.ACTION_DREAM_SETTINGS));
    }

    private void showInputs() {
        if (inputsPopup != null && inputsPopup.isShowing()) {
            inputsPopup.dismiss();
            return;
        }
        View anchor = findViewById(R.id.btnInputs);
        View panel = getLayoutInflater().inflate(R.layout.popup_inputs, root, false);
        LinearLayout rows = panel.findViewById(R.id.rows);

        // Compact: as wide as the Inputs pill (a touch wider so "HDMI 1" fits), hanging right below it.
        int width = Math.max(anchor.getWidth(), (int) (150 * density));
        final PopupWindow popup = new PopupWindow(panel, width, ViewGroup.LayoutParams.WRAP_CONTENT, true);
        popup.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));   // needed for Back to dismiss
        popup.setOutsideTouchable(true);
        popup.setAnimationStyle(0);
        popup.setElevation(0f);
        popup.setOnDismissListener(() -> {
            if (inputsPopup == popup) inputsPopup = null;
        });
        inputsPopup = popup;

        TvInputManager tim = (TvInputManager) getSystemService(TV_INPUT_SERVICE);
        boolean sawNonHdmi = false;
        if (tim != null) {
            List<TvInputInfo> inputs = new ArrayList<>(tim.getTvInputList());
            List<TvInputInfo> hdmis = hdmiInputs();
            int hdmiIndex = 0;
            for (TvInputInfo info : hdmis) {
                hdmiIndex++;
                String cec = cecDeviceName(inputs, info.getId());
                String label = "HDMI " + hdmiIndex;
                if (!cec.isEmpty()) label = label + "  " + cec;
                final String id = info.getId();
                int state = tim.getInputState(id);
                addInputRow(rows, popup, R.drawable.ic_input, label, state, () -> switchInput(id));
            }
            Collections.sort(inputs, (a, b) ->
                    String.valueOf(a.loadLabel(this)).compareToIgnoreCase(String.valueOf(b.loadLabel(this))));
            for (TvInputInfo info : inputs) {
                if (!info.isPassthroughInput() || info.getType() == TvInputInfo.TYPE_HDMI) continue;
                CharSequence l = info.loadLabel(this);
                String label = l == null ? info.getId() : l.toString();
                final String id = info.getId();
                if (rows.getChildCount() > 0 && !sawNonHdmi) addSeparator(rows);
                sawNonHdmi = true;
                addInputRow(rows, popup, R.drawable.ic_av, label, tim.getInputState(id),
                        () -> switchInput(id));
            }
        }
        if (!liveTvPkg.isEmpty()) {
            if (rows.getChildCount() > 0) addSeparator(rows);
            addInputRow(rows, popup, R.drawable.ic_livetv, getString(R.string.live_tv), -1, this::openLiveTv);
            addInputRow(rows, popup, R.drawable.ic_input, getString(R.string.inputs), -1, this::openOemInputs);
        }
        if (rows.getChildCount() == 0) {
            if (!liveTvPkg.isEmpty()) {
                openLiveTv();
            } else {
                Toast.makeText(this, R.string.no_inputs, Toast.LENGTH_SHORT).show();
            }
            return;
        }

        // Fit the widest row: TVs that report a status on every port (Sony) would otherwise squeeze the names out.
        panel.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED);
        popup.setWidth(Math.max(width, panel.getMeasuredWidth()));

        // Drop in: fade and unfold from the top edge.
        panel.setAlpha(0f);
        panel.setPivotY(0f);
        panel.setScaleY(0.92f);
        panel.setTranslationY(-8 * density);
        popup.showAsDropDown(anchor, 0, (int) (10 * density), Gravity.START);
        panel.animate().alpha(1f).scaleY(1f).translationY(0f).setDuration(220)
                .setInterpolator(new android.view.animation.DecelerateInterpolator(1.6f)).start();
        rows.getChildAt(0).requestFocus();
    }

    private void addSeparator(LinearLayout rows) {
        View line = new View(this);
        line.setBackgroundColor(0x1FFFFFFF);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (int) density);
        int m = (int) (6 * density), h = (int) (12 * density);
        lp.setMargins(h, m, h, m);
        rows.addView(line, lp);
    }

    private void addInputRow(LinearLayout rows, PopupWindow popup, int iconRes, String title, int state, Runnable action) {
        View row = getLayoutInflater().inflate(R.layout.item_input, rows, false);
        ((ImageView) row.findViewById(R.id.icon)).setImageResource(iconRes);
        ((TextView) row.findViewById(R.id.title)).setText(title);
        TextView status = row.findViewById(R.id.status);
        View dot = row.findViewById(R.id.dot);
        // This TV reports "standby" for every port whether or not something is plugged in, so only
        // definite states are shown.
        if (state == TvInputManager.INPUT_STATE_CONNECTED) {
            status.setText(R.string.connected);
            dot.setVisibility(View.VISIBLE);
        } else if (state == TvInputManager.INPUT_STATE_DISCONNECTED) {
            status.setText(R.string.not_connected);
            dot.setVisibility(View.GONE);
        } else {
            status.setVisibility(View.GONE);
            dot.setVisibility(View.GONE);
        }
        row.setOnClickListener(v -> {
            action.run();
            popup.dismiss();
        });
        rows.addView(row);
    }
}
