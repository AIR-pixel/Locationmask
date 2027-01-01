#!/system/bin/sh
# Auto mark current slot boot successful to prevent A/B retry-count exhaustion -> fastboot
# 安装位置：/data/adb/service.d/99-mark-boot-ok.sh（权限 0755，属主 root:root）

B=/data/adb/ksu/bin/bootctl
if [ ! -x "$B" ]; then
    B=$(command -v bootctl 2>/dev/null || echo bootctl)
fi

SUFFIX=$(getprop ro.boot.slot_suffix)
case "$SUFFIX" in
    _b) SLOT_NUM=1 ;;
    *)  SLOT_NUM=0 ;;
esac

LOG=/data/adb/noksu/boot-ok.log
if [ ! -d /data/adb/noksu ]; then
    LOG=/data/adb/boot-ok.log
fi

i=0
while [ "$(getprop sys.boot_completed)" != "1" ] && [ "$i" -lt 180 ]; do
    sleep 2
    i=$((i+2))
done
echo "$(date) boot_completed=$(getprop sys.boot_completed) slot=${SUFFIX} slot_num=${SLOT_NUM}" >> "$LOG"
for n in 1 2 3 4 5; do
    "$B" mark-boot-successful
    rc=$?
    "$B" is-slot-marked-successful "$SLOT_NUM"
    ok=$?
    echo "$(date) try=$n mark_rc=$rc slot${SLOT_NUM}_ok=$ok" >> "$LOG"
    [ "$ok" -eq 0 ] && exit 0
    sleep 5
done
exit 0
