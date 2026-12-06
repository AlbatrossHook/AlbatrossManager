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
import android.os.SystemClock;
import android.util.Log;

/**
 * 检测 system_server 是否还映射着“已被替换”的 libalbatross_base.so。
 *
 * <p>换核心时部署路径用 rename 替换（见 {@link ServerManager#atomicReplace}），
 * 旧 inode 不会被截断，但 system_server **不会热重载**库/agent：它继续跑注入时
 * 的旧 inode，直到 system_server 重启。判据就是 /proc/&lt;pid&gt;/maps 里
 * libalbatross_base.so 的行尾带 {@code (deleted)}——路径已不指向该 inode。
 *
 * <p>只读 maps，不做注入；没有 system_server、没注入过、或者部署内容相同
 * （{@code cmp} 跳过，inode 没换）时都返回 stale=false，避免误报。
 *
 * <p>检测需要 root（已连接的服务端 shell 或本机 su）。探测结果在
 * {@link #CACHE_TTL_MS} 内复用，避免 STATUS/界面每条动作都读一遍 maps；
 * 部署核心、启动服务和重启 system_server 后调用 {@link #invalidate()}。
 */
public final class SystemServerStaleDetector {

  private static final String TAG = "SystemServerStale";
  /**
   * 与 system_server 映射替换相关的最小探测：只输出 pid + 匹配到的 maps 行。
   * grep 用部署路径精确匹配——裸匹配 'libalbatross_base.so' 会把别目录的同名
   * 库（app32 安装目录、albatross-verify 副本等）的段也算进来，误报 stale。
   */
  static String buildProbeCommand(String... deployedLibPaths) {
    StringBuilder grep = new StringBuilder("grep -F");
    int pathCount = 0;
    if (deployedLibPaths != null) {
      for (String path : deployedLibPaths) {
        if (path != null && !path.isEmpty()) {
          grep.append(" -e ").append(ServerManager.shellQuote(path));
          pathCount++;
        }
      }
    }
    if (pathCount == 0) {
      return "echo " + PROBE_UNSUPPORTED;
    }
    /* pidof/grep 缺失或被裁（部分厂商 ROM）以及 grep 异常退出（rc!=0 && rc!=1，
     * 如 127 命令不存在、2 参数/读 maps 失败）时原来会落到空匹配 → stale=false，
     * 那正是 fail-open。这里前置检查 pidof 与 grep，并在 grep 后检查退出码：
     * 仅 0（命中）与 1（正常未命中）视为有效结果，其余显式报 PROBE_UNSUPPORTED /
     * PROBE_FAILED，调用方记 unknown。 */
    return "command -v pidof >/dev/null 2>&1 && command -v grep >/dev/null 2>&1 "
        + "|| { echo " + PROBE_UNSUPPORTED + "; exit 0; }; "
        + "set -- $(pidof system_server); pid=$1; "
        + "if [ -z \"$pid\" ]; then echo NO_SYSTEM_SERVER; "
        + "else echo \"pid=$pid\"; "
        + "if [ -r /proc/$pid/maps ]; then " + grep + " /proc/$pid/maps 2>/dev/null; "
        + "rc=$?; "
        + "if [ \"$rc\" -ne 0 ] && [ \"$rc\" -ne 1 ]; then echo " + PROBE_FAILED + ":$rc; fi; "
        + "else echo MAPS_UNREADABLE; fi; fi";
  }

  /**
   * 部署路径 + canonical 路径（rootPath 可能是符号链接；/proc/&lt;pid&gt;/maps 打印的是
   * 解析后的 dentry 路径）。两处都 grep，避免 symlink rootPath 下永远 matched=0 被
   * 当成"确认干净"。
   */
  static String[] probePaths(Context context) {
    String deployed = deployedLibPath(context);
    String canonical = deployed;
    try {
      canonical = new java.io.File(deployed).getCanonicalPath();
    } catch (Throwable ignore) {
      // 取不到 canonical：保留部署路径，行为退回旧口径
    }
    return canonical.equals(deployed) ? new String[]{deployed} : new String[]{deployed, canonical};
  }

  /** 部署路径下的 base 库全路径（rootPath 可不带尾斜杠）。 */
  static String deployedLibPath(Context context) {
    String base = ServerManager.getInstance(context).getRootPath();
    return (base.endsWith("/") ? base : base + "/") + LIB_NAME;
  }
  static final String NO_SYSTEM_SERVER = "NO_SYSTEM_SERVER";
  /** 探测工具缺失（如 pidof/grep 被裁）：不能据此判"确认不 stale"。 */
  static final String PROBE_UNSUPPORTED = "PROBE_UNSUPPORTED";
  /** grep 异常退出（rc!=0 && rc!=1，如 127/2）：不能把空输出当成"确认不 stale"。 */
  static final String PROBE_FAILED = "PROBE_FAILED";
  static final String MAPS_UNREADABLE = "MAPS_UNREADABLE";
  private static final String LIB_NAME = "libalbatross_base.so";
  private static final String DELETED_SUFFIX = "(deleted)";
  /** 缓存窗口：STATUS 可能被脚本高频调用，避免每次都 fork 一个 root shell。 */
  static final long CACHE_TTL_MS = 5000L;

  private static final Object CACHE_LOCK = new Object();
  private static Result cachedResult;
  private static long cachedAtElapsedMs;

  private SystemServerStaleDetector() {
  }

  /**
   * 一次检测的结果。checked=false 表示没能拿到结果（没有 root/服务端、su 超时、
   * 输出不认识等），此时 stale 恒为 false，调用方不能把它当成“已确认不 stale”。
   */
  public static final class Result {
    public final boolean checked;
    public final boolean systemServerPresent;
    public final int pid;
    public final int mappedSegments;
    public final int staleSegments;
    public final long checkedAtMs;
    public final String raw;

