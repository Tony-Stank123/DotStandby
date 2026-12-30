package com.dotstandby.app;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.NotificationManager;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.PorterDuff;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.Ringtone;
import android.media.RingtoneManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.Vibrator;
import android.provider.ContactsContract;
import android.provider.Settings;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Display;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.animation.Interpolator;
import android.view.animation.OvershootInterpolator;
import android.view.animation.PathInterpolator;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONObject;

public class MainActivity extends Activity {
    private static final int ALLOWED_CATEGORIES = 44;
    private static final int GREY = 0xFF8A8A8A;
    private static final int DIM_TEXT = 0xFF5C5C5C;
    private static final int[] ACCENTS = {0xFFD71921, 0xFFFF6A13, 0xFF3B82FF, 0xFF34D07A, 0xFFFFB000, 0xFFB26BFF};
    private static final String[] ACCENT_NAMES = {"RED", "ORANGE", "BLUE", "GREEN", "AMBER", "VIOLET"};
    private static final long[] SHIFT_MS = {30000, 60000, 120000, 300000};
    private static final String[] SHIFT_NAMES = {"30 SEC", "1 MIN", "2 MIN", "5 MIN"};
    private static final float[] RANGE_DP = {6f, 12f, 20f};
    private static final String[] RANGE_NAMES = {"LOW", "MEDIUM", "HIGH"};
    private static final String[] TZ_CODES = {"OFF", "UTC", "LON", "NYC", "SFO", "DXB", "SIN", "TYO", "SYD"};
    private static final String[] TZ_IDS = {null, "UTC", "Europe/London", "America/New_York", "America/Los_Angeles", "Asia/Dubai", "Asia/Singapore", "Asia/Tokyo", "Australia/Sydney"};
    private static final String[] NIGHT_NAMES = {"OFF", "22–06", "20–07", "00–06"};
    private static final int[][] NIGHT_HOURS = {{0, 0}, {22, 6}, {20, 7}, {0, 6}};
    private static final String[] POMO_NAMES = {"25/5", "50/10", "45/15", "90/20"};
    private static final int[] GOALS = {1, 2, 3, 4, 6, 8};
    private static final String[] GOAL_NAMES = {"1H", "2H", "3H", "4H", "6H", "8H"};
    private static final int[] DECK_COLS = {0, 3, 4, 5};
    private static final String[] DECK_COL_NAMES = {"AUTO", "3", "4", "5"};
    private static final long[] DECK_IDLE_MS = {0L, 120000L, 300000L, 600000L, 1800000L};
    private static final String[] DECK_IDLE_NAMES = {"NEVER", "2 MIN", "5 MIN", "10 MIN", "30 MIN"};
    private static final String[] TAB_NAMES = {"CLOCK", "STOPWATCH", "TIMER", "DECK", "FACES", "MENU"};

    private static final Interpolator EMPHASIZED = new PathInterpolator(0.05f, 0.7f, 0.1f, 1f);
    private static final Interpolator STANDARD = new PathInterpolator(0.2f, 0f, 0f, 1f);
    private static final Interpolator ACCEL = new PathInterpolator(0.3f, 0f, 0.8f, 0.15f);

