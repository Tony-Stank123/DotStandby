package com.dotstandby.app;

import android.content.SharedPreferences;

/* JADX INFO: loaded from: classes.dex */
public class Chrono {
    public static final int[][] PROFILES = {new int[]{25, 5, 15}, new int[]{50, 10, 20}, new int[]{45, 15, 30}, new int[]{90, 20, 30}};
    public int lapCount;
    public long lastLapAt;
    public long lastLapLen;
    public long pendingFocusMs;
    public int pendingSessions;
    public int pomoCount;
    public boolean pomoOn;
    public int pomoPhase;
    public long swAccum;
    public boolean swRunning;
    public long swStart;
    public boolean tmDone;
    public long tmEnd;
    public long tmRunStart;
    public boolean tmRunning;
    public long tmTotal = 1500000;
    public long tmLeftPaused = 1500000;
    public boolean pomoAuto = true;
    public int pomoFocus = 25;
    public int pomoShort = 5;
    public int pomoLong = 15;

    private static long now() {
        return System.currentTimeMillis();
    }

    public long swElapsed() {
        return (this.swRunning ? now() - this.swStart : 0L) + this.swAccum;
    }

    public void swToggle() {
        if (this.swRunning) {
            long jNow = now() - this.swStart;
            this.swAccum += jNow;
            this.pendingFocusMs = jNow + this.pendingFocusMs;
            this.swRunning = false;
            return;
        }
        this.swStart = now();
        this.swRunning = true;
    }

    public void swReset() {
        if (this.swRunning) {
            this.pendingFocusMs += now() - this.swStart;
        }
        this.swRunning = false;
        this.swAccum = 0L;
        this.lapCount = 0;
        this.lastLapAt = 0L;
        this.lastLapLen = 0L;
    }

    public void swLap() {
        long jSwElapsed = swElapsed();
        if (jSwElapsed > 0) {
            this.lapCount++;
            this.lastLapLen = jSwElapsed - this.lastLapAt;
            this.lastLapAt = jSwElapsed;
        }
    }

    public boolean countsAsFocus() {
        return !this.pomoOn || this.pomoPhase == 0;
    }

    private long phaseMs() {
        int i;
        if (this.pomoPhase == 0) {
            i = this.pomoFocus;
        } else {
            i = this.pomoPhase == 1 ? this.pomoShort : this.pomoLong;
        }
        return ((long) i) * 60000;
    }

    public long tmLeft() {
        return this.tmRunning ? Math.max(0L, this.tmEnd - now()) : this.tmLeftPaused;
    }

    private void flushTm() {
        if (!this.tmRunning || !countsAsFocus()) {
            return;
        }
        this.pendingFocusMs += Math.max(0L, now() - this.tmRunStart);
    }

    public void tmToggle() {
        if (!this.tmDone) {
            if (this.tmRunning) {
                flushTm();
                this.tmLeftPaused = tmLeft();
                this.tmRunning = false;
                return;
            } else {
                if (this.tmLeftPaused <= 0) {
                    this.tmLeftPaused = this.tmTotal;
                }
                this.tmRunStart = now();
                this.tmEnd = now() + this.tmLeftPaused;
                this.tmRunning = true;
                return;
            }
        }
        tmReset();
    }

    public void tmReset() {
        flushTm();
        this.tmRunning = false;
        this.tmDone = false;
        this.tmLeftPaused = this.tmTotal;
    }

    public void tmSetTotal(long j) {
        this.pomoOn = false;
        flushTm();
        this.tmTotal = Math.max(60000L, Math.min(j, 356400000L));
        this.tmRunning = false;
        this.tmDone = false;
        this.tmLeftPaused = this.tmTotal;
    }

    public void tmAdd(long j) {
        if (this.tmDone) {
            tmReset();
        }
        long jMax = Math.max(60000L, Math.min(this.tmTotal + j, 356400000L));
        long j2 = jMax - this.tmTotal;
        this.tmTotal = jMax;
        if (!this.tmRunning) {
            this.tmLeftPaused = Math.max(1000L, this.tmLeftPaused + j2);
        } else {
            this.tmEnd = now() + Math.max(1000L, j2 + tmLeft());
        }
    }

