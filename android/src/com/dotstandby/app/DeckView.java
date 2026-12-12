package com.dotstandby.app;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.Build;
import android.os.SystemClock;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.Locale;

/** Stream-deck grid: big tappable app/website tiles that launch shortcuts on the PC. */
public class DeckView extends View {
    public interface Listener {
        void onLaunch(DeckClient.Tile tile, int index);
        void onExit();
        void onTapEmpty();
    }

    private static final String[] DOW = {"SUN", "MON", "TUE", "WED", "THU", "FRI", "SAT"};
    private static final String[] MON = {"JAN", "FEB", "MAR", "APR", "MAY", "JUN", "JUL", "AUG", "SEP", "OCT", "NOV", "DEC"};

    private final float density;
    private final int slop;
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint iconPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final RectF rf = new RectF();
    private final RectF rf2 = new RectF();
    private final Path clip = new Path();
    private final Calendar cal = Calendar.getInstance();

    private Listener listener;
    private List<DeckClient.Tile> tiles = new ArrayList<>();
    private int colsPref = 0, serverCols = 0;
    private int state = DeckClient.OFFLINE;
    private String pcName = "";
    private int accent = 0xFFD71921;
    private boolean night, is24 = true, idleDim = true;

    // per-tile animation
    private float[] press = new float[0], pressV = new float[0], pressT = new float[0];
    private long[] ringAt = new long[0], shakeAt = new long[0];
    private long enterAt;

    private String banner = "";
    private int bannerColor;
    private long bannerAt, bannerUntil;

    // layout
    private float cell, gap, left, gridT, gridH, headerH, pad;
    private int cols = 3, rows = 1, perPage = 1, pages = 1;

    // paging
    private float pageOff, pageV, pageTarget;
    private final float[] vb = new float[1];

    // touch
    private float downX, downY, startOff;
    private boolean dragging, longFired;
    private int downTile = -1;
    private VelocityTracker vt;
    private long lastNs;
    private long lastTouch = System.currentTimeMillis();
    private float dim = 1f;
    private boolean rateRequested;

    private final Runnable longR = new Runnable() {
        @Override public void run() {
            if (downTile >= 0 && downTile < tiles.size() && !dragging) {
                longFired = true;
                performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
                DeckClient.Tile t = tiles.get(downTile);
                showBanner(t.label.toUpperCase(Locale.ROOT) + "  ·  " + typeName(t.type), 0xFFB4B4B4);
                pressT[downTile] = 1f;
                kick();
            }
        }
    };

    public DeckView(Context ctx, Typeface tf) {
        super(ctx);
        density = ctx.getResources().getDisplayMetrics().density;
        slop = ViewConfiguration.get(ctx).getScaledTouchSlop();
        text.setTypeface(tf);
        stroke.setStyle(Paint.Style.STROKE);
        setBackgroundColor(0xFF000000);
    }

    public void setListener(Listener l) { listener = l; }

    public void configure(int acc, boolean nightMode, boolean h24, boolean idle, int columns) {
        accent = acc;
        night = nightMode;
        is24 = h24;
        idleDim = idle;
        colsPref = columns;
        if (nightMode) {
            ColorMatrix m = new ColorMatrix(new float[]{
                0.33f, 0.55f, 0.12f, 0, 0,
                0.04f, 0.07f, 0.02f, 0, 0,
                0.04f, 0.07f, 0.02f, 0, 0,
                0, 0, 0, 1, 0});
            iconPaint.setColorFilter(new ColorMatrixColorFilter(m));
        } else {
            iconPaint.setColorFilter(null);
        }
        requestLayoutCalc();
        invalidate();
    }

    public void setTiles(List<DeckClient.Tile> list, int columns) {
        boolean wasEmpty = tiles.isEmpty();
        tiles = list == null ? new ArrayList<DeckClient.Tile>() : list;
        serverCols = columns;
        int n = tiles.size();
        press = new float[n];
        pressV = new float[n];
        pressT = new float[n];
        ringAt = new long[n];
        shakeAt = new long[n];
        for (int i = 0; i < n; i++) { press[i] = 1f; pressT[i] = 1f; }
        requestLayoutCalc();
        if (wasEmpty && n > 0) enterAt = SystemClock.uptimeMillis();
        if (pageTarget > pages - 1) pageTarget = pages - 1;
        kick();
    }

