package com.fastlauncher.tv;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.text.TextUtils;
import android.view.KeyEvent;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.animation.OvershootInterpolator;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * App tiles. The first {@link MainActivity#COLUMNS} positions are the pinned dock (favourites, fixed order),
 * the rest is alphabetical.
 */
public class AppAdapter extends RecyclerView.Adapter<AppAdapter.Holder> {

    interface TileListener {
        void onTileFocused(int position, View card);

        /** Called for D-pad Up/Down on a tile. Return true when handled. */
        boolean onTileVerticalKey(int position, int keyCode);

        void onTileLongPress(int position, View card);
    }

    static final class Entry {
        final String label;
        final ComponentName component;
        final String pkg;
        final Drawable banner;
        final Drawable icon;
        final int category;
        int ambient;

        Entry(String label, ComponentName component, Drawable banner, Drawable icon, int category) {
            this.label = label;
            this.component = component;
            this.pkg = component.getPackageName();
            this.banner = banner;
            this.icon = icon;
            this.category = category;
        }
    }

    static final float FOCUS_SCALE = 1.10f;

    private final Context ctx;
    private final TileListener listener;
    private final int dockSize;
    /** Dock order: prefs if the user rearranged, else config.xml. */
    private final List<String> favourites;
    /** Never shown as tiles (res/values/config.xml, hidden_apps). */
    private final Set<String> hidden;
    private final List<Entry> items = new ArrayList<>();
    private List<Entry> cached = new ArrayList<>();
    private boolean library = false;
    private String filter = "";
    private int category = -10; // all, -11 recent, -12 other
    private final java.util.concurrent.ExecutorService scanner = java.util.concurrent.Executors.newSingleThreadExecutor();
    private boolean closed;
    void close() { closed = true; scanner.shutdownNow(); }
    void refresh(Runnable done) {
        scanner.execute(() -> {
            List<Entry> result = scan();
            new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
                if (closed) return;
                cached = result;
                items.clear();
                if (!reload()) notifyDataSetChanged();
                if (done != null) done.run();
            });
        });
    }
    void setMode(boolean all, String query) {
        library = all;
        category = -10;
        filter = query == null ? "" : query.trim().toLowerCase(java.util.Locale.ROOT);
        reload();
    }

    void setCategory(int type) {
        library = true; filter = ""; category = type; reload();
    }
    private List<String> recent() {
        return new ArrayList<>(Arrays.asList(ctx.getSharedPreferences("launcher", Context.MODE_PRIVATE)
            .getString("recent_apps","").split(",")));
    }
    AppAdapter(Context ctx, TileListener listener, int dockSize) {
        this.ctx = ctx;
        this.listener = listener;
        this.dockSize = dockSize;
        this.favourites = loadDock(ctx, dockSize);
        this.hidden = new HashSet<>(Arrays.asList(ctx.getResources().getStringArray(R.array.hidden_apps)));
        hidden.addAll(ctx.getSharedPreferences("launcher", Context.MODE_PRIVATE)
                .getStringSet("user_hidden", Collections.emptySet()));
        // Tiles keep their identity across reload(), so a focused tile stays on its app instead of
        // its view being rebound to whatever app now sits in that slot.
        setHasStableIds(true);
    }

    String pkgAt(int position) {
        return position >= 0 && position < items.size() ? items.get(position).pkg : null;
    }

    static ArrayList<String> loadDock(Context ctx, int max) {
        String raw = ctx.getSharedPreferences("launcher", Context.MODE_PRIVATE).getString("dock", "");
        ArrayList<String> out = new ArrayList<>();
        if (!ctx.getSharedPreferences("launcher", Context.MODE_PRIVATE).contains("dock")) {
            Collections.addAll(out, ctx.getResources().getStringArray(R.array.dock_apps));
        } else {
            for (String p : (raw == null ? "" : raw).split(",")) {
                if (!p.isEmpty()) out.add(p);
            }
        }
        while (out.size() > max) out.remove(out.size() - 1);
        return out;
    }

    static void saveDock(Context ctx, List<String> dock) {
        ctx.getSharedPreferences("launcher", Context.MODE_PRIVATE)
                .edit().putString("dock", TextUtils.join(",", dock)).apply();
    }

    /** Reloads the app list. Returns true when the tiles actually changed. */
    boolean reload() {
        favourites.clear();
        favourites.addAll(loadDock(ctx, dockSize));
        hidden.clear();
        hidden.addAll(Arrays.asList(ctx.getResources().getStringArray(R.array.hidden_apps)));
        hidden.addAll(ctx.getSharedPreferences("launcher", Context.MODE_PRIVATE)
                .getStringSet("user_hidden", Collections.emptySet()));
        List<Entry> fresh = new ArrayList<>();
        List<String> recent = recent();
        for (Entry e : cached) {
            if (hidden.contains(e.pkg)) continue;
            if (!library && !favourites.contains(e.pkg)) continue;
            if (category == -11 && !recent.contains(e.pkg)) continue;
            if (category == -12 && (e.category == 0 || e.category == 1 || e.category == 2)) continue;
            if (category >= 0 && category != e.category) continue;
            if (!filter.isEmpty() && !e.label.toLowerCase(java.util.Locale.ROOT).contains(filter)
                    && !e.pkg.contains(filter)) continue;
            fresh.add(e);
        }
        Collections.sort(fresh, (a, b) -> {
            if (category == -11) return Integer.compare(recent.indexOf(a.pkg),recent.indexOf(b.pkg));
            if (library) return a.label.compareToIgnoreCase(b.label);
            int fa = favourites.indexOf(a.pkg), fb = favourites.indexOf(b.pkg);
            if (fa >= 0 || fb >= 0) {
                if (fa < 0) return 1;
                if (fb < 0) return -1;
                return Integer.compare(fa, fb);
            }
            return a.label.compareToIgnoreCase(b.label);
        });
        if (sameList(items, fresh)) return false;
        items.clear();
        items.addAll(fresh);
        notifyDataSetChanged();
        return true;
    }

    private List<Entry> scan() {
        PackageManager pm = ctx.getPackageManager();
        Intent probe = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER);
        List<ResolveInfo> found = pm.queryIntentActivities(probe, 0);
        List<Entry> fresh = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (ResolveInfo ri : found) {
            if (ri.activityInfo == null) continue;
            String pkg = ri.activityInfo.packageName;
            if (pkg.equals(ctx.getPackageName())) continue;
            if (!seen.add(pkg)) continue;
            Drawable banner = ri.activityInfo.loadBanner(pm);
            if (banner == null) banner = ri.activityInfo.applicationInfo.loadBanner(pm);
            Drawable icon = ri.loadIcon(pm);
            String label = String.valueOf(ri.loadLabel(pm));
            fresh.add(new Entry(label, new ComponentName(pkg, ri.activityInfo.name), banner, icon, ri.activityInfo.applicationInfo.category));
        }
        return fresh;
    }

    private static boolean sameList(List<Entry> a, List<Entry> b) {
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) {
            if (!a.get(i).component.equals(b.get(i).component)) return false;
        }
        return true;
    }

    @NonNull
    @Override
    public Holder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        View v = LayoutInflater.from(parent.getContext()).inflate(R.layout.item_app, parent, false);
        return new Holder(v, listener);
    }

    @Override
    public void onBindViewHolder(@NonNull Holder h, int position) {
        Entry e = items.get(position);
        h.name.setText(e.label);
        h.card.setContentDescription(e.label);
        float density = ctx.getResources().getDisplayMetrics().density;
        int available = ctx.getResources().getDisplayMetrics().widthPixels - (int)(128 * density);
        int width = Math.min((int)(180 * density), Math.max((int)(66*density), available / dockSize - (int)(20*density)));
        ViewGroup.LayoutParams cardLp = h.card.getLayoutParams();
        cardLp.width = width; cardLp.height = width * 9 / 16; h.card.setLayoutParams(cardLp);
        android.widget.FrameLayout.LayoutParams nameLp = (android.widget.FrameLayout.LayoutParams) h.name.getLayoutParams();
        nameLp.width = width; nameLp.topMargin = cardLp.height + (int)(7*density); h.name.setLayoutParams(nameLp);
        h.name.setVisibility(!library ? View.INVISIBLE : View.VISIBLE);   // the dock has no labels
        boolean focused = h.card.isFocused();   // a rebind after reload() can hit the focused tile
        h.name.setAlpha(focused ? 1f : 0f);
        h.card.setScaleX(focused ? FOCUS_SCALE : 1f);
        h.card.setScaleY(focused ? FOCUS_SCALE : 1f);
        if (e.banner != null) {
            h.banner.setImageDrawable(e.banner);
            h.banner.setVisibility(View.VISIBLE);
            h.icon.setVisibility(View.GONE);
            h.label.setVisibility(View.GONE);
        } else {
            h.banner.setImageDrawable(null);
            h.banner.setVisibility(View.GONE);
            h.icon.setImageDrawable(e.icon);
            h.icon.setVisibility(View.VISIBLE);
            h.label.setText(e.label);
            h.label.setVisibility(View.VISIBLE);
        }
        h.card.setOnClickListener(v -> launch(e));
        h.card.setOnLongClickListener(v -> {
            int pos = h.getBindingAdapterPosition();
            if (listener != null && pos != RecyclerView.NO_POSITION) listener.onTileLongPress(pos, h.card);
            return true;
        });
    }

    private void launch(Entry e) {
        Intent i = new Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER)
                .setComponent(e.component)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        try {
            ctx.startActivity(i);
            List<String> recent = recent();
            recent.remove(""); recent.remove(e.pkg); recent.add(0,e.pkg);
            while (recent.size() > 12) recent.remove(recent.size()-1);
            ctx.getSharedPreferences("launcher", Context.MODE_PRIVATE).edit()
                .putString("recent_apps",TextUtils.join(",",recent)).apply();
        } catch (Exception ex) {
            Toast.makeText(ctx, ctx.getString(R.string.cant_open, e.label), Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    public int getItemCount() {
        return items.size();
    }

    @Override
    public long getItemId(int position) {
        return items.get(position).component.flattenToShortString().hashCode();
    }

    /** Stable key for the app at a position (its component), or null. */
    String keyAt(int position) {
        return position >= 0 && position < items.size() ? items.get(position).component.flattenToShortString() : null;
    }

    /** Position of the app with this key, or -1 when it is gone. */
    int positionOf(String key) {
        if (key == null) return -1;
        for (int i = 0; i < items.size(); i++) {
            if (items.get(i).component.flattenToShortString().equals(key)) return i;
        }
        return -1;
    }

    String labelAt(int position) {
        return position >= 0 && position < items.size() ? items.get(position).label : "";
    }

    /** A vivid colour sampled from the app's banner (or icon), cached per entry. */
    int ambientColorAt(int position) {
        if (position < 0 || position >= items.size()) return 0xFF444444;
        Entry e = items.get(position);
        if (e.ambient == 0) e.ambient = vividColor(e.banner != null ? e.banner : e.icon);
        return e.ambient;
    }

    private static int vividColor(Drawable live) {
        if (live == null) return 0xFF444444;
        // Draw a private copy: changing the bounds of the drawable an ImageView shows would blank the tile.
        Drawable d = live.getConstantState() != null ? live.getConstantState().newDrawable().mutate() : live;
        Rect saved = new Rect(d.getBounds());
        int n = 12;
        Bitmap bmp = Bitmap.createBitmap(n, n, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        d.setBounds(0, 0, n, n);
        d.draw(c);
        d.setBounds(saved);
        float[] hsv = new float[3];
        int best = 0xFF444444;
        float bestScore = -1f;
        long r = 0, g = 0, b = 0;
        for (int y = 0; y < n; y++) {
            for (int x = 0; x < n; x++) {
                int p = bmp.getPixel(x, y);
                r += Color.red(p);
                g += Color.green(p);
                b += Color.blue(p);
                Color.colorToHSV(p, hsv);
                float score = hsv[1] * Math.min(1f, hsv[2] * 1.4f);   // saturated and not too dark
                if (score > bestScore) {
                    bestScore = score;
                    best = p;
                }
            }
        }
        bmp.recycle();
        if (bestScore < 0.25f) {   // nearly monochrome banner (e.g. white): use its average, lifted
            int avg = Color.rgb((int) (r / (n * n)), (int) (g / (n * n)), (int) (b / (n * n)));
            Color.colorToHSV(avg, hsv);
            hsv[2] = Math.max(hsv[2], 0.55f);
            return Color.HSVToColor(hsv);
        }
        Color.colorToHSV(best, hsv);
        hsv[1] = Math.min(1f, hsv[1] * 1.1f);
        hsv[2] = Math.max(0.5f, hsv[2]);
        return Color.HSVToColor(hsv);
    }

    static final class Holder extends RecyclerView.ViewHolder {
        final View card;
        final ImageView banner;
        final ImageView icon;
        final TextView label;
        final TextView name;

        Holder(View v, TileListener listener) {
            super(v);
            card = v.findViewById(R.id.card);
            banner = v.findViewById(R.id.banner);
            icon = v.findViewById(R.id.icon);
            label = v.findViewById(R.id.label);
            name = v.findViewById(R.id.name);

            final boolean lite = v.getContext().getSharedPreferences("launcher", Context.MODE_PRIVATE).getBoolean("lite", false);
            final float density = v.getResources().getDisplayMetrics().density;
            final float radius = density * 16f;
            card.setOutlineProvider(new ViewOutlineProvider() {
                @Override
                public void getOutline(View view, Outline outline) {
                    outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), radius);
                }
            });
            card.setClipToOutline(true);

            card.setOnKeyListener((view, keyCode, event) -> {
                if (event.getAction() != KeyEvent.ACTION_DOWN) return false;
                if (keyCode != KeyEvent.KEYCODE_DPAD_UP && keyCode != KeyEvent.KEYCODE_DPAD_DOWN) return false;
                int pos = getBindingAdapterPosition();
                return listener != null && pos != RecyclerView.NO_POSITION && listener.onTileVerticalKey(pos, keyCode);
            });

            card.setOnFocusChangeListener((view, focused) -> {
                float s = focused ? FOCUS_SCALE : 1.0f;
                view.animate().scaleX(s).scaleY(s)
                        .setDuration(lite ? 0 : (focused ? 260 : 180))
                        .setInterpolator(new OvershootInterpolator(focused ? 1.6f : 0f))
                        .start();
                name.animate().alpha(focused ? 1f : 0f)
                        .translationY(focused ? density * 4f : -density * 6f)
                        .setDuration(lite ? 0 : 220).start();
                int pos = getBindingAdapterPosition();
                if (focused && listener != null && pos != RecyclerView.NO_POSITION) {
                    listener.onTileFocused(pos, view);
                }
            });
        }
    }
}
