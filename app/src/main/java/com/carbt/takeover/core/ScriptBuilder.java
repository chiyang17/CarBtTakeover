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
            sb.append("if [ \"$FROZEN\" = 1 ]; then\n");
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
            appendWait(sb, "[ \"$(getprop init.svc." + p.vendor.service + ")\" != running ]", wait);
            // 厂家服务没停下来就不要动设备节点，避免抢占硬件
            sb.append("if [ \"$(getprop init.svc.").append(p.vendor.service).append(")\" = running ]; then echo VSVC_ERR=not_stopped; exit 2; fi\n");
        }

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
            sb.append("stop ").append(s).append('\n');
            sb.append("start ").append(s).append('\n');
            appendWait(sb, "[ \"$(getprop init.svc." + n.service + ")\" = running ]", wait);
            sb.append("if [ \"$(getprop init.svc.").append(n.service).append(")\" != running ]; then echo NSVC_WARN=not_running; fi\n");
        }

        appendHook(sb, p.scripts.postSwitchNative);
        sb.append("echo ").append(MARK_NATIVE).append('\n');
        return sb.toString();
    }

    // ------------------------------------------------------------------ 切回厂家

    public static String restoreVendor(VehicleProfile p) {
        StringBuilder sb = new StringBuilder();
        if (p.scripts.restoreVendor != null) {
            sb.append(p.scripts.restoreVendor).append('\n');
            sb.append("echo ").append(MARK_VENDOR).append('\n');
            return sb.toString();
        }
        int wait = Math.max(1, p.timing.serviceWaitSec);
        VehicleProfile.NativeStack n = p.nativeStack;

        appendHook(sb, p.scripts.preRestoreVendor);

        if (n.service != null) {
            sb.append("echo STEP=stop_native_service\n");
            sb.append("stop ").append(q(n.service)).append('\n');
            appendWait(sb, "[ \"$(getprop init.svc." + n.service + ")\" != running ]", wait);
            sb.append("if [ \"$(getprop init.svc.").append(n.service).append(")\" = running ]; then echo NSVC_WARN=not_stopped; fi\n");
        }

        if (n.node != null) {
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

    /** 单引号转义 */
    public static String q(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }
}
