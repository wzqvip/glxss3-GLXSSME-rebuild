package com.wzqvip.voltagebar;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent i) {
        if (VoltageService.isEnabled(c)) VoltageService.start(c);
    }
}
