#!/system/bin/sh
[ -f /dev/voltage_battery.pid ] && kill $(cat /dev/voltage_battery.pid) 2>/dev/null
echo -1 > /sys/class/power_supply/battery/capacity