    public boolean pollTimerDone() {
        if (!this.tmRunning || now() < this.tmEnd) {
            return false;
        }
        if (countsAsFocus()) {
            this.pendingFocusMs += Math.max(0L, this.tmEnd - this.tmRunStart);
            this.pendingSessions++;
        }
        this.tmRunning = false;
        if (this.pomoOn) {
            advancePhase(this.pomoPhase == 0);
            this.tmTotal = phaseMs();
            this.tmLeftPaused = this.tmTotal;
            if (this.pomoAuto) {
                this.tmDone = false;
                this.tmRunStart = now();
                this.tmEnd = now() + this.tmTotal;
                this.tmRunning = true;
                return true;
            }
            this.tmDone = true;
            this.tmLeftPaused = 0L;
            return true;
        }
        this.tmDone = true;
        this.tmLeftPaused = 0L;
        return true;
    }

    private void advancePhase(boolean z) {
        if (this.pomoPhase == 0) {
            if (z) {
                this.pomoCount++;
            }
            this.pomoPhase = (z && this.pomoCount % 4 == 0) ? 2 : 1;
            return;
        }
        this.pomoPhase = 0;
    }

    public void setProfile(int i) {
        int[] iArr = PROFILES[Math.max(0, Math.min(i, PROFILES.length - 1))];
        boolean z = (this.pomoFocus == iArr[0] && this.pomoShort == iArr[1] && this.pomoLong == iArr[2]) ? false : true;
        this.pomoFocus = iArr[0];
        this.pomoShort = iArr[1];
        this.pomoLong = iArr[2];
        if (!z || !this.pomoOn || this.tmRunning || this.tmDone) {
            return;
        }
        this.tmTotal = phaseMs();
        this.tmLeftPaused = this.tmTotal;
    }

    public void pomoToggle() {
        flushTm();
        if (!this.pomoOn) {
            this.pomoOn = true;
            this.pomoPhase = 0;
            this.pomoCount = 0;
            this.tmRunning = false;
            this.tmDone = false;
            this.tmTotal = phaseMs();
            this.tmLeftPaused = this.tmTotal;
            return;
        }
        this.pomoOn = false;
    }

    public void pomoSkip() {
        if (this.pomoOn) {
            flushTm();
            this.tmRunning = false;
            this.tmDone = false;
            advancePhase(false);
            this.tmTotal = phaseMs();
            this.tmLeftPaused = this.tmTotal;
        }
    }

    public void save(SharedPreferences sharedPreferences) {
        sharedPreferences.edit().putBoolean("c_swRunning", this.swRunning).putLong("c_swStart", this.swStart).putLong("c_swAccum", this.swAccum).putInt("c_lapCount", this.lapCount).putLong("c_lastLapAt", this.lastLapAt).putLong("c_lastLapLen", this.lastLapLen).putLong("c_tmTotal", this.tmTotal).putBoolean("c_tmRunning", this.tmRunning).putLong("c_tmEnd", this.tmEnd).putLong("c_tmRunStart", this.tmRunStart).putLong("c_tmLeftPaused", this.tmLeftPaused).putBoolean("c_tmDone", this.tmDone).putBoolean("c_pomoOn", this.pomoOn).putInt("c_pomoPhase", this.pomoPhase).putInt("c_pomoCount", this.pomoCount).putLong("c_pendMs", this.pendingFocusMs).putInt("c_pendSess", this.pendingSessions).apply();
    }

    public void load(SharedPreferences sharedPreferences) {
        this.swRunning = sharedPreferences.getBoolean("c_swRunning", false);
        this.swStart = sharedPreferences.getLong("c_swStart", 0L);
        this.swAccum = sharedPreferences.getLong("c_swAccum", 0L);
        this.lapCount = sharedPreferences.getInt("c_lapCount", 0);
        this.lastLapAt = sharedPreferences.getLong("c_lastLapAt", 0L);
        this.lastLapLen = sharedPreferences.getLong("c_lastLapLen", 0L);
        this.tmTotal = sharedPreferences.getLong("c_tmTotal", 1500000L);
        this.tmRunning = sharedPreferences.getBoolean("c_tmRunning", false);
        this.tmEnd = sharedPreferences.getLong("c_tmEnd", 0L);
        this.tmRunStart = sharedPreferences.getLong("c_tmRunStart", 0L);
        this.tmLeftPaused = sharedPreferences.getLong("c_tmLeftPaused", this.tmTotal);
        this.tmDone = sharedPreferences.getBoolean("c_tmDone", false);
        this.pomoOn = sharedPreferences.getBoolean("c_pomoOn", false);
        this.pomoPhase = sharedPreferences.getInt("c_pomoPhase", 0);
        this.pomoCount = sharedPreferences.getInt("c_pomoCount", 0);
        this.pendingFocusMs = sharedPreferences.getLong("c_pendMs", 0L);
        this.pendingSessions = sharedPreferences.getInt("c_pendSess", 0);
    }
}
