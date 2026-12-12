package com.dotstandby.app;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.Build;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import java.lang.reflect.Method;
import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.Locale;
import java.util.Random;
import java.util.TimeZone;

/**
 * The standby canvas: ten clock faces, three time modes and a placeholder page for the deck.
 * v4 adds per-element transitions (dot-matrix wave, rolling digits, split-flap cards, gliding
 * seconds head, ticking hands, colon fade, eased bars, word crossfade, alarm pulse).
 */
public class StandbyView extends View {
    public static final int CLOCK = 0;
    public static final int STOPWATCH = 1;
    public static final int TIMER = 2;
    public static final int DECK = 3;
    public static final int MAX_MODE = 3;
    public static final int FACES = 10;
    public static final int F_DOT = 0;
    public static final int F_ORBIT = 1;
    public static final int F_MONO = 2;
    public static final int F_BINARY = 3;
    public static final int F_GRID = 4;
    public static final int F_CARDS = 5;
    public static final int F_BARS = 6;
    public static final int F_CLASSIC = 7;
    public static final int F_WORDS = 8;
    public static final int F_DATE = 9;

    public static final String[] NAMES = {"DOT MATRIX", "ORBIT", "MONO", "BINARY", "DAY GRID", "CARDS", "BARS", "CLASSIC", "WORDS", "DATE"};
    public static final String[] MODE_NAMES = {"CLOCK", "STOPWATCH", "TIMER", "DECK"};
    private static final String[][] GLYPHS = {
        {"01110", "10001", "10011", "10101", "11001", "10001", "01110"},
        {"00100", "01100", "00100", "00100", "00100", "00100", "01110"},
        {"01110", "10001", "00001", "00010", "00100", "01000", "11111"},
        {"11110", "00001", "00001", "01110", "00001", "00001", "11110"},
        {"00010", "00110", "01010", "10010", "11111", "00010", "00010"},
        {"11111", "10000", "11110", "00001", "00001", "10001", "01110"},
        {"00110", "01000", "10000", "11110", "10001", "10001", "01110"},
        {"11111", "00001", "00010", "00100", "01000", "01000", "01000"},
        {"01110", "10001", "10001", "01110", "10001", "10001", "01110"},
        {"01110", "10001", "10001", "01111", "00001", "00010", "01100"}};
    private static final String[] DIGIT = {"0", "1", "2", "3", "4", "5", "6", "7", "8", "9"};
    private static final String[] HOURW = {"TWELVE", "ONE", "TWO", "THREE", "FOUR", "FIVE", "SIX", "SEVEN", "EIGHT", "NINE", "TEN", "ELEVEN"};
    private static final String[] MINW = {"", "FIVE", "TEN", "QUARTER", "TWENTY", "TWENTY FIVE", "HALF"};
    private static final String[] BAR_LBL = {"H", "M", "S"};
    private static final int[] BITS = {2, 4, 3, 4, 3, 4};
    private static final String[] TWO = new String[100];
    private static final float[] COS60 = new float[60];
    private static final float[] SIN60 = new float[60];

    // Transition lengths (ms)
    private static final long DIGIT_MS = 560;
    private static final long ROLL_MS = 440;
    private static final long FLIP_MS = 600;
    private static final long HEAD_MS = 380;
    private static final long HAND_MS = 340;
    private static final long WORD_MS = 650;
    private static final long BIT_MS = 320;

    public interface Listener {
        void onBrightnessBegin();
        void onBrightnessDelta(float f);
        void onBrightnessEnd();
        void onBrowseFace(int i);
        void onLock(int i);
        void onLongPress();
        void onModeChanged(int i);
        void onTap();
        void onShift(float x, float y);
    }

    static {
        for (int i = 0; i < 100; i++) TWO[i] = (i < 10 ? "0" : "") + i;
        for (int i = 0; i < 60; i++) {
            double r = Math.toRadians(i * 6 - 90);
            COS60[i] = (float) Math.cos(r);
            SIN60[i] = (float) Math.sin(r);
        }
    }

    private static String two(int i) { return TWO[i < 0 ? 0 : (i > 99 ? 99 : i)]; }
    private static int mod(int a, int b) { return ((a % b) + b) % b; }
    private static float clamp(float f, float lo, float hi) { return f < lo ? lo : (f > hi ? hi : f); }
    private static int clampI(int i, int lo, int hi) { return i < lo ? lo : (i > hi ? hi : i); }
    private static float lerp(float a, float b, float t) { return a + (b - a) * t; }

    static float easeOutCubic(float t) { t = 1f - clamp(t, 0f, 1f); return 1f - t * t * t; }
    static float easeInOutCubic(float t) {
        t = clamp(t, 0f, 1f);
        if (t < 0.5f) return 4f * t * t * t;
        float u = -2f * t + 2f;
        return 1f - u * u * u / 2f;
    }
    static float easeOutBack(float t) {
        t = clamp(t, 0f, 1f);
        float c1 = 1.4f, c3 = c1 + 1f, u = t - 1f;
        return 1f + c3 * u * u * u + c1 * u * u;
    }
    static int lerpColor(int a, int b, float t) {
        t = clamp(t, 0f, 1f);
        int aa = a >>> 24, ar = (a >> 16) & 255, ag = (a >> 8) & 255, ab = a & 255;
        int ba = b >>> 24, br = (b >> 16) & 255, bg = (b >> 8) & 255, bb = b & 255;
        return ((int) (aa + (ba - aa) * t) << 24) | ((int) (ar + (br - ar) * t) << 16)
            | ((int) (ag + (bg - ag) * t) << 8) | (int) (ab + (bb - ab) * t);
    }
    static int withAlpha(int c, float a) {
        return (((int) ((c >>> 24) * clamp(a, 0f, 1f) + 0.5f)) << 24) | (c & 0xFFFFFF);
    }

    private final Paint dot = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint big = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rf = new RectF();
    private final SimpleDateFormat dateFmt = new SimpleDateFormat("EEE, dd MMM", Locale.getDefault());
    private final Calendar cal = Calendar.getInstance();
    private final Date tmpDate = new Date();
    private final Random rnd = new Random();
    private final float density;
    private final int slop;

    private Chrono chrono = new Chrono();
    private Listener listener;
    private int mode = CLOCK;
    private boolean is24 = true, showSeconds = true, night = false, dndActive = false;
    private int battery = -1, lastBat = -2, accent = 0xFFD71921;
    private String sA = "00", sB = "00", timeStr = "00:00";
    private String tl = "", tr = "", bl = "", br = "", dateStr = "", batStr = "", clockBl = "";
    private boolean tlAccent, colonOn = true;
    private int lastMin = -1, dayNum = 1, dowIdx, mA, mB, bh, bm, bs, head;
    private float frac;
    private Calendar calTz;
    private String tzCode;
    private final String[] wl = {"", "", ""};
    private final int[] wk = new int[3];
    private int nW;

    // transitions
    private long frameMs;
    private long animUntil;
    private final int[] dCur = new int[6];
    private final int[] dPrev = new int[6];
    private final long[] dAt = new long[6];
    private String prevSA = "00", prevSB = "00";
    private long sAAt, sBAt;
    private float headFrom, headTo;
    private long headAt;
    private float secFrom, secTo;
    private long secAt;
    private float colonA = 1f;
    private float barH, barM, barS, tBarH, tBarM, tBarS;
    private final String[] wlPrev = {"", "", ""};
    private final int[] wkPrev = new int[3];
    private int nWPrev;
    private String wordsKey = "";
    private long wordsAt;
    private final int[] binCur = new int[6];
    private final int[] binPrev = new int[6];
    private final long[] binAt = new long[6];
    private float pulse;

    // gestures / springs
    private float downX, downY;
    private int gesture;
    private boolean longFired, dragging, browsing;
    private VelocityTracker vt;
    private float pos, posTarget, posV, startPos;
    private int lastIdx;
    private float zoom, zoomTarget, zoomV;
    private float inset, insetTarget, insetV;
    private float pageX, pageTarget, pageV;
    private int pageDir, pendingMode = -1;
    private final float[] vbuf = new float[1];
    private long lastNs;
    private long hintUntil, hudUntil;
    private float hudVal;
    private float labelSize;
    private float curAlpha = 1f;
    private float p1, p2, p3;
    private final int[] BIN = new int[6];

    // OLED shield
    private boolean shieldOn = true, idleDim = true;
    private long shiftIntervalMs = 60000L, shiftNext;
    private float shiftRangeDp = 12f, shiftT = 1f, sx, sy, sx0, sy0, tx, ty;
    private float dim = 1f, dimTarget = 1f;
    private long lastTouch = System.currentTimeMillis();

