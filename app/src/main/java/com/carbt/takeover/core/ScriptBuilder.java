package com.carbt.takeover.core;

import com.carbt.takeover.profile.VehicleProfile;

/**
 * 根据车型配置生成 root 脚本。不依赖 Android API，可在电脑上测试。
 *
 * 只使用 Android 5.x 的 mksh / toolbox 就有的命令：getprop stop start pm ps grep wc ls ln mknod chown chmod rm sleep。
 * 每一步输出 STEP=xxx，出错输出 XXX_ERR=原因 并以非 0 退出，成功最后输出完成标记。
 */
public final class ScriptBuilder {

    public static final String MARK_NATIVE = "__SWITCH_NATIVE_DONE__";
    public static final String MARK_VENDOR = "__RESTORE_VENDOR_DONE__";
    public static final String FW_MARK = "---FW---";

    private ScriptBuilder() {}

    // ------------------------------------------------------------------ 检测

    public static String detect(VehicleProfile p) {
        if (p.scripts.detect != null) return p.scripts.detect;
        StringBuilder sb = new StringBuilder();
        if (p.vendor.packages.isEmpty()) {
            sb.append("echo VPKG=0\n");
        } else {
            sb.append("NL='\n'\n");
            sb.append("D=\"$NL$(pm list packages -d 2>/dev/null)$NL\"\n");
            sb.append("C=0\n");
            for (String pkg : p.vendor.packages) {
                sb.append("case \"$D\" in *\"${NL}package:").append(pkg).append("${NL}\"*) C=$((C+1));; esac\n");
            }
            sb.append("echo \"VPKG=$C\"\n");
        }
        sb.append("echo \"VSVC=").append(svcProp(p.vendor.service)).append("\"\n");
        sb.append("echo \"NSVC=").append(svcProp(p.nativeStack.service)).append("\"\n");
        sb.append("echo \"VPROC=").append(procCount(p.vendor.process)).append("\"\n");
        sb.append("echo \"NPROC=").append(procCount(p.nativeStack.process)).append("\"\n");
        sb.append("echo \"VNODE=").append(lsNode(p.vendor.node)).append("\"\n");
        sb.append("echo \"NNODE=").append(lsNode(p.nativeStack.node)).append("\"\n");
        sb.append("echo ").append(FW_MARK).append('\n');
        sb.append("dumpsys bluetooth_manager 2>/dev/null | grep -iE 'state:|enabled:' | head -4\n");
        return sb.toString();
    }

    // ------------------------------------------------------------------ 切到原生

