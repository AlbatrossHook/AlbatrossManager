/*
 * Copyright 2025 QingWan (qingwanmail@foxmail.com)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package qing.albatross.manager.utils;


import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import qing.albatross.manager.R;
import qing.albatross.manager.client.ShellExecResult;
import qing.albatross.manager.data.ConfigManager;
import qing.albatross.manager.data.ServerDatabaseHelper;
import qing.albatross.manager.plugin.PluginDelegate;
import qing.albatross.manager.model.ServerInfo;

public class ServerManager {

  private static final String TAG = "ServerManager";
  //服务启动后探测的首次间隔与最大间隔，失败时按 1.5 倍退避
  private static final long PROBE_FIRST_INTERVAL_MS = 80;
  private static final long PROBE_MAX_INTERVAL_MS = 600;
  //启动最长等待时间
  private static final long START_TIMEOUT_MS = 15000;
  //超过该时间仍未连上，就先确认一下服务进程是否还活着
  private static final long ALIVE_CHECK_AFTER_MS = 2500;
  //su 辅助命令的超时，避免授权弹窗导致一直等待
  private static final long SU_COMMAND_TIMEOUT_MS = 3000;
  private static final int MAX_CAPTURED_OUTPUT = 8 * 1024;
  private static final Pattern PID_PATTERN = Pattern.compile("\\b\\d{2,}\\b");
  //su 命令成功时回显的标记
  private static final String SU_SUCCESS_TAG = "__ALB_SU_OK__";
  //su 候选路径：现代 Magisk 把 su 挂在 /system_ext/bin（API30+）/ /debug_ramdisk，经典路径排后面。
  //候选一律要"真的能用"才算数（/debug_ramdisk/su 在 SELinux 下 app 往往不可执行）
  private static final String[] SU_CANDIDATES = {
      "/system/bin/su", "/system_ext/bin/su", "/debug_ramdisk/su", "/system/xbin/su", "/sbin/su",
      "/system/su", "/system/bin/.ext/su", "/system/usr/we-need-root/su",
      "/data/local/xbin/su", "/data/local/bin/su", "/data/local/su"};
  //`su -v` 快速判别：MagiskSU/KernelSU 由客户端本地应答（不弹授权框），userdebug 的假 su 会直接报参数错
  private static final long SU_PROBE_FAST_TIMEOUT_MS = 1500;
  //`su -c id` 兜底：真起一次 root，首次可能弹授权框，给一点时间
  private static final long SU_PROBE_DEEP_TIMEOUT_MS = 5000;
  // system_server 重启是显式动作：冷却防止 UI 连点/广播循环；设备端 marker 跨
  // Manager 进程（stop 会带走界面进程），60s 内拒绝第二次请求。
  static final long SYSTEM_SERVER_RESTART_COOLDOWN_MS = 5000L;
  static final long SYSTEM_SERVER_RESTART_MARKER_TTL_S = 60L;
  static final String RESTART_LAUNCHED_TAG = "RESTART_LAUNCHED";
  static final String RESTART_BUSY_TAG = "RESTART_BUSY";
  static final String RESTART_NO_SYSTEM_SERVER_TAG = "RESTART_NO_SYSTEM_SERVER";
  /** 设备缺少 pidof（toybox/busybox 被裁剪）：不能误报成"system_server 未运行"。 */
  static final String RESTART_NO_PIDOF_TAG = "RESTART_NO_PIDOF";
  /** 部署目录缺失/不可写：与"已有活跃重启请求"区分，避免把环境问题报成 BUSY。 */
  static final String RESTART_NO_DIR_TAG = "RESTART_NO_MARKER_DIR";
  private static final Object RESTART_LOCK = new Object();
  private static long lastSystemServerRestartAtMs = 0;

  private static ServerManager instance;
  private final Context context;
  //  private final FileStorageManager fileStorage;
  private final ConfigManager configManager;
  private Process serverProcess;
  private boolean isServerRunning = false;
  private volatile long lastStartCostMs = 0;
  private volatile String lastStartError;

  private final ServerDatabaseHelper dbHelper;


  private ServerManager(Context context) {
    this.context = context.getApplicationContext();
    this.dbHelper = ServerDatabaseHelper.getInstance(this.context);
    this.configManager = ConfigManager.getInstance(context);
  }

  public static synchronized ServerManager getInstance(Context context) {
    if (instance == null) {
      instance = new ServerManager(context);
    }
    return instance;
  }


  /**
   * 原子替换部署文件：先写同目录临时文件再 rename，绝不 truncate 目标 inode。
   *
   * <p>直接 `cp src dst` 会以 O_TRUNC 打开 dst：如果 dst 正被进程映射
   * （system_server / 已注入 app 的 libalbatross_base.so 就是这样），截断窗口内
   * 取指令会 SIGBUS BUS_ADRERR（fault addr == eip）；写完后新旧构建的段布局
   * 不一致，已加载进程还会跳到错误指令（SIGSEGV SI_KERNEL）。rename 只换目录项，
   * 旧 inode 的映射保持原内容，新进程/新 dlopen 才看到新文件。
   *
   * <p>内容一致时直接跳过（cmp）：部署同一份核心不应无谓更换 inode——已注入的
   * system_server 会因此被判成"映射了已替换的库"（服务端告警）。
   *
   * <p>临时名必须**每个 shell 唯一**（`.tmp.$$`）：`startServer()` 没有同步，UI 线程
   * （ServerStatusFragment）和 `ManagerCommandReceiver` executor 可能并发进入，各起
   * 一个 su shell。固定 `.tmp` 会让 A 的 `mv` 搬走 B 正在写的半成品——又变回截断/
   * 混合镜像。`$$` 由目标 shell（su 拉起的 mksh/sh）展开成该 shell 的 pid；同一次
   * startServer 的多条命令共用一个 shell，正是需要的"同一调用内稳定、不同调用不同"。
   */
  static String atomicReplace(String src, String dst) {
    return atomicReplace(src, dst, null);
  }

  /**
   * mode 非空时在 .tmp 上 chmod 再 mv：目标文件落地即带正确权限（先 rename 再
   * chmod 会在两条命令之间留下"内容已换、权限未改"的窗口；分开成独立命令时
   * chmod 失败还不影响 mv 的已落地事实，更难发现）。cp/mv 任一失败清掉 .tmp，
   * 不留半成品。路径经 shellQuote（src/dst 可能含 rootPath 里的空格）。
   */
  static String atomicReplace(String src, String dst, String mode) {
    String tmp = shellQuote(dst) + ".tmp.$$";
    /* 内容一致也要修一次权限：外部工具/老版本部署可能把目标改成不可执行/不可读，
     * 而 cmp 相等就整段跳过会让 START_SERVER 永远起不来（2026-11-25 审核）。
     * 内容不一致时仍在 .tmp 上 chmod 后 rename，落地即带最终权限。 */
    String repairMode = mode == null ? ":"
        : "chmod " + mode + " " + shellQuote(dst) + " 2>/dev/null || true";
    return "if cmp -s " + shellQuote(src) + " " + shellQuote(dst)
        + "; then " + repairMode + "; "
        + "else cp " + shellQuote(src) + " " + tmp
        + (mode == null ? "" : " && chmod " + mode + " " + tmp)
        + " && mv -f " + tmp + " " + shellQuote(dst)
        + " || rm -f " + tmp + "; fi";
  }

  /** 单引号转义，避免用户配置的 rootPath 里有空格/引号时拼坏 shell 命令。 */
  static String shellQuote(String value) {
    return "'" + value.replace("'", "'\\''") + "'";
  }

  /** 进程内冷却：距离上次成功发出重启请求不足 5s 时不允许再来一次。 */
  static boolean restartCoolingDown(long nowMs, long lastMs) {
    return lastMs != 0 && nowMs >= lastMs && nowMs - lastMs < SYSTEM_SERVER_RESTART_COOLDOWN_MS;
  }

  /**
   * system_server 重启命令。`stop` 可能带走 adbd 甚至 Manager 自己（app 进程），
   * 所以 stop/start 必须放在**脱离 Manager 的 root 子 shell**里一次发完：Manager
   * 侧只负责确认已启动，不能 stop 完再回来发 start。
   *
   * <p>序列：`stop` → 等 system_server 真的退出（最多 10s）→ **再等 5s** 让
   * adbd/zygote 等 init 服务停干净 → 若 system_server 还活着 `kill -9` 兜底 →
   * `start`。
   * 只等 pid 消失是不够的：API30 x86 模拟器实测 stop 后 1s（system_server 已退出、
   * 其它服务还在停）就 start，会撞上 WindowManager 未初始化，新 system_server 在
   * `systemReady` 抛 `getTopDisplayFocusedStack()` NPE 并反复重启；固定等 5s 后
   * 启动则稳定。**start 之后不要再补第二次**：这个模拟器上 system_server 要 4s+
   * 才出现，+3s 的"还没起来就再 start 一次"同样会触发上面的崩溃循环。
   * 设备端 marker 记录请求时间，60s 内拒绝重复请求（Manager 被 stop 带走后，
   * 重启起来的界面/其它会话不能再点一次）。marker **不随内层脚本结束删除**：
   * system_server 启动窗口（~20s）正是最危险的重复请求时机，删早了等于没有
   * 60s 去重；过期由下一次请求用 mv 原子退休。marker 内容非数字（写入者
   * create 后被 kill/文件损坏）时没有时间信息可读，按文件 mtime 判活跃：
   * TTL 内仍按 BUSY（可能是 create→write 窗口），超过 TTL 说明写入者已死，
   * 按损坏退休并重新认领；stat 不可用则 fail-safe 回 BUSY。
   *
   * <p>输出约定：`RESTART_LAUNCHED` / `RESTART_BUSY` /
   * `RESTART_NO_SYSTEM_SERVER` / `RESTART_NO_MARKER_DIR` / `RESTART_NO_PIDOF`，
   * 以及 `restart-pid-before=<pid>` 供调用方回报。
   */
  static String buildRestartSystemServerCommand(String rootPath) {
    String base = rootPath.endsWith("/") ? rootPath : rootPath + "/";
    String log = base + "system_server_restart.log";
    String marker = base + "system_server_restart.pending";
    String inner = "echo restart-requested-$(date +%s); "
        + "stop; n=0; "
        + "while pidof system_server >/dev/null 2>&1 && [ $n -lt 10 ]; do sleep 1; n=$((n+1)); done; "
        + "sleep 5; "
        + "echo restart-stopped-$(date +%s); "
        + "if pidof system_server >/dev/null 2>&1; then kill -9 $(pidof system_server); sleep 1; fi; "
        + "start; "
        + "echo restart-start-sent-$(date +%s)";
    return "export ALB_RESTART_MARKER=" + shellQuote(marker) + "; "
        + "export ALB_RESTART_LOG=" + shellQuote(log) + "; "
        + "if [ ! -d " + shellQuote(base) + " ] || [ ! -w " + shellQuote(base) + " ]; then echo "
        + RESTART_NO_DIR_TAG + "; exit 0; fi; "
        /* .stale.$$ 只在“搬走 → 二次判定 → 清理”这个窗口存在；脚本被杀时
         * 由 trap 收尾，不留下会让后续请求困惑的垃圾文件。 */
        + "trap 'rm -f \"$ALB_RESTART_MARKER.stale.$$\"' EXIT; "
        /* pidof 缺失时 pid_before 为空，会被下面的判断误报成“system_server
         * 未运行”；工具缺失要单独给原因（toybox 可被裁剪）。 */
        + "if ! command -v pidof >/dev/null 2>&1; then echo " + RESTART_NO_PIDOF_TAG + "; exit 0; fi; "
        + "pid_before=$(pidof system_server); "
        + "if [ -z \"$pid_before\" ]; then echo " + RESTART_NO_SYSTEM_SERVER_TAG + "; exit 0; fi; "
        + "now=$(date +%s); "
        + "if [ -f \"$ALB_RESTART_MARKER\" ]; then "
        + "last=$(cat \"$ALB_RESTART_MARKER\" 2>/dev/null); "
        + "case \"$last\" in "
        /* 内容非数字有两种来源：另一个请求 create 之后、write 之前被 kill（空文件/
         * 半写），或者文件损坏。内容本身没有时间信息，只能用文件 mtime 判断“写入者
         * 是否还活着”：mtime 在 TTL 内时仍可能是 create→write 的极短窗口（7d333aa
         * 要保护的就是这个窗口），按 BUSY 处理；mtime 距今已过 TTL（含 mtime 在未
         * 来超过 TTL 的时钟回跳）说明写入者早就不在了，按损坏退休——否则每次请求
         * 都会把非数字内容原样放回，永久 RESTART_BUSY，Manager 再也无法重启
         * system_server（只能手动删 marker）。mtime 取不到（stat 被裁剪/命令失败）
         * 时无法区分“正在写”和“写死了”，fail-safe 回 BUSY：宁可让用户手动删
         * marker，也不冒并发双 stop/start 的风险。 */
        + "''|*[!0-9]*) last_mtime=$(stat -c %Y \"$ALB_RESTART_MARKER\" 2>/dev/null); "
        + "case \"$last_mtime\" in ''|*[!0-9]*) echo "
        + RESTART_BUSY_TAG + "; exit 0;; esac; "
        + "if [ \"$last_mtime\" -le \"$((now + " + SYSTEM_SERVER_RESTART_MARKER_TTL_S + "))\" ] "
        + "&& [ $((now - last_mtime)) -lt " + SYSTEM_SERVER_RESTART_MARKER_TTL_S + " ]; then echo "
        + RESTART_BUSY_TAG + "; exit 0; fi;; "
        /* 时钟回跳：last 明显在未来（超过 TTL，如回跳前写入的 next-run 时间）
         * 按 stale 退休；轻微未来（now < last <= now+TTL）仍按活跃 BUSY，避免
         * 回跳后 marker 永远挡住重启。 */
        + "*) if [ \"$last\" -le \"$((now + " + SYSTEM_SERVER_RESTART_MARKER_TTL_S + "))\" ] "
        + "&& [ $((now - last)) -lt " + SYSTEM_SERVER_RESTART_MARKER_TTL_S + " ]; then echo "
        + RESTART_BUSY_TAG + "; exit 0; fi;; "
        + "esac; "
        /* stale marker 退休必须原子：`rm -f` + noclobber 认领的组合下，B 的 rm 可能
         * 删掉 A 刚创建的 claim（两个都 launch）。mv 抢所有权，输家回 BUSY。 */
        + "if mv -f \"$ALB_RESTART_MARKER\" \"$ALB_RESTART_MARKER.stale.$$\" 2>/dev/null; "
        + "then "
        /* mv 之后必须再读一次搬走的文件：B 的 cat 可能看到旧内容，而 mv 搬走的
         * 是 A 刚认领的新 marker——不复查就会双启动。只有确认内容真的 stale
         * 才继续；否则把文件放回去（marker 已被别的请求重建时保留那份，只删
         * 我们搬走的副本）。搬走的是非数字内容时与上面同一口径按 mtime 判定
         * （stat 失败按未确认处理 → 放回 + BUSY），不冒险双 stop/start。 */
        + "moved=$(cat \"$ALB_RESTART_MARKER.stale.$$\" 2>/dev/null); "
        + "case \"$moved\" in "
        + "''|*[!0-9]*) moved_mtime=$(stat -c %Y \"$ALB_RESTART_MARKER.stale.$$\" 2>/dev/null); "
        + "case \"$moved_mtime\" in ''|*[!0-9]*) confirmed=0;; "
        + "*) if [ \"$moved_mtime\" -le \"$((now + " + SYSTEM_SERVER_RESTART_MARKER_TTL_S + "))\" ] "
        + "&& [ $((now - moved_mtime)) -lt " + SYSTEM_SERVER_RESTART_MARKER_TTL_S + " ]; then confirmed=0; "
        + "else confirmed=1; fi;; esac;; "
        + "*) if [ \"$moved\" -gt \"$((now + " + SYSTEM_SERVER_RESTART_MARKER_TTL_S + "))\" ] "
        + "|| [ $((now - moved)) -ge " + SYSTEM_SERVER_RESTART_MARKER_TTL_S + " ]; then confirmed=1; "
        + "else confirmed=0; fi;; esac; "
        + "if [ \"$confirmed\" != 1 ]; then "
        + "if [ ! -f \"$ALB_RESTART_MARKER\" ]; then "
        + "mv -f \"$ALB_RESTART_MARKER.stale.$$\" \"$ALB_RESTART_MARKER\" 2>/dev/null; "
        + "else rm -f \"$ALB_RESTART_MARKER.stale.$$\"; fi; "
        + "echo " + RESTART_BUSY_TAG + "; exit 0; fi; "
        + "rm -f \"$ALB_RESTART_MARKER.stale.$$\"; "
        + "else echo " + RESTART_BUSY_TAG + "; exit 0; fi; fi; "
        /* 认领必须原子：`> file` 的"判无再写"是 TOCTOU（两个并发请求都看到 marker
         * 不存在就都写 marker、都 launch，重复 stop/start）。子 shell 里 noclobber
         * 让第二个写者直接失败——与上面 stale-marker 的 rm 组合后，并发下最多一个
         * 请求能拿到 marker。 */
        + "if ! ( set -C; echo $now > \"$ALB_RESTART_MARKER\" ) 2>/dev/null; then echo "
        + RESTART_BUSY_TAG + "; exit 0; fi; "
        + "echo restart-pid-before=$pid_before; "
        + "nohup sh -c '" + inner + "' >>\"$ALB_RESTART_LOG\" 2>&1 & "
        + "echo " + RESTART_LAUNCHED_TAG;
  }

  /** 显式重启 system_server 的结果；失败必须带可读原因，不能静默。 */
  public static final class SystemServerRestartResult {
    public final boolean ok;
    public final String detail;
    public final String error;

    SystemServerRestartResult(boolean ok, String detail, String error) {
      this.ok = ok;
      this.detail = detail;
      this.error = error;
    }

    static SystemServerRestartResult success(String detail) {
      return new SystemServerRestartResult(true, detail, null);
    }

    static SystemServerRestartResult fail(String error) {
      return new SystemServerRestartResult(false, null, error);
    }
  }

  /**
   * 显式重启 system_server，让新部署的核心/agent 生效。
   *
   * <p>**只在用户点确认或显式广播 RESTART_SYSTEM_SERVER 时调用**：重启会带走
   * system_server 与所有应用（部分 ROM 可能整机重启/adb 断开），绝不自动触发。
   * 不重启的语义：system_server 继续跑注入时映射的旧库，换核心只影响新启动的
   * 进程，STATUS 会显示 systemServerStale=true。
   */
  /** 规范化部署根路径：去空白、空则回退默认、确保以 '/' 结尾。 */
  static String normalizeRootPath(String rootPath) {
    if (rootPath == null || rootPath.trim().isEmpty()) {
      return "/data/local/tmp/albatross/";
    }
    String p = rootPath.trim();
    return p.endsWith("/") ? p : (p + "/");
  }

  /** 部署根路径：用户配置（去首尾空白），缺省 /data/local/tmp/albatross/。 */
  String getRootPath() {
    return normalizeRootPath(dbHelper.getRootPath());
  }

  public SystemServerRestartResult restartSystemServer() {
    String command = buildRestartSystemServerCommand(getRootPath());
    String output;
    synchronized (RESTART_LOCK) {
      long now = SystemClock.elapsedRealtime();
      if (restartCoolingDown(now, lastSystemServerRestartAtMs)) {
        long remainMs = SYSTEM_SERVER_RESTART_COOLDOWN_MS - (now - lastSystemServerRestartAtMs);
        return SystemServerRestartResult.fail(
            "重启请求过于频繁，请 " + Math.max(1, (remainMs + 999) / 1000) + "s 后再试");
      }
      // 先占位，避免 UI 与广播 executor 同时进入各发一次 stop/start
      lastSystemServerRestartAtMs = now;
    }
    try {
      output = runSuCommand(command);
    } catch (Throwable e) {
      Log.e(TAG, "重启 system_server 失败: " + e, e);
      output = null;
    }
    // stop/start 已在设备端后台排队/执行，映射状态一定会变：无论输出如何都别再用旧缓存
    SystemServerStaleDetector.invalidate();
    SystemServerRestartResult result = parseRestartOutput(output);
    if (!result.ok) {
      synchronized (RESTART_LOCK) {
        // 没有真正发出请求：允许立即重试（不用等 5s 冷却）
        lastSystemServerRestartAtMs = 0;
      }
    }
    return result;
  }

  static SystemServerRestartResult parseRestartOutput(String output) {
    if (output == null) {
      return SystemServerRestartResult.fail(
          "无法执行 root 命令（需要 root 或已连接的服务端）");
    }
    if (output.contains(RESTART_NO_SYSTEM_SERVER_TAG)) {
      return SystemServerRestartResult.fail("system_server 未运行，未发送重启请求");
    }
    if (output.contains(RESTART_NO_PIDOF_TAG)) {
      return SystemServerRestartResult.fail(
          "设备缺少 pidof 命令（toybox/busybox 被裁剪），无法确认 system_server 状态，未发送重启请求");
    }
    if (output.contains(RESTART_NO_DIR_TAG)) {
      return SystemServerRestartResult.fail("部署目录不存在或不可写，未发送重启请求");
    }
    if (output.contains(RESTART_BUSY_TAG)) {
      return SystemServerRestartResult.fail("设备端已有 60s 内的重启请求，已忽略本次");
    }
    if (!output.contains(RESTART_LAUNCHED_TAG)) {
      String tail = output.trim();
      if (tail.length() > 200) {
        tail = tail.substring(tail.length() - 200);
      }
      return SystemServerRestartResult.fail("重启命令未确认启动: " + tail);
    }
    java.util.regex.Matcher matcher =
        java.util.regex.Pattern.compile("restart-pid-before=(\\d+)").matcher(output);
    String pid = matcher.find() ? matcher.group(1) : "?";
    return SystemServerRestartResult.success(
        "system_server 重启已请求(pid=" + pid + ")，stop/start 在设备端后台执行");
  }

  /**
   * 构建服务启动命令
   */
  private List<String> buildStartCommands(ServerInfo serverInfo, String rootPath, boolean launch) {
    String root = normalizeRootPath(rootPath);
    List<String> commands = new ArrayList<>();
    // 创建服务运行目录
    commands.add("mkdir -p " + shellQuote(root));
    // 复制服务文件到目标路径
//    String serverFileName = "albatross_server";
    String libFileName = "libalbatross_base.so";
    String serverPath = serverInfo.getServerPath();
    String serverFileDst = root + "albatross_server";
    commands.add(atomicReplace(serverPath, serverFileDst, "755"));
    String agentPath = serverInfo.getAgentPath();
    commands.add(atomicReplace(serverInfo.getLibPath(), root + libFileName, "644"));
    // 如果有32位库文件，也进行复制
    if (serverInfo.isSupport32Bit() && serverInfo.getLib32Path() != null) {
      commands.add("mkdir -p " + shellQuote(root + "32bit/"));
      commands.add(atomicReplace(serverInfo.getLib32Path(), root + "32bit/" + libFileName, "644"));
    }
    String appAgentPath = root + "app_agent.dex";
    String systemAgent = root + "system_server.dex";
    commands.add(atomicReplace(agentPath + "/app_agent.dex", appAgentPath, "444"));
    commands.add(atomicReplace(agentPath + "/system_server.dex", systemAgent, "444"));
    String SERVER_ADDRESS = ConfigManager.getInstance(context).getServerAddress();
    if (launch) {
      // 设置LD_LIBRARY_PATH，确保能找到库文件
      commands.add("export LD_LIBRARY_PATH=" + shellQuote(root) + ":$LD_LIBRARY_PATH");
      // 启动服务（后台运行）
      commands.add("nohup " + shellQuote(serverFileDst) + " " + shellQuote(SERVER_ADDRESS)
          + " >" + shellQuote(root + "albatross_manager.log") + " 2>&1 &");
    } else {
      commands.add("echo success");
    }
    commands.add("exit");
    return commands;
  }

  /**
   * 启动服务（使用当前选中的版本）
   */
  public boolean startServer() {
    if (isServerRunning) {
      Log.i(TAG, "服务已在运行中");
      return true;
    }
    long connectStart = SystemClock.elapsedRealtime();
    if (connectToRunningServer()) {
      isServerRunning = true;
      lastStartCostMs = SystemClock.elapsedRealtime() - connectStart;
      // 连的是既有实例：它可能刚被别的会话部署过新核心，映射状态要重新探测
      SystemServerStaleDetector.invalidate();
      Log.i(TAG, "服务已在运行，直接连接成功，耗时:" + lastStartCostMs + "ms");
      return true;
    }
    if (!isDeviceRooted()) {
      Log.e(TAG, "未获取Root权限，无法启动服务");
      showToast(context.getString(R.string.server_no_root));
      return false;
    }
    String suPath = configManager.getSuFilePath();
    // 获取当前选中的服务版本信息
    ServerInfo currentServer = dbHelper.getCurrentServerInfo();
    if (currentServer == null) {
      Log.e(TAG, "未找到当前服务版本信息");
      showToast(context.getString(R.string.server_not_found));
      return false;
    }
    // 获取Root路径配置（统一规范化）
    String rootPath = getRootPath();
    Process suProcess = null;
    lastStartError = null;
    lastStartCostMs = 0;
    try {
      List<String> commands = buildStartCommands(currentServer, rootPath, true);
      // 使用交互式SU启动服务
      suProcess = Runtime.getRuntime().exec(suPath);
      DataOutputStream outputStream = new DataOutputStream(suProcess.getOutputStream());
      // 命令可能在复制文件时失败，其输出用于启动失败时定位问题
      StringBuilder suOutput = new StringBuilder();
      startOutputReaders(suProcess, suOutput);
      // 执行所有命令
      for (String cmd : commands) {
        outputStream.writeBytes(cmd + "\n");
        outputStream.flush();
      }
      // 命令写入后立即开始探测，服务就绪即刻返回，不再固定等待
      if (waitForServer()) {
        isServerRunning = true;
        // buildStartCommands 可能刚把被 system_server 映射的库 rename 替换掉
        SystemServerStaleDetector.invalidate();
        Log.i(TAG, "服务启动成功, 版本: " + currentServer.getVersion() + ", 耗时:" + lastStartCostMs + "ms");
        showToast(context.getString(R.string.server_start_success_cost,
            currentServer.getVersion(), lastStartCostMs / 1000f));
        serverProcess = suProcess;
        return true;
      }
      lastStartError = buildFailureReason(rootPath, suOutput.toString());
      Log.e(TAG, "服务启动失败:" + lastStartError);
      showToast(context.getString(R.string.server_start_failed_reason, lastStartError));
      return false;
    } catch (Throwable e) {
      lastStartError = e.toString();
      Log.e(TAG, "服务启动异常: " + e.getMessage(), e);
      showToast(context.getString(R.string.server_start_exception_format, e.getMessage()));
      if (suProcess != null) {
        startOutputReaders(suProcess, null);
      }
      return false;
    }
  }

  /**
   * 尝试连接已经在运行的服务端（Magisk 模块开机拉起，或上次会话遗留的实例）。
   * 连上后特权命令都走服务端 shell，Manager 自己不需要 su/root 授权。
   */
  private boolean connectToRunningServer() {
    try {
      /* 先加载核心再看连接：PluginDelegate/PluginConnection 引用了 agent dex 的类，
       * 未 patchClassLoader 时先碰它们会让 PluginConnection 初始化失败并被永久
       * 钉成 erroneous（Manager 被系统回收后由广播拉起就是这个顺序）。instance
       * 只可能在 CoreBootstrap.load 里创建，所以"已连接"必然意味着核心已加载，
       * 这里换序不会多加载。 */
      if (!CoreBootstrap.isCoreLoaded()) {
        // 加载核心只读 App 私有目录（dex + so），不需要 root
        CoreBootstrap.Result result = CoreBootstrap.load(context);
        if (!result.ok) {
          Log.w(TAG, "连接运行中服务前加载核心失败: " + result.error);
          return false;
        }
      }
      if (PluginDelegate.isServerRunning()) {
        return true;
      }
      return PluginDelegate.ensureConnected(dbHelper, context);
    } catch (Throwable e) {
      Log.w(TAG, "连接运行中服务失败: " + e);
      return false;
    }
  }

  /**
   * 轮询等待服务就绪。连接失败会立刻返回（socket 不存在/拒绝），所以这里可以密集探测，
   * 正常情况下服务就绪后几十毫秒内即可返回。
   */
  private boolean waitForServer() {
    long start = SystemClock.elapsedRealtime();
    long interval = PROBE_FIRST_INTERVAL_MS;
    boolean aliveChecked = false;
    while (true) {
      if (PluginDelegate.checkIsRunning(dbHelper, context)) {
        lastStartCostMs = SystemClock.elapsedRealtime() - start;
        return true;
      }
      long elapsed = SystemClock.elapsedRealtime() - start;
      if (elapsed >= START_TIMEOUT_MS) {
        lastStartCostMs = elapsed;
        return false;
      }
      if (!aliveChecked && elapsed >= ALIVE_CHECK_AFTER_MS && !isServerProcessAlive()) {
        // 进程已经不在了，再等下去也不会起来
        lastStartCostMs = elapsed;
        return false;
      }
      aliveChecked = true;
      try {
        Thread.sleep(Math.min(interval, START_TIMEOUT_MS - elapsed));
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return false;
      }
      interval = Math.min(interval * 3 / 2, PROBE_MAX_INTERVAL_MS);
    }
  }

  /**
   * 服务进程是否存活，用于启动失败时提前结束等待
   */
  private boolean isServerProcessAlive() {
    // 判断不了时按存活处理，避免误判导致提前失败
    String result = execSuCommand("pidof albatross_server");
    if (result == null) {
      return true;
    }
    // pidof 输出的是 pid 列表，su 可能把提示信息混在输出里，只认其中的数字
    return PID_PATTERN.matcher(result).find();
  }

  /**
   * 启动失败的原因：su 的输出与服务日志尾部
   */
  private String buildFailureReason(String rootPath, String suOutput) {
    StringBuilder reason = new StringBuilder();
    String root = normalizeRootPath(rootPath);
    String log = execSuCommand("tail -c 1500 " + shellQuote(root + "albatross_manager.log"));
    if (log != null && log.trim().length() > 0) {
      reason.append(log.trim());
    }
    if (suOutput != null && suOutput.trim().length() > 0) {
      if (reason.length() > 0) {
        reason.append('\n');
      }
      reason.append(suOutput.trim());
    }
    if (reason.length() == 0) {
      reason.append(context.getString(R.string.server_start_no_output));
    }
    return reason.length() > 600 ? reason.substring(reason.length() - 600) : reason.toString();
  }

  /**
   * 用 su 执行一条命令并返回输出，失败或超时返回 null。
   * 只在服务端不可用时作为兜底；正常优先走 {@link #runSuCommand} 的服务端 shell。
   */
  private String execSuCommand(String command) {
    String suPath = configManager.getSuFilePath();
    if (suPath == null) {
      return null;
    }
    Process process = null;
    try {
      process = new ProcessBuilder(suPath, "-c", command)
          .redirectErrorStream(true)
          .start();
      // su 可能因为没有授权而一直等待，不能无限等下去
      if (!process.waitFor(SU_COMMAND_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
        Log.w(TAG, "命令执行超时:" + command);
        return null;
      }
      // 进程已退出，此时读取输出不会阻塞
      StringBuilder output = new StringBuilder();
      try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
        String line;
        while ((line = reader.readLine()) != null) {
          output.append(line).append('\n');
        }
      }
      return output.toString();
    } catch (Throwable e) {
      Log.w(TAG, "执行命令失败:" + command, e);
      return null;
    } finally {
      if (process != null) {
        process.destroy();
      }
    }
  }

  /**
   * 已连接的服务端连接。服务端以 root 运行，特权命令直接走它的 shell RPC，
   * Manager 自己不需要 su。未连接时只在核心已加载的情况下重连一次。
   */
  private synchronized PluginDelegate serverDelegate() {
    PluginDelegate delegate = PluginDelegate.get();
    if (delegate != null) {
      return delegate;
    }
    if (!CoreBootstrap.isCoreLoaded()) {
      return null;
    }
    try {
      if (PluginDelegate.ensureConnected(dbHelper, context)) {
        return PluginDelegate.get();
      }
    } catch (Throwable e) {
      Log.w(TAG, "重连服务端失败: " + e);
    }
    return null;
  }

  /** 服务端是否已连接（连上后可用它的 root shell，不再需要 Manager 自己的 su） */
  public boolean isServerShellAvailable() {
    try {
      return PluginDelegate.isServerRunning();
    } catch (Throwable e) {
      return false;
    }
  }

  /** 合并服务端 shell 的 stdout/stderr；su 路径本来就是合并输出，保持语义一致 */
  private static String shellOutput(ShellExecResult result) {
    StringBuilder output = new StringBuilder();
    if (result.stdout != null) {
      output.append(result.stdout);
    }
    if (result.stderr != null && result.stderr.length() > 0) {
      if (output.length() > 0 && output.charAt(output.length() - 1) != '\n') {
        output.append('\n');
      }
      output.append(result.stderr);
    }
    return output.toString();
  }

  /**
   * 服务上次启动耗时(ms)，未启动过或正在启动时为 0
   */
  public long getLastStartCostMs() {
    return lastStartCostMs;
  }

  /**
   * 执行一条需要 root 的命令：已连上服务端时走服务端 shell RPC（Manager 不需要 root），
   * 连不上时才退回本机 su。失败或超时返回 null。
   */
  public String runSuCommand(String command) {
    PluginDelegate delegate = serverDelegate();
    if (delegate != null) {
      ShellExecResult result = delegate.execShell(command);
      if (result != null) {
        Log.d(TAG, "服务端 shell: " + command + " -> exit " + result.exitCode);
        return shellOutput(result);
      }
      Log.w(TAG, "服务端 shell 无结果: " + command);
      if (PluginDelegate.get() != null) {
        // 连接还在但不通：不要为同一条命令再弹一次 su 授权框
        return null;
      }
      // 连接已断，退回本机 su
    }
    return execSuCommand(command);
  }

  /**
   * 执行一条需要 root 的命令，成功(退出码 0)返回 true。服务端优先，本机 su 兜底。
   */
  public boolean runSuChecked(String command) {
    PluginDelegate delegate = serverDelegate();
    if (delegate != null) {
      ShellExecResult result = delegate.execShell(command);
      if (result != null) {
        if (result.exitCode != 0) {
          Log.e(TAG, "服务端 shell 退出码 " + result.exitCode + ": " + command +
              " -> " + shellOutput(result));
        }
        return result.exitCode == 0;
      }
      Log.e(TAG, "服务端 shell 执行失败: " + command);
      if (PluginDelegate.get() != null) {
        return false;
      }
      // 连接已断，落到下面的本机 su 兜底
    }
    String suPath = configManager.getSuFilePath();
    if (suPath == null) {
      // 没有连接服务端时才自动探测 su（探测本身可能触发一次授权框）
      if (!isDeviceRooted()) {
        Log.e(TAG, "未配置su文件且没有可用服务端，无法执行: " + command);
        return false;
      }
      suPath = configManager.getSuFilePath();
      if (suPath == null) {
        return false;
      }
    }
    String result = execSuCommand(command + " && echo " + SU_SUCCESS_TAG);
    boolean ok = result != null && result.contains(SU_SUCCESS_TAG);
    if (!ok) {
      Log.e(TAG, "su 执行失败: " + command + " -> " + result);
    }
    return ok;
  }

  /**
   * 安装/覆盖安装一个 apk：优先让已连接的服务端（root）执行 pm install，
   * 没有服务端时才用本机 su。
   */
  public boolean installPackage(String apkPath) {
    PluginDelegate delegate = serverDelegate();
    if (delegate != null) {
      ShellExecResult result = delegate.execShell("pm install -r " + apkPath);
      if (result != null) {
        String output = shellOutput(result);
        boolean ok = result.exitCode == 0 && output.contains("Success");
        Log.i(TAG, "服务端 pm install " + apkPath + " -> " + (ok ? "success" : output));
        return ok;
      }
      Log.e(TAG, "服务端 pm install 无结果: " + apkPath);
      if (PluginDelegate.get() != null) {
        return false;
      }
      // 连接已断，落到下面的本机 su 兜底
    }
    if (!isDeviceRooted()) {
      Log.e(TAG, "未获取Root权限，无法安装: " + apkPath);
      return false;
    }
    String result = execSuCommand("pm install -r " + apkPath);
    boolean ok = result != null && result.contains("Success");
    Log.i(TAG, "pm install " + apkPath + " -> " + (ok ? "success" : String.valueOf(result)));
    return ok;
  }

  public boolean installServer() {
    // 检查Root权限
    if (!isDeviceRooted()) {
      Log.e(TAG, "未获取Root权限，无法启动服务");
      showToast(context.getString(R.string.server_no_root));
      return false;
    }
    String suPath = configManager.getSuFilePath();
    // 获取当前选中的服务版本信息
    ServerInfo currentServer = dbHelper.getCurrentServerInfo();
    if (currentServer == null) {
      Log.e(TAG, "未找到当前服务版本信息");
      showToast(context.getString(R.string.server_not_found));
      return false;
    }
    // 获取Root路径配置（统一规范化）
    String rootPath = getRootPath();
    try {
      List<String> commands = buildStartCommands(currentServer, rootPath, false);
      // 使用交互式SU启动服务
      Process suProcess = Runtime.getRuntime().exec(suPath);
      DataOutputStream outputStream = new DataOutputStream(suProcess.getOutputStream());
      // 执行所有命令
      for (String cmd : commands) {
        outputStream.writeBytes(cmd + "\n");
        outputStream.flush();
      }
      int code = suProcess.waitFor();
      try (BufferedReader reader = new BufferedReader(new InputStreamReader(suProcess.getInputStream()))) {
        String bytesRead;
        while ((bytesRead = reader.readLine()) != null) {
          if (bytesRead.contains("success"))
            return true;
        }
      }
      return false;
    } catch (Throwable e) {
      Log.e(TAG, "服务启动异常: " + e.getMessage(), e);
      showToast(context.getString(R.string.server_start_error));
      return false;
    }
  }

  /**
   * 检查服务是否正在运行
   */
  public boolean checkServerRunning() {
    isServerRunning = PluginDelegate.isServerRunning();
    return isServerRunning;
//    try {
//      Process process = Runtime.getRuntime().exec(configManager.getSuFilePath() + " -c pidof albatross_server");
//      // 读取输出
//      process.waitFor();
//      try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
//        String bytesRead = reader.readLine();
//        if (bytesRead == null || bytesRead.length() < 2)
//          return false;
//        return Integer.parseInt(bytesRead) > 0; // 有输出表示进程存在
//      }
//    } catch (IOException | InterruptedException e) {
//      Log.e(TAG, "检查服务状态异常: " + e.getMessage(), e);
//      return false;
//    }
  }


  /**
   * 停止服务
   */
  public boolean stopServer() {
    if (!isServerRunning) {
      // 可能只是还没做过连接检查：先连一次已在运行的服务端（不启动它），
      // 连上后用 RPC 停止，Manager 不需要本机 root。
      isServerRunning = connectToRunningServer();
    }
    if (!isServerRunning) {
      Log.i(TAG, "服务未在运行");
      return true;
    }
    try {
      // 优先让服务自己退出，失败时兜底 kill
      if (!PluginDelegate.stopServer()) {
        Log.w(TAG, "RPC 停止失败，改用 kill");
        execSuCommand("kill $(pidof albatross_server)");
      }
      if (waitForServerStopped()) {
        isServerRunning = false;
        if (serverProcess != null) {
          serverProcess.destroy();
          serverProcess = null;
        }
        Log.i(TAG, "服务已停止");
        showToast(context.getString(R.string.server_stopped));
        return true;
      }
      Log.e(TAG, "服务停止失败，进程仍然存在");
      showToast(context.getString(R.string.server_stop_error));
      return false;
    } catch (Throwable e) {
      Log.e(TAG, "停止服务器异常: " + e.getMessage(), e);
      showToast(context.getString(R.string.server_stop_error));
      return false;
    }
  }

  /**
   * 确认服务进程已经退出，避免界面显示与实际状态不一致
   */
  private boolean waitForServerStopped() {
    for (int i = 0; i < 3; i++) {
      String result = execSuCommand("pidof albatross_server");
      // 查不到进程、或者查询本身失败（su 无响应），都按已停止处理，停止请求已经发出去了
      if (result == null || !PID_PATTERN.matcher(result).find()) {
        return true;
      }
      try {
        Thread.sleep(150);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return false;
      }
    }
    return false;
  }


  /**
   * 读取进程输出的线程
   */
  private void startOutputReaders(Process process) {
    startOutputReaders(process, null);
  }

  /**
   * 读取进程输出，sink 不为空时把输出保存下来（启动失败时用于定位问题）
   */
  private void startOutputReaders(Process process, StringBuilder sink) {
    // 读取标准输出
    new Thread(() -> {
      try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
        String line;
        while ((line = reader.readLine()) != null) {
          Log.d(TAG, "Server输出: " + line);
          appendOutput(sink, line);
          // 可以在这里处理服务器输出
        }
      } catch (IOException e) {
        Log.e(TAG, "读取Server输出失败: " + e.getMessage());
      }
    }).start();
    // 读取错误输出
    new Thread(() -> {
      try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getErrorStream()))) {
        String line;
        while ((line = reader.readLine()) != null) {
          Log.e(TAG, "Server错误: " + line);
          appendOutput(sink, line);
          // 可以在这里处理服务器错误
        }
      } catch (IOException e) {
        Log.e(TAG, "读取Server错误输出失败: " + e.getMessage());
      }
    }).start();
  }

  private static void appendOutput(StringBuilder sink, String line) {
    if (sink == null) {
      return;
    }
    synchronized (sink) {
      if (sink.length() < MAX_CAPTURED_OUTPUT) {
        sink.append(line).append('\n');
      }
    }
  }

  /**
   * 检查设备是否已 root。
   * <p>
   * 候选 su **必须真的可用**才算数：先 `su -v` 快速判别（由 su 客户端本地应答，不触发授权弹窗，
   * 顺手排除 userdebug 的假 su 以及 SELinux 下不可执行的路径），都不行再 `su -c id` 真探测一次
   * （MagiskSU 首次会弹授权框，授权成功后以后都走快速路径）。
   * 只判"文件存在"是不够的——旧逻辑会把 /system/xbin/su 这种假 su 存下来，后面所有 su 调用都失败。
   */
  public boolean isDeviceRooted() {
    List<String> candidates = suCandidates();
    for (String path : candidates) {
      if (isSuVersionOk(path)) {
        rememberSuPath(path);
        return true;
      }
    }
    for (String path : candidates) {
      if (isSuIdOk(path)) {
        rememberSuPath(path);
        return true;
      }
    }
    String found = whichSu();
    if (isSuVersionOk(found) || isSuIdOk(found)) {
      rememberSuPath(found);
      return true;
    }
    Log.w(TAG, "没有找到可用的 su（候选都试过：" + candidates + "）");
    return false;
  }

  /** 候选顺序：已配置的路径 > 内置候选（去重） */
  private List<String> suCandidates() {
    List<String> list = new ArrayList<>();
    String configured = configManager.getSuFilePath();
    if (configured != null && !configured.isEmpty()) {
      list.add(configured);
    }
    for (String path : SU_CANDIDATES) {
      if (!list.contains(path)) {
        list.add(path);
      }
    }
    return list;
  }

  private void rememberSuPath(String path) {
    if (path != null && !path.equals(configManager.getSuFilePath())) {
      configManager.saveSuFilePath(path);
    }
  }

  /** `su -v` 有版本串输出且退出码 0 → 是可用的 su（MagiskSU/KernelSU 等） */
  private boolean isSuVersionOk(String suPath) {
    if (!isExecutablePath(suPath)) {
      return false;
    }
    String out = runSuProbe(suPath, SU_PROBE_FAST_TIMEOUT_MS, "-v");
    return out != null && !out.trim().isEmpty();
  }

  /** `su -c id` 能拿到 uid=0 → 真能用（可能弹一次授权框） */
  private boolean isSuIdOk(String suPath) {
    if (!isExecutablePath(suPath)) {
      return false;
    }
    String out = runSuProbe(suPath, SU_PROBE_DEEP_TIMEOUT_MS, "-c", "id");
    return out != null && out.contains("uid=0");
  }

  private boolean isExecutablePath(String path) {
    if (path == null || path.isEmpty()) {
      return false;
    }
    File file = new File(path);
    return file.exists() && file.canExecute();
  }

  /** 跑一条 su 探测命令；超时/异常返回 null（探测只用于判可用性，失败不当异常往上抛） */
  private String runSuProbe(String suPath, long timeoutMs, String... args) {
    List<String> command = new ArrayList<>();
    command.add(suPath);
    for (String arg : args) {
      command.add(arg);
    }
    Process process = null;
    try {
      process = new ProcessBuilder(command).redirectErrorStream(true).start();
      if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
        Log.d(TAG, "su 探测超时: " + suPath);
        return null;
      }
      // 进程已退出，此时读取输出不会阻塞
      StringBuilder output = new StringBuilder();
      try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
        String line;
        while ((line = reader.readLine()) != null) {
          output.append(line).append('\n');
        }
      }
      return output.toString();
    } catch (Throwable e) {
      Log.d(TAG, "su 探测失败: " + suPath + " -> " + e.getMessage());
      return null;
    } finally {
      if (process != null) {
        process.destroy();
      }
    }
  }

  private String whichSu() {
    try {
      Process process = Runtime.getRuntime().exec(new String[]{"/system/bin/sh", "-c", "which su"});
      BufferedReader in = new BufferedReader(new InputStreamReader(process.getInputStream()));
      String line = in.readLine();
      return line == null ? null : line.trim();
    } catch (IOException e) {
      Log.d(TAG, "检查su命令失败: " + e.getMessage());
      return null;
    }
  }

  /**
   * 显示Toast消息
   */
  private void showToast(String message) {
    // 判断当前线程是否为主线程
    if (Looper.myLooper() == Looper.getMainLooper()) {
      // 已经在主线程，直接显示Toast
      Toast.makeText(context, message, Toast.LENGTH_SHORT).show();
    } else {
      // 不在主线程，通过Handler切换到主线程
      new Handler(Looper.getMainLooper()).post(() -> {
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show();
      });
    }
  }


}
