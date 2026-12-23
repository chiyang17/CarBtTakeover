package com.carbt.takeover.probe;

/**
 * 只读探测脚本：不 stop/start 任何服务，不改任何文件。
 * 输出用 "### 段名" 分隔，ProbeResult 负责解析；原始输出也原样放进诊断包。
 *
 * 只用 Android 5.x toolbox 就有的命令（不用 awk / tr / sed）。
 */
public final class ProbeScript {

    private ProbeScript() {}

    public static String build() {
        StringBuilder sb = new StringBuilder();
        sec(sb, "GETPROP", "getprop");
        sec(sb, "PS", "ps");
        sec(sb, "DEV", "ls -l /dev");
        sec(sb, "PROC_DEVICES", "cat /proc/devices");
        sec(sb, "PKG_ALL", "pm list packages");
        sec(sb, "PKG_DISABLED", "pm list packages -d");
        sec(sb, "HAL", "ls -l /system/lib/hw /vendor/lib/hw /system/vendor/lib/hw /system/lib64/hw /vendor/lib64/hw /vendor/bin/hw 2>/dev/null | grep -i blue");
        sec(sb, "LIBBT", "ls -l /system/lib /vendor/lib /system/vendor/lib /system/lib64 /vendor/lib64 2>/dev/null | grep -iE 'libbt|bluetooth|bluedroid'");
        sec(sb, "BT_SYS", "ls /sys/class/bluetooth 2>/dev/null");
        sec(sb, "RFKILL",
                "for f in /sys/class/rfkill/*; do [ -e \"$f/type\" ] && echo \"$f $(cat $f/type) $(cat $f/state) $(cat $f/name 2>/dev/null)\"; done");
        // 蓝牙相关进程各自打开了哪些设备节点：判断“谁占着蓝牙硬件”最直接的证据
        sec(sb, "FD",
                "for d in /proc/[0-9]*; do\n"
              + "  n=$(cat $d/cmdline 2>/dev/null)\n"
              + "  case \"$n\" in\n"
              + "    *[bB][tT]*|*[bB]luetooth*|*goc*|*GOC*|*nfore*|*hci*)\n"
              // 进程名用 cat 原样输出（不经过 echo，避免反斜杠被解释），下一行解析
              + "      echo \"PID ${d#/proc/}\"\n"
              + "      cat $d/cmdline 2>/dev/null; echo\n"
              + "      ls -l $d/fd 2>/dev/null | grep ' /dev/'\n"
              + "      ;;\n"
              + "  esac\n"
              + "done");
        sec(sb, "INIT_RC",
                "grep -n -iE '^service .*(bt|blue|goc|nfore|hci)' /*.rc /system/etc/init/*.rc /vendor/etc/init/*.rc 2>/dev/null");
        sec(sb, "DUMPSYS", "dumpsys bluetooth_manager 2>/dev/null | head -40");
        sb.append("echo '### END'\n");
        return sb.toString();
    }

    private static void sec(StringBuilder sb, String name, String cmd) {
        sb.append("echo '### ").append(name).append("'\n").append(cmd).append('\n');
    }
}