    public static String switchNative(VehicleProfile p) {
        StringBuilder sb = new StringBuilder();
        if (p.scripts.switchNative != null) {
            sb.append(p.scripts.switchNative).append('\n');
            sb.append("echo ").append(MARK_NATIVE).append('\n');
            return sb.toString();
        }
        int wait = Math.max(1, p.timing.serviceWaitSec);
        VehicleProfile.NativeStack n = p.nativeStack;

        appendHook(sb, p.scripts.preSwitchNative);
        appendNativeUsedCheck(sb);

        // 解冻 + 预热（内置 Link2SD「解冻」效果）：
        // 厂家包若被冻结（pm disable-user），开机时厂家服务没跑过，MTK combo 芯片可能从未初始化，
        // 这时直接交接给原生会 enable 超时。故先 pm enable 把厂家包启用回来，让厂家服务跑一次
        // 把芯片初始化好（等厂家节点出现），再往下 disable+stop 交接给原生。只在检测到冻结时触发。
        if (!p.vendor.packages.isEmpty()) {
            sb.append("echo STEP=unfreeze_vendor_pkg\n");
            sb.append("NL='\n'\n");
            sb.append("DIS=\"$NL$(pm list packages -d 2>/dev/null)$NL\"\n");
            sb.append("FROZEN=0\n");
            for (String pkg : p.vendor.packages) {
                sb.append("case \"$DIS\" in *\"${NL}package:").append(pkg)
                        .append("${NL}\"*) FROZEN=1; pm enable ").append(q(pkg)).append(" >/dev/null 2>&1;; esac\n");
            }
            // 本次开机原生碰过芯片：不预热（预热要现场启动厂家服务），包已 pm enable，直接往下走
            sb.append("if [ \"$FROZEN\" = 1 ] && [ \"$NU\" = 1 ]; then echo VENDOR_WAS_FROZEN=1; echo VENDOR_PRIME_SKIPPED=native_used_this_boot; fi\n");
            sb.append("if [ \"$FROZEN\" = 1 ] && [ \"$NU\" = 0 ]; then\n");
            sb.append("echo VENDOR_WAS_FROZEN=1\n");
            if (p.vendor.service != null) {
                sb.append("start ").append(q(p.vendor.service)).append('\n');
                appendWait(sb, "[ \"$(getprop init.svc." + p.vendor.service + ")\" = running ]", wait);
            }
            if (p.vendor.node != null) {
                appendWait(sb, "[ -e " + q(p.vendor.node) + " ]", wait);
                sb.append("echo \"VENDOR_NODE_PRIMED=$([ -e ").append(q(p.vendor.node)).append(" ] && echo 1 || echo 0)\"\n");
            }
            sb.append("sleep 1\n");   // 给芯片初始化留点余量
            sb.append("fi\n");
        }

        if (!p.vendor.packages.isEmpty()) {
            sb.append("echo STEP=disable_vendor_pkg\n");
            for (String pkg : p.vendor.packages) sb.append("pm disable ").append(q(pkg)).append(" >/dev/null 2>&1\n");
        }

        if (p.vendor.service != null) {
            String s = q(p.vendor.service);
            sb.append("echo STEP=stop_vendor_service\n");
            sb.append("stop ").append(s).append('\n');
            appendWait(sb, stoppedCond(p.vendor.service), wait);
            // 厂家服务没停下来就不要动设备节点，避免抢占硬件
            sb.append("if [ \"$(getprop init.svc.").append(p.vendor.service).append(")\" = running ]; then echo VSVC_ERR=not_stopped; exit 2; fi\n");
        }

        // 原生接手前的安全闸：厂家进程必须全部退出、厂家节点不能有任何进程占着。
        // init 的 stop 只保证服务主进程退出，gocsdk 之类会 fork 子进程（缤越上是 3 个），
        // 残留的子进程仍握着芯片节点时再启动原生，两套程序同时驱动同一块 MTK 芯片会让内核驱动卡死（整机卡死）。
        appendVendorExitGuard(sb, p, wait);

        if (n.node != null) {
            String node = q(n.node);
            sb.append("echo STEP=prepare_node\n");
            sb.append("N=").append(node).append('\n');
            sb.append("if [ -L \"$N\" ]; then\n");
            sb.append("  echo \"NODE_BEFORE=$(ls -l \"$N\" 2>/dev/null)\"\n");
            sb.append("  rm -f \"$N\"\n");
            sb.append("elif [ -c \"$N\" ]; then\n");
            sb.append("  echo \"NODE_BEFORE=$(ls -l \"$N\" 2>/dev/null)\"\n");
            sb.append("  echo NODE_KEEP=char_device\n");
            sb.append("elif [ -e \"$N\" ]; then\n");
            sb.append("  echo \"NODE_ERR=unexpected_type $(ls -l \"$N\" 2>/dev/null)\"\n");
            sb.append("  exit 3\n");
            sb.append("fi\n");
            if (n.linkToVendorNode && p.vendor.node != null) {
                sb.append("if [ ! -e \"$N\" ] && [ -e ").append(q(p.vendor.node)).append(" ]; then ln -s ")
                        .append(q(p.vendor.node)).append(" \"$N\"; fi\n");
            }
            if (n.major >= 0) {
                sb.append("if [ ! -e \"$N\" ]; then mknod \"$N\" c ").append(n.major).append(' ').append(n.minor).append(" 2>/dev/null; fi\n");
            }
            sb.append("if [ ! -e \"$N\" ]; then echo NODE_ERR=create_failed; exit 4; fi\n");
            sb.append("chown ").append(q(n.owner + ":" + n.group)).append(" \"$N\" 2>/dev/null\n");
            sb.append("chmod ").append(n.mode).append(" \"$N\" 2>/dev/null\n");
            sb.append("echo \"NODE_AFTER=$(ls -l \"$N\" 2>/dev/null)\"\n");
        }

        if (n.service != null) {
            String s = q(n.service);
            sb.append("echo STEP=restart_native_service\n");
            // 先写记号再启动原生：哪怕启动过程中出事，之后也不会再现场启动厂家服务
            sb.append("cat /proc/sys/kernel/random/boot_id > ").append(NATIVE_USED_MARK).append(" 2>/dev/null || : > ")
                    .append(NATIVE_USED_MARK).append("\n");
            sb.append("stop ").append(s).append('\n');
            // stop 是异步的：等旧进程真正退出再 start，否则新旧两个 mtkbt 可能交叠，或 start 被 init 忽略
            appendWait(sb, stoppedCond(n.service), wait);
            sb.append("start ").append(s).append('\n');
            appendWait(sb, "[ \"$(getprop init.svc." + n.service + ")\" = running ]", wait);
            sb.append("if [ \"$(getprop init.svc.").append(n.service).append(")\" != running ]; then echo NSVC_WARN=not_running; fi\n");

            // 原生起来后盯几秒：厂家进程被别的程序重新拉起来，就立刻停掉原生、交给回滚，不让两边抢芯片
            String comm = commName(p.vendor.process);
            if (comm != null) {
                sb.append("echo STEP=watch_vendor\n");
                sb.append("i=0; while [ $i -lt 3 ]; do ");
                appendCommCount(sb, "VC", comm);
                sb.append("if [ \"$VC\" != 0 ]; then echo VPROC_ERR=vendor_came_back; stop ").append(s)
                        .append("; exit 7; fi; sleep 1; i=$((i+1)); done\n");
            }
        }

        appendHook(sb, p.scripts.postSwitchNative);
        sb.append("echo ").append(MARK_NATIVE).append('\n');
        return sb.toString();
    }