    private boolean rateRequested;
    private Method setFrameRateM;

    private final Runnable longPressR = new Runnable() {
        @Override public void run() {
            if (gesture == 1 && !browsing) {
                gesture = 4;
                longFired = true;
                performHapticFeedback(0);
                if (listener != null) listener.onLongPress();
            }
        }
    };

    public StandbyView(Context context, Typeface typeface) {
        super(context);
        density = context.getResources().getDisplayMetrics().density;
        slop = ViewConfiguration.get(context).getScaledTouchSlop();
        text.setTypeface(typeface);
        text.setLetterSpacing(0.12f);
        big.setTypeface(typeface);
        big.setTextAlign(Paint.Align.LEFT);
        line.setStyle(Paint.Style.STROKE);
        line.setStrokeCap(Paint.Cap.ROUND);
        setBackgroundColor(0xFF000000);
        shiftNext = System.currentTimeMillis() + 20000;
    }

    public void setListener(Listener l) { listener = l; }
    public void setChrono(Chrono c) { chrono = c; }
    public int getMode() { return mode; }
    public boolean isBrowsing() { return browsing; }
    public int centerFace() { return mod(Math.round(pos), FACES); }
    public float shiftX() { return sx; }
    public float shiftY() { return sy; }
    public float dimLevel() { return dim; }

    public void setMode(int m) {
        mode = m;
        pendingMode = -1;
        pageTarget = 0f;
        pageX = 0f;
        refresh();
    }

    public void requestMode(int m) {
        if (m == mode || pendingMode >= 0 || m < 0 || m > MAX_MODE) return;
        if (getWidth() == 0) {
            setMode(m);
            if (listener != null) listener.onModeChanged(mode);
            return;
        }
        pageDir = m > mode ? 1 : -1;
        pendingMode = m;
        pageTarget = -pageDir * getWidth() * 0.35f;
        showModeHint();
        kick();
    }

    public void showModeHint() {
        hintUntil = System.currentTimeMillis() + 2400;
        kick();
    }

    public void showBrightness(float f) {
        hudVal = f;
        hudUntil = System.currentTimeMillis() + 1400;
        kick();
    }

    public void configure(boolean h24, boolean seconds, boolean nightMode, int acc) {
        is24 = h24;
        showSeconds = seconds;
        night = nightMode;
        accent = acc;
        lastMin = -1;
        refresh();
    }

    public void setWorld(String code, String id) {
        tzCode = code;
        calTz = (code == null || id == null) ? null : Calendar.getInstance(TimeZone.getTimeZone(id));
        lastMin = -1;
    }

    public void setStatus(boolean dnd, int bat) {
        dndActive = dnd;
        battery = bat;
    }

    public void setShield(boolean on, long interval, float rangeDp, boolean idle) {
        boolean was = shieldOn;
        shieldOn = on;
        shiftIntervalMs = interval;
        shiftRangeDp = rangeDp;
        idleDim = idle;
        if (!on && was) startShiftTo(0f, 0f);
        if (on) shiftNext = Math.min(shiftNext, System.currentTimeMillis() + 3000);
        if (!idle) dimTarget = 1f;
        invalidate();
    }

    public void setBottomInset(float f) {
        insetTarget = f;
        kick();
    }

    public void setFace(int i) {
        posTarget = i;
        pos = i;
        posV = 0f;
        lastIdx = i;
        invalidate();
    }

    public void setBrowsing(boolean b) {
        browsing = b;
        zoomTarget = b ? 1f : 0f;
        if (!b) posTarget = Math.round(pos);
        kick();
    }

    public int lockCurrent() {
        int f = centerFace();
        setBrowsing(false);
        return f;
    }

    public void cancelBrowse(int face) {
        int r = Math.round(pos);
        posTarget = r + (mod((face - mod(r, FACES)) + 5, FACES) - 5);
        browsing = false;
        zoomTarget = 0f;
        kick();
    }

    public void poke() {
        lastTouch = System.currentTimeMillis();
        if (!idleDim || dimTarget >= 1f) return;
        dimTarget = 1f;
        kick();
    }

    public void refresh() {
        long now = System.currentTimeMillis();
        if (battery != lastBat) {
            lastBat = battery;
            batStr = battery >= 0 ? "BAT " + battery + "%" : "";
        }
        br = batStr;
        if (mode == CLOCK || mode == DECK) {
            cal.setTimeInMillis(now);
            int h = cal.get(Calendar.HOUR_OF_DAY), m = cal.get(Calendar.MINUTE), s = cal.get(Calendar.SECOND);
            boolean pm = h >= 12;
            int hh = h;
            if (!is24) { hh = h % 12; if (hh == 0) hh = 12; }
            mA = hh; mB = m; bh = h; bm = m; bs = s; head = s;
            frac = ((h * 60) + m + (s / 60f)) / 1440f;
            colonOn = !showSeconds || s % 2 == 0;
            dayNum = cal.get(Calendar.DAY_OF_MONTH);
            dowIdx = (cal.get(Calendar.DAY_OF_WEEK) + 5) % 7;
            tl = dndActive ? "● DND ON" : "○ DND OFF";
            tlAccent = dndActive;
            tr = is24 ? "24H" : (pm ? "PM" : "AM");
            if (m != lastMin || dateStr.length() == 0) {
                lastMin = m;
                tmpDate.setTime(now);
                dateStr = dateFmt.format(tmpDate).toUpperCase(Locale.getDefault());
                if (calTz != null) {
                    calTz.setTimeInMillis(now);
                    clockBl = dateStr + "  " + tzCode + " " + two(calTz.get(Calendar.HOUR_OF_DAY)) + ":" + two(calTz.get(Calendar.MINUTE));
                } else {
                    clockBl = dateStr;
                }
            }
            bl = clockBl;
            int r5 = ((m + 2) / 5) * 5;
            int h12 = h % 12;
            if (r5 >= 60) { r5 = 0; h12 = (h12 + 1) % 12; }
            if (r5 == 0) {
                wl[0] = HOURW[h12]; wk[0] = 2; wl[1] = "O'CLOCK"; wk[1] = 1; nW = 2;
            } else if (r5 <= 30) {
                wl[0] = MINW[r5 / 5]; wk[0] = 0; wl[1] = "PAST"; wk[1] = 1; wl[2] = HOURW[h12]; wk[2] = 2; nW = 3;
            } else {
                wl[0] = MINW[(60 - r5) / 5]; wk[0] = 0; wl[1] = "TO"; wk[1] = 1; wl[2] = HOURW[(h12 + 1) % 12]; wk[2] = 2; nW = 3;
            }
        } else if (mode == STOPWATCH) {
            long el = chrono.swElapsed();
            long secs = el / 1000;
            bh = (int) (secs / 3600); bm = (int) ((secs / 60) % 60); bs = (int) (secs % 60);
            boolean hrs = secs >= 3600;
            if (hrs) { mA = bh; mB = bm; } else { mA = bm; mB = bs; }
            head = bs;
            frac = (el % 3600000) / 3600000f;
            colonOn = !chrono.swRunning || bs % 2 == 0;
            tl = dndActive ? "STOPWATCH ● DND" : "STOPWATCH";
            tlAccent = chrono.swRunning;
            tr = hrs ? "HRS:MIN" : (chrono.swRunning ? "RUNNING" : (el > 0 ? "PAUSED" : "READY"));
            if (chrono.lapCount > 0) {
                long l = chrono.lastLapLen / 1000;
                bl = "LAP " + chrono.lapCount + "  " + two((int) ((l / 60) % 100)) + ":" + two((int) (l % 60));
            } else {
                bl = "";
            }
            wordsForTimer(hrs);
        } else {
            long left = chrono.tmLeft();
            long secs = (999 + left) / 1000;
            bh = (int) (secs / 3600); bm = (int) ((secs / 60) % 60); bs = (int) (secs % 60);
            boolean hrs = secs >= 3600;
            if (hrs) { mA = bh; mB = bm; } else { mA = bm; mB = bs; }
            long total = Math.max(1L, chrono.tmTotal);
            head = chrono.tmDone ? -1 : clampI(((int) Math.ceil((left * 60.0d) / total)) - 1, -1, 59);
            frac = clamp(1f - (left / (float) total), 0f, 1f);
            colonOn = !chrono.tmRunning || bs % 2 == 0;
            String label = "TIMER";
            if (chrono.pomoOn) {
                label = chrono.pomoPhase == 0 ? "FOCUS " + ((chrono.pomoCount % 4) + 1) + "/4"
                    : (chrono.pomoPhase == 1 ? "SHORT BREAK" : "LONG BREAK");
            }
            if (dndActive) label = label + " ● DND";
            tl = label;
            tlAccent = chrono.tmRunning || chrono.tmDone;
            tr = chrono.tmDone ? "DONE" : (chrono.tmRunning ? "RUNNING" : (left < chrono.tmTotal ? "PAUSED" : "READY"));
            long t = chrono.tmTotal / 1000;
            bl = "TOTAL " + two((int) ((t / 60) % 100)) + ":" + two((int) (t % 60));
            wordsForTimer(hrs);
        }
        String nA = two(mA), nB = two(mB);
        trackTransitions(nA, nB);
        sA = nA;
        sB = nB;
        timeStr = sA + ":" + sB;

        long wall = System.currentTimeMillis();
        if (idleDim) dimTarget = (wall - lastTouch <= 120000 || browsing) ? 1f : 0.55f;
        if (shieldOn && shiftT >= 1f && wall >= shiftNext) {
            float range = shiftRangeDp * density;
            float ang = rnd.nextFloat() * 6.2831855f;
            float mag = range * (0.55f + 0.45f * rnd.nextFloat());
            float nx = (float) Math.cos(ang) * mag, ny = (float) Math.sin(ang) * mag * 0.8f;
            float dx = nx - sx, dy = ny - sy;
            if (dx * dx + dy * dy < range * range * 0.36f) { nx = -nx; ny = -ny; }
            startShiftTo(nx, ny);
            shiftNext = shiftIntervalMs + wall;
        }
        kick();
    }

