package com.wzqvip.voltagebar;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.view.View;
import android.widget.TextView;

import java.util.Collections;
import java.util.Locale;
import java.util.Set;
import java.util.WeakHashMap;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 状态栏的「74%」改成「74% 3.96V」。
 *
 * 只在系统自己写完百分比之后补上电压；任何一步出错都只记日志，状态栏保持原样。
 * 全部在 SystemUI 主线程上执行。
 */
public class Hook implements IXposedHookLoadPackage {
    private static final String METER = "com.android.systemui.battery.BatteryMeterView";

    private final Set<View> meters = Collections.newSetFromMap(new WeakHashMap<>());
    private boolean listening;
    private int milliVolt;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam p) {
        if (!"com.android.systemui".equals(p.packageName)) return;
        try {
            XposedHelpers.findAndHookMethod(METER, p.classLoader, "setPercentTextAtCurrentLevel", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        View meter = (View) param.thisObject;
                        meters.add(meter);
                        listen(meter.getContext());
                        apply(meter);
                    } catch (Throwable t) {
                        XposedBridge.log(t);
                    }
                }
            });
            XposedBridge.log("voltagebar: hooked");
        } catch (Throwable t) {
            XposedBridge.log(t);
        }
    }

    private void listen(Context view) {
        if (listening) return;
        listening = true;
        Context c = view.getApplicationContext() != null ? view.getApplicationContext() : view;
        // 粘性广播：注册时立刻拿到当前电压
        Intent now = c.registerReceiver(new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent i) {
                try {
                    update(i);
                    for (View m : meters) apply(m);
                } catch (Throwable t) {
                    XposedBridge.log(t);
                }
            }
        }, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (now != null) update(now);
    }

    private void update(Intent i) {
        milliVolt = i.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0);
    }

    private void apply(View meter) {
        TextView text = (TextView) XposedHelpers.getObjectField(meter, "mBatteryPercentView");
        // 显示「剩余时间」时不动它
        if (text == null || milliVolt <= 0 || XposedHelpers.getObjectField(meter, "mEstimateText") != null) return;
        int level = XposedHelpers.getIntField(meter, "mLevel");
        String s = String.format(Locale.US, "%d%% %.2fV", level, milliVolt / 1000f);
        if (!s.contentEquals(text.getText())) text.setText(s);
    }
}