    // ------------------------------------------------------------------ 切回厂家

    public static String restoreVendor(VehicleProfile p) { return restoreVendor(p, true); }

    /**
     * @param nativeOff 原生蓝牙是否已确认彻底关闭。没有的话芯片还在上下电，不能强杀 mtkbt、删节点、启动厂家服务，
     *                  只把厂家包启用回来，其余交给重启。
     */
    public static String restoreVendor(VehicleProfile p, boolean nativeOff) {
        StringBuilder sb = new StringBuilder();
        if (p.scripts.restoreVendor != null) {
            sb.append(p.scripts.restoreVendor).append('\n');
            sb.append("echo ").append(MARK_VENDOR).append('\n');
            return sb.toString();
        }
        int wait = Math.max(1, p.timing.serviceWaitSec);
        VehicleProfile.NativeStack n = p.nativeStack;

        appendHook(sb, p.scripts.preRestoreVendor);
        appendNativeUsedCheck(sb);

        if (!nativeOff) sb.append("echo STEP=skip_stop_native_service\n");
        if (nativeOff && n.service != null) {
            sb.append("echo STEP=stop_native_service\n");
            sb.append("stop ").append(q(n.service)).append('\n');
            appendWait(sb, stoppedCond(n.service), wait);
            sb.append("if [ \"$(getprop init.svc.").append(n.service).append(")\" = running ]; then echo NSVC_WARN=not_stopped; fi\n");
        }

        if (nativeOff && n.node != null) {
            sb.append("echo STEP=cleanup_node\n");
            sb.append("N=").append(q(n.node)).append('\n');
            sb.append("echo \"NODE_BEFORE=$(ls -l \"$N\" 2>/dev/null)\"\n");
            sb.append("if [ -L \"$N\" ]; then rm -f \"$N\"\n");
            if (n.removeNodeOnRestore) {
                sb.append("elif [ -c \"$N\" ]; then rm -f \"$N\"\n");
            }
            sb.append("fi\n");
        }

        if (!p.vendor.packages.isEmpty()) {
            sb.append("echo STEP=enable_vendor_pkg\n");
            for (String pkg : p.vendor.packages) sb.append("pm enable ").append(q(pkg)).append(" >/dev/null 2>&1\n");
        }

        if (p.vendor.restoreNeedsReboot || !nativeOff) {
            // 不现场启动厂家服务：原生碰过芯片后热启动厂家服务可能让内核崩溃，配置已恢复，重启后系统会正常拉起它
            sb.append("echo STEP=skip_start_vendor_service\n");
            sb.append("echo REBOOT_REQUIRED=1\n");
        } else {
            sb.append("if [ \"$NU\" = 1 ]; then\n");
            sb.append("echo STEP=skip_start_vendor_service\n");
            sb.append("echo REBOOT_REQUIRED=1\n");
            sb.append("else\n");
            if (p.vendor.service != null) {
                sb.append("echo STEP=start_vendor_service\n");
                sb.append("start ").append(q(p.vendor.service)).append('\n');
                appendWait(sb, "[ \"$(getprop init.svc." + p.vendor.service + ")\" = running ]", wait);
            }
            if (p.vendor.node != null) {
                appendWait(sb, "[ -e " + q(p.vendor.node) + " ]", wait);
            }
            if (p.vendor.service != null) {
                sb.append("if [ \"$(getprop init.svc.").append(p.vendor.service).append(")\" != running ]; then echo VSVC_ERR=not_running; exit 5; fi\n");
            }
            sb.append("fi\n");
        }

        appendHook(sb, p.scripts.postRestoreVendor);
        sb.append("echo ").append(MARK_VENDOR).append('\n');
        return sb.toString();
    }