    public void setState(int s, String name) {
        if (s == state && name.equals(pcName)) return;
        boolean cameOnline = s == DeckClient.ONLINE && state != DeckClient.ONLINE;
        state = s;
        pcName = name == null ? "" : name;
        if (cameOnline) showBanner("CONNECTED TO " + (pcName.isEmpty() ? "PC" : pcName.toUpperCase(Locale.ROOT)), accent);
        kick();
    }

    /** Entrance: tiles pop in with a stagger. */
    public void enter() {
        enterAt = SystemClock.uptimeMillis();
        lastTouch = System.currentTimeMillis();
        dim = 1f;
        kick();
    }

    public void tick() { invalidate(); }

    public long idleMs() { return System.currentTimeMillis() - lastTouch; }

    public void result(int index, boolean ok, String msg) {
        long now = SystemClock.uptimeMillis();
        if (index >= 0 && index < tiles.size()) {
            if (ok) ringAt[index] = now; else shakeAt[index] = now;
        }
        if (ok) performHapticFeedback(Build.VERSION.SDK_INT >= 30 ? 16 /* CONFIRM */ : HapticFeedbackConstants.VIRTUAL_KEY);
        else performHapticFeedback(Build.VERSION.SDK_INT >= 30 ? 17 /* REJECT */ : HapticFeedbackConstants.LONG_PRESS);
        showBanner(msg.toUpperCase(Locale.ROOT), ok ? accent : 0xFFE5484D);
    }

    public void showBanner(String s, int color) {
        banner = s;
        bannerColor = color;
        bannerAt = SystemClock.uptimeMillis();
        bannerUntil = bannerAt + 2200;
        kick();
    }

    private static String typeName(String t) {
        if ("url".equals(t)) return "WEBSITE";
        if ("app".equals(t)) return "APP";
        if ("key".equals(t)) return "KEYS";
        if ("cmd".equals(t)) return "COMMAND";
        return t == null ? "" : t.toUpperCase(Locale.ROOT);
    }

    // ------------------------------------------------------------ layout

    private void requestLayoutCalc() {
        if (getWidth() > 0) calc(getWidth(), getHeight());
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        super.onSizeChanged(w, h, ow, oh);
        calc(w, h);
    }

    private void calc(int w, int h) {
        boolean land = w > h;
        pad = (land ? 28f : 20f) * density;
        headerH = (land ? 64f : 92f) * density;
        float footer = 40f * density;
        gap = (land ? 12f : 14f) * density;
        gridT = pad + headerH;
        gridH = h - gridT - footer - pad * 0.5f;
        float gridW = w - 2f * pad;
        int c = colsPref > 0 ? colsPref : (serverCols > 0 && !land ? serverCols : 0);
        if (c <= 0) {
            if (land) {
                float target = Math.min(150f * density, (gridH - gap) / 2f);
                c = Math.max(4, Math.round((gridW + gap) / (target + gap)));
            } else {
                c = 3;
            }
        }
        cols = Math.max(2, Math.min(8, c));
        cell = Math.min((gridW - (cols - 1) * gap) / cols, 170f * density);
        rows = Math.max(1, (int) ((gridH + gap) / (cell + gap)));
        perPage = cols * rows;
        pages = Math.max(1, (tiles.size() + perPage - 1) / perPage);
        float totalW = cols * cell + (cols - 1) * gap;
        left = (w - totalW) * 0.5f;
    }

    private float pageTop(int page) {
        // every page shares the first page's grid so rows line up while swiping
        int n = Math.min(perPage, tiles.size());
        int used = Math.max(1, (n + cols - 1) / cols);
        float block = used * cell + (used - 1) * gap;
        return gridT + Math.max(0f, gridH - block) * 0.42f;
    }

    private void tileRect(int i, RectF out) {
        int page = i / perPage, k = i % perPage, r = k / cols, c = k % cols;
        float x = left + c * (cell + gap) + (page - pageOff) * getWidth();
        float y = pageTop(page) + r * (cell + gap);
        out.set(x, y, x + cell, y + cell);
    }

    private int hit(float x, float y) {
        for (int i = 0; i < tiles.size(); i++) {
            tileRect(i, rf2);
            if (rf2.contains(x, y)) return i;
        }
        return -1;
    }

