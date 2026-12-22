# 直供电手机：用电压当电量

给改了直供电的 LG G8X（mh2lm / sm8150，LineageOS 21，APatch root）用。原电量计按库仑计数，
直供电后只会一路掉到 0% 并触发自动关机；这里改成按电池端电压换算。

## module/ — 电量模块（APatch / Magisk / KernelSU 通用格式）

每 5 秒读 `battery/voltage_now`，约 1 分钟滑动平均，按 `curve.conf` 换算后写入
`/sys/class/power_supply/battery/capacity`（smb5 驱动的 `fake_capacity`）。
整个系统都用这个数；写 `-1` 交还给原电量计。

- `post-fs-data.sh`：开机早期先写一次，避免系统先读到原电量计的 0% 而关机。
- 改曲线：编辑 `/data/adb/modules/voltage_battery/curve.conf`，约 5 秒生效。
- 低压保护还在：平均电压降到 3.4 V 时写 0%，系统正常关机。
- 恢复：在 APatch 里停用或卸载模块，约 5 秒内交还。**注意**：原电量计此时可能是 0%，
  没插充电器时交还会让系统立即关机。

安装：把 `module/` 里的文件打成 zip，在 APatch 里刷入。

## statusbar/ — 电压显示（一个 APK，两种方式）

    cd statusbar && gradle assembleDebug

**常驻通知（不需要 Zygisk，已在真机上使用）**：点一次「状态栏电压」图标即打开。下拉显示
电量、电压、电流、温度，状态栏图标就是电压数字。跟着系统电池广播更新，电量模块约每 30 秒
催一次。展开通知点「关闭」停用；开着的话开机后自动恢复。

**接在百分比后面（Xposed）**：把「74%」改成「74% 3.96V」。需要 Zygisk + LSPosed/Vector，
作用域只选「系统界面」，并把 LineageOS 的电量百分比设为显示在图标旁边。
**尚未在真机上看到效果**：那台手机缺 Zygisk，Vector 没有注入。