    Result(boolean checked, boolean systemServerPresent, int pid, int mappedSegments,
           int staleSegments, long checkedAtMs, String raw) {
      this.checked = checked;
      this.systemServerPresent = systemServerPresent;
      this.pid = pid;
      this.mappedSegments = mappedSegments;
      this.staleSegments = staleSegments;
      this.checkedAtMs = checkedAtMs;
      this.raw = raw;
    }

    /** true 仅当确实看到“已替换的库仍被映射”的段。 */
    public boolean isStale() {
      return checked && systemServerPresent && staleSegments > 0;
    }

    static Result unavailable(String raw, long nowMs) {
      return new Result(false, false, -1, 0, 0, nowMs, raw);
    }
  }

  /**
   * 读取（或返回缓存中的）system_server 映射状态。
   *
   * @param force true 时跳过缓存（部署/启动/重启动作后使用）
   */
  public static Result check(Context context, boolean force) {
    synchronized (CACHE_LOCK) {
      if (!force && cachedResult != null
          && SystemClock.elapsedRealtime() - cachedAtElapsedMs < CACHE_TTL_MS) {
        return cachedResult;
      }
    }
    Result result;
    try {
      String output = ServerManager.getInstance(context).runSuCommand(
          buildProbeCommand(probePaths(context)));
      result = parseProbeOutput(output, System.currentTimeMillis());
    } catch (Throwable e) {
      Log.w(TAG, "检测 system_server 映射失败: " + e);
      result = Result.unavailable(String.valueOf(e), System.currentTimeMillis());
    }
    synchronized (CACHE_LOCK) {
      cachedResult = result;
      cachedAtElapsedMs = SystemClock.elapsedRealtime();
    }
    return result;
  }

  /** 丢弃缓存；部署新核心、启动服务、请求重启 system_server 后调用。 */
  public static void invalidate() {
    synchronized (CACHE_LOCK) {
      cachedResult = null;
    }
  }

  /**
   * 解析探测输出：首行 {@code pid=<n>} 或 {@code NO_SYSTEM_SERVER}，后面是
   * grep 出来的 maps 行（可能为空）。su 的授权提示等噪声行直接忽略。
   */
  static Result parseProbeOutput(String output, long nowMs) {
    if (output == null) {
      return Result.unavailable(null, nowMs);
    }
    boolean sawNoSystemServer = false;
    boolean probeUnsupported = false;
    boolean probeFailed = false;
    boolean mapsUnreadable = false;
    boolean sawPid = false;
    int pid = -1;
    int mapped = 0;
    int stale = 0;
    for (String rawLine : output.split("\n")) {
      String line = rawLine.trim();
      if (line.isEmpty()) {
        continue;
      }
      if (line.equals(PROBE_UNSUPPORTED)) {
        probeUnsupported = true;
        continue;
      }
      if (line.equals(PROBE_FAILED) || line.startsWith(PROBE_FAILED + ":")) {
        probeFailed = true;
        continue;
      }
      if (line.equals(NO_SYSTEM_SERVER)) {
        sawNoSystemServer = true;
        continue;
      }
      if (line.equals(MAPS_UNREADABLE)) {
        mapsUnreadable = true;
        continue;
      }
      if (line.startsWith("pid=")) {
        try {
          pid = Integer.parseInt(line.substring("pid=".length()).trim());
          sawPid = true;
        } catch (NumberFormatException ignore) {
          // 噪声行，保持“未解析到 pid”
        }
        continue;
      }
      if (line.contains(LIB_NAME)) {
        mapped++;
        if (line.endsWith(DELETED_SUFFIX)) {
          stale++;
        }
      }
    }
    if (probeUnsupported || probeFailed) {
      // 工具缺失或 grep 异常退出 ≠ 确认干净：记 unknown，不能报"确认干净"
      return Result.unavailable(output, nowMs);
    }
    if (sawNoSystemServer) {
      return new Result(true, false, -1, 0, 0, nowMs, output);
    }
    if (mapsUnreadable || !sawPid) {
      // su 无响应、权限拒绝、maps 读不了：不能据此判断 stale=false 是“确认过”
      return Result.unavailable(output, nowMs);
    }
    return new Result(true, true, pid, mapped, stale, nowMs, output);
  }

  /**
   * systemServerStale 字段值的三态口径：checked=false 时输出 "unknown"——
   * 探测失败与"确认过不 stale"不能都报 false，false 会让调用方/排障按
   * "映射干净"处理，把探测失败伪装成健康。STATUS 与各 action 返回值
   * （LOAD_CORE/START_SERVER 也带 systemServerStale）必须走同一口径。
   */
  public static String staleFieldValue(Result value) {
    if (value == null || !value.checked) {
      return "unknown";
    }
    return value.isStale() ? "true" : "false";
  }

  /**
   * 把检测结果追加到 STATUS 返回串末尾。字段必须保持无逗号/空格，runner 用
   * sed 按 key= 提取；新字段一律追加在最后，不改动既有字段顺序。
   */
  public static void appendStatusFields(StringBuilder builder, Result result) {
    Result value = result == null ? Result.unavailable(null, 0) : result;
    builder.append(", systemServerStale=").append(staleFieldValue(value));
    builder.append(", systemServerPid=").append(value.pid);
    builder.append(", systemServerMapped=").append(value.mappedSegments);
    builder.append(", systemServerStaleSegments=").append(value.staleSegments);
  }
}
