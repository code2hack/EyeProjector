#!/system/bin/sh
# Runs inside the authorized Rokid shell, with no user-supplied command or arguments.
pkg=com.code2hack.eyeprojector.directrg
reader=$pkg.NativePadReader
power=eyeprojector-native-power-99
pad=eyeprojector-native-pad-99

listens() {
    awk -v target="@$1" '$4 == "00010000" && $8 == target { found=1 } END { exit !found }' /proc/net/unix
}

helper_status() {
    listens "$power" || return 1
    if awk -v target="@$pad" '$6 == "03" && $8 == target { found=1 } END { exit !found }' /proc/net/unix; then
        echo "Helper running. Power and pad are connected."
    else
        echo "Power helper running. Native pad is detached."
    fi
}

input_node() {
    for entry in /sys/class/input/event*; do
        read -r name < "$entry/device/name" || continue
        if [ "$name" = "$1" ]; then
            echo "/dev/input/${entry##*/}"
            return 0
        fi
    done
    return 1
}

helper_status && exit 0
apk=$(pm path "$pkg" | sed -n 's/^package:\(.*\/base\.apk\)$/\1/p')
[ -r "$apk" ] || { echo "Receiver APK unavailable."; exit 1; }
pad_node=$(input_node 'ROKID,PSOC-TP-R') || { echo "Rokid pad unavailable."; exit 1; }
function_node=$(input_node qpnp_pon) || { echo "Rokid Function input unavailable."; exit 1; }
if ! listens "$pad"; then
    am start -W -n "$pkg/.ReceiverActivity" >/dev/null || { echo "Could not open EyeProjector."; exit 1; }
    for i in 1 2 3 4 5; do listens "$pad" && break; sleep 0.4; done
fi
listens "$pad" || { echo "Receiver pad listener is not ready."; exit 1; }
CLASSPATH="$apk" nohup /system/bin/app_process /system/bin "$reader" "$pad_node" "$pad" "$function_node" \
    >/data/local/tmp/eyeprojector-native-reader.log 2>&1 </dev/null &
for i in 1 2 3 4 5 6 7 8 9 10; do
    sleep 0.3
    if listens "$power" && awk -v target="@$pad" '$6 == "03" && $8 == target { found=1 } END { exit !found }' /proc/net/unix; then
        echo "Helper started. Power and pad are connected."
        exit 0
    fi
done
helper_status || { echo "Helper failed to start."; exit 1; }

