package com.dotstandby.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Talks to the PC companion (deck.py) over the adb reverse tunnel: 127.0.0.1:8765 on the phone
 * is forwarded to the PC. Requests carry the pairing token the companion pushes with
 * "adb shell am broadcast" (only the shell user can send it, see PairReceiver).
 */
public class DeckClient {
    public static final int OFFLINE = 0;
    public static final int ONLINE = 1;
    public static final int UNPAIRED = 2;

    public static class Tile {
        public String id = "", label = "", type = "", symbol = "", iconKey = "";
        public int color = 0xFF2A2A2A;
        public Bitmap icon;
    }

    public interface Listener {
        void onDeck(List<Tile> tiles, int columns);
        void onState(int state, String pcName);
    }

    public interface LaunchResult {
        void done(boolean ok, String message);
    }

    private final SharedPreferences sp;
    private final File dir;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Handler bg;
    private Listener listener;
    private boolean polling;
    private String version = null;
    private int state = -1;
    private String pcName = "";

    public DeckClient(Context ctx, SharedPreferences sp) {
        this.sp = sp;
        this.dir = new File(ctx.getFilesDir(), "deck");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        HandlerThread t = new HandlerThread("deck-net");
        t.start();
        bg = new Handler(t.getLooper());
    }

    public void setListener(Listener l) { listener = l; }
    public int state() { return state < 0 ? OFFLINE : state; }

    private String base() {
        String host = sp.getString("deckHost", "127.0.0.1:8765");
        if (host == null || host.trim().isEmpty()) host = "127.0.0.1:8765";
        return "http://" + host.trim();
    }

    public void start() {
        if (polling) return;
        polling = true;
        bg.post(new Runnable() { @Override public void run() { loadCache(); } });
        bg.post(poll);
    }

    public void stop() {
        polling = false;
        bg.removeCallbacks(poll);
    }

    public void refreshNow() {
        version = null;
        bg.removeCallbacks(poll);
        bg.post(poll);
    }

    private final Runnable poll = new Runnable() {
        @Override public void run() {
            if (!polling) return;
            int next;
            try {
                Resp r = request("GET", "/api/deck", null, 1500, 3000);
                if (r.code == 401 || r.code == 403) {
                    setState(UNPAIRED);
                    next = 2500;
                } else if (r.code == 200) {
                    JSONObject o = new JSONObject(new String(r.body, "UTF-8"));
                    pcName = o.optString("pc", "PC");
                    setState(ONLINE);
                    String v = o.optString("version", "");
                    if (!v.equals(version)) {
                        version = v;
                        List<Tile> tiles = parse(o, true);
                        writeFile(new File(dir, "deck.json"), r.body);
                        publish(tiles, o.optInt("columns", 0));
                    }
                    next = 2000;
                } else {
                    setState(OFFLINE);
                    next = 3000;
                }
            } catch (Exception e) {
                setState(OFFLINE);
                next = 3000;
            }
            if (polling) bg.postDelayed(this, next);
        }
    };

    private void loadCache() {
        try {
            File f = new File(dir, "deck.json");
            if (!f.exists()) return;
            byte[] b = readAll(new FileInputStream(f));
            JSONObject o = new JSONObject(new String(b, "UTF-8"));
            publish(parse(o, false), o.optInt("columns", 0));
        } catch (Exception ignored) {
        }
    }

    private List<Tile> parse(JSONObject o, boolean fetchIcons) {
        List<Tile> out = new ArrayList<>();
        JSONArray arr = o.optJSONArray("tiles");
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject t = arr.optJSONObject(i);
            if (t == null) continue;
            Tile tile = new Tile();
            tile.id = t.optString("id", "");
            tile.label = t.optString("label", "");
            tile.type = t.optString("type", "");
            tile.symbol = t.optString("symbol", "");
            tile.iconKey = t.optString("icon", "");
            try {
                String c = t.optString("color", "");
                if (c.length() > 0) tile.color = Color.parseColor(c);
            } catch (Exception ignored) {
            }
            if (tile.iconKey.length() > 0) tile.icon = icon(tile, fetchIcons);
            out.add(tile);
        }
        return out;
    }

    private Bitmap icon(Tile t, boolean fetch) {
        String safe = (t.id + "_" + t.iconKey).replaceAll("[^A-Za-z0-9_.-]", "_");
        File f = new File(dir, safe + ".png");
        try {
            if (!f.exists() && fetch) {
                Resp r = request("GET", "/api/icon/" + t.id, null, 1500, 5000);
                if (r.code == 200 && r.body.length > 0) writeFile(f, r.body);
            }
            if (f.exists()) return BitmapFactory.decodeFile(f.getAbsolutePath());
        } catch (Exception ignored) {
        }
        return null;
    }

    public void launch(final Tile t, final LaunchResult cb) {
        bg.post(new Runnable() {
            @Override public void run() {
                boolean ok = false;
                String msg;
                try {
                    JSONObject body = new JSONObject();
                    body.put("id", t.id);
                    Resp r = request("POST", "/api/launch", body.toString().getBytes("UTF-8"), 1500, 8000);
                    if (r.code == 200) {
                        JSONObject o = new JSONObject(new String(r.body, "UTF-8"));
                        ok = o.optBoolean("ok", false);
                        msg = o.optString("message", ok ? "OPENED" : "FAILED");
                        setState(ONLINE);
                    } else if (r.code == 401 || r.code == 403) {
                        msg = "NOT PAIRED";
                        setState(UNPAIRED);
                    } else {
                        msg = "PC ERROR " + r.code;
                    }
                } catch (Exception e) {
                    msg = "PC OFFLINE";
                    setState(OFFLINE);
                }
                final boolean fOk = ok;
                final String fMsg = msg;
                main.post(new Runnable() { @Override public void run() { cb.done(fOk, fMsg); } });
            }
        });
    }

    private void setState(final int s) {
        if (s == state) return;
        state = s;
        final String name = pcName;
        main.post(new Runnable() {
            @Override public void run() { if (listener != null) listener.onState(s, name); }
        });
    }

    private void publish(final List<Tile> tiles, final int cols) {
        main.post(new Runnable() {
            @Override public void run() { if (listener != null) listener.onDeck(tiles, cols); }
        });
    }

    private static class Resp {
        int code;
        byte[] body = new byte[0];
    }

    private Resp request(String method, String path, byte[] body, int connectMs, int readMs) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(base() + path).openConnection();
        try {
            c.setRequestMethod(method);
            c.setConnectTimeout(connectMs);
            c.setReadTimeout(readMs);
            c.setUseCaches(false);
            c.setRequestProperty("X-Deck-Token", sp.getString("deckToken", ""));
            if (body != null) {
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json");
                OutputStream os = c.getOutputStream();
                os.write(body);
                os.close();
            }
            Resp r = new Resp();
            r.code = c.getResponseCode();
            InputStream is = r.code >= 400 ? c.getErrorStream() : c.getInputStream();
            if (is != null) r.body = readAll(is);
            return r;
        } finally {
            c.disconnect();
        }
    }

    private static byte[] readAll(InputStream is) throws Exception {
        try {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) bo.write(buf, 0, n);
            return bo.toByteArray();
        } finally {
            is.close();
        }
    }

    private static void writeFile(File f, byte[] b) throws Exception {
        File tmp = new File(f.getPath() + ".tmp");
        FileOutputStream fo = new FileOutputStream(tmp);
        try { fo.write(b); } finally { fo.close(); }
        //noinspection ResultOfMethodCallIgnored
        tmp.renameTo(f);
    }
}