    private final Chrono chrono = new Chrono();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private Ringtone alarmTone;
    private boolean askedForAccess, browsing, controlsShown, lastAutoNight, deckShown;
    private float brightBase, brightPending = -1f;
    private FrameLayout coach, root, deckLayer;
    private LinearLayout controls, actions;
    private FrameLayout tabsFrame;
    private View tabIndicator;
    private final TextView[] tabViews = new TextView[TAB_NAMES.length];
    private int lockedFace, mode;
    private Typeface mono;
    private NotificationManager nm;
    private ScrollView panel;
    private LinearLayout panelCard;
    private FrameLayout panelFrame;
    private boolean panelIsSettings;
    private SharedPreferences sp;
    private StandbyView view;
    private DeckView deck;
    private DeckClient deckClient;
    private int deckState = DeckClient.OFFLINE;
    private String deckPc = "";
    private List<DeckClient.Tile> deckTiles = new ArrayList<>();

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (chrono.pollTimerDone()) onTimerDone();
            drainStats();
            if (autoNightNow() != lastAutoNight) applyDisplayPrefs();
            view.setStatus(isDndActiveByUs(), readBattery());
            view.refresh();
            if (deckShown) {
                deck.tick();
                long lim = DECK_IDLE_MS[sp.getInt("deckIdle", 3) % DECK_IDLE_MS.length];
                if (lim > 0 && deck.idleMs() > lim && panel == null && !controlsShown) {
                    hideDeck();
                    view.requestMode(StandbyView.CLOCK);
                }
            }
            handler.postDelayed(this, nextDelay());
        }
    };
    private final Runnable hideControlsR = new Runnable() { @Override public void run() { hideControls(); } };
    private final Runnable hidePanelR = new Runnable() { @Override public void run() { hidePanel(); } };
    private final Runnable stopAlarmR = new Runnable() { @Override public void run() { stopAlarm(); } };

    private long nextDelay() {
        long now = System.currentTimeMillis();
        long d;
        if (mode == StandbyView.STOPWATCH && chrono.swRunning) {
            d = (1000 - (chrono.swElapsed() % 1000)) + 5;
        } else if (mode == StandbyView.TIMER && chrono.tmRunning) {
            long r = chrono.tmLeft() % 1000;
            d = (r != 0 ? r : 1000L) + 5;
        } else {
            d = (1000 - (now % 1000)) + 5;
        }
        if (chrono.tmRunning) d = Math.min(d, Math.max(5L, (chrono.tmEnd - now) + 5));
        return Math.max(5L, d);
    }

    private void restartTick() {
        handler.removeCallbacks(tick);
        handler.post(tick);
    }

    @Override
    protected void onCreate(Bundle bundle) {
        super.onCreate(bundle);
        sp = getSharedPreferences("standby", 0);
        nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        mono = Typeface.createFromAsset(getAssets(), "mono.ttf");
        chrono.load(sp);
        mode = sp.getInt("mode", 0) % (StandbyView.MAX_MODE + 1);
        lockedFace = sp.getInt("face", 0) % StandbyView.FACES;
        Window window = getWindow();
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON | WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED);
        if (Build.VERSION.SDK_INT >= 28) {
            WindowManager.LayoutParams lp = window.getAttributes();
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            window.setAttributes(lp);
        }
        root = new FrameLayout(this);
        root.setBackgroundColor(0xFF000000);
        view = new StandbyView(this, mono);
        view.setChrono(chrono);
        view.setMode(mode);
        view.setFace(lockedFace);
        view.setListener(new StandbyView.Listener() {
            @Override public void onTap() { toggleControls(); }
            @Override public void onLongPress() { if (panel == null && !browsing) startBrowse(); }
            @Override public void onLock(int i) { lockFace(); }
            @Override public void onBrowseFace(int i) { }
            @Override public void onModeChanged(int i) { modeChanged(i); }
            @Override public void onBrightnessBegin() { brightBase = currentBrightness(); brightPending = brightBase; }
            @Override public void onBrightnessDelta(float f) {
                float b = Math.max(0.02f, Math.min(1f, brightBase + f));
                brightPending = b;
                WindowManager.LayoutParams lp = getWindow().getAttributes();
                lp.screenBrightness = b;
                getWindow().setAttributes(lp);
                view.showBrightness(b);
            }
            @Override public void onBrightnessEnd() {
                if (brightPending > 0f) sp.edit().putFloat("bright", brightPending).apply();
            }
            @Override public void onShift(float x, float y) {
                if (deck != null) { deck.setTranslationX(x); deck.setTranslationY(y); }
            }
        });
        root.addView(view, new FrameLayout.LayoutParams(-1, -1));

        deck = new DeckView(this, mono);
        deck.setListener(new DeckView.Listener() {
            @Override public void onLaunch(DeckClient.Tile tile, final int index) {
                stopAlarm();
                deckClient.launch(tile, new DeckClient.LaunchResult() {
                    @Override public void done(boolean ok, String message, List<String> steps) {
                        deck.result(index, ok, message);
                        for (String s : steps) runPhoneStep(s);
                    }
                });
            }
            @Override public void onEditMove(DeckClient.Tile t, int index) { sendEdit(json("op", "move", "id", t.id, "index", index), false); }
            @Override public void onEditRemove(DeckClient.Tile t) { sendEdit(json("op", "remove", "id", t.id), true); }
            @Override public void onEditTile(DeckClient.Tile t) { showRename(t); }
            @Override public void onEditAdd() { showAdd(); }
            @Override public void onEditDone() { deck.setEditing(false); }
            @Override public void onExit() {
                hideDeck();
                view.requestMode(StandbyView.TIMER);
            }
            @Override public void onTapEmpty() { toggleControls(); }
        });
        deckLayer = new FrameLayout(this);
        deckLayer.addView(deck, new FrameLayout.LayoutParams(-1, -1));
        deckLayer.setVisibility(View.GONE);
        root.addView(deckLayer, new FrameLayout.LayoutParams(-1, -1));
        deckClient = new DeckClient(this, sp);
        deckClient.setListener(new DeckClient.Listener() {
            @Override public void onDeck(List<DeckClient.Tile> tiles, int columns) {
                deckTiles = tiles;
                deck.setTiles(tiles, columns);
            }
            @Override public void onState(int state, String pcName) {
                deckState = state;
                deckPc = pcName;
                deck.setState(state, pcName);
            }
        });

        controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.VERTICAL);
        controls.setPadding(dp(14), dp(40), dp(14), dp(8));
        controls.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, new int[]{0, 0xF0000000, 0xFF000000}));
        controls.setVisibility(View.GONE);
        controls.setAlpha(0f);
        controls.setClickable(true);
        actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.VERTICAL);
        controls.addView(actions, new LinearLayout.LayoutParams(-1, -2));
        buildTabs();
        root.addView(controls, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
        setContentView(root);
        applyDisplayPrefs();
        if (mode == StandbyView.DECK) {
            root.post(new Runnable() { @Override public void run() { showDeck(); } });
        }
    }

    @Override
    public void onUserInteraction() {
        super.onUserInteraction();
        if (view != null) view.poke();
        if (panel != null) bumpPanel();
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (sp.getBoolean("dnd", true)) enterDnd();
    }

    @Override
    protected void onResume() {
        super.onResume();
        hideSystemBars();
        requestHighRefreshRate();
        applyDisplayPrefs();
        chrono.load(sp);
        restartTick();
        if (deckShown) deckClient.start();
        if (!sp.getBoolean("coach_done", false) && coach == null) {
            root.post(new Runnable() { @Override public void run() { showCoach(); } });
        } else if (sp.getBoolean("dnd", true) && !hasDndAccess() && !askedForAccess) {
            askedForAccess = true;
            showPanel();
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        handler.removeCallbacks(tick);
        deckClient.stop();
        drainStats();
        chrono.save(sp);
        sp.edit().putInt("mode", mode).apply();
    }

    @Override
    protected void onStop() {
        super.onStop();
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        if (pm == null || pm.isInteractive() || isFinishing()) restoreDnd();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        stopAlarm();
        if (isFinishing()) restoreDnd();
    }

    @Override
    public void onWindowFocusChanged(boolean focus) {
        super.onWindowFocusChanged(focus);
        if (focus) hideSystemBars();
    }

    @Override
    public void onBackPressed() {
        if (coach != null) { dismissCoach(); return; }
        if (panel != null) { hidePanel(); return; }
        if (browsing) { cancelBrowse(); return; }
        if (controlsShown) { hideControls(); return; }
        if (deck.editing()) { deck.setEditing(false); return; }
        if (deckShown) { hideDeck(); view.requestMode(StandbyView.CLOCK); return; }
        super.onBackPressed();
    }

    private void hideSystemBars() {
        getWindow().getDecorView().setSystemUiVisibility(5894);
    }

    private void requestHighRefreshRate() {
        try {
            Display d = getWindowManager().getDefaultDisplay();
            Display.Mode cur = d.getMode(), best = cur;
            for (Display.Mode m : d.getSupportedModes()) {
                if (m.getPhysicalWidth() == cur.getPhysicalWidth() && m.getPhysicalHeight() == cur.getPhysicalHeight()
                    && m.getRefreshRate() > best.getRefreshRate()) best = m;
            }
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.preferredRefreshRate = best.getRefreshRate();
            lp.preferredDisplayModeId = best.getModeId();
            getWindow().setAttributes(lp);
        } catch (Throwable ignored) {
        }
    }

    private boolean autoNightNow() {
        int i = sp.getInt("autoNight", 0) % NIGHT_HOURS.length;
        if (i == 0) return false;
        int from = NIGHT_HOURS[i][0], to = NIGHT_HOURS[i][1];
        int h = Calendar.getInstance().get(Calendar.HOUR_OF_DAY);
        return from > to ? (h >= from || h < to) : (h >= from && h < to);
    }

    private int accent() { return ACCENTS[sp.getInt("accent", 0) % ACCENTS.length]; }

    private void applyDisplayPrefs() {
        lastAutoNight = autoNightNow();
        boolean night = sp.getBoolean("night", false) || lastAutoNight;
        view.configure(sp.getBoolean("h24", true), sp.getBoolean("seconds", true), night, accent());
        view.setShield(sp.getBoolean("shield", true), SHIFT_MS[sp.getInt("shiftInt", 1) % SHIFT_MS.length],
            RANGE_DP[sp.getInt("shiftRange", 1) % RANGE_DP.length], sp.getBoolean("idleDim", true));
        int tz = sp.getInt("tz", 0) % TZ_CODES.length;
        view.setWorld(tz == 0 ? null : TZ_CODES[tz], TZ_IDS[tz]);
        chrono.setProfile(sp.getInt("pomoProf", 0));
        chrono.pomoAuto = sp.getBoolean("pomoAuto", true);
        deck.configure(accent(), night, sp.getBoolean("h24", true), sp.getBoolean("idleDim", true),
            DECK_COLS[sp.getInt("deckCols", 0) % DECK_COLS.length]);
        float b = sp.getFloat("bright", -1f);
        WindowManager.LayoutParams lp = getWindow().getAttributes();
        lp.screenBrightness = night ? 0.05f : (b <= 0f ? -1f : b);
        getWindow().setAttributes(lp);
        if (tabIndicator != null) tintIndicator();
        view.refresh();
    }

    private float currentBrightness() {
        float f = getWindow().getAttributes().screenBrightness;
        if (f < 0f) {
            try { return Settings.System.getInt(getContentResolver(), "screen_brightness", 128) / 255f; }
            catch (Throwable t) { return 0.5f; }
        }
        return f;
    }

    private int readBattery() {
        Intent i = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (i == null) return -1;
        int level = i.getIntExtra("level", -1), scale = i.getIntExtra("scale", 100);
        return level >= 0 ? Math.round(level * 100f / scale) : -1;
    }

    // ---------------------------------------------------------------- DND

    private boolean hasDndAccess() { return nm != null && nm.isNotificationPolicyAccessGranted(); }

    private boolean isDndActiveByUs() { return sp.getBoolean("saved", false) && hasDndAccess(); }

    private void enterDnd() {
        if (!hasDndAccess()) return;
        try {
            if (!sp.getBoolean("saved", false)) {
                NotificationManager.Policy p = nm.getNotificationPolicy();
                sp.edit().putBoolean("saved", true).putInt("prevFilter", nm.getCurrentInterruptionFilter())
                    .putInt("prevCats", p.priorityCategories).putInt("prevCalls", p.priorityCallSenders)
                    .putInt("prevMsgs", p.priorityMessageSenders).putInt("prevFx", Build.VERSION.SDK_INT >= 24 ? p.suppressedVisualEffects : 0).commit();
            }
            nm.setNotificationPolicy(new NotificationManager.Policy(ALLOWED_CATEGORIES, 2, 2));
            nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_PRIORITY);
        } catch (SecurityException ignored) {
        }
    }

    private void restoreDnd() {
        if (!sp.getBoolean("saved", false)) return;
        if (hasDndAccess()) {
            try {
                nm.setNotificationPolicy(Build.VERSION.SDK_INT >= 24
                    ? new NotificationManager.Policy(sp.getInt("prevCats", 0), sp.getInt("prevCalls", 0), sp.getInt("prevMsgs", 0), sp.getInt("prevFx", 0))
                    : new NotificationManager.Policy(sp.getInt("prevCats", 0), sp.getInt("prevCalls", 0), sp.getInt("prevMsgs", 0)));
                int f = sp.getInt("prevFilter", 1);
                nm.setInterruptionFilter(f != 0 ? f : 1);
            } catch (SecurityException ignored) {
            }
        }
        sp.edit().putBoolean("saved", false).commit();
    }

    // ---------------------------------------------------------------- stats

    private static String dayKey(int back) {
        Calendar c = Calendar.getInstance();
        c.add(Calendar.DAY_OF_YEAR, -back);
        return "" + (c.get(Calendar.DAY_OF_MONTH) + c.get(Calendar.YEAR) * 10000 + (c.get(Calendar.MONTH) + 1) * 100);
    }

    private void drainStats() {
        if (chrono.pendingFocusMs > 0 || chrono.pendingSessions > 0) {
            String k = dayKey(0);
            sp.edit().putLong("st_" + k, sp.getLong("st_" + k, 0L) + chrono.pendingFocusMs)
                .putInt("ss_" + k, sp.getInt("ss_" + k, 0) + chrono.pendingSessions).apply();
            chrono.pendingFocusMs = 0L;
            chrono.pendingSessions = 0;
            chrono.save(sp);
        }
    }

    private long focusMs(int back) {
        long j = sp.getLong("st_" + dayKey(back), 0L);
        if (back != 0) return j;
        long now = System.currentTimeMillis();
        if (chrono.swRunning) j += now - chrono.swStart;
        return (chrono.tmRunning && chrono.countsAsFocus()) ? j + (now - chrono.tmRunStart) : j;
    }

    private static String fmtHM(long ms) {
        long m = ms / 60000;
        return m >= 60 ? (m / 60) + "H " + (m % 60) + "M" : m + "M";
    }

    // ---------------------------------------------------------------- timer alarm

    private void onTimerDone() {
        drainStats();
        chrono.save(sp);
        boolean auto = chrono.pomoOn && chrono.pomoAuto;
        if (sp.getBoolean("sound", true)) startAlarm(auto ? 4000L : 12000L);
        try {
            Vibrator v = (Vibrator) getSystemService(VIBRATOR_SERVICE);
            if (v != null) v.vibrate(new long[]{0, 400, 200, 400, 200, 400}, -1);
        } catch (Throwable ignored) {
        }
        if (!controlsShown) {
            if (!auto && !deckShown) showControls();
        } else {
            rebuildControls();
        }
    }

    private void startAlarm(long ms) {
        try {
            stopAlarm();
            alarmTone = RingtoneManager.getRingtone(this, RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM));
            if (alarmTone != null) {
                alarmTone.setStreamType(4);
                alarmTone.play();
                handler.postDelayed(stopAlarmR, ms);
            }
        } catch (Throwable ignored) {
        }
    }

    private void stopAlarm() {
        handler.removeCallbacks(stopAlarmR);
        try { if (alarmTone != null) alarmTone.stop(); } catch (Throwable ignored) { }
        alarmTone = null;
    }

    // ---------------------------------------------------------------- deck

    private void modeChanged(int i) {
        int old = mode;
        mode = i;
        sp.edit().putInt("mode", i).apply();
        restartTick();
        if (i == StandbyView.DECK) showDeck();
        else if (deckShown) hideDeck();
        if (controlsShown) {
            switchActions(i > old ? 1 : -1);
            scheduleHide();
        }
    }

    private void showDeck() {
        if (deckShown) return;
        deckShown = true;
        deckClient.start();
        deckLayer.animate().cancel();
        deckLayer.setVisibility(View.VISIBLE);
        deckLayer.setTranslationX(root.getWidth() * 0.28f);
        deckLayer.setAlpha(0f);
        deckLayer.animate().translationX(0f).alpha(1f).setDuration(440).setInterpolator(EMPHASIZED).withEndAction(null).start();
        deck.enter();
    }

    private void hideDeck() {
        if (!deckShown) return;
        deckShown = false;
        deck.setEditing(false);
        deckClient.stop();
        deckLayer.animate().cancel();
        deckLayer.animate().translationX(root.getWidth() * 0.28f).alpha(0f).setDuration(260).setInterpolator(ACCEL)
            .withEndAction(new Runnable() {
                @Override public void run() { if (!deckShown) deckLayer.setVisibility(View.GONE); }
            }).start();
    }

    // ---------------------------------------------------------------- deck editing

    private static JSONObject json(Object... kv) {
        JSONObject o = new JSONObject();
        try {
            for (int i = 0; i < kv.length; i += 2) o.put((String) kv[i], kv[i + 1]);
        } catch (Exception ignored) {
        }
        return o;
    }

    private void startEdit() {
        if (deckState != DeckClient.ONLINE) { deck.showBanner("CONNECT TO THE PC TO EDIT", 0xFFE0A030); return; }
        if (!deckClient.canEdit()) { deck.showBanner("UPDATE DECK.PY ON THE PC TO EDIT HERE", 0xFFE0A030); return; }
        hideControls();
        deck.setEditing(true);
        deckClient.apps(new DeckClient.AppsResult() {  // warm up the PC's app list
            @Override public void done(List<String> apps, List<String[]> keys) { }
        });
    }

    private void sendEdit(JSONObject body, final boolean announce) {
        deckClient.edit(body, new DeckClient.LaunchResult() {
            @Override public void done(boolean ok, String message, List<String> steps) {
                if (!ok) deck.showBanner(message, 0xFFE5484D);
                else if (announce) deck.showBanner(message, accent());
            }
        });
    }

    private void addTile(JSONObject body) {
        hidePanel();
        deckClient.edit(body, new DeckClient.LaunchResult() {
            @Override public void done(boolean ok, String message, List<String> steps) {
                deck.showBanner(message, ok ? accent() : 0xFFE5484D);
                if (ok) handler.postDelayed(new Runnable() { @Override public void run() { deck.showLastPage(); } }, 250L);
            }
        });
    }

    /** Steps a routine runs on the phone itself. */
    private void runPhoneStep(String s) {
        if (s.startsWith("timer=")) {
            int min;
            try { min = Integer.parseInt(s.substring(6)); } catch (NumberFormatException e) { return; }
            chrono.tmSetTotal(min * 60000L);
            chrono.tmToggle();
            goLater(StandbyView.TIMER);
        } else if (s.equals("stopwatch")) {
            if (!chrono.swRunning) chrono.swToggle();
            goLater(StandbyView.STOPWATCH);
        } else if (s.equals("clock")) {
            goLater(StandbyView.CLOCK);
        } else if (s.equals("dnd=on")) {
            if (!hasDndAccess()) { deck.showBanner("ALLOW DO NOT DISTURB ACCESS IN MENU", 0xFFE0A030); return; }
            sp.edit().putBoolean("dnd", true).commit();
            enterDnd();
        } else if (s.equals("dnd=off")) {
            sp.edit().putBoolean("dnd", false).commit();
            restoreDnd();
        }
        drainStats();
        chrono.save(sp);
        restartTick();
    }

    /** Leaves the deck after the tile's confirmation ring has played. */
    private void goLater(final int target) {
        handler.postDelayed(new Runnable() {
            @Override public void run() { if (deckShown) { hideDeck(); view.requestMode(target); } }
        }, 750L);
    }

    private EditText field(String hint, String value, boolean url) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setText(value);
        e.setSelection(e.length());
        e.setTypeface(mono);
        e.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        e.setTextColor(0xFFFFFFFF);
        e.setHintTextColor(0xFF6A6A6A);
        e.setSingleLine(true);
        e.setInputType(InputType.TYPE_CLASS_TEXT | (url ? InputType.TYPE_TEXT_VARIATION_URI : InputType.TYPE_TEXT_FLAG_CAP_WORDS));
        e.setTypeface(mono);
        e.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        e.setPadding(dp(16), dp(13), dp(16), dp(13));
        GradientDrawable g = new GradientDrawable();
        g.setColor(0xFF161616);
        g.setCornerRadius(dp(16));
        g.setStroke(dp(1), 0xFF2E2E2E);
        e.setBackground(g);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(12);
        e.setLayoutParams(lp);
        onText(e, null);
        return e;
    }

    /** Runs r on every change; typing also keeps the panel from timing out. */
    private void onText(EditText e, final Runnable r) {
        e.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void afterTextChanged(Editable s) {
                if (panel != null) bumpPanel();
                if (r != null) r.run();
            }
        });
    }

    /** What Enter does in a field: closes the keyboard, then runs r (may be null). */
    private void onEnter(final EditText e, final Runnable r) {
        e.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override public boolean onEditorAction(TextView v, int action, KeyEvent k) {
                if (k != null && k.getAction() != KeyEvent.ACTION_DOWN) return true;
                InputMethodManager im = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
                if (im != null) im.hideSoftInputFromWindow(e.getWindowToken(), 0);
                if (r != null) r.run();
                return true;
            }
        });
    }

    /** Focuses a field and opens the keyboard once the card has slid in. */
    private void typeInto(final EditText e) {
        e.postDelayed(new Runnable() {
            @Override public void run() {
                if (!e.isAttachedToWindow()) return;
                e.requestFocus();
                InputMethodManager im = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
                if (im != null) im.showSoftInput(e, 0);
            }
        }, 300L);
    }

    private View.OnClickListener click(final Runnable r) {
        return new View.OnClickListener() { @Override public void onClick(View v) { r.run(); } };
    }

    private void needText(EditText e, String why) {
        e.setHint(why);
        e.setHintTextColor(0xFFE5484D);
        e.requestFocus();
    }

    private void closeButton(LinearLayout c, String s, final Runnable r) {
        c.addView(pbutton(s, false, new View.OnClickListener() {
            @Override public void onClick(View v) { if (r == null) hidePanel(); else r.run(); }
        }));
    }

    private final Runnable backToAdd = new Runnable() { @Override public void run() { showAdd(); } };

    private void showAdd() {
        LinearLayout c = newCard("ADD A TILE");
        c.addView(pbutton("INSTALLED APP", false, new View.OnClickListener() { @Override public void onClick(View v) { showAddApp(); } }));
        c.addView(pbutton("WEBSITE", false, new View.OnClickListener() { @Override public void onClick(View v) { showAddSite(); } }));
        c.addView(pbutton("MEDIA KEY", false, new View.OnClickListener() { @Override public void onClick(View v) { showAddKey(); } }));
        c.addView(pbutton("ROUTINE  ·  SEVERAL STEPS IN ONE TAP", false, new View.OnClickListener() { @Override public void onClick(View v) { showAddRoutine(); } }));
        closeButton(c, "CANCEL", null);
        wrapCard(c, false);
    }

    private TextView listRow(String s) {
        TextView t = label(s, 13f, 0xFFE0E0E0);
        t.setLetterSpacing(0.02f);
        t.setSingleLine(true);
        t.setPadding(dp(8), dp(13), dp(8), dp(13));
        pressable(t);
        return t;
    }

    private void showAddApp() {
        LinearLayout c = newCard("INSTALLED APP");
        final EditText find = field("Search", "", false);
        onEnter(find, null);
        c.addView(find);
        final TextView note = label("READING THE PC'S APP LIST…", 10.5f, GREY);
        note.setPadding(0, dp(12), 0, dp(4));
        c.addView(note);
        final LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        c.addView(list, new LinearLayout.LayoutParams(-1, -2));
        closeButton(c, "BACK", backToAdd);
        final List<String> all = new ArrayList<>();
        final Runnable fill = new Runnable() {
            @Override public void run() {
                String q = find.getText().toString().trim().toLowerCase(Locale.ROOT);
                list.removeAllViews();
                int hits = 0;
                for (final String name : all) {
                    if (!name.toLowerCase(Locale.ROOT).contains(q)) continue;
                    if (++hits > 30) continue;
                    TextView row = listRow(name);
                    row.setOnClickListener(new View.OnClickListener() {
                        @Override public void onClick(View v) { addTile(json("op", "add", "kind", "app", "name", name)); }
                    });
                    list.addView(row, new LinearLayout.LayoutParams(-1, -2));
                }
                note.setText(hits == 0 ? "NO MATCHING APPS" : (hits > 30 ? hits + " APPS  ·  TYPE TO NARROW" : hits + (hits == 1 ? " APP" : " APPS")));
            }
        };
        wrapCard(c, false);
        deckClient.apps(new DeckClient.AppsResult() {
            @Override public void done(List<String> apps, List<String[]> keys) {
                if (apps == null) { note.setText("COULDN'T REACH THE PC"); return; }
                all.addAll(apps);
                fill.run();
                onText(find, fill);
            }
        });
    }

    private void showAddSite() {
        LinearLayout c = newCard("WEBSITE");
        final EditText url = field("Address, like youtube.com", "", true);
        final EditText name = field("Name (optional)", "", false);
        c.addView(url);
        c.addView(name);
        final Runnable add = new Runnable() {
            @Override public void run() {
                String u = url.getText().toString().trim();
                if (u.isEmpty()) { needText(url, "Type an address"); return; }
                addTile(json("op", "add", "kind", "url", "url", u, "label", name.getText().toString().trim()));
            }
        };
        url.setImeOptions(EditorInfo.IME_ACTION_NEXT | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        onEnter(name, add);
        c.addView(pbutton("ADD", true, click(add)));
        closeButton(c, "BACK", backToAdd);
        wrapCard(c, false);
        typeInto(url);
    }

    private void showAddKey() {
        LinearLayout c = newCard("MEDIA KEY");
        final TextView note = label("LOADING…", 10.5f, GREY);
        note.setPadding(0, dp(12), 0, dp(4));
        c.addView(note);
        final LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        c.addView(list, new LinearLayout.LayoutParams(-1, -2));
        closeButton(c, "BACK", backToAdd);
        wrapCard(c, false);
        deckClient.apps(new DeckClient.AppsResult() {
            @Override public void done(List<String> apps, List<String[]> keys) {
                if (apps == null) { note.setText("COULDN'T REACH THE PC"); return; }
                note.setText("PICK ONE");
                for (final String[] k : keys) {
                    TextView row = listRow(k[1]);
                    row.setOnClickListener(new View.OnClickListener() {
                        @Override public void onClick(View v) { addTile(json("op", "add", "kind", "key", "key", k[0])); }
                    });
                    list.addView(row, new LinearLayout.LayoutParams(-1, -2));
                }
            }
        });
    }

    /** Pick existing tiles in the order they should run, plus what the phone should do afterwards. */
    private void showAddRoutine() {
        LinearLayout c = newCard("ROUTINE");
        final EditText name = field("Name, like Study", "", false);
        onEnter(name, null);
        c.addView(name);
        TextView h1 = label("TAP TILES IN THE ORDER THEY SHOULD RUN", 10.5f, GREY);
        h1.setPadding(0, dp(16), 0, dp(4));
        c.addView(h1);
        final List<String> picked = new ArrayList<>();
        final List<TextView> rows = new ArrayList<>();
        final List<DeckClient.Tile> tiles = new ArrayList<>(deckTiles);
        final Runnable paint = new Runnable() {
            @Override public void run() {
                for (int i = 0; i < rows.size(); i++) {
                    int n = picked.indexOf(tiles.get(i).id);
                    rows.get(i).setText((n < 0 ? "·  " : (n + 1) + "  ") + tiles.get(i).label);
                    rows.get(i).setTextColor(n < 0 ? 0xFF9A9A9A : 0xFFFFFFFF);
                }
            }
        };
        for (final DeckClient.Tile t : tiles) {
            TextView row = listRow(t.label);
            row.setPadding(dp(8), dp(10), dp(8), dp(10));
            row.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (!picked.remove(t.id)) picked.add(t.id);
                    paint.run();
                }
            });
            rows.add(row);
            c.addView(row, new LinearLayout.LayoutParams(-1, -2));
        }
        paint.run();
        TextView h2 = label("THEN, ON THIS PHONE", 10.5f, GREY);
        h2.setPadding(0, dp(14), 0, 0);
        c.addView(h2);
        final int[] dnd = {0}, clock = {0};
        c.addView(chips(new String[]{"DND: LEAVE", "DND ON", "DND OFF"}, dnd));
        c.addView(chips(new String[]{"STAY ON DECK", "TIMER 25M", "TIMER 50M", "STOPWATCH", "CLOCK"}, clock));
        final TextView err = label("", 10.5f, 0xFFE5484D);
        err.setPadding(0, dp(10), 0, 0);
        c.addView(err);
        c.addView(pbutton("ADD ROUTINE", true, new View.OnClickListener() {
            @Override public void onClick(View v) {
                String n = name.getText().toString().trim();
                JSONArray phone = new JSONArray();
                if (dnd[0] > 0) phone.put(dnd[0] == 1 ? "dnd=on" : "dnd=off");
                if (clock[0] > 0) phone.put(new String[]{"timer=25", "timer=50", "stopwatch", "clock"}[clock[0] - 1]);
                if (n.isEmpty()) { needText(name, "Give it a name"); err.setText("GIVE THE ROUTINE A NAME"); return; }
                if (picked.isEmpty() && phone.length() == 0) { err.setText("PICK AT LEAST ONE STEP"); return; }
                addTile(json("op", "add", "kind", "multi", "label", n, "tiles", new JSONArray(picked), "phone", phone));
            }
        }));
        closeButton(c, "BACK", backToAdd);
        wrapCard(c, false);
    }

    /** One-of-many chips that write the picked index to sel[0]. */
    private View chips(String[] names, final int[] sel) {
        HorizontalScrollView hs = new HorizontalScrollView(this);
        hs.setHorizontalScrollBarEnabled(false);
        hs.setOverScrollMode(View.OVER_SCROLL_NEVER);
        final LinearLayout row = new LinearLayout(this);
        row.setPadding(0, dp(8), 0, 0);
        for (int i = 0; i < names.length; i++) {
            final int idx = i;
            TextView t = label(names[i], 11f, i == sel[0] ? 0xFFFFFFFF : GREY);
            t.setPadding(dp(14), dp(9), dp(14), dp(9));
            t.setSingleLine(true);
            t.setBackground(pill(i == sel[0], 0xFF2E2E2E, 18));
            t.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    sel[0] = idx;
                    for (int k = 0; k < row.getChildCount(); k++) {
                        TextView o = (TextView) row.getChildAt(k);
                        o.setBackground(pill(k == idx, 0xFF2E2E2E, 18));
                        o.setTextColor(k == idx ? 0xFFFFFFFF : GREY);
                    }
                }
            });
            pressable(t);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
            lp.rightMargin = dp(6);
            row.addView(t, lp);
        }
        hs.addView(row);
        return hs;
    }

    private void showRename(final DeckClient.Tile t) {
        LinearLayout c = newCard("RENAME TILE");
        final EditText name = field("Name", t.label, false);
        c.addView(name);
        final Runnable save = new Runnable() {
            @Override public void run() {
                String n = name.getText().toString().trim();
                if (n.isEmpty()) { needText(name, "Type a name"); return; }
                hidePanel();
                if (!n.equals(t.label)) sendEdit(json("op", "rename", "id", t.id, "label", n), true);
            }
        };
        onEnter(name, save);
        c.addView(pbutton("SAVE", true, click(save)));
        closeButton(c, "CANCEL", null);
        wrapCard(c, false);
        name.setSelectAllOnFocus(true);
        typeInto(name);
    }

    // ---------------------------------------------------------------- widgets

    private int dp(float f) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, f, getResources().getDisplayMetrics()));
    }

    private TextView label(String s, float size, int color) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, size);
        t.setTextColor(color);
        t.setTypeface(mono);
        t.setLetterSpacing(0.08f);
        return t;
    }

    private void launch(String... actionsToTry) {
        for (String a : actionsToTry) {
            try {
                startActivity(new Intent(a).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                return;
            } catch (Exception ignored) {
            }
        }
    }

    /** Springy press feedback: quick squash, overshooting release. */
    private void pressable(View v) {
        v.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View b, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        b.animate().scaleX(0.93f).scaleY(0.93f).setDuration(90).setInterpolator(STANDARD).start();
                        b.performHapticFeedback(1);
                        break;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        b.animate().scaleX(1f).scaleY(1f).setDuration(320).setInterpolator(new OvershootInterpolator(3f)).start();
                        break;
                }
                return false;
            }
        });
    }

    private GradientDrawable pill(boolean on, int stroke, float radius) {
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(dp(radius));
        g.setStroke(dp(1), on ? accent() : stroke);
        if (on) g.setColor(accent());
        return g;
    }

    private TextView cbtn(String s, boolean on, float weight, View.OnClickListener l) {
        TextView t = label(s, 11f, on ? 0xFFFFFFFF : GREY);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(4), dp(12), dp(4), dp(12));
        t.setSingleLine(true);
        t.setBackground(pill(on, 0xFF333333, 22));
        t.setOnClickListener(l);
        pressable(t);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, weight);
        lp.leftMargin = dp(3);
        lp.rightMargin = dp(3);
        t.setLayoutParams(lp);
        return t;
    }

    private TextView cbtn(String s, boolean on, View.OnClickListener l) { return cbtn(s, on, 1f, l); }

    private LinearLayout hrow() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(7);
        l.setLayoutParams(lp);
        return l;
    }

    private View.OnClickListener act(final Runnable r) {
        return new View.OnClickListener() {
            @Override public void onClick(View v) {
                stopAlarm();
                r.run();
                drainStats();
                chrono.save(sp);
                view.refresh();
                rebuildControls();
                scheduleHide();
                restartTick();
            }
        };
    }

    // ---------------------------------------------------------------- controls bar

    private void buildTabs() {
        tabsFrame = new FrameLayout(this);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < TAB_NAMES.length; i++) {
            final int idx = i;
            TextView t = label(TAB_NAMES[i], 9.5f, DIM_TEXT);
            t.setSingleLine(true);
            t.setGravity(Gravity.CENTER);
            t.setPadding(0, dp(12), 0, dp(14));
            t.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (idx <= StandbyView.MAX_MODE) view.requestMode(idx);
                    else if (idx == 4) startBrowse();
                    else showPanel();
                }
            });
            pressable(t);
            tabViews[i] = t;
            row.addView(t, new LinearLayout.LayoutParams(0, -2, 1f));
        }
        tabsFrame.addView(row, new FrameLayout.LayoutParams(-1, -2));
        tabIndicator = new View(this);
        tintIndicator();
        FrameLayout.LayoutParams ip = new FrameLayout.LayoutParams(dp(22), dp(3), Gravity.BOTTOM | Gravity.START);
        ip.bottomMargin = dp(6);
        tabsFrame.addView(tabIndicator, ip);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(4);
        controls.addView(tabsFrame, lp);
    }

    private void tintIndicator() {
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(dp(2));
        g.setColor(accent());
        tabIndicator.setBackground(g);
    }

    private void updateTabs(final boolean animate) {
        for (int i = 0; i < tabViews.length; i++) {
            boolean on = i == mode;
            tabViews[i].setTextColor(on ? 0xFFFFFFFF : (i > StandbyView.MAX_MODE ? GREY : DIM_TEXT));
        }
        final TextView t = tabViews[Math.min(mode, StandbyView.MAX_MODE)];
        if (t.getWidth() == 0) {
            t.post(new Runnable() { @Override public void run() { if (t.getWidth() > 0) updateTabs(false); } });
            return;
        }
        float x = t.getLeft() + t.getWidth() * 0.5f - dp(11);
        if (animate && tabIndicator.getTranslationX() != 0f) {
            tabIndicator.animate().translationX(x).setDuration(380).setInterpolator(new OvershootInterpolator(1.4f)).start();
        } else {
            tabIndicator.setTranslationX(x);
        }
    }

    private void toggleControls() {
        stopAlarm();
        if (panel != null) { hidePanel(); return; }
        if (!controlsShown || browsing) showControls(); else hideControls();
    }

    private void showControls() {
        boolean was = controlsShown;
        controlsShown = true;
        rebuildControls();
        controls.animate().cancel();
        if (!was) {
            controls.setVisibility(View.VISIBLE);
            controls.setTranslationY(dp(44));
            controls.setAlpha(0f);
            controls.animate().alpha(1f).translationY(0f).setDuration(420).setInterpolator(EMPHASIZED).start();
            stagger(actions, 60, 45);
            tabsFrame.setAlpha(0f);
            tabsFrame.setTranslationY(dp(10));
            tabsFrame.animate().alpha(1f).translationY(0f).setStartDelay(120).setDuration(360).setInterpolator(EMPHASIZED).start();
        } else {
            controls.animate().alpha(1f).translationY(0f).setDuration(160).setInterpolator(STANDARD).start();
        }
        scheduleHide();
    }

    private void stagger(ViewGroup g, long base, long step) {
        for (int i = 0; i < g.getChildCount(); i++) {
            View c = g.getChildAt(i);
            c.setAlpha(0f);
            c.setTranslationY(dp(14));
            c.animate().alpha(1f).translationY(0f).setStartDelay(base + i * step).setDuration(360).setInterpolator(EMPHASIZED).start();
        }
    }

    private void hideControls() {
        if (browsing) return;
        controlsShown = false;
        handler.removeCallbacks(hideControlsR);
        view.setBottomInset(0f);
        controls.animate().cancel();
        controls.animate().alpha(0f).translationY(dp(28)).setDuration(220).setInterpolator(ACCEL).withEndAction(new Runnable() {
            @Override public void run() { if (!controlsShown) controls.setVisibility(View.GONE); }
        }).start();
    }

    private void scheduleHide() {
        handler.removeCallbacks(hideControlsR);
        if (!browsing) handler.postDelayed(hideControlsR, deckShown ? 5000L : 7000L);
    }

    private void syncInset() {
        controls.post(new Runnable() {
            @Override public void run() {
                if (controlsShown && !deckShown) view.setBottomInset(controls.getHeight() * 0.85f);
                else view.setBottomInset(0f);
            }
        });
    }

    /** Slides the action rows sideways when the mode changes. */
    private void switchActions(final int dir) {
        actions.animate().cancel();
        actions.animate().alpha(0f).translationX(-dir * dp(18)).setDuration(110).setInterpolator(ACCEL).withEndAction(new Runnable() {
            @Override public void run() {
                rebuildControls();
                actions.setTranslationX(dir * dp(18));
                actions.animate().alpha(1f).translationX(0f).setDuration(300).setInterpolator(EMPHASIZED).withEndAction(null).start();
            }
        }).start();
    }

    private void rebuildControls() {
        actions.removeAllViews();
        tabsFrame.setVisibility(browsing ? View.GONE : View.VISIBLE);
        if (browsing) {
            TextView hint = label("SWIPE TO SPIN  ·  TAP CENTRE TO LOCK", 9.5f, DIM_TEXT);
            hint.setGravity(Gravity.CENTER);
            hint.setPadding(0, 0, 0, dp(2));
            actions.addView(hint, new LinearLayout.LayoutParams(-1, -2));
            LinearLayout r = hrow();
            r.addView(cbtn("CANCEL", false, new View.OnClickListener() { @Override public void onClick(View v) { cancelBrowse(); } }));
            r.addView(cbtn("LOCK THIS FACE", true, 1.6f, new View.OnClickListener() { @Override public void onClick(View v) { lockFace(); } }));
            actions.addView(r);
            syncInset();
            return;
        }
        if (mode == StandbyView.CLOCK) {
            LinearLayout r = hrow();
            final boolean night = sp.getBoolean("night", false);
            r.addView(cbtn(night ? "NIGHT ON" : "NIGHT", night, act(new Runnable() {
                @Override public void run() { sp.edit().putBoolean("night", !night).commit(); applyDisplayPrefs(); }
            })));
            final boolean h24 = sp.getBoolean("h24", true);
            r.addView(cbtn(h24 ? "24H" : "12H", false, act(new Runnable() {
                @Override public void run() { sp.edit().putBoolean("h24", !h24).commit(); applyDisplayPrefs(); }
            })));
            r.addView(cbtn("STATS", false, new View.OnClickListener() { @Override public void onClick(View v) { showStats(); } }));
            actions.addView(r);
        } else if (mode == StandbyView.STOPWATCH) {
            LinearLayout r = hrow();
            r.addView(cbtn("RESET", false, act(new Runnable() { @Override public void run() { chrono.swReset(); } })));
            r.addView(cbtn(chrono.swRunning ? "PAUSE" : (chrono.swElapsed() > 0 ? "RESUME" : "START"), true, 1.4f,
                act(new Runnable() { @Override public void run() { chrono.swToggle(); } })));
            r.addView(cbtn("LAP", false, act(new Runnable() { @Override public void run() { chrono.swLap(); } })));
            r.addView(cbtn("STATS", false, new View.OnClickListener() { @Override public void onClick(View v) { showStats(); } }));
            actions.addView(r);
        } else if (mode == StandbyView.TIMER) {
            LinearLayout r = hrow();
            if (!chrono.pomoOn) r.addView(cbtn("−5", false, 0.8f, act(new Runnable() { @Override public void run() { chrono.tmAdd(-300000L); } })));
            r.addView(cbtn("−1", false, 0.8f, act(new Runnable() { @Override public void run() { chrono.tmAdd(-60000L); } })));
            String main = chrono.tmDone ? "DISMISS" : (chrono.tmRunning ? "PAUSE" : (chrono.tmLeft() < chrono.tmTotal ? "RESUME" : "START"));
            r.addView(cbtn(main, true, 1.6f, act(new Runnable() { @Override public void run() { chrono.tmToggle(); } })));
            r.addView(cbtn("+1", false, 0.8f, act(new Runnable() { @Override public void run() { chrono.tmAdd(60000L); } })));
            if (chrono.pomoOn) r.addView(cbtn("SKIP", false, 0.9f, act(new Runnable() { @Override public void run() { chrono.pomoSkip(); } })));
            else r.addView(cbtn("+5", false, 0.8f, act(new Runnable() { @Override public void run() { chrono.tmAdd(300000L); } })));
            actions.addView(r);
            LinearLayout r2 = hrow();
            for (final int m : new int[]{25, 5, 15, 50}) {
                r2.addView(cbtn(m + "M", !chrono.pomoOn && chrono.tmTotal == m * 60000L, 0.9f,
                    act(new Runnable() { @Override public void run() { chrono.tmSetTotal(m * 60000L); } })));
            }
            r2.addView(cbtn("POMO", chrono.pomoOn, 1.1f, act(new Runnable() { @Override public void run() { chrono.pomoToggle(); } })));
            actions.addView(r2);
        } else {
            LinearLayout r = hrow();
            r.addView(cbtn("EDIT", deckState == DeckClient.ONLINE, 1.3f, new View.OnClickListener() {
                @Override public void onClick(View v) { startEdit(); }
            }));
            r.addView(cbtn("RELOAD", false, new View.OnClickListener() {
                @Override public void onClick(View v) { deckClient.refreshNow(); deck.enter(); scheduleHide(); }
            }));
            final int ci = sp.getInt("deckCols", 0) % DECK_COLS.length;
            r.addView(cbtn("COLS " + DECK_COL_NAMES[ci], false, act(new Runnable() {
                @Override public void run() { sp.edit().putInt("deckCols", (ci + 1) % DECK_COLS.length).commit(); applyDisplayPrefs(); deck.enter(); }
            })));
            r.addView(cbtn("SETUP", deckState != DeckClient.ONLINE, new View.OnClickListener() {
                @Override public void onClick(View v) { showDeckHelp(); }
            }));
            actions.addView(r);
        }
        updateTabs(true);
        syncInset();
    }

    private void startBrowse() {
        if (browsing) return;
        if (deckShown) { hideDeck(); view.setMode(StandbyView.CLOCK); modeChanged(StandbyView.CLOCK); }
        browsing = true;
        handler.removeCallbacks(hideControlsR);
        if (!controlsShown) {
            controlsShown = true;
            rebuildControls();
            controls.setVisibility(View.VISIBLE);
            controls.setTranslationY(dp(44));
            controls.animate().alpha(1f).translationY(0f).setDuration(420).setInterpolator(EMPHASIZED).start();
        }
        view.setBrowsing(true);
        rebuildControls();
    }

    private void lockFace() {
        if (!browsing) return;
        lockedFace = view.lockCurrent();
        browsing = false;
        sp.edit().putInt("face", lockedFace).apply();
        rebuildControls();
        scheduleHide();
    }

    private void cancelBrowse() {
        browsing = false;
        view.cancelBrowse(lockedFace);
        rebuildControls();
        scheduleHide();
    }

    // ---------------------------------------------------------------- overlays

    private void showOverlay(ScrollView sv, LinearLayout card, FrameLayout frame, boolean settings) {
        if (panel != null) root.removeView(panel);
        handler.removeCallbacks(hideControlsR);
        controlsShown = false;
        view.setBottomInset(0f);
        controls.animate().cancel();
        controls.setVisibility(View.GONE);
        controls.setAlpha(0f);
        panel = sv;
        panelCard = card;
        panelFrame = frame;
        panelIsSettings = settings;
        sv.setAlpha(0f);
        root.addView(sv, new FrameLayout.LayoutParams(-1, -1));
        sv.animate().alpha(1f).setDuration(220).setInterpolator(STANDARD).start();
        card.setTranslationY(dp(56));
        card.setScaleX(0.96f);
        card.setScaleY(0.96f);
        card.animate().translationY(0f).scaleX(1f).scaleY(1f).setDuration(460).setInterpolator(EMPHASIZED).start();
        bumpPanel();
    }

    private void hidePanel() {
        handler.removeCallbacks(hidePanelR);
        final ScrollView sv = panel;
        if (sv == null) return;
        panel = null;
        InputMethodManager im = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (im != null) im.hideSoftInputFromWindow(sv.getWindowToken(), 0);
        if (panelCard != null) panelCard.animate().translationY(dp(32)).alpha(0f).setDuration(180).setInterpolator(ACCEL).start();
        sv.animate().alpha(0f).setDuration(200).setInterpolator(ACCEL).withEndAction(new Runnable() {
            @Override public void run() { root.removeView(sv); }
        }).start();
        hideSystemBars();
    }

    private void bumpPanel() {
        handler.removeCallbacks(hidePanelR);
        handler.postDelayed(hidePanelR, 45000L);
    }

    private LinearLayout newCard(String title) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(22), dp(22), dp(22), dp(20));
        card.setClickable(true);
        GradientDrawable g = new GradientDrawable();
        g.setColor(0xFF0C0C0C);
        g.setCornerRadius(dp(30));
        g.setStroke(dp(1), 0xFF1F1F1F);
        card.setBackground(g);
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(label("● ", 15f, accent()));
        head.addView(label(title, 15f, 0xFFFFFFFF));
        card.addView(head);
        return card;
    }

    private ScrollView wrapCard(LinearLayout card, boolean settings) {
        int w = Math.min(Math.round(getResources().getDisplayMetrics().widthPixels * 0.92f), dp(400));
        FrameLayout frame = new FrameLayout(this);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(w, -2, Gravity.CENTER);
        lp.topMargin = dp(20);
        lp.bottomMargin = dp(20);
        frame.addView(card, lp);
        frame.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { hidePanel(); } });
        ScrollView sv = new ScrollView(this);
        sv.setFillViewport(true);
        sv.setVerticalScrollBarEnabled(false);
        sv.setBackgroundColor(0xEB000000);
        if (Build.VERSION.SDK_INT >= 26) sv.setDefaultFocusHighlightEnabled(false);
        sv.addView(frame, new FrameLayout.LayoutParams(-1, -2));
        showOverlay(sv, card, frame, settings);
        return sv;
    }

    private TextView pbutton(String s, boolean on, View.OnClickListener l) {
        TextView t = label(s, 12f, on ? 0xFFFFFFFF : GREY);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(14), dp(13), dp(14), dp(13));
        t.setBackground(pill(on, 0xFF2E2E2E, 24));
        if (l != null) t.setOnClickListener(l);
        pressable(t);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(8);
        t.setLayoutParams(lp);
        return t;
    }

    private void section(LinearLayout card, String s) {
        View div = new View(this);
        div.setBackgroundColor(0xFF1C1C1C);
        LinearLayout.LayoutParams dl = new LinearLayout.LayoutParams(-1, dp(1));
        dl.topMargin = dp(18);
        card.addView(div, dl);
        TextView t = label(s, 11f, accent());
        t.setPadding(0, dp(14), 0, dp(4));
        card.addView(t);
    }

    private Switch toggle(String s, final String key, boolean def, final boolean dnd) {
        Switch sw = new Switch(this);
        sw.setText(s);
        sw.setTextColor(0xFFFFFFFF);
        sw.setTypeface(mono);
        sw.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        sw.setLetterSpacing(0.04f);
        sw.setChecked(sp.getBoolean(key, def));
        sw.setPadding(0, dp(10), 0, dp(10));
        int[][] states = {{android.R.attr.state_checked}, {}};
        sw.setThumbTintList(new ColorStateList(states, new int[]{accent(), 0xFFBDBDBD}));
        sw.setTrackTintList(new ColorStateList(states, new int[]{(accent() & 0x00FFFFFF) | 0x77000000, 0xFF3A3A3A}));
        sw.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(CompoundButton b, boolean on) {
                b.performHapticFeedback(4);
                sp.edit().putBoolean(key, on).commit();
                if (dnd) { if (on) enterDnd(); else restoreDnd(); }
                applyDisplayPrefs();
            }
        });
        return sw;
    }

    /** Title plus a scrollable row of chips; the selected chip is filled with the accent. */
    private View choice(String title, final String key, final String[] names, final int def) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(0, dp(10), 0, dp(2));
        box.addView(label(title, 10.5f, GREY));
        HorizontalScrollView hs = new HorizontalScrollView(this);
        hs.setHorizontalScrollBarEnabled(false);
        hs.setOverScrollMode(View.OVER_SCROLL_NEVER);
        final LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, dp(6), 0, 0);
        final int sel = sp.getInt(key, def) % names.length;
        for (int i = 0; i < names.length; i++) {
            final int idx = i;
            final TextView c = label(names[i], 11f, i == sel ? 0xFFFFFFFF : GREY);
            c.setPadding(dp(14), dp(9), dp(14), dp(9));
            c.setSingleLine(true);
            c.setBackground(pill(i == sel, 0xFF2E2E2E, 18));
            c.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    sp.edit().putInt(key, idx).commit();
                    for (int k = 0; k < row.getChildCount(); k++) {
                        TextView o = (TextView) row.getChildAt(k);
                        o.setBackground(pill(k == idx, 0xFF2E2E2E, 18));
                        o.setTextColor(k == idx ? 0xFFFFFFFF : GREY);
                    }
                    applyDisplayPrefs();
                }
            });
            pressable(c);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
            lp.rightMargin = dp(6);
            row.addView(c, lp);
        }
        hs.addView(row);
        box.addView(hs);
        return box;
    }

    private View accentChoice() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(0, dp(12), 0, dp(2));
        box.addView(label("ACCENT  ·  " + ACCENT_NAMES[sp.getInt("accent", 0) % ACCENTS.length], 10.5f, GREY));
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, dp(8), 0, 0);
        int sel = sp.getInt("accent", 0) % ACCENTS.length;
        for (int i = 0; i < ACCENTS.length; i++) {
            final int idx = i;
            View sw = new View(this);
            GradientDrawable g = new GradientDrawable();
            g.setShape(GradientDrawable.OVAL);
            g.setColor(ACCENTS[i]);
            if (i == sel) g.setStroke(dp(3), 0xFFFFFFFF);
            sw.setBackground(g);
            sw.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    sp.edit().putInt("accent", idx).commit();
                    applyDisplayPrefs();
                    refreshPanel();
                }
            });
            pressable(sw);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(32), dp(32));
            lp.rightMargin = dp(12);
            row.addView(sw, lp);
        }
        box.addView(row);
        return box;
    }

    /** Rebuilds the settings card in place (keeps scroll position, no entrance animation). */
    private void refreshPanel() {
        if (panel == null || !panelIsSettings) return;
        final int y = panel.getScrollY();
        LinearLayout fresh = buildSettingsCard();
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) panelCard.getLayoutParams();
        panelFrame.removeView(panelCard);
        panelFrame.addView(fresh, lp);
        panelCard = fresh;
        panel.post(new Runnable() { @Override public void run() { if (panel != null) panel.scrollTo(0, y); } });
    }

    private void showPanel() {
        wrapCard(buildSettingsCard(), true);
    }

    private LinearLayout buildSettingsCard() {
        LinearLayout c = newCard("DOT STANDBY");
        boolean access = hasDndAccess();
        TextView st = label((access ? "DND ACCESS: GRANTED" : "DND ACCESS: NOT GRANTED") + "   ·   V4.1", 10.5f, access ? DIM_TEXT : accent());
        st.setPadding(0, dp(6), 0, 0);
        c.addView(st);

        section(c, "DISPLAY");
        c.addView(toggle("24-HOUR CLOCK", "h24", true, false));
        c.addView(toggle("SHOW SECONDS", "seconds", true, false));
        c.addView(toggle("NIGHT MODE (DIM + RED)", "night", false, false));
        float b = sp.getFloat("bright", -1f);
        final TextView bl = label(b > 0f ? "BRIGHTNESS  ·  " + Math.round(b * 100f) + "%" : "BRIGHTNESS  ·  SYSTEM", 10.5f, GREY);
        bl.setPadding(0, dp(12), 0, dp(2));
        c.addView(bl);
        SeekBar sb = new SeekBar(this);
        sb.setMax(100);
        sb.setProgress(b > 0f ? Math.round(b * 100f) : 0);
        sb.getProgressDrawable().setColorFilter(accent(), PorterDuff.Mode.SRC_IN);
        sb.getThumb().setColorFilter(accent(), PorterDuff.Mode.SRC_IN);
        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean user) {
                if (!user) return;
                sp.edit().putFloat("bright", p == 0 ? -1f : Math.max(0.02f, p / 100f)).apply();
                bl.setText(p == 0 ? "BRIGHTNESS  ·  SYSTEM" : "BRIGHTNESS  ·  " + p + "%");
                applyDisplayPrefs();
            }
            @Override public void onStartTrackingTouch(SeekBar s) { }
            @Override public void onStopTrackingTouch(SeekBar s) { }
        });
        c.addView(sb);
        c.addView(choice("AUTO NIGHT", "autoNight", NIGHT_NAMES, 0));
        c.addView(accentChoice());
        c.addView(choice("WORLD CLOCK", "tz", TZ_CODES, 0));

        section(c, "STREAM DECK");
        String ds = deckState == DeckClient.ONLINE ? "CONNECTED TO " + (deckPc.isEmpty() ? "PC" : deckPc.toUpperCase())
            : (deckState == DeckClient.UNPAIRED ? "PAIRING…" : "PC NOT CONNECTED (OPEN DECK TO CHECK)");
        c.addView(label(ds, 10.5f, deckState == DeckClient.ONLINE ? accent() : DIM_TEXT));
        c.addView(choice("COLUMNS", "deckCols", DECK_COL_NAMES, 0));
        c.addView(choice("BACK TO CLOCK WHEN IDLE", "deckIdle", DECK_IDLE_NAMES, 3));
        c.addView(pbutton("OPEN DECK", true, new View.OnClickListener() {
            @Override public void onClick(View v) { hidePanel(); view.requestMode(StandbyView.DECK); }
        }));
        c.addView(pbutton("DECK SETUP GUIDE", false, new View.OnClickListener() {
            @Override public void onClick(View v) { showDeckHelp(); }
        }));

        section(c, "STUDY");
        c.addView(toggle("TIMER ALARM SOUND", "sound", true, false));
        c.addView(toggle("POMODORO AUTO-START", "pomoAuto", true, false));
        c.addView(choice("POMODORO  (FOCUS / BREAK)", "pomoProf", POMO_NAMES, 0));
        c.addView(choice("DAILY GOAL", "goal", GOAL_NAMES, 2));
        c.addView(pbutton("STUDY STATS", false, new View.OnClickListener() { @Override public void onClick(View v) { showStats(); } }));

        section(c, "OLED SHIELD");
        c.addView(toggle("PIXEL SHIFT", "shield", true, false));
        c.addView(toggle("DIM WHEN IDLE (2 MIN)", "idleDim", true, false));
        c.addView(choice("SHIFT EVERY", "shiftInt", SHIFT_NAMES, 1));
        c.addView(choice("SHIFT RANGE", "shiftRange", RANGE_NAMES, 1));

        section(c, "DO NOT DISTURB");
        c.addView(toggle("AUTO DO NOT DISTURB", "dnd", true, true));
        if (!access) {
            c.addView(pbutton("GRANT DND ACCESS", true, new View.OnClickListener() {
                @Override public void onClick(View v) { launch("android.settings.NOTIFICATION_POLICY_ACCESS_SETTINGS"); }
            }));
        }
        c.addView(pbutton("CHOOSE ALLOWED APPS", false, new View.OnClickListener() {
            @Override public void onClick(View v) {
                launch("android.settings.ZEN_MODE_PRIORITY_SETTINGS", "android.settings.ZEN_MODE_SETTINGS", "android.settings.SOUND_SETTINGS");
            }
        }));
        c.addView(pbutton("STAR ALLOWED CONTACTS", false, new View.OnClickListener() {
            @Override public void onClick(View v) {
                try { startActivity(new Intent(Intent.ACTION_VIEW, ContactsContract.Contacts.CONTENT_URI).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); }
                catch (Exception ignored) { }
            }
        }));
        View sp1 = new View(this);
        c.addView(sp1, new LinearLayout.LayoutParams(-1, dp(10)));
        c.addView(pbutton("HOW TO USE", false, new View.OnClickListener() {
            @Override public void onClick(View v) { hidePanel(); showCoach(); }
        }));
        c.addView(pbutton("CLOSE", false, new View.OnClickListener() { @Override public void onClick(View v) { hidePanel(); } }));
        TextView note = label("Calls and messages from starred contacts, plus alarms, ring through. Apps you allow in system DND settings can notify you too. The timer alarm only sounds while this app is open.", 10f, DIM_TEXT);
        note.setPadding(0, dp(14), 0, 0);
        c.addView(note);
        return c;
    }

    private void showDeckHelp() {
        LinearLayout c = newCard("STREAM DECK");
        String st = deckState == DeckClient.ONLINE ? "STATUS  ·  CONNECTED TO " + (deckPc.isEmpty() ? "PC" : deckPc.toUpperCase())
            : (deckState == DeckClient.UNPAIRED ? "STATUS  ·  WAITING FOR PAIRING" : "STATUS  ·  PC NOT CONNECTED");
        TextView s = label(st, 10.5f, deckState == DeckClient.ONLINE ? accent() : GREY);
        s.setPadding(0, dp(8), 0, dp(4));
        c.addView(s);
        String[][] steps = {
            {"1", "Plug the phone into your PC with USB debugging on."},
            {"2", "On the PC, double-click deck.bat in the DotStandby\\pc-companion folder. It runs in the system tray; right-click its icon and tick Start with Windows to skip this step next time."},
            {"3", "Tap empty space on the deck, then EDIT. Tap + to add an app, website, media key or routine. Hold and drag to reorder. Anything else, such as key combos, is added on the PC:"},
        };
        for (String[] r : steps) c.addView(stepRow(r[0], r[1]));
        String[] code = {"python deck.py add \"Task Manager\" ctrl+shift+esc", "python deck.py routine Study notion.so wait:2 media_play_pause phone:timer=25"};
        for (String k : code) {
            TextView t = label(k, 10.5f, 0xFFE0E0E0);
            t.setLetterSpacing(0f);
            t.setPadding(dp(12), dp(7), dp(12), dp(7));
            GradientDrawable g = new GradientDrawable();
            g.setColor(0xFF161616);
            g.setCornerRadius(dp(10));
            t.setBackground(g);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
            lp.topMargin = dp(6);
            c.addView(t, lp);
        }
        c.addView(stepRow("4", "Or let Claude do it: deck.py has an MCP server, so an AI assistant can add tiles and open apps/sites for you (python deck.py mcp)."));
        c.addView(stepRow("•", "Tap a tile to launch it on the PC. Hold a tile to see what it is. Swipe to change pages; swipe right on the first page to go back."));
        c.addView(pbutton("RELOAD NOW", true, new View.OnClickListener() {
            @Override public void onClick(View v) { deckClient.refreshNow(); hidePanel(); }
        }));
        c.addView(pbutton("CLOSE", false, new View.OnClickListener() { @Override public void onClick(View v) { hidePanel(); } }));
        wrapCard(c, false);
    }

    private View stepRow(String n, String body) {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setPadding(0, dp(12), 0, 0);
        r.addView(label(n, 12f, accent()), new LinearLayout.LayoutParams(dp(24), -2));
        TextView t = label(body, 11.5f, 0xFFC8C8C8);
        t.setLetterSpacing(0.02f);
        t.setLineSpacing(0, 1.15f);
        r.addView(t, new LinearLayout.LayoutParams(0, -2, 1f));
        return r;
    }

    private View barView(float h, int color) {
        View v = new View(this);
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(4));
        v.setBackground(g);
        v.setLayoutParams(new LinearLayout.LayoutParams(-1, Math.max(dp(3), dp(h))));
        return v;
    }

    private void showStats() {
        drainStats();
        LinearLayout c = newCard("STUDY STATS");
        final long today = focusMs(0);
        int sessions = sp.getInt("ss_" + dayKey(0), 0);
        int goalH = GOALS[sp.getInt("goal", 2) % GOALS.length];
        long goalMs = goalH * 3600000L;
        TextView tl = label("TODAY", 11f, GREY);
        tl.setPadding(0, dp(14), 0, 0);
        c.addView(tl);
        final TextView big = label(fmtHM(0), 34f, 0xFFFFFFFF);
        c.addView(big);
        ValueAnimator va = ValueAnimator.ofFloat(0f, 1f);
        va.setDuration(900);
        va.setStartDelay(200);
        va.setInterpolator(EMPHASIZED);
        va.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override public void onAnimationUpdate(ValueAnimator a) { big.setText(fmtHM((long) (today * (float) a.getAnimatedValue()))); }
        });
        va.start();
        c.addView(label(sessions + (sessions == 1 ? " SESSION" : " SESSIONS") + " COMPLETED", 11f, GREY));
        int pct = (int) Math.min(100L, (today * 100) / goalMs);
        TextView gl = label("GOAL " + goalH + "H  ·  " + pct + "%", 11f, GREY);
        gl.setPadding(0, dp(16), 0, dp(6));
        c.addView(gl);
        FrameLayout track = new FrameLayout(this);
        GradientDrawable tg = new GradientDrawable();
        tg.setColor(0xFF1B1B1B);
        tg.setCornerRadius(dp(5));
        track.setBackground(tg);
        LinearLayout fillRow = new LinearLayout(this);
        View fill = new View(this);
        GradientDrawable fg = new GradientDrawable();
        fg.setColor(accent());
        fg.setCornerRadius(dp(5));
        fill.setBackground(fg);
        fillRow.addView(fill, new LinearLayout.LayoutParams(0, dp(10), Math.max(1, pct)));
        fillRow.addView(new View(this), new LinearLayout.LayoutParams(0, dp(10), Math.max(1, 100 - pct)));
        track.addView(fillRow, new FrameLayout.LayoutParams(-1, -2));
        c.addView(track, new LinearLayout.LayoutParams(-1, -2));
        fill.setPivotX(0f);
        fill.setScaleX(0f);
        fill.animate().scaleX(1f).setStartDelay(260).setDuration(900).setInterpolator(EMPHASIZED).start();

        TextView l7 = label("LAST 7 DAYS", 11f, GREY);
        l7.setPadding(0, dp(20), 0, dp(8));
        c.addView(l7);
        long[] days = new long[7];
        long max = goalMs;
        for (int i = 0; i < 7; i++) { days[i] = focusMs(6 - i); max = Math.max(max, days[i]); }
        LinearLayout bars = new LinearLayout(this);
        bars.setOrientation(LinearLayout.HORIZONTAL);
        bars.setGravity(Gravity.BOTTOM);
        for (int i = 0; i < 7; i++) {
            Calendar cal = Calendar.getInstance();
            cal.add(Calendar.DAY_OF_YEAR, -(6 - i));
            int dow = (cal.get(Calendar.DAY_OF_WEEK) + 5) % 7;
            LinearLayout col = new LinearLayout(this);
            col.setOrientation(LinearLayout.VERTICAL);
            col.setGravity(Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
            TextView v = label(days[i] >= 60000 ? "" + (days[i] / 60000) : "-", 9f, i == 6 ? 0xFFFFFFFF : GREY);
            v.setGravity(Gravity.CENTER);
            col.addView(v, new LinearLayout.LayoutParams(-1, -2));
            View bar = barView(86f * days[i] / max, i == 6 ? accent() : 0xFF4A4A4A);
            LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) bar.getLayoutParams();
            lp.topMargin = dp(3);
            lp.bottomMargin = dp(3);
            lp.leftMargin = dp(5);
            lp.rightMargin = dp(5);
            col.addView(bar, lp);
            bar.setPivotY(Math.max(dp(3), dp(86f * days[i] / max)));
            bar.setScaleY(0f);
            bar.animate().scaleY(1f).setStartDelay(220 + i * 55L).setDuration(560).setInterpolator(new OvershootInterpolator(1.3f)).start();
            v.setAlpha(0f);
            v.animate().alpha(1f).setStartDelay(420 + i * 55L).setDuration(300).start();
            TextView d = label("" + "MTWTFSS".charAt(dow), 10f, i == 6 ? 0xFFFFFFFF : GREY);
            d.setGravity(Gravity.CENTER);
            col.addView(d, new LinearLayout.LayoutParams(-1, -2));
            bars.addView(col, new LinearLayout.LayoutParams(0, -2, 1f));
        }
        c.addView(bars, new LinearLayout.LayoutParams(-1, -2));
        TextView note = label("Counts stopwatch time, finished timers and Pomodoro focus sessions (breaks excluded). Minutes shown above each bar.", 10f, DIM_TEXT);
        note.setPadding(0, dp(16), 0, 0);
        c.addView(note);
        c.addView(pbutton("CLOSE", false, new View.OnClickListener() { @Override public void onClick(View v) { hidePanel(); } }));
        wrapCard(c, false);
    }

    private void showCoach() {
        if (coach != null) return;
        coach = new FrameLayout(this);
        coach.setBackgroundColor(0xF2000000);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(26), dp(20), dp(26), dp(20));
        box.addView(label("● HOW TO USE", 15f, 0xFFFFFFFF));
        String[][] rows = {
            {"TAP", "show controls"},
            {"HOLD", "pick a clock face"},
            {"SWIPE ◄ ►", "clock / stopwatch / timer / deck"},
            {"SWIPE ▲ ▼", "brightness"},
            {"DECK", "tap PC shortcuts over USB"},
            {"MENU", "settings, goal, shield"}};
        for (String[] r : rows) {
            LinearLayout l = new LinearLayout(this);
            l.setOrientation(LinearLayout.HORIZONTAL);
            l.setPadding(0, dp(14), 0, 0);
            l.addView(label(r[0], 13f, accent()), new LinearLayout.LayoutParams(dp(112), -2));
            l.addView(label(r[1], 13f, 0xFFCCCCCC));
            box.addView(l);
        }
        TextView go = label("TAP ANYWHERE TO START", 11f, GREY);
        go.setPadding(0, dp(28), 0, 0);
        box.addView(go);
        coach.addView(box, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));
        coach.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { dismissCoach(); } });
        coach.setAlpha(0f);
        root.addView(coach, new FrameLayout.LayoutParams(-1, -1));
        coach.animate().alpha(1f).setDuration(260).setInterpolator(STANDARD).start();
        stagger(box, 80, 70);
    }

    private void dismissCoach() {
        final FrameLayout f = coach;
        if (f == null) return;
        coach = null;
        sp.edit().putBoolean("coach_done", true).apply();
        f.animate().alpha(0f).setDuration(200).setInterpolator(ACCEL).withEndAction(new Runnable() {
            @Override public void run() { root.removeView(f); }
        }).start();
        if (sp.getBoolean("dnd", true) && !hasDndAccess() && !askedForAccess) {
            askedForAccess = true;
            handler.postDelayed(new Runnable() { @Override public void run() { showPanel(); } }, 260L);
        }
    }
}