    // ------------------------------------------------------------------ 工具

    private static String svcProp(String svc) {
        return svc == null ? "" : "$(getprop init.svc." + svc + ")";
    }

    /** ps | grep -c '[g]ocsdk'：方括号技巧避免匹配到 grep 自身 */
    private static String procCount(String proc) {
        if (proc == null) return "0";
        String pat = "[" + proc.charAt(0) + "]" + proc.substring(1);
        return "$(ps 2>/dev/null | grep -c " + q(pat) + ")";
    }

    /**
     * 厂家进程全部退出 + 厂家节点无人占用，才允许原生接手。
     * 按 /proc/PID/comm 精确匹配进程名（不用 ps|grep，避免误伤名字相近的进程）；
     * 等待后仍有残留则 kill -9，再不行就中止（exit 5 / 6，由上层回滚）。
     */
    private static void appendVendorExitGuard(StringBuilder sb, VehicleProfile p, int wait) {
        String comm = commName(p.vendor.process);
        if (comm != null) {
            sb.append("echo STEP=wait_vendor_exit\n");
            sb.append("i=0; while :; do ");
            appendCommCount(sb, "VC", comm);
            sb.append("[ \"$VC\" = 0 ] && break; i=$((i+1)); [ $i -ge ").append(wait).append(" ] && break; sleep 1; done\n");
            sb.append("if [ \"$VC\" != 0 ]; then\n");
            sb.append("  echo \"VPROC_LEFT=$VC\"\n");
            sb.append("  for d in /proc/[0-9]*; do C=''; { read -r C < $d/comm; } 2>/dev/null; [ \"$C\" = ").append(q(comm))
                    .append(" ] && kill -9 ${d#/proc/} 2>/dev/null; done\n");
            sb.append("  sleep 1\n  ");
            appendCommCount(sb, "VC", comm);
            sb.append("\n");
            sb.append("  if [ \"$VC\" != 0 ]; then echo VPROC_ERR=still_running; exit 5; fi\n");
            sb.append("  echo VPROC_KILLED=1\n");
            sb.append("fi\n");
        }
        if (p.vendor.node != null) {
            sb.append("echo STEP=check_vendor_node_free\n");
            sb.append("H=''; for d in /proc/[0-9]*; do case \"$(ls -l $d/fd 2>/dev/null)\" in *").append(q(p.vendor.node))
                    .append("*) H=\"$H ${d#/proc/}\";; esac; done\n");
            sb.append("if [ -n \"$H\" ]; then for x in $H; do echo \"VNODE_HOLDER=$x $(cat /proc/$x/comm 2>/dev/null)\"; done; ")
                    .append("echo VNODE_ERR=busy; exit 6; fi\n");
        }
    }

