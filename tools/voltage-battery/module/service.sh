#!/system/bin/sh
# 每 5 秒读一次电压，平滑后换算成电量写回内核；写 -1 = 交还给原电量计。
MODDIR=${0%/*}
BAT=${VB_BAT:-/sys/class/power_supply/battery}
STEP=${VB_STEP:-5}
PIDF=${VB_PID:-/dev/voltage_battery.pid}

[ -w $BAT/capacity ] || exit 1

# $1 = 毫伏，结果放 PCT
convert() {
    PCT=100; pm=; pp=
    while read -r m p _; do
        case $m in ''|\#*) continue ;; esac
        if [ $1 -le $m ]; then
            if [ -z "$pm" ]; then PCT=$p; else PCT=$((pp + (p - pp) * ($1 - pm) / (m - pm))); fi
            return
        fi
        pm=$m; pp=$p; PCT=$p
    done < $MODDIR/curve.conf
}

# 开机早期（post-fs-data）只写一次，赶在系统读到原电量计的 0% 而关机之前
if [ "$1" = once ]; then
    read -r uv < $BAT/voltage_now
    [ "${uv:-0}" -gt 2000000 ] && { convert $((uv / 1000)); echo $PCT > $BAT/capacity; }
    exit 0
fi

if [ -f $PIDF ] && grep -q service.sh /proc/$(cat $PIDF)/cmdline 2>/dev/null; then exit 0; fi
echo $$ > $PIDF
restore() { echo -1 > $BAT/capacity; rm -f $PIDF; exit 0; }
trap restore TERM INT

avg=0; shown=-1; n=0
while :; do
    [ -f $MODDIR/disable ] || [ -f $MODDIR/remove ] && restore
    read -r uv < $BAT/voltage_now
    if [ "${uv:-0}" -gt 2000000 ]; then
        # 约 1 分钟的滑动平均（单位 0.1 mV），避开瞬间压降
        v=$((uv / 100))
        if [ $avg -eq 0 ]; then avg=$v; else avg=$((avg + (v - avg) / 12)); fi
        convert $((avg / 10))
        d=$((PCT - shown)); [ $d -lt 0 ] && d=$((-d))
        # 差 2% 以上才跳数字；到 0 或 100 立即写。每 30 秒重写一次，让系统刷新电压
        if [ $shown -lt 0 ] || [ $d -ge 2 ] || { [ $d -gt 0 ] && { [ $PCT -eq 0 ] || [ $PCT -eq 100 ]; }; }; then
            shown=$PCT; n=0
            echo $shown > $BAT/capacity
        else
            n=$((n + 1))
            [ $n -ge 6 ] && { n=0; echo $shown > $BAT/capacity; }
        fi
    fi
    sleep $STEP
done