    // ------------------------------------------------------------ touch

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        lastTouch = System.currentTimeMillis();
        if (vt == null) vt = VelocityTracker.obtain();
        vt.addMovement(e);
        float x = e.getX(), y = e.getY();
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = x;
                downY = y;
                startOff = pageOff;
                pageV = 0f;
                dragging = false;
                longFired = false;
                downTile = hit(x, y);
                if (downTile >= 0) {
                    pressT[downTile] = 0.9f;
                    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                    postDelayed(longR, 450);
                }
                kick();
                return true;
            case MotionEvent.ACTION_MOVE: {
                float dx = x - downX, dy = y - downY;
                if (!dragging && Math.abs(dx) > slop && Math.abs(dx) > Math.abs(dy)) {
                    dragging = true;
                    removeCallbacks(longR);
                    if (downTile >= 0) pressT[downTile] = 1f;
                }
                if (!dragging && Math.abs(dy) > slop * 1.5f && downTile >= 0) {
                    removeCallbacks(longR);
                    pressT[downTile] = 1f;
                    downTile = -1;
                }
                if (dragging) {
                    float raw = startOff - dx / Math.max(1, getWidth());
                    if (raw < 0f) raw = -rubber(-raw);
                    else if (raw > pages - 1) raw = (pages - 1) + rubber(raw - (pages - 1));
                    pageOff = raw;
                    pageTarget = raw;
                }
                kick();
                return true;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                removeCallbacks(longR);
                boolean up = e.getActionMasked() == MotionEvent.ACTION_UP;
                if (dragging) {
                    vt.computeCurrentVelocity(1000);
                    float vx = vt.getXVelocity();
                    float raw = startOff - (x - downX) / Math.max(1, getWidth());
                    if (up && startOff < 0.01f && (raw < -0.22f || (raw < -0.04f && vx > 1100f))) {
                        pageTarget = 0f;
                        if (listener != null) listener.onExit();
                    } else {
                        float proj = pageOff - 0.22f * vx / Math.max(1, getWidth());
                        int t = Math.round(proj);
                        int s = Math.round(startOff);
                        t = Math.max(s - 1, Math.min(s + 1, t));
                        pageTarget = Math.max(0, Math.min(pages - 1, t));
                        pageV = -vx / Math.max(1, getWidth());
                    }
                } else if (downTile >= 0) {
                    int i = downTile;
                    pressT[i] = 1f;
                    if (up && !longFired && hit(x, y) == i && listener != null) {
                        pressV[i] -= 2.5f; // little kick so the release overshoots
                        listener.onLaunch(tiles.get(i), i);
                    }
                } else if (up && Math.abs(x - downX) < slop && Math.abs(y - downY) < slop && listener != null) {
                    listener.onTapEmpty();
                }
                downTile = -1;
                dragging = false;
                vt.recycle();
                vt = null;
                kick();
                return true;
            }
            default:
                return true;
        }
    }

    private static float rubber(float over) { return 0.45f * (1f - 1f / (over * 1.6f + 1f)); }

    // ------------------------------------------------------------ animation

    private void kick() {
        if (!rateRequested && Build.VERSION.SDK_INT >= 35) {
            rateRequested = true;
            try {
                Method m = View.class.getMethod("setRequestedFrameRate", Float.TYPE);
                m.invoke(this, 120f);
            } catch (Throwable ignored) {
            }
        }
        invalidate();
    }

    private float spring(float x, float target, float[] v, float k, float damping, float dt) {
        int n = Math.max(1, (int) Math.ceil(dt / 0.004f));
        float h = dt / n, c = 2f * (float) Math.sqrt(k) * damping, vel = v[0];
        for (int i = 0; i < n; i++) {
            vel += ((-k) * (x - target) - c * vel) * h;
            x += vel * h;
        }
        v[0] = vel;
        return x;
    }

    private boolean advance(float dt) {
        boolean live = false;
        long now = SystemClock.uptimeMillis();
        if (!dragging) {
            if (Math.abs(pageOff - pageTarget) > 0.0005f || Math.abs(pageV) > 0.002f) {
                vb[0] = pageV;
                pageOff = spring(pageOff, pageTarget, vb, 260f, 0.9f, dt);
                pageV = vb[0];
                live = true;
            } else { pageOff = pageTarget; pageV = 0f; }
        } else live = true;
        for (int i = 0; i < press.length; i++) {
            if (Math.abs(press[i] - pressT[i]) > 0.0008f || Math.abs(pressV[i]) > 0.004f) {
                vb[0] = pressV[i];
                press[i] = spring(press[i], pressT[i], vb, 520f, 0.5f, dt);
                pressV[i] = vb[0];
                live = true;
            } else { press[i] = pressT[i]; pressV[i] = 0f; }
            if (now - ringAt[i] < 800 || now - shakeAt[i] < 520) live = true;
        }
        if (now - enterAt < 1200 || now < bannerUntil + 400) live = true;
        float dt2 = (idleDim && idleMs() > 120000) ? 0.55f : 1f;
        if (Math.abs(dim - dt2) > 0.003f) {
            float step = (dt2 < dim ? 0.25f : 3f) * dt;
            dim = dim < dt2 ? Math.min(dt2, dim + step) : Math.max(dt2, dim - step);
            live = true;
        }
        return live;
    }

    // ------------------------------------------------------------ drawing

    private int lit() { return night ? 0xFF8F1C21 : 0xFFF5F5F5; }
    private int grey() { return night ? 0xFF5E1519 : 0xFF8A8A8A; }
    private int acc() { return night ? 0xFF8F1C21 : accent; }

    @Override
    protected void onDraw(Canvas canvas) {
        long ns = System.nanoTime();
        float dt = lastNs == 0 ? 0.008f : Math.min(0.05f, (ns - lastNs) / 1.0E9f);
        lastNs = ns;
        boolean live = advance(dt);
        int w = getWidth(), h = getHeight();
        if (w == 0) return;
        long now = SystemClock.uptimeMillis();
        drawHeader(canvas, w, now);
        if (tiles.isEmpty()) drawEmpty(canvas, w, h);
        int first = Math.max(0, (int) Math.floor(pageOff) * perPage);
        int last = Math.min(tiles.size(), ((int) Math.ceil(pageOff) + 1) * perPage);
        for (int i = first; i < last; i++) drawTile(canvas, i, now, w);
        if (pages > 1) drawDots(canvas, w, h);
        if (dim < 0.999f) canvas.drawColor(((int) ((1f - dim) * 255f)) << 24);
        if (live) postInvalidateOnAnimation(); else lastNs = 0;
    }

    private void drawHeader(Canvas c, int w, long now) {
        float ent = StandbyView.easeOutCubic((now - enterAt) / 420f);
        float yb = pad + 26f * density - (1f - ent) * 10f * density;
        int a = (int) (255 * ent);
        int dotC = state == DeckClient.ONLINE ? acc() : (state == DeckClient.UNPAIRED ? 0xFFE0A030 : 0xFF4A4A4A);
        if (state == DeckClient.ONLINE) {
            float br = 0.75f + 0.25f * (float) Math.sin(now / 520.0);
            fill.setColor(StandbyView.withAlpha(dotC, 0.25f * br * ent));
            c.drawCircle(pad + 5f * density, yb - 6f * density, 9f * density, fill);
        }
        fill.setColor(StandbyView.withAlpha(dotC, ent));
        c.drawCircle(pad + 5f * density, yb - 6f * density, 4.5f * density, fill);
        text.setLetterSpacing(0.14f);
        text.setTextAlign(Paint.Align.LEFT);
        text.setTextSize(17f * density);
        text.setColor(StandbyView.withAlpha(lit(), ent));
        c.drawText("DECK", pad + 18f * density, yb, text);

        String status;
        int sc = grey();
        if (state == DeckClient.ONLINE) status = (pcName.isEmpty() ? "PC" : pcName.toUpperCase(Locale.ROOT)) + "  ·  USB";
        else if (state == DeckClient.UNPAIRED) status = "PAIRING…  KEEP DECK.BAT RUNNING";
        else status = "PC OFFLINE  ·  RUN DECK.BAT";
        float sy = yb + 22f * density;
        text.setTextSize(11f * density);
        text.setLetterSpacing(0.1f);
        if (now < bannerUntil + 400) {
            float bp = Math.min(1f, (now - bannerAt) / 180f);
            float out = now < bannerUntil ? 1f : 1f - (now - bannerUntil) / 400f;
            text.setColor(StandbyView.withAlpha(sc, ent * (1f - bp * out)));
            c.drawText(fit(status, w * 0.55f), pad, sy + bp * out * 8f * density, text);
            text.setColor(StandbyView.withAlpha(night ? 0xFF8F1C21 : bannerColor, ent * bp * out));
            c.drawText(fit(banner, w * 0.6f), pad, sy - (1f - bp) * 8f * density, text);
        } else {
            text.setColor(StandbyView.withAlpha(sc, ent));
            c.drawText(fit(status, w * 0.6f), pad, sy, text);
        }

        cal.setTimeInMillis(System.currentTimeMillis());
        int hr = cal.get(Calendar.HOUR_OF_DAY);
        if (!is24) { hr %= 12; if (hr == 0) hr = 12; }
        int mi = cal.get(Calendar.MINUTE);
        String t = (hr < 10 ? "0" : "") + hr + ":" + (mi < 10 ? "0" : "") + mi;
        text.setTextAlign(Paint.Align.RIGHT);
        text.setLetterSpacing(0.02f);
        text.setTextSize(30f * density);
        text.setColor(StandbyView.withAlpha(lit(), ent));
        c.drawText(t, w - pad, yb + 4f * density, text);
        text.setTextSize(11f * density);
        text.setLetterSpacing(0.1f);
        text.setColor(StandbyView.withAlpha(grey(), ent));
        String d = DOW[cal.get(Calendar.DAY_OF_WEEK) - 1] + " " + cal.get(Calendar.DAY_OF_MONTH) + " " + MON[cal.get(Calendar.MONTH)];
        c.drawText(d, w - pad, sy, text);
    }

    private void drawEmpty(Canvas c, int w, int h) {
        text.setTextAlign(Paint.Align.CENTER);
        text.setLetterSpacing(0.1f);
        float y = gridT + gridH * 0.38f;
        text.setTextSize(15f * density);
        text.setColor(lit());
        c.drawText("NO SHORTCUTS YET", w * 0.5f, y, text);
        text.setTextSize(11.5f * density);
        text.setColor(grey());
        String[] lines = state == DeckClient.ONLINE
            ? new String[]{"ADD ONE FROM YOUR PC:", "python deck.py add YouTube youtube.com", "python deck.py add Spotify", "OR ASK CLAUDE TO ADD IT FOR YOU"}
            : new String[]{"1. PLUG THE PHONE INTO YOUR PC (USB DEBUGGING ON)", "2. RUN deck.bat IN THE pc-companion FOLDER", "3. TILES APPEAR HERE AUTOMATICALLY"};
        for (int i = 0; i < lines.length; i++) {
            c.drawText(fit(lines[i], w - 2f * pad), w * 0.5f, y + (34f + i * 22f) * density, text);
        }
    }

    private void drawDots(Canvas c, int w, int h) {
        float g = 12f * density, y = h - pad * 0.5f - 18f * density;
        float x0 = w * 0.5f - (pages - 1) * g * 0.5f;
        for (int i = 0; i < pages; i++) {
            fill.setColor(night ? 0xFF2A0F11 : 0xFF333333);
            c.drawCircle(x0 + i * g, y, 2.6f * density, fill);
        }
        fill.setColor(acc());
        float p = Math.max(-0.4f, Math.min(pages - 0.6f, pageOff));
        c.drawCircle(x0 + p * g, y, 3.6f * density, fill);
    }

    private String fit(String s, float max) {
        if (text.measureText(s) <= max) return s;
        String t = s;
        while (t.length() > 1 && text.measureText(t + "…") > max) t = t.substring(0, t.length() - 1);
        return t.trim() + "…";
    }

    private void drawTile(Canvas c, int i, long now, int w) {
        tileRect(i, rf);
        if (rf.right < -cell || rf.left > w + cell) return;
        DeckClient.Tile t = tiles.get(i);
        int k = i % perPage;
        float ep = (now - enterAt - 50 - k * 32) / 480f;
        float enter = ep >= 1f ? 1f : StandbyView.easeOutBack(Math.max(0f, ep));
        float alpha = ep >= 1f ? 1f : StandbyView.easeOutCubic(Math.max(0f, ep));
        if (alpha <= 0.01f) return;
        float pageDist = Math.abs((i / perPage) - pageOff);
        float pageFade = 1f - Math.min(1f, pageDist) * 0.6f;
        alpha *= pageFade;
        float s = (0.7f + 0.3f * enter) * press[i];
        float cx = rf.centerX(), cy = rf.centerY();
        float shake = 0f;
        long se = now - shakeAt[i];
        if (se < 520) shake = (float) Math.sin(se / 520f * Math.PI * 6) * (1f - se / 520f) * 9f * density;

        c.save();
        c.translate(shake, 0f);
        c.scale(s, s, cx, cy);
        float rad = cell * 0.24f;
        float pressedAmt = Math.max(0f, Math.min(1f, (1f - pressT[i]) * 10f));
        fill.setColor(StandbyView.withAlpha(StandbyView.lerpColor(night ? 0xFF120708 : 0xFF121212, night ? 0xFF1E0B0D : 0xFF1F1F1F, pressedAmt), alpha));
        c.drawRoundRect(rf, rad, rad, fill);
        stroke.setStrokeWidth(1f * density);
        stroke.setColor(StandbyView.withAlpha(night ? 0xFF1E0B0D : 0xFF222222, alpha));
        c.drawRoundRect(rf, rad, rad, stroke);

        float isz = cell * 0.46f;
        float ix = cx - isz * 0.5f, iy = rf.top + cell * 0.15f;
        rf2.set(ix, iy, ix + isz, iy + isz);
        Bitmap b = t.icon;
        if (b != null) {
            c.save();
            clip.reset();
            clip.addRoundRect(rf2, isz * 0.24f, isz * 0.24f, Path.Direction.CW);
            c.clipPath(clip);
            iconPaint.setAlpha((int) (255 * alpha));
            c.drawBitmap(b, new Rect(0, 0, b.getWidth(), b.getHeight()), rf2, iconPaint);
            c.restore();
        } else if (t.symbol != null && t.symbol.length() > 0) {
            text.setTextAlign(Paint.Align.CENTER);
            text.setLetterSpacing(0f);
            text.setTextSize(isz * (t.symbol.length() > 2 ? 0.5f : 0.78f));
            text.setColor(StandbyView.withAlpha(lit(), alpha));
            Paint.FontMetrics fm = text.getFontMetrics();
            c.drawText(t.symbol, cx, rf2.centerY() - (fm.ascent + fm.descent) * 0.5f, text);
        } else {
            int col = night ? 0xFF3A0F13 : t.color;
            fill.setColor(StandbyView.withAlpha(col, alpha));
            c.drawRoundRect(rf2, isz * 0.24f, isz * 0.24f, fill);
            String letter = t.label.length() > 0 ? t.label.substring(0, 1).toUpperCase(Locale.ROOT) : "?";
            text.setTextAlign(Paint.Align.CENTER);
            text.setLetterSpacing(0f);
            text.setTextSize(isz * 0.56f);
            text.setColor(StandbyView.withAlpha(night ? 0xFF8F1C21 : 0xFFFFFFFF, alpha));
            Paint.FontMetrics fm = text.getFontMetrics();
            c.drawText(letter, cx, rf2.centerY() - (fm.ascent + fm.descent) * 0.5f, text);
        }

        float ls = Math.max(9.5f * density, Math.min(13f * density, cell * 0.095f));
        text.setTextAlign(Paint.Align.CENTER);
        text.setLetterSpacing(0.08f);
        text.setTextSize(ls);
        text.setColor(StandbyView.withAlpha(night ? 0xFF6E1A1E : 0xFFC8C8C8, alpha));
        c.drawText(fit(t.label.toUpperCase(Locale.ROOT), cell * 0.86f), cx, rf.top + cell * 0.86f, text);

        long re = now - ringAt[i];
        if (re < 800) {
            float p = re / 800f;
            float e = StandbyView.easeOutCubic(p);
            float grow = e * 10f * density;
            rf2.set(rf.left - grow, rf.top - grow, rf.right + grow, rf.bottom + grow);
            stroke.setStrokeWidth((3f - 2f * e) * density);
            stroke.setColor(StandbyView.withAlpha(acc(), (1f - p) * alpha));
            c.drawRoundRect(rf2, rad + grow, rad + grow, stroke);
        }
        c.restore();
    }
}