    /** 统计 comm 恰好等于 name 的进程数，结果放到变量 var。用内建 read，不为每个进程启动一次 cat（车机上一轮要好几秒，容易拖到脚本超时） */
    private static void appendCommCount(StringBuilder sb, String var, String comm) {
        sb.append(var).append("=0; for d in /proc/[0-9]*; do C=''; { read -r C < $d/comm; } 2>/dev/null; [ \"$C\" = ").append(q(comm))
                .append(" ] && ").append(var).append("=$((").append(var).append("+1)); done; ");
    }

    /** 进程名 → /proc/PID/comm 的值：取路径最后一段，内核只保留前 15 个字符 */
    static String commName(String process) {
        if (process == null || process.trim().isEmpty()) return null;
        String b = process.trim();
        int slash = b.lastIndexOf('/');
        if (slash >= 0) b = b.substring(slash + 1);
        return b.length() > 15 ? b.substring(0, 15) : b;
    }

    /** 服务已停稳：init 执行 stop 后会先进入 stopping，进程退出才变 stopped */
    private static String stoppedCond(String svc) {
        return "S=$(getprop init.svc." + svc + "); [ \"$S\" != running ] && [ \"$S\" != stopping ]";
    }

    private static String lsNode(String node) {
        return node == null ? "" : "$(ls -l " + q(node) + " 2>/dev/null)";
    }

    private static void appendWait(StringBuilder sb, String cond, int sec) {
        sb.append("i=0; while [ $i -lt ").append(sec).append(" ]; do ").append(cond)
                .append(" && break; sleep 1; i=$((i+1)); done\n");
    }

    private static void appendHook(StringBuilder sb, String hook) {
        if (hook == null) return;
        sb.append("echo STEP=custom_hook\n").append(hook).append('\n');
    }

    /**
     * “本次开机原生蓝牙碰过芯片”的记号：内容是 /proc/sys/kernel/random/boot_id（每次开机都不同），重启后自动失效。
     * 只要本次开机原生碰过芯片，任何脚本都不现场启动厂家服务——MTK 共用芯片的车上这会导致内核崩溃（FE-6 实测）。
     * boot_id 读不到时两边都是空，判为“碰过”，宁可多要求一次重启。
     */
    static final String NATIVE_USED_MARK = "/data/local/tmp/.carbt_native_used";

    private static void appendNativeUsedCheck(StringBuilder sb) {
        sb.append("NU=0; [ \"$(cat ").append(NATIVE_USED_MARK).append(" 2>/dev/null)\" = \"$(cat /proc/sys/kernel/random/boot_id 2>/dev/null)\" ] && NU=1\n");
        sb.append("echo \"NATIVE_USED_THIS_BOOT=$NU\"\n");
    }

    /** 单引号转义 */
    public static String q(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }
}
