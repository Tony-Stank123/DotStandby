package com.dotstandby.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

/**
 * Receives the pairing token from the PC companion. The manifest guards it with
 * android.permission.DUMP, which only the adb shell (and system) holds, so other apps on the
 * phone cannot pair themselves or swap the token.
 */
public class PairReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context ctx, Intent intent) {
        String token = intent.getStringExtra("token");
        String host = intent.getStringExtra("host");
        if (token == null || token.length() < 16) return;
        SharedPreferences.Editor e = ctx.getSharedPreferences("standby", 0).edit().putString("deckToken", token);
        if (host != null && host.matches("[A-Za-z0-9.\\-]+:\\d{2,5}")) e.putString("deckHost", host);
        e.apply();
        setResultData("paired");
    }
}