    /** Records the old state of everything that animates so the next frames can interpolate. */
    private void trackTransitions(String nA, String nB) {
        long t = SystemClock.uptimeMillis();
        setDigit(0, mA / 10, t);
        setDigit(1, mA % 10, t);
        setDigit(2, mB / 10, t);
        setDigit(3, mB % 10, t);
        setDigit(4, dayNum / 10, t);
        setDigit(5, dayNum % 10, t);
        if (!nA.equals(sA)) { prevSA = sA; sAAt = t; until(t + FLIP_MS); }
        if (!nB.equals(sB)) { prevSB = sB; sBAt = t; until(t + FLIP_MS); }

        if (head != (int) headTo) {
            float cur = headPos(t);
            if (head < 0 || Math.abs(head - cur) > 3f) cur = head;
            headFrom = cur;
            headTo = head;
            headAt = t;
            until(t + HEAD_MS);
        }
        if (bs != (int) secTo || secFrom != secTo) {
            if (bs != (int) secTo) {
                float cur = secShown(t);
                if (bs < cur - 30f) cur -= 60f;
                else if (bs > cur + 30f) cur += 60f;
                if (Math.abs(bs - cur) > 2.5f) cur = bs;
                secFrom = cur;
                secTo = bs;
                secAt = t;
                until(t + HAND_MS);
            }
        }
        tBarH = ((bh % 12) + bm / 60f) / 12f;
        tBarM = (bm + bs / 60f) / 60f;
        tBarS = bs / 60f;

        StringBuilder k = new StringBuilder();
        for (int i = 0; i < nW; i++) k.append(wl[i]).append('|');
        String key = k.toString();
        if (!key.equals(wordsKey)) {
            if (wordsKey.length() > 0) {
                for (int i = 0; i < 3; i++) { wlPrev[i] = curWl[i]; wkPrev[i] = curWk[i]; }
                nWPrev = curNw;
                wordsAt = t;
                until(t + WORD_MS);
            }
            wordsKey = key;
            for (int i = 0; i < 3; i++) { curWl[i] = wl[i]; curWk[i] = wk[i]; }
            curNw = nW;
        }
        int[] b = {bh / 10, bh % 10, bm / 10, bm % 10, bs / 10, bs % 10};
        for (int i = 0; i < 6; i++) {
            if (binCur[i] != b[i]) { binPrev[i] = binCur[i]; binCur[i] = b[i]; binAt[i] = t; until(t + BIT_MS); }
        }
    }

    private final String[] curWl = {"", "", ""};
    private final int[] curWk = new int[3];
    private int curNw;

    private void setDigit(int slot, int v, long t) {
        v = clampI(v, 0, 9);
        if (dCur[slot] != v) {
            dPrev[slot] = dCur[slot];
            dCur[slot] = v;
            dAt[slot] = t;
            until(t + DIGIT_MS + 60);
        }
    }

    private void until(long t) { if (t > animUntil) animUntil = t; }

    private float headPos(long t) {
        float p = clamp((t - headAt) / (float) HEAD_MS, 0f, 1f);
        return headFrom + (headTo - headFrom) * easeOutCubic(p);
    }

    private float secShown(long t) {
        float p = clamp((t - secAt) / (float) HAND_MS, 0f, 1f);
        return secFrom + (secTo - secFrom) * easeOutBack(p);
    }

    private void wordsForTimer(boolean hrs) {
        wl[0] = two(mA) + (hrs ? " HRS" : " MIN"); wk[0] = 2;
        wl[1] = two(mB) + (hrs ? " MIN" : " SEC"); wk[1] = 0;
        wl[2] = "";
        nW = 2;
    }

    private void startShiftTo(float x, float y) {
        sx0 = sx; sy0 = sy; tx = x; ty = y; shiftT = 0f;
        kick();
    }

    private void kick() {
        requestHighRate();
        invalidate();
    }

