#!/system/bin/sh
# 模块卸载时执行：停掉模块拉起的服务、清掉模块产生的临时文件。
# 注意：不会卸载 AlbatrossManager / 插件 APK，也不动它们在 /data/data 下的数据，
#       需要彻底清理请自行卸载应用。

MODDIR=${MODDIR:-${0%/*}}
[ -f "$MODDIR/module_info.sh" ] && . "$MODDIR/module_info.sh"

_pid=$(pidof albatross_server 2>/dev/null | tr -d '\r')
if [ -n "$_pid" ]; then
  kill $_pid 2>/dev/null
fi

rm -rf /data/adb/albatross

if [ -n "$MGR_PKG" ]; then
  rm -rf "/data/data/$MGR_PKG/files/magisk" "/storage/emulated/0/Android/data/$MGR_PKG/files/magisk"
fi

log -t AlbModule "uninstall.sh: 已停止 albatross_server 并清理临时文件" 2>/dev/null