    private void requestHighRate() {
        if (rateRequested || Build.VERSION.SDK_INT < 35) return;
        rateRequested = true;
        try {
            if (setFrameRateM == null) setFrameRateM = View.class.getMethod("setRequestedFrameRate", Float.TYPE);
            setFrameRateM.invoke(this, 120f);
        } catch (Throwable ignored) {
        }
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

    private float approach(float cur, float target, float rate, float dt) {
        if (target < cur - 0.35f) return target; // wrapped around: snap instead of running backwards
        return cur + (target - cur) * (1f - (float) Math.exp(-rate * dt));
    }

    private boolean advance(float dt) {
        boolean live;
        if (dragging) {
            live = true;
        } else if (Math.abs(pos - posTarget) > 4.0E-4f || Math.abs(posV) > 0.003f) {
            vbuf[0] = posV; pos = spring(pos, posTarget, vbuf, 230f, 0.92f, dt); posV = vbuf[0];
            live = true;
        } else {
            pos = posTarget; posV = 0f; live = false;
        }
        if (Math.abs(zoom - zoomTarget) > 5.0E-4f || Math.abs(zoomV) > 0.003f) {
            vbuf[0] = zoomV; zoom = spring(zoom, zoomTarget, vbuf, 190f, 0.95f, dt); zoomV = vbuf[0];
            live = true;
        } else { zoom = zoomTarget; zoomV = 0f; }
        if (Math.abs(inset - insetTarget) > 0.3f || Math.abs(insetV) > 0.5f) {
            vbuf[0] = insetV; inset = spring(inset, insetTarget, vbuf, 210f, 1f, dt); insetV = vbuf[0];
            live = true;
        } else { inset = insetTarget; insetV = 0f; }
        if (gesture == 2) {
            live = true;
        } else if (Math.abs(pageX - pageTarget) > 0.4f || Math.abs(pageV) > 2f) {
            vbuf[0] = pageV; pageX = spring(pageX, pageTarget, vbuf, 300f, 0.88f, dt); pageV = vbuf[0];
            live = true;
        } else { pageX = pageTarget; pageV = 0f; }
        if (pendingMode >= 0 && getWidth() > 0 && Math.abs(pageX) > getWidth() * 0.26f) {
            mode = pendingMode;
            pendingMode = -1;
            pageX = pageDir * getWidth() * 0.35f;
            pageTarget = 0f;
            pageV = 0f;
            refresh();
            post(new Runnable() {
                @Override public void run() { if (listener != null) listener.onModeChanged(mode); }
            });
            live = true;
        }
        if (shiftT < 1f) {
            shiftT = Math.min(1f, shiftT + dt / 4.5f);
            float e = shiftT * shiftT * (3f - 2f * shiftT);
            sx = sx0 + (tx - sx0) * e;
            sy = sy0 + (ty - sy0) * e;
            if (listener != null) listener.onShift(sx, sy);
            live = true;
        }
        if (Math.abs(dim - dimTarget) > 0.002f) {
            float step = (dimTarget < dim ? 0.25f : 2.5f) * dt;
            dim = dim < dimTarget ? Math.min(dimTarget, dim + step) : Math.max(dimTarget, dim - step);
            live = true;
        }
        float ct = colonOn ? 1f : 0f;
        if (Math.abs(colonA - ct) > 0.01f) {
            colonA += (ct - colonA) * (1f - (float) Math.exp(-14f * dt));
            live = true;
        } else colonA = ct;
        barH = approach(barH, tBarH, 9f, dt);
        barM = approach(barM, tBarM, 9f, dt);
        barS = approach(barS, tBarS, 11f, dt);
        if (Math.abs(barH - tBarH) + Math.abs(barM - tBarM) + Math.abs(barS - tBarS) > 0.0015f) live = true;
        else { barH = tBarH; barM = tBarM; barS = tBarS; }

        if (SystemClock.uptimeMillis() < animUntil) live = true;
        long now = System.currentTimeMillis();
        if (now < hudUntil + 400 || now < hintUntil + 400) live = true;
        int r = Math.round(pos);
        if (r != lastIdx) {
            lastIdx = r;
            if (browsing) {
                performHapticFeedback(4);
                if (listener != null) listener.onBrowseFace(mod(r, FACES));
            }
        }
        if (mode == TIMER && chrono.tmDone && now - chrono.tmEnd < 30000) return true;
        return live;
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        poke();
        int a = e.getActionMasked();
        return browsing ? touchBrowse(e, a) : touchNormal(e, a);
    }

    private boolean touchNormal(MotionEvent e, int action) {
        switch (action) {
            case MotionEvent.ACTION_DOWN:
                downX = e.getX();
                downY = e.getY();
                gesture = 1;
                longFired = false;
                if (vt == null) vt = VelocityTracker.obtain();
                vt.clear();
                vt.addMovement(e);
                postDelayed(longPressR, 480L);
                showModeHint();
                return true;
            case MotionEvent.ACTION_MOVE: {
                if (vt != null) vt.addMovement(e);
                float dx = e.getX() - downX, dy = e.getY() - downY;
                if (gesture == 1 && (Math.abs(dx) > slop * 1.4f || Math.abs(dy) > slop * 1.4f)) {
                    removeCallbacks(longPressR);
                    if (Math.abs(dx) > Math.abs(dy)) {
                        gesture = 2;
                    } else {
                        gesture = 3;
                        if (listener != null) listener.onBrightnessBegin();
                    }
                }
                if (gesture == 2) {
                    boolean canGo = (dx < 0f && mode < MAX_MODE) || (dx > 0f && mode > 0);
                    pageX = (canGo ? 0.55f : 0.18f) * dx;
                    pageTarget = pageX;
                    kick();
                } else if (gesture == 3) {
                    if (listener != null) listener.onBrightnessDelta((-dy) / (getHeight() * 0.8f));
                }
                return true;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                removeCallbacks(longPressR);
                int g = gesture;
                gesture = 0;
                if (g == 2) {
                    float dx = e.getX() - downX;
                    float vx = 0f;
                    if (vt != null) { vt.computeCurrentVelocity(1000); vx = vt.getXVelocity(); }
                    int dir = 0;
                    if (dx < 0f && mode < MAX_MODE && ((-dx) > getWidth() * 0.18f || vx < -900f)) dir = 1;
                    else if (dx > 0f && mode > 0 && (dx > getWidth() * 0.18f || vx > 900f)) dir = -1;
                    if (dir != 0 && action == MotionEvent.ACTION_UP) {
                        performHapticFeedback(1);
                        requestMode(mode + dir);
                    } else {
                        pageTarget = 0f;
                        kick();
                    }
                } else if (g == 3) {
                    if (listener != null) listener.onBrightnessEnd();
                } else if (g == 1 && action == MotionEvent.ACTION_UP && listener != null) {
                    listener.onTap();
                }
                if (vt != null) { vt.recycle(); vt = null; }
                return true;
            }
            default:
                return true;
        }
    }

    private boolean touchBrowse(MotionEvent e, int action) {
        float half = getWidth() * 0.5f;
        if (vt == null) vt = VelocityTracker.obtain();
        vt.addMovement(e);
        switch (action) {
            case MotionEvent.ACTION_DOWN:
                downX = e.getX();
                startPos = pos;
                dragging = false;
                gesture = 1;
                posV = 0f;
                posTarget = pos;
                return true;
            case MotionEvent.ACTION_MOVE: {
                float dx = e.getX() - downX;
                if (!dragging && Math.abs(dx) > slop) { dragging = true; gesture = 0; }
                if (dragging) { pos = startPos - dx / half; kick(); }
                return true;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                if (dragging) {
                    vt.computeCurrentVelocity(1000);
                    float v = (-vt.getXVelocity()) / half;
                    int r = Math.round(pos + 0.18f * v);
                    int s = Math.round(startPos);
                    posTarget = Math.max(s - 3, Math.min(s + 3, r));
                    posV = v;
                    dragging = false;
                    kick();
                } else if (gesture == 1 && action == MotionEvent.ACTION_UP) {
                    float x = e.getX();
                    int r = Math.round(pos);
                    if (x < getWidth() * 0.3f) { posTarget = r - 1; kick(); }
                    else if (x > getWidth() * 0.7f) { posTarget = r + 1; kick(); }
                    else if (listener != null) listener.onLock(centerFace());
                }
                gesture = 0;
                vt.recycle();
                vt = null;
                return true;
            }
            default:
                return true;
        }
    }

    // ---------------------------------------------------------------- colours

    private int fx(int c) {
        return (((int) (((c >>> 24) * curAlpha) + 0.5f)) << 24)
            | (((int) (((c >> 16) & 255) * dim)) << 16)
            | (((int) (((c >> 8) & 255) * dim)) << 8)
            | ((int) ((c & 255) * dim));
    }

    private int baseLit() { return night ? 0xFF8F1C21 : 0xFFF5F5F5; }
    private int litC() { return pulse > 0f ? lerpColor(baseLit(), accC(), pulse) : baseLit(); }
    private int unlitC() { return night ? 0xFF140809 : 0xFF1B1B1B; }
    private int accC() { return night ? 0xFF8F1C21 : accent; }
    private int grayC() { return night ? 0xFF3A0F13 : 0xFF5A5A5A; }
    private int textC() { return night ? 0xFF5E1519 : 0xFF8A8A8A; }
    private int softC() { return night ? 0xFF6E1A1E : 0xFFB4B4B4; }

    // ---------------------------------------------------------------- drawing

    @Override
    protected void onDraw(Canvas canvas) {
        long ns = System.nanoTime();
        float dt = lastNs == 0 ? 0.008f : Math.min(0.05f, (ns - lastNs) / 1.0E9f);
        lastNs = ns;
        frameMs = SystemClock.uptimeMillis();
        boolean live = advance(dt);
        int w = getWidth(), h = getHeight();
        if (w == 0 || h == 0) return;
        long now = System.currentTimeMillis();
        boolean alarm = mode == TIMER && chrono.tmDone && now - chrono.tmEnd < 30000;
        pulse = alarm ? 0.5f - 0.5f * (float) Math.cos((now - chrono.tmEnd) * 6.2831855f / 900f) : 0f;
        labelSize = clamp(Math.min(w, h) * 0.034f, 11f * density, 16f * density);
        float cy = (h - inset) * 0.5f;
        float avail = h - inset * 0.6f;
        float pageFade = 1f - clamp(Math.abs(pageX) / (w * 0.4f), 0f, 1f) * 0.85f;
        canvas.save();
        canvas.translate(sx, sy);
        if (mode != DECK) {
            canvas.save();
            canvas.translate(pageX, 0f);
            float cx = w * 0.5f, pivotY = cy + w;
            for (int ring = 2; ring >= 0; ring--) {
                for (int f = 0; f < FACES; f++) {
                    float d = f - pos;
                    float rel = d - Math.round(d / 10f) * 10;
                    float ad = Math.abs(rel);
                    if (Math.round(ad) != ring || ad >= 2.4f || (zoom < 0.002f && ad > 0.98f)) continue;
                    float alpha = lerp(clamp(1f - 2f * ad, 0f, 1f), clamp(1f - 0.5f * ad, 0f, 1f), zoom) * pageFade;
                    if (alpha <= 0.01f) continue;
                    float sc = 1f - ((Math.min(ad, 2f) * 0.16f) + 0.3f) * zoom;
                    canvas.save();
                    canvas.rotate(rel * 30f * zoom, cx, pivotY);
                    canvas.scale(sc, sc, cx, cy);
                    drawFace(canvas, f, w, h, cy, avail, alpha);
                    canvas.restore();
                }
            }
            canvas.restore();
        }
        drawOverlays(canvas, w, h, now);
        canvas.restore();
        if (live) postInvalidateOnAnimation();
        else lastNs = 0L;
    }

    private void drawOverlays(Canvas canvas, int w, int h, long now) {
        float cx = w * 0.5f;
        if (zoom > 0.02f) {
            int cur = mod(Math.round(pos), FACES);
            curAlpha = clamp(1f - Math.abs(pos - Math.round(pos)) * 2.4f, 0f, 1f) * zoom;
            float y = (h - inset) - 30f * density;
            text.setTextSize(labelSize * 1.15f);
            text.setTextAlign(Paint.Align.CENTER);
            text.setColor(fx(baseLit()));
            canvas.drawText(NAMES[cur], cx, y, text);
            curAlpha = zoom;
            float gap = 11f * density;
            float x0 = cx - 9f * gap * 0.5f;
            float fp = mod(Math.round(pos), FACES) + (pos - Math.round(pos));
            for (int i = 0; i < FACES; i++) {
                dot.setColor(fx(unlitC() | 0x282828));
                canvas.drawCircle(x0 + i * gap, y + 16f * density, 2.2f * density, dot);
            }
            // sliding indicator follows the wheel continuously
            float ix = x0 + clamp(fp, -0.5f, FACES - 0.5f) * gap;
            dot.setColor(fx(accC()));
            canvas.drawCircle(ix, y + 16f * density, 3.2f * density, dot);
        }
        if (now < hintUntil && inset < 20f * density && zoom < 0.05f) {
            curAlpha = clamp((hintUntil - now) / 500f, 0f, 1f);
            text.setTextSize(labelSize * 0.8f);
            text.setTextAlign(Paint.Align.LEFT);
            float gap = 1.6f * labelSize, total = 0f;
            for (int i = 0; i <= MAX_MODE; i++) total += (i < MAX_MODE ? gap : 0f) + text.measureText(MODE_NAMES[i]);
            float x = cx - 0.5f * total, y = h - 30f * density;
            for (int i = 0; i <= MAX_MODE; i++) {
                text.setColor(fx(i == mode ? baseLit() : textC()));
                canvas.drawText(MODE_NAMES[i], x, y, text);
                if (i == mode) {
                    dot.setColor(fx(accC()));
                    canvas.drawCircle(x + text.measureText(MODE_NAMES[i]) * 0.5f, y + 9f * density, 2f * density, dot);
                }
                x += text.measureText(MODE_NAMES[i]) + gap;
            }
        }
        if (now < hudUntil + 400) {
            curAlpha = now < hudUntil ? 1f : clamp(1f - (now - hudUntil) / 400f, 0f, 1f);
            float lv = hudVal * 20f;
            float step = 9f * density, x = w - 26f * density, y0 = h * 0.5f + 19 * step * 0.5f;
            for (int i = 0; i < 20; i++) {
                float on = clamp(lv - i, 0f, 1f);
                dot.setColor(fx(lerpColor(unlitC(), baseLit(), on)));
                canvas.drawCircle(x, y0 - i * step, 2.2f * density, dot);
            }
        }
    }

    private void drawFace(Canvas canvas, int face, float w, float h, float cy, float avail, float alpha) {
        curAlpha = alpha;
        boolean land = w > h;
        float mn = Math.min(w, h);
        float lab = labelSize;
        float gap = mn * 0.045f;
        float unit = 0f, fw, fh;
        if (face == F_DATE && mode != CLOCK && mode != DECK) face = F_DOT;
        switch (face) {
            case F_DOT: {
                float a, b;
                if (land) { unit = Math.min((0.84f * w) / 31f, (0.46f * avail) / 7f); a = 31f * unit; b = 7f * unit; }
                else { unit = Math.min((0.78f * w) / 12f, (0.5f * avail) / 17f); a = 12f * unit; b = 17f * unit; }
                fw = a;
                fh = showSeconds ? b + secThickness(a) + gap : b;
                break;
            }
            case F_ORBIT: {
                float s = land ? Math.min(0.55f * w, 0.62f * avail) : Math.min(0.78f * w, 0.52f * avail);
                fw = s; fh = s;
                break;
            }
            case F_MONO: {
                float a, b;
                if (land) { unit = Math.min((0.84f * w) / 3.06f, (0.5f * avail) / 0.72f); a = 3.06f * unit; b = 0.72f * unit; }
                else { unit = Math.min((0.8f * w) / 1.224f, (0.5f * avail) / 1.72f); a = 1.224f * unit; b = 1.72f * unit; }
                fw = a;
                fh = b + (showSeconds ? secThickness(a) + gap : 0f);
                break;
            }
            case F_BINARY: {
                if (land) { unit = Math.min((0.8f * w) / 6.6f, (0.5f * avail) / 3f); float pad = 0.3f * unit; fw = 6.6f * unit + 2f * pad; fh = 2f * pad + 3f * unit; }
                else { unit = Math.min((0.7f * w) / 3f, (0.55f * avail) / 6.6f); float pad = 0.3f * unit; fw = 3f * unit + 2f * pad; fh = 2f * pad + 6.6f * unit; }
                break;
            }
            case F_GRID: {
                float tsize = lab * 3f;
                float a, b;
                if (land) { unit = Math.min((0.84f * w) / 24f, (0.46f * avail) / 12f); a = 24f * unit; b = 12f * unit; }
                else { unit = Math.min((0.72f * w) / 12f, (0.45f * avail) / 24f); a = 12f * unit; b = 24f * unit; }
                fw = a;
                fh = b + tsize * 0.72f + 0.9f * gap;
                break;
            }
            case F_CARDS: {
                float cw, ch, g, tw;
                if (land) {
                    ch = Math.min(0.55f * avail, (0.36f * w) / 0.82f);
                    cw = ch * 0.82f; g = 0.16f * ch; fh = ch; tw = 2f * cw + g;
                } else {
                    ch = Math.min(0.27f * avail, 0.7f * w);
                    cw = Math.min(0.8f * w, 1.1f * ch); g = 0.12f * ch; fh = 2f * ch + g; tw = cw;
                }
                p1 = cw; p2 = ch; p3 = g;
                if (showSeconds) fh += secThickness(tw) + gap;
                fw = tw;
                break;
            }
            case F_BARS: {
                if (land) {
                    float bhgt = Math.min(0.4f * avail, 0.3f * w);
                    float bw = Math.min(0.13f * w, 0.28f * bhgt);
                    float g = 0.85f * bw;
                    p1 = bw; p2 = g; p3 = bhgt;
                    fh = 0.9f * lab + bhgt + bw * 0.72f * 0.62f + 0.5f * gap + 0.5f * gap;
                    fw = g * 2f + 3f * bw;
                } else {
                    float row = Math.min(0.11f * avail, 0.13f * w);
                    float g = 0.7f * row;
                    p1 = row; p2 = g;
                    fh = g * 2f + row * 3f;
                    fw = 0.78f * w;
                }
                break;
            }
            case F_CLASSIC: {
                float s = land ? Math.min(0.5f * w, 0.74f * avail) : Math.min(0.82f * w, 0.55f * avail);
                fw = s; fh = s;
                break;
            }
            case F_WORDS: {
                int maxLen = 6;
                for (int i = 0; i < nW; i++) maxLen = Math.max(maxLen, wl[i].length());
                for (int i = 0; i < nWPrev && frameMs - wordsAt < WORD_MS; i++) maxLen = Math.max(maxLen, wlPrev[i].length());
                float s = land ? Math.min((0.84f * w) / (maxLen * 0.612f), (0.52f * avail) / 3.36f)
                    : Math.min((0.82f * w) / (maxLen * 0.612f), (0.45f * avail) / 3.36f);
                p1 = s;
                fw = maxLen * 0.612f * s;
                fh = nW * s * 1.12f + ((mode == CLOCK || mode == DECK) ? s * 0.36f + 0.45f * s : 0f);
                break;
            }
            default: {
                if (land) { unit = Math.min((0.84f * w) / 28.5f, (0.5f * avail) / 7f); fh = 7f * unit; fw = 28.5f * unit; }
                else { unit = Math.min((0.78f * w) / 12f, (0.3f * avail) / 7f); fh = 15.4f * unit; fw = 12f * unit; }
                break;
            }
        }
        float top = cy - (lab + gap + fh + gap + lab) * 0.5f;
        float x = 0.5f * (w - fw);
        float y = top + lab + gap;
        text.setTextSize(lab);
        text.setTextAlign(Paint.Align.LEFT);
        text.setColor(fx(tlAccent ? accC() : textC()));
        canvas.drawText(tl, x, top + 0.85f * lab, text);
        text.setColor(fx(textC()));
        text.setTextAlign(Paint.Align.RIGHT);
        canvas.drawText(tr, x + fw, top + 0.85f * lab, text);
        float by = y + fh + gap + 0.85f * lab;
        text.setTextAlign(Paint.Align.LEFT);
        canvas.drawText(bl, x, by, text);
        text.setTextAlign(Paint.Align.RIGHT);
        canvas.drawText(br, x + fw, by, text);
        switch (face) {
            case F_DOT: figDot(canvas, x, y, fw, unit, land, gap); break;
            case F_ORBIT: figOrbit(canvas, x, y, fw); break;
            case F_MONO: figMono(canvas, x, y, fw, unit, land, gap); break;
            case F_BINARY: figBinary(canvas, x, y, unit, land); break;
            case F_GRID: figGrid(canvas, x, y, unit, land, gap, lab); break;
            case F_CARDS: figCards(canvas, x, y, land, gap); break;
            case F_BARS: figBars(canvas, x, y, fw, land, gap); break;
            case F_CLASSIC: figClassic(canvas, x, y, fw); break;
            case F_WORDS: figWords(canvas, x, y); break;
            default: figDate(canvas, x, y, unit, land); break;
        }
    }

    /** Dot-matrix digit; changed dots fade/pop in a diagonal wave. */
    private void glyph(Canvas canvas, int slot, float x, float y, float cell) {
        String[] nw = GLYPHS[dCur[slot]], od = GLYPHS[dPrev[slot]];
        long el = frameMs - dAt[slot];
        boolean anim = el < DIGIT_MS + 60;
        float pt = el / (float) DIGIT_MS;
        int lit = fx(litC()), unl = fx(unlitC());
        float r = cell * 0.37f;
        for (int row = 0; row < 7; row++) {
            String n = nw[row], o = od[row];
            for (int col = 0; col < 5; col++) {
                boolean on = n.charAt(col) == '1';
                float cxp = col * cell + x + 0.5f * cell, cyp = row * cell + y + 0.5f * cell;
                if (!anim || on == (o.charAt(col) == '1')) {
                    dot.setColor(on ? lit : unl);
                    canvas.drawCircle(cxp, cyp, r, dot);
                    continue;
                }
                float delay = row * 0.055f + col * 0.02f;
                float p = clamp((pt - delay) / 0.55f, 0f, 1f);
                if (on) {
                    dot.setColor(lerpColor(unl, lit, easeOutCubic(p)));
                    canvas.drawCircle(cxp, cyp, r * (0.55f + 0.45f * easeOutBack(p)), dot);
                } else {
                    float e = easeInOutCubic(p);
                    dot.setColor(lerpColor(lit, unl, e));
                    canvas.drawCircle(cxp, cyp, r * (1f - 0.22f * (float) Math.sin(Math.PI * p)), dot);
                }
            }
        }
    }

    private void colon(Canvas canvas, float x, float y, float cell) {
        float r = cell * 0.37f;
        int off = fx(unlitC());
        int on = lerpColor(off, fx(accC()), colonA);
        for (int i = 0; i < 7; i++) {
            dot.setColor((i == 2 || i == 4) ? on : off);
            canvas.drawCircle(cell * 0.5f + x, i * cell + y + cell * 0.5f, r, dot);
        }
    }

    /** Sixty-dot progress line with a head that glides between positions. */
    private void secLine(Canvas canvas, float x, float y, float w) {
        float step = w / 60f;
        float r = Math.max(0.28f * step, 0.8f * density);
        int acc = fx(accC()), gray = fx(grayC()), unl = fx(unlitC());
        for (int i = 0; i < 60; i++) {
            dot.setColor(i < head ? gray : unl);
            canvas.drawCircle((i + 0.5f) * step + x, y, r, dot);
        }
        if (head >= 0) {
            float hp = clamp(headPos(frameMs), 0f, 59f);
            dot.setColor(acc);
            canvas.drawCircle((hp + 0.5f) * step + x, y, r * 1.15f, dot);
        }
    }

    private float secThickness(float w) { return Math.max((w / 60f) * 0.56f, 1.6f * density); }

    private void figDot(Canvas canvas, float x, float y, float w, float u, boolean land, float gap) {
        float bodyH;
        if (land) {
            glyph(canvas, 0, x, y, u);
            float x2 = x + 7f * u;
            glyph(canvas, 1, x2, y, u);
            float xc = x2 + 8f * u;
            colon(canvas, xc, y, u);
            float x3 = xc + 4f * u;
            glyph(canvas, 2, x3, y, u);
            glyph(canvas, 3, x3 + 7f * u, y, u);
            bodyH = 7f * u;
        } else {
            glyph(canvas, 0, x, y, u);
            glyph(canvas, 1, x + 7f * u, y, u);
            float y2 = y + 10f * u;
            glyph(canvas, 2, x, y2, u);
            glyph(canvas, 3, x + 7f * u, y2, u);
            bodyH = 17f * u;
        }
        if (showSeconds) secLine(canvas, x, bodyH + y + gap + secThickness(w) * 0.5f, w);
    }

    private void figOrbit(Canvas canvas, float x, float y, float s) {
        float cx = x + 0.5f * s, cy = y + 0.5f * s;
        float rad = 0.5f * s - 0.02f * s;
        float r = Math.max(0.01f * s, 1.1f * density);
        int acc = fx(accC()), gray = fx(grayC()), unl = fx(unlitC());
        int tick = fx(night ? 0xFF5E1519 : 0xFF9A9A9A);
        for (int i = 0; i < 60; i++) {
            float px = cx + COS60[i] * rad, py = cy + SIN60[i] * rad;
            if (i % 5 == 0) { dot.setColor(tick); canvas.drawCircle(px, py, 1.7f * r, dot); }
            else { dot.setColor(i < head ? gray : unl); canvas.drawCircle(px, py, r, dot); }
        }
        if (head >= 0) {
            double a = Math.toRadians(headPos(frameMs) * 6f - 90f);
            dot.setColor(acc);
            canvas.drawCircle(cx + (float) Math.cos(a) * rad, cy + (float) Math.sin(a) * rad, 1.8f * r, dot);
        }
        if (mode == CLOCK || mode == DECK) {
            float sec = secShown(frameMs);
            dot.setColor(fx(litC()));
            double ha = (((bh % 12) + bm / 60f) / 12f) * 6.2831853d - 1.5707963d;
            double ma = ((bm + sec / 60f) / 60f) * 6.2831853d - 1.5707963d;
            float hc = (float) Math.cos(ha), hs = (float) Math.sin(ha), mc = (float) Math.cos(ma), ms = (float) Math.sin(ma);
            for (int i = 1; i <= 7; i++) {
                float d = (0.5f * rad * i) / 7f;
                canvas.drawCircle(hc * d + cx, d * hs + cy, 2.4f * r, dot);
            }
            for (int i = 1; i <= 11; i++) {
                float d = (0.8f * rad * i) / 11f;
                canvas.drawCircle(mc * d + cx, d * ms + cy, 1.9f * r, dot);
            }
            dot.setColor(acc);
            canvas.drawCircle(cx, cy, 3.2f * r, dot);
            return;
        }
        big.setLetterSpacing(0f);
        big.setTextSize(0.19f * s);
        big.setColor(fx(litC()));
        canvas.drawText(timeStr, cx - big.measureText(timeStr) * 0.5f, 0.19f * s * 0.35f + cy, big);
    }

    /** Draws two digit slots with a vertical rolling transition. */
    private void rollPair(Canvas canvas, int slot, float x, float base, float adv, float capH, int color) {
        for (int k = 0; k < 2; k++) {
            int sl = slot + k;
            float cx = x + k * adv;
            long el = frameMs - dAt[sl];
            if (el >= ROLL_MS || dPrev[sl] == dCur[sl]) {
                big.setColor(color);
                canvas.drawText(DIGIT[dCur[sl]], cx, base, big);
                continue;
            }
            float p = easeOutCubic(el / (float) ROLL_MS);
            float travel = capH * 1.18f;
            canvas.save();
            canvas.clipRect(cx - adv * 0.1f, base - capH * 1.12f, cx + adv * 1.05f, base + capH * 0.12f);
            big.setColor(withAlpha(color, 1f - p));
            canvas.drawText(DIGIT[dPrev[sl]], cx, base - p * travel, big);
            big.setColor(withAlpha(color, p));
            canvas.drawText(DIGIT[dCur[sl]], cx, base + (1f - p) * travel, big);
            canvas.restore();
        }
    }

    private void figMono(Canvas canvas, float x, float y, float w, float size, boolean land, float gap) {
        big.setLetterSpacing(0f);
        big.setTextSize(size);
        float adv = size * 0.612f, capH = size * 0.72f;
        int lit = fx(litC()), unl = fx(unlitC());
        float bodyH;
        if (land) {
            float base = y + capH;
            big.setColor(unl);
            canvas.drawText("88", x, base, big);
            canvas.drawText("88", 3f * adv + x, base, big);
            rollPair(canvas, 0, x, base, adv, capH, lit);
            rollPair(canvas, 2, 3f * adv + x, base, adv, capH, lit);
            big.setColor(lerpColor(unl, fx(accC()), colonA));
            canvas.drawText(":", adv * 2f + x, base, big);
            bodyH = capH;
        } else {
            float b1 = capH + y, b2 = 1.72f * size + y;
            big.setColor(unl);
            canvas.drawText("88", x, b1, big);
            canvas.drawText("88", x, b2, big);
            rollPair(canvas, 0, x, b1, adv, capH, lit);
            rollPair(canvas, 2, x, b2, adv, capH, lit);
            dot.setColor(lerpColor(unl, fx(accC()), colonA));
            canvas.drawCircle(2f * adv + x + 0.14f * size, 0.86f * size + y, 0.04f * size, dot);
            bodyH = 1.72f * size;
        }
        if (showSeconds) secLine(canvas, x, bodyH + y + gap + secThickness(w) * 0.5f, w);
    }

    private void figBinary(Canvas canvas, float x, float y, float u, boolean land) {
        float r = u * 0.3f, groupGap = u * 0.8f;
        int lit = fx(litC()), acc = fx(accC()), unl = fx(unlitC());
        int none = fx(night ? 0xFF0A0805 : 0xFF0C0C0C);
        for (int c = 0; c < 6; c++) {
            int bits = BITS[c];
            long el = frameMs - binAt[c];
            float p = el >= BIT_MS ? 1f : easeOutCubic(el / (float) BIT_MS);
            int onC = c >= 4 ? acc : lit;
            for (int b = 0; b < 4; b++) {
                int mask = 8 >> b;
                boolean exists = mask < (1 << bits);
                boolean on = exists && (binCur[c] & mask) != 0;
                boolean was = exists && (binPrev[c] & mask) != 0;
                float off = c * u + (c / 2) * groupGap;
                float px = land ? x + r + off : x + r + b * u;
                float py = land ? y + r + b * u : y + r + off;
                int col;
                if (!exists) col = none;
                else if (p >= 1f || on == was) col = on ? onC : unl;
                else col = on ? lerpColor(unl, onC, p) : lerpColor(onC, unl, p);
                dot.setColor(col);
                canvas.drawCircle(px, py, r, dot);
            }
        }
    }

    private void figGrid(Canvas canvas, float x, float y, float u, boolean land, float gap, float lab) {
        float r = u * 0.36f;
        int filled = (int) (frac * 288f);
        int gray = fx(grayC()), unl = fx(unlitC());
        int cur = lerpColor(unl, fx(accC()), 0.25f + 0.75f * colonA);
        for (int i = 0; i < 288; i++) {
            int a = i / 12, b = i % 12;
            float px = land ? (a * u) + x + 0.5f * u : (b * u) + x + 0.5f * u;
            float py = land ? (b * u) + y + 0.5f * u : (a * u) + y + 0.5f * u;
            dot.setColor(i < filled ? gray : (i == filled ? cur : unl));
            canvas.drawCircle(px, py, r, dot);
        }
        float rows = land ? 12f : 24f;
        float ts = 3f * lab;
        big.setLetterSpacing(0f);
        big.setTextSize(ts);
        big.setColor(fx(litC()));
        canvas.drawText(timeStr, x, rows * u + y + 0.9f * gap + ts * 0.72f, big);
    }

    /** One half (top or bottom) of a flip card. */
    private void cardHalf(Canvas canvas, float cx, float cy, float cw, float ch, String s, boolean topHalf,
                          float scaleY, float shade, int bg, int fg, float textSize, float capH) {
        canvas.save();
        float mid = cy + ch * 0.5f;
        if (topHalf) canvas.clipRect(cx - 1, cy - 1, cx + cw + 1, mid);
        else canvas.clipRect(cx - 1, mid, cx + cw + 1, cy + ch + 1);
        if (scaleY != 1f) canvas.scale(1f, scaleY, cx + cw * 0.5f, mid);
        float rad = ch * 0.1f;
        rf.set(cx, cy, cx + cw, cy + ch);
        dot.setColor(bg);
        canvas.drawRoundRect(rf, rad, rad, dot);
        big.setTextSize(textSize);
        big.setColor(shade > 0f ? lerpColor(fg, withAlpha(fg, 0.35f), shade) : fg);
        canvas.drawText(s, (cw - big.measureText(s)) * 0.5f + cx, mid + 0.5f * capH, big);
        if (shade > 0f) {
            dot.setColor(withAlpha(0xFF000000, shade * 0.55f * curAlpha));
            canvas.drawRoundRect(rf, rad, rad, dot);
        }
        canvas.restore();
    }

    private void figCards(Canvas canvas, float x, float y, boolean land, float gap) {
        float cw = p1, ch = p2, g = p3;
        int bg = fx(night ? 0xFF1A0B0B : 0xFF161616);
        int black = fx(0xFF000000);
        int fg = fx(litC());
        float ts = Math.min(0.8f * ch, (0.88f * cw) / 1.224f);
        float capH = ts * 0.72f;
        big.setLetterSpacing(0f);
        for (int i = 0; i < 2; i++) {
            float cx = land ? x + i * (cw + g) : x;
            float cy = land ? y : i * (ch + g) + y;
            String nw = i == 0 ? sA : sB, od = i == 0 ? prevSA : prevSB;
            long el = frameMs - (i == 0 ? sAAt : sBAt);
            if (el >= FLIP_MS || nw.equals(od)) {
                cardHalf(canvas, cx, cy, cw, ch, nw, true, 1f, 0f, bg, fg, ts, capH);
                cardHalf(canvas, cx, cy, cw, ch, nw, false, 1f, 0f, bg, fg, ts, capH);
            } else {
                float p = el / (float) FLIP_MS;
                // behind: new top, old bottom
                cardHalf(canvas, cx, cy, cw, ch, nw, true, 1f, 0f, bg, fg, ts, capH);
                cardHalf(canvas, cx, cy, cw, ch, od, false, 1f, p < 0.5f ? 0f : (1f - p) * 1.2f, bg, fg, ts, capH);
                if (p < 0.5f) {
                    float s = 1f - easeInOutCubic(p * 2f);
                    cardHalf(canvas, cx, cy, cw, ch, od, true, Math.max(0.001f, s), (1f - s) * 0.9f, bg, fg, ts, capH);
                } else {
                    float s = easeOutBack((p - 0.5f) * 2f);
                    cardHalf(canvas, cx, cy, cw, ch, nw, false, Math.max(0.001f, Math.min(1.04f, s)), (1f - Math.min(1f, s)) * 0.9f, bg, fg, ts, capH);
                }
            }
            dot.setColor(black);
            float hinge = Math.max(1.5f * density, 0.012f * ch);
            float mid = cy + ch * 0.5f;
            canvas.drawRect(cx, mid - hinge * 0.5f, cx + cw, mid + hinge * 0.5f, dot);
            float notch = 0.035f * ch;
            canvas.drawCircle(cx, mid, notch, dot);
            canvas.drawCircle(cx + cw, mid, notch, dot);
        }
        float tw = land ? 2f * cw + g : cw;
        float th = land ? ch : 2f * ch + g;
        if (land) {
            dot.setColor(lerpColor(fx(unlitC()), fx(accC()), colonA));
            float px = x + cw + 0.5f * g;
            canvas.drawCircle(px, 0.38f * ch + y, 0.025f * ch, dot);
            canvas.drawCircle(px, 0.62f * ch + y, 0.025f * ch, dot);
        }
        if (showSeconds) secLine(canvas, x, secThickness(tw) * 0.5f + th + y + gap, tw);
    }

    private void figBars(Canvas canvas, float x, float y, float w, boolean land, float gap) {
        float[] fr = {barH, barM, barS};
        int unl = fx(unlitC()), lit = fx(litC()), acc = fx(accC());
        big.setLetterSpacing(0f);
        if (land) {
            float bw = p1, g = p2, bhgt = p3;
            float ts = bw * 0.62f, half = gap * 0.5f, ls = labelSize * 0.9f;
            big.setTextSize(ts);
            text.setTextSize(ls);
            text.setTextAlign(Paint.Align.CENTER);
            for (int i = 0; i < 3; i++) {
                float bx = x + i * (bw + g);
                int v = i == 0 ? ((mode == CLOCK || mode == DECK) ? mA : bh) : (i == 1 ? bm : bs);
                String s = two(v);
                big.setColor(i == 2 ? acc : lit);
                canvas.drawText(s, (bw - big.measureText(s)) * 0.5f + bx, 0.72f * ts + y, big);
                float top = 0.72f * ts + y + half;
                rf.set(bx, top, bx + bw, top + bhgt);
                dot.setColor(unl);
                canvas.drawRoundRect(rf, 0.5f * bw, 0.5f * bw, dot);
                rf.set(bx, (top + bhgt) - Math.max(bw, fr[i] * bhgt), bx + bw, top + bhgt);
                dot.setColor(i == 2 ? acc : lit);
                canvas.drawRoundRect(rf, 0.5f * bw, 0.5f * bw, dot);
                text.setColor(fx(textC()));
                canvas.drawText(BAR_LBL[i], bx + 0.5f * bw, top + bhgt + half + 0.85f * ls, text);
            }
        } else {
            float row = p1, g = p2;
            float ts = row * 0.95f;
            big.setTextSize(ts);
            float lead = 1.224f * ts + 0.45f * row;
            float th = row * 0.46f;
            for (int i = 0; i < 3; i++) {
                float ry = y + i * (row + g);
                int v = i == 0 ? ((mode == CLOCK || mode == DECK) ? mA : bh) : (i == 1 ? bm : bs);
                big.setColor(i == 2 ? acc : lit);
                canvas.drawText(two(v), x, 0.5f * row + ry + 0.36f * ts, big);
                float bx = x + lead, bwid = w - lead, by = ry + (row - th) * 0.5f;
                rf.set(bx, by, bx + bwid, by + th);
                dot.setColor(unl);
                canvas.drawRoundRect(rf, 0.5f * th, 0.5f * th, dot);
                rf.set(bx, by, Math.max(th, fr[i] * bwid) + bx, by + th);
                dot.setColor(i == 2 ? acc : lit);
                canvas.drawRoundRect(rf, 0.5f * th, 0.5f * th, dot);
            }
        }
    }

    private void figClassic(Canvas canvas, float x, float y, float s) {
        float cx = x + 0.5f * s, cy = y + 0.5f * s;
        float rad = 0.5f * s * 0.97f;
        int major = fx(night ? 0xFF5E1519 : 0xFF9A9A9A);
        int minor = fx(night ? 0xFF2A0F11 : 0xFF3A3A3A);
        for (int i = 0; i < 60; i++) {
            boolean m = i % 5 == 0;
            float inner = rad * (m ? 0.86f : 0.94f);
            line.setStrokeWidth(m ? 0.014f * s : 0.005f * s);
            line.setColor(m ? major : minor);
            canvas.drawLine(cx + COS60[i] * inner, cy + SIN60[i] * inner, cx + COS60[i] * rad, cy + SIN60[i] * rad, line);
        }
        big.setLetterSpacing(0f);
        float ns = s * 0.085f;
        big.setTextSize(ns);
        big.setColor(fx(litC()));
        String[] nums = {"12", "3", "6", "9"};
        float[] ux = {0f, 1f, 0f, -1f}, uy = {-1f, 0f, 1f, 0f};
        for (int i = 0; i < 4; i++) {
            canvas.drawText(nums[i], (ux[i] * rad * 0.7f + cx) - big.measureText(nums[i]) * 0.5f, uy[i] * rad * 0.7f + cy + 0.36f * ns, big);
        }
        float sec = secShown(frameMs);
        double ha = (((bh % 12) + bm / 60f) / 12f) * 6.2831853d - 1.5707963d;
        double ma = ((bm + clamp(sec, 0f, 60f) / 60f) / 60f) * 6.2831853d - 1.5707963d;
        double sa = (sec / 60f) * 6.2831853d - 1.5707963d;
        line.setColor(fx(litC()));
        line.setStrokeWidth(0.03f * s);
        canvas.drawLine(cx, cy, cx + (float) Math.cos(ha) * rad * 0.5f, cy + (float) Math.sin(ha) * rad * 0.5f, line);
        line.setStrokeWidth(0.02f * s);
        canvas.drawLine(cx, cy, cx + (float) Math.cos(ma) * rad * 0.78f, cy + (float) Math.sin(ma) * rad * 0.78f, line);
        line.setColor(fx(accC()));
        line.setStrokeWidth(0.008f * s);
        float sc = (float) Math.cos(sa), ss = (float) Math.sin(sa);
        canvas.drawLine(cx - sc * rad * 0.15f, cy - ss * rad * 0.15f, cx + sc * rad * 0.88f, cy + ss * rad * 0.88f, line);
        dot.setColor(fx(accC()));
        canvas.drawCircle(cx, cy, 0.026f * s, dot);
        dot.setColor(fx(0xFF000000));
        canvas.drawCircle(cx, cy, 0.01f * s, dot);
    }

    private int wordColor(int kind) {
        return kind == 2 ? litC() : (kind == 1 ? accC() : softC());
    }

    private void figWords(Canvas canvas, float x, float y) {
        float s = p1;
        big.setLetterSpacing(0f);
        big.setTextSize(s);
        float lh = s * 1.12f;
        long el = frameMs - wordsAt;
        float p = el >= WORD_MS ? 1f : easeInOutCubic(el / (float) WORD_MS);
        if (p < 1f) {
            float save = curAlpha;
            for (int i = 0; i < nWPrev; i++) {
                float lp = clamp(p * 1.6f - i * 0.15f, 0f, 1f);
                curAlpha = save * (1f - lp);
                big.setColor(fx(wordColor(wkPrev[i])));
                canvas.drawText(wlPrev[i], x, i * lh + y + 0.72f * s - lp * s * 0.35f, big);
            }
            curAlpha = save;
        }
        float save = curAlpha;
        for (int i = 0; i < nW; i++) {
            float lp = p >= 1f ? 1f : clamp((p - 0.25f - i * 0.1f) / 0.6f, 0f, 1f);
            curAlpha = save * easeOutCubic(lp);
            big.setColor(fx(wordColor(wk[i])));
            canvas.drawText(wl[i], x, i * lh + y + 0.72f * s + (1f - easeOutCubic(lp)) * s * 0.35f, big);
        }
        curAlpha = save;
        if (mode == CLOCK || mode == DECK) {
            big.setTextSize(0.5f * s);
            big.setColor(fx(textC()));
            canvas.drawText(timeStr, x, nW * lh + y + 0.45f * s + s * 0.36f, big);
        }
    }

    private void figDate(Canvas canvas, float x, float y, float u, boolean land) {
        glyph(canvas, 4, x, y, u);
        glyph(canvas, 5, x + 7f * u, y, u);
        big.setLetterSpacing(0f);
        if (land) {
            float tx0 = x + 16f * u, ts = 4f * u;
            big.setTextSize(ts);
            big.setColor(fx(litC()));
            canvas.drawText(timeStr, tx0, ts * 0.72f + y + 0.3f * u, big);
            weekRow(canvas, tx0, y + 6.2f * u, 12.24f * u, 0.42f * u);
            return;
        }
        float ts = (12f * u) / 3.06f;
        big.setTextSize(ts);
        big.setColor(fx(litC()));
        float by = ts * 0.72f + 9f * u + y;
        canvas.drawText(timeStr, x, by, big);
        weekRow(canvas, x, by + 2.2f * u, 12f * u, 0.36f * u);
    }

    private void weekRow(Canvas canvas, float x, float y, float w, float r) {
        float step = w / 7f;
        int acc = fx(accC()), gray = fx(grayC()), unl = fx(unlitC());
        for (int i = 0; i < 7; i++) {
            dot.setColor(i == dowIdx ? acc : (i < dowIdx ? gray : unl));
            canvas.drawCircle(x + (i + 0.5f) * step, y, i == dowIdx ? 1.5f * r : r, dot);
        }
    }
}
