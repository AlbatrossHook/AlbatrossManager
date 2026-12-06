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
package qing.albatross.manager.plugin;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.util.Log;
import android.widget.Toast;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import qing.albatross.core.Albatross;
import qing.albatross.manager.client.Const;
import qing.albatross.manager.client.DisconnectException;
import qing.albatross.manager.client.ShellExecResult;
import qing.albatross.manager.data.ConfigManager;
import qing.albatross.manager.data.Plugin;
import qing.albatross.manager.data.PluginDatabaseHelper;
import qing.albatross.manager.data.PluginRuleDatabaseHelper;
import qing.albatross.manager.data.ServerDatabaseHelper;
import qing.albatross.manager.utils.RuntimeOptions;

public final class PluginDelegate {

  private static final String TAG = "PluginDelegate";
  public static final byte DEX_LOAD_SUCCESS = 20;
  /* RPC 客户端没有可配的 socket 读超时：服务端卡死/重启窗口里 stopServer、
   * pushFlags 会无限期阻塞，Manager 的单线程命令执行器随之永久卡住，调用方
   * 只能等 60~90s 超时后杀进程（表现成 SET_OPTION/SELECT_CORE 超时、Manager
   * 被重启）。看门狗把单次 RPC 限制在 10s；超时先 close 连接打断阻塞读。 */
  private static final ExecutorService RPC_GUARD = Executors.newCachedThreadPool(r -> {
    Thread t = new Thread(r, "plugin-rpc-guard");
    t.setDaemon(true);
    return t;
  });
  private static final long RPC_TIMEOUT_MS = 10000L;
  /**
   * 注入结果复核的**基础**预算：重连（若干本地 unix socket RPC）+ 两次查询，正常在
   * 百毫秒级。会跑插件探针时，{@link #verifyInjected} 的外层预算在此基础上再加探针
   * 预算（见 {@link #verifyBudgetMs}）——外层把整个复核（含探针）包在一起计时，
   * 预算不够会先于探针打断它，还会顺带把健康连接拆掉。
   */
  private static final long VERIFY_TIMEOUT_MS = 6000L;
  /**
   * 插件加载探针预算：探针要排在目标进程里"那次没回来的加载"之后（agent 的 RPC
   * 串行处理），所以比基础预算宽。根服务侧对目标进程的转发超时现在是
   * 30s（loadDexTimeout），这里给 12s：要么很快拿到明确结论（已加载/明确失败），
   * 要么按"未确认"收尾——绝不能把 Manager 一次动作拖过上层 60s 的预算。
   */
  private static final long VERIFY_PROBE_TIMEOUT_MS = 12000L;
  /** 连接存活探测预算：健康连接上一次 get_tid 是微秒级，超时说明连接/服务端有问题。 */
  private static final long ALIVE_PROBE_TIMEOUT_MS = 3000L;

  /**
   * 复核的外层预算（包住"查询 + 探针"整体）。探针可能跑时必须 ≥ 探针预算，否则
   * 外层 future 先超时、cancel 打断内层探针，"排队等加载"的核心场景全部塌缩成
   * VERIFY_UNKNOWN（2026-11-14 审核 P1 的形态）。总链预算（根服务转发 30s +
   * 存活探测 3s + 复核 18s ≈ 51s）仍收在上层 60s 内——由单测结构断言钉住。
   */
  static long verifyBudgetMs(boolean probeMayRun) {
    return probeMayRun ? VERIFY_TIMEOUT_MS + VERIFY_PROBE_TIMEOUT_MS : VERIFY_TIMEOUT_MS;
  }
  PluginConnection connection;
  boolean isLsposedInjected;
  /* 与 PluginConnection.instance 同一族：写入发生在命令执行器/UI 线程（checkIsRunning、
   * disconnection），读取来自任意线程（广播 handler、后台补下发回调）。volatile 保证
   * 发布可见性；发布顺序见 checkIsRunning（先把字段填好再赋给 instance）。 */
  static volatile PluginDelegate instance;
  //当前服务包的 app_agent.dex 是否支持运行选项（JIT/对抗/内存注入）
  static volatile boolean agentDexSupportOptions = true;

  /** 在共享看门狗线程里执行可能阻塞的调用（如 startActivity），超时即放弃等待。
   * 被放弃的线程可能仍卡在旧调用上（daemon，不影响命令执行器）。 */
  public static void runWithTimeout(String what, long timeoutMs, Runnable task) {
    Future<?> future = RPC_GUARD.submit(task);
    try {
      future.get(timeoutMs, TimeUnit.MILLISECONDS);
    } catch (TimeoutException e) {
      future.cancel(true);
      Log.e(TAG, what + " timeout after " + timeoutMs + "ms");
    } catch (ExecutionException e) {
      Log.e(TAG, what + " failed: " + e.getCause());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private static <T> T runRpcWithTimeout(String what, Callable<T> rpc) throws Exception {
    return runRpcWithTimeout(what, RPC_TIMEOUT_MS, rpc);
  }

  private static <T> T runRpcWithTimeout(String what, long timeoutMs, Callable<T> rpc) throws Exception {
    Future<T> future = RPC_GUARD.submit(rpc);
    try {
      return future.get(timeoutMs, TimeUnit.MILLISECONDS);
    } catch (TimeoutException e) {
      future.cancel(true);
      Log.e(TAG, what + " timeout after " + timeoutMs + "ms, closing connection");
      disconnection();
      throw e;
    } catch (ExecutionException e) {
      Throwable cause = e.getCause();
      if (cause instanceof Exception)
        throw (Exception) cause;
      throw new RuntimeException(cause);
    }
  }

  public static boolean isServerRunning() {
    if (instance != null) {
      boolean closed;
      try {
        closed = instance.connection.isClosed();
      } catch (Exception e) {
        throw new RuntimeException(e);
      }
      if (closed) {
        disconnection();
        return false;
      }
      return true;
    }
    return false;
  }

  public static PluginDelegate get() {
    return instance;
  }

  /**
   * 把运行选项下发给 app_agent.dex，只影响之后创建的连接与之后发起的注入。
   * 旧服务包的 dex 没有对应接口，此时只置位提示标志，不影响其它功能。
   */
  private static void applyRuntimeOptions(Context context) {
    try {
      int initFlags = RuntimeOptions.initFlags(context);
      int injectFlags = RuntimeOptions.injectFlags(context);
      boolean changed = initFlags != PluginConnection.getInitFlags() ||
          injectFlags != PluginConnection.getInjectFlags();
      PluginConnection.setInitFlags(initFlags);
      PluginConnection.setInjectFlags(injectFlags);
      agentDexSupportOptions = true;
      if (changed) {
        Log.i(TAG, "下发运行选项 initFlags=0x" + Integer.toHexString(initFlags) +
            ", injectFlags=0x" + Integer.toHexString(injectFlags));
      }
    } catch (Throwable e) {
      agentDexSupportOptions = false;
      Log.e(TAG, "当前服务包的 app_agent.dex 不支持运行选项:" + e);
    }
  }

  /**
   * 运行选项改变后重新下发：已连接时重连，让服务端拿到新的 flags
   */
  public static boolean reApplyRuntimeOptions(ServerDatabaseHelper dbHelper, Context context) {
    if (!isServerRunning()) {
      return false;
    }
    try {
      // 尽量复用现有连接：重连会新建会话，连续切换选项时容易把连接搞掉
      runRpcWithTimeout("pushFlags", () -> {
        instance.connection.pushFlags();
        return null;
      });
      return true;
    } catch (Throwable e) {
      Log.e(TAG, "在原连接上重下发选项失败，改为重连: " + e);
      disconnection();
      return checkIsRunning(dbHelper, context);
    }
  }

  /**
   * 服务相关操作前调用：没连上就重新建立连接（服务重启后无需手动刷新）
   */
  public static boolean ensureConnected(ServerDatabaseHelper dbHelper, Context context) {
    if (isServerRunning()) {
      return true;
    }
    return checkIsRunning(dbHelper, context);
  }

  public static boolean isAgentDexSupportOptions() {
    return agentDexSupportOptions;
  }

  /**
   * 内核隐藏（rwbp）：需要设备已加载 rwbp.ko，开启后不可撤销
   */
  public static boolean extendKpmHide() {
    if (!isServerRunning())
      return false;
    try {
      return instance.connection.supportExtendKpm();
    } catch (Throwable e) {
      Log.e(TAG, "extend kpm hide fail", e);
      return false;
    }
  }

  public static boolean sync(ServerDatabaseHelper dbHelper, Context context) {
    return sync(dbHelper, context, null);
  }

  /**
   * 一次全量下发的报告。{@code transportOk} 是"与服务端的往返走完了"，{@code registered}
   * 是"真正注册成功的插件数"——两者不是一回事：产物（dex/apk）还没下发到设备、或设备
   * 镜像被清掉时，插件会被跳过，往返成功但目标进程里没有这个插件。上层提示应看
   * {@code registered} / {@code unresolved}，不要只看返回值。
   */
  public static final class SyncReport {
    public boolean transportOk;
    public int registered;
    /** 因产物缺失被跳过的插件数（跳过前已从服务端注销，避免留下指向不存在文件的规则）。 */
    public int unresolved;
  }

  /** 产物解析：返回设备上可读的 dex/apk 路径，产物缺失时抛异常。JVM 单测注入假实现。 */
  interface ArtifactResolver {
    String dexPath(Plugin plugin) throws Exception;
  }

  /** 注册动作（addPlugin + 规则 / deletePlugin）；生产实现是 {@link DelegateSink}。 */
  interface PluginSink {
    /** @return 插件本身是否注册成功；规则失败数单独回填到 ruleErrors */
    boolean register(Plugin plugin, String dexPath, int[] ruleErrors);

    void remove(Plugin plugin);
  }

  /** 把 {@link PluginDelegate} 的 RPC 方法适配成 {@link PluginSink}（规则从 DB 现取）。 */
  private static final class DelegateSink implements PluginSink {
    private final PluginDelegate delegate;
    private final Context context;

    DelegateSink(PluginDelegate delegate, Context context) {
      this.delegate = delegate;
      this.context = context.getApplicationContext();
    }

    @Override
    public boolean register(Plugin plugin, String dexPath, int[] ruleErrors) {
      boolean ok = delegate.addPlugin(plugin.getId(), dexPath, plugin.getLibPath(),
          plugin.getClassName(), plugin.getParams(), plugin.getFlags());
      List<PluginRuleDatabaseHelper.Rule> rules =
          PluginRuleDatabaseHelper.getInstance(context).getRules(plugin.getPackageName());
      for (PluginRuleDatabaseHelper.Rule rule : rules) {
        if (!delegate.addPluginRule(plugin.getId(), rule.targetPackage, rule.processes,
            rule.componentTypes) && ruleErrors != null)
          ruleErrors[0]++;
      }
      return ok;
    }

    @Override
    public void remove(Plugin plugin) {
      delegate.deletePlugin(plugin.getId());
    }
  }

  static ArtifactResolver resolver(Context context) {
    final Context application = context.getApplicationContext();
    return plugin -> PluginArtifacts.dexPath(application, plugin);
  }

  /**
   * 注册一批插件：enabled 的 addPlugin + 规则，disabled 的从服务端注销。
   *
   * <p>产物解析失败时**必须先注销再跳过**（不能把指向不存在文件的规则留在服务端），并把
   * 插件记进 {@code unresolved} 供补下发完成后重试。旧实现只"跳过"不重试 ⇒ 同步往返
   * 成功、插件没注册、规则为空，而返回值为 true。
   *
   * @param deleteBeforeAdd 先 delete 再 add（sync 的覆盖语义）；连接新建后的首轮注册不需要
   * @return 真正注册成功的插件数
   */
  static int registerPlugins(List<Plugin> plugins, ArtifactResolver resolver, PluginSink sink,
                             boolean deleteBeforeAdd, int[] ruleErrors, List<Plugin> unresolved) {
    int registered = 0;
    for (Plugin plugin : plugins) {
      String dexPath;
      try {
        dexPath = resolver.dexPath(plugin);
      } catch (Exception e) {
        sink.remove(plugin);
        if (unresolved != null)
          unresolved.add(plugin);
        /* 不在这里打日志：本方法要能在纯 JVM 单测里跑（android.util.Log 只有桩）。
         * 调用方按 unresolved 计数汇总打印。 */
        continue;
      }
      if (deleteBeforeAdd)
        sink.remove(plugin);
      if (!plugin.isEnabled()) {
        if (!deleteBeforeAdd)
          sink.remove(plugin);
        continue;
      }
      if (sink.register(plugin, dexPath, ruleErrors))
        registered++;
    }
    return registered;
  }

  /**
   * 全量重下发插件与规则。
   *
   * @param ruleErrors 可选：回填本次下发失败的规则条数（旧 agent 的 SET_FILTER_ERR、
   *                   连接异常等）。调用方（SET_RULE）用它把"过滤没生效"暴露给自动化，
   *                   同时保持 serverSynced 仍表示"同步往返是否完成"的旧语义。
   */
  public static boolean sync(ServerDatabaseHelper dbHelper, Context context, int[] ruleErrors) {
    return sync(dbHelper, context, ruleErrors, null);
  }

  /**
   * 全量重下发插件与规则（带报告）。
   *
   * @param report 可选：回填"传输往返是否完成"与"实际注册成功的插件数"（见 {@link SyncReport}）
   * @return 传输往返是否完成；插件是否真的注册上要看 report
   */
  public static boolean sync(ServerDatabaseHelper dbHelper, Context context, int[] ruleErrors,
                             SyncReport report) {
    SyncReport out = report != null ? report : new SyncReport();
    out.transportOk = false;
    out.registered = 0;
    out.unresolved = 0;
    if (!isServerRunning())
      return false;
    try {
      PluginConnection connection = instance.connection;
      if (connection != null) {
        if (connection.isLsposedInjected()) {
          instance.isLsposedInjected = true;
          Albatross.getMainHandler().post(() -> {
            Toast.makeText(Albatross.currentApplication(), "检测到lspoed注入了，无法使用launch模式，仅支持立即注入到lsposed未注入的app中", Toast.LENGTH_SHORT).show();
          });
          out.transportOk = true;
          return true;
        }
        instance.isLsposedInjected = false;
        PluginDatabaseHelper databaseHelper = PluginDatabaseHelper.getInstance(context);
        List<Plugin> plugins = databaseHelper.getAllPlugins();
        List<Plugin> unresolved = new ArrayList<>();
        out.registered = registerPlugins(plugins, resolver(context), new DelegateSink(instance, context),
            true, ruleErrors, unresolved);
        out.unresolved = unresolved.size();
        out.transportOk = true;
        if (out.unresolved > 0) {
          Log.w(TAG, "sync: " + out.unresolved + "/" + plugins.size()
              + " plugin(s) skipped (artifact missing)");
          /* 与连接路径同一收敛机制：补下发完成后再注册一次被跳过的插件。 */
          registerAfterMaterialize(context, unresolved);
        }
        return true;
      }
    } catch (Exception e) {
      Log.e(TAG, "sync failed", e);
      return false;
    }
    return false;
  }


  public static boolean checkIsRunning(ServerDatabaseHelper dbHelper, Context context) {
    if (isServerRunning())
      return true;
    String lib32 = dbHelper.getCurrentServerInfo().getLib32Path();
    String rootPath = dbHelper.getRootPath();
    if (lib32 != null) {
      lib32 = rootPath + ConfigManager.LIB32_DIR_NAME + "/" + ConfigManager.LIB_NAME;
    }
    try {
      String appAgentPath = rootPath + ConfigManager.APP_AGENT_FILE;
      File agentFile = new File(appAgentPath);
      if (!agentFile.exists()) {

      }
      String SERVER_ADDRESS = ConfigManager.getInstance(context).getServerAddress();
      applyRuntimeOptions(context);
      // namespace.json 在核心包版本目录里（<versionDir>/namespace.json），而注入下发的是
      // 共享根目录的 app_agent.dex；两者必须分开传，否则 manager_namespace 永远读不到。
      String versionAgentPath = dbHelper.getCurrentServerInfo().getAgentPath() != null
          ? dbHelper.getCurrentServerInfo().getAgentPath() + "/" + ConfigManager.APP_AGENT_FILE
          : appAgentPath;
      PluginConnection connection = PluginConnection.create(SERVER_ADDRESS, lib32, appAgentPath,
          rootPath + ConfigManager.SYSTEM_AGENT_FILE, versionAgentPath);
      if (connection != null) {
        /* 先填好字段再发布到 volatile instance：否则另一个线程可能拿到 connection 还是
         * null / isLsposedInjected 还没算出的半成品。 */
        PluginDelegate delegate = new PluginDelegate();
        delegate.connection = connection;
        delegate.isLsposedInjected = connection.isLsposedInjected();
        instance = delegate;
        if (delegate.isLsposedInjected) {
          Albatross.getMainHandler().post(() -> {
            Toast.makeText(Albatross.currentApplication(), "检测到lspoed注入了，无法使用launch模式，仅支持立即注入到lsposed未注入的app中", Toast.LENGTH_SHORT).show();
          });
          return true;
        }
        // 本地文件导入的插件可能因为当时没有 root/服务端而没下发产物，连上后补一次。
        // 只在后台 executor 里跑（自己签发 su/RPC），这里不阻塞；补下发完成后
        // registerAfterMaterialize 会把首轮因产物缺失被跳过的插件再注册一次。
        PluginArtifacts.materializeAsync(context);
        PluginDatabaseHelper databaseHelper = PluginDatabaseHelper.getInstance(context);
        List<Plugin> plugins = databaseHelper.getAllPlugins();
        List<Plugin> unresolved = new ArrayList<>();
        int registered = registerPlugins(plugins, resolver(context),
            new DelegateSink(delegate, context), false, null, unresolved);
        Log.i(TAG, "connected: registered " + registered + "/" + plugins.size()
            + " plugin(s), " + unresolved.size() + " waiting for artifact");
        if (!unresolved.isEmpty())
          registerAfterMaterialize(context, unresolved);
        return true;
      }
    } catch (Exception e) {
      Log.e(TAG, "connect/sync failed", e);
      return false;
    }
    return false;
  }

  /**
   * 补下发完成后再注册一次首轮被跳过的插件（{@link PluginArtifacts#materializeAsync} 的完成回调）。
   *
   * <p>回调在后台线程执行：这里可以发 su/RPC。只重试首轮失败的那几个插件（按 row id 重新
   * 从 DB 取最新行——materialize 会回写 dex_path），不重连、不改 DB。
   */
  private static void registerAfterMaterialize(Context context, List<Plugin> unresolved) {
    final Context application = context.getApplicationContext();
    final List<Integer> ids = new ArrayList<>(unresolved.size());
    for (Plugin plugin : unresolved)
      ids.add(plugin.getId());
    PluginArtifacts.materializeAsync(application, () -> {
      PluginDelegate current = instance;
      if (current == null) {
        Log.i(TAG, "materialize done but connection is gone; next connect re-registers");
        return;
      }
      List<Plugin> retry = new ArrayList<>();
      try {
        for (Plugin plugin : PluginDatabaseHelper.getInstance(application).getAllPlugins()) {
          if (ids.contains(plugin.getId()))
            retry.add(plugin);
        }
      } catch (Throwable e) {
        Log.w(TAG, "materialize retry: cannot read plugins", e);
        return;
      }
      if (retry.isEmpty())
        return;
      List<Plugin> stillMissing = new ArrayList<>();
      int registered = registerPlugins(retry, resolver(application),
          new DelegateSink(current, application), false, null, stillMissing);
      Log.i(TAG, "materialize retry: registered " + registered + "/" + retry.size()
          + " plugin(s), " + stillMissing.size() + " still missing artifact");
    });
  }


  public static PluginDelegate create(ServerDatabaseHelper dbHelper, Context context) {
    if (instance != null)
      return instance;
    try {
      checkIsRunning(dbHelper, context);
      return instance;
    } catch (Exception e) {
      Log.e("Albatross", "inject", e);
    }
    return null;
  }

  public static String injectPlugin(String targetPackage, String pluginApk, String pluginClass, String param1, int param2) {
    return injectPlugin(targetPackage, pluginApk, null, pluginClass, param1, param2);
  }

  public static String injectPlugin(String targetPackage, String pluginApk, String pluginLib,
                                    String pluginClass, String param1, int param2) {
    if (instance == null)
      return "服务没有连接";
    return instance.inject(targetPackage, pluginApk, pluginLib, pluginClass, param1, param2);
  }


  public String inject(String targetPackage, String pluginApk, String pluginClass, String param1, int param2) {
    return inject(targetPackage, pluginApk, null, pluginClass, param1, param2);
  }

  public String inject(String targetPackage, String pluginApk, String pluginLib,
                       String pluginClass, String param1, int param2) {
    try {
      int res = pluginLib == null || pluginLib.isEmpty()
          ? connection.doInject(targetPackage, pluginApk, pluginClass, param1, param2)
          : connection.doInject(targetPackage, pluginApk, pluginLib, pluginClass, param1, param2);
      /* 0（DEX_SEND_ERR）与"Manager↔根服务这条 RPC 自己超时/发送失败"同码，-2 也可能
       * 来自 pid 查询本身的超时（连接坏时 getProcessPid 返回 0）。这两类结果都不是
       * "服务端明确拒绝"，直接报失败会把"注入其实成功、只是 ack 没回来"判成失败
       * （真机 6300/A15 实测）。先复核目标进程状态，再决定文案；明确失败（-1/正码/
       * 其它负码）不受影响。见 InjectVerdict 的注释。 */
      /* 初值必须是 VERIFY_NOT_ATTEMPTED 而不是 VERIFY_UNKNOWN：-2 + 连接健康时
       * 下面刻意不复核，结论就是"服务端明确说没这个进程"（文案"找不到对应的进程"）；
       * 用 UNKNOWN 会把这条精确原因退化成"结果未知"。 */
      Verify verify = Verify.notAttempted();
      /* -2 且连接健康时是服务端明确答复"没这个进程"，不必复核（复核只会把结论变成
       * "未注入"，丢掉更准确的原因）；连接坏了时这个 -2 不可信。 */
      if (InjectVerdict.needsVerify(res)
          && (res != InjectVerdict.NO_PROCESS || !isConnectionAlive(connection))) {
        verify = verifyInjected(targetPackage, pluginApk, pluginLib, pluginClass, param1, param2);
        Log.w(TAG, "inject " + targetPackage + " res=" + res + " 需要复核，复核结果="
            + verify + "（1=已注入 2=未注入 4=插件已加载 5=插件未加载 3=未知）");
      }
      return InjectVerdict.mapInjectResult(res, verify.state, verify.probe);
    } catch (Throwable e) {
      e.printStackTrace();
      return "err " + e;
    }
  }

  /**
   * 复核结论：目标的注入状态 + 插件加载探针的返回码。
   *
   * <p>{@code state} 见 {@link InjectVerdict} 的 VERIFY_x / VERIFIED_x 常量；
   * {@code probe} 是探针（再发一次 loadPlugin）的 DexLoadResult 码，
   * {@link InjectVerdict#PROBE_NOT_RUN} 表示没跑出结论。
   */
  private static final class Verify {
    final int state;
    final int probe;

    Verify(int state, int probe) {
      this.state = state;
      this.probe = probe;
    }

    static Verify unknown() {
      return new Verify(InjectVerdict.VERIFY_UNKNOWN, InjectVerdict.PROBE_NOT_RUN);
    }

    /** 没做复核（原结果本身明确，或按连接健康度刻意不复核）。 */
    static Verify notAttempted() {
      return new Verify(InjectVerdict.VERIFY_NOT_ATTEMPTED, InjectVerdict.PROBE_NOT_RUN);
    }

    @Override
    public String toString() {
      return "state=" + state + ", probe=" + probe;
    }
  }

  private static boolean isConnectionAlive(PluginConnection conn) {
    if (conn == null)
      return false;
    try {
      return runRpcWithTimeout("injectAliveProbe", ALIVE_PROBE_TIMEOUT_MS, conn::isAlive);
    } catch (Throwable e) {
      return false;
    }
  }

  /**
   * 复核目标进程的注入状态（RPC 超时/发送失败后调用）。
   *
   * <p>两级：{@code get_address(pid)} 只证明 agent 在目标进程里（顺带让根服务把
   * 超时后被摘掉的实例表项重新认领回来），再用 {@code loadPlugin} 当探针确认
   * **插件是否真的加载完了**——ack 丢失时插件也可能加载失败，只证到 agent 在就
   * 报成功是错的。
   *
   * @return 复核结论（{@link Verify}）；最差也是 {@link InjectVerdict#VERIFY_UNKNOWN}
   */
  private static Verify verifyInjected(String targetPackage, String pluginDex, String pluginLib,
                                       String pluginClass, String param1, int param2) {
    /* 有插件参数就会跑 loadPlugin 探针（probePluginLoaded 的短路条件相同）：外层预算
     * 必须把探针预算含进来，否则 6s 先到、cancel 打断排队的探针，还会 disconnection()。 */
    boolean probeMayRun = pluginDex != null && !pluginDex.isEmpty();
    try {
      return runRpcWithTimeout("verifyInject", verifyBudgetMs(probeMayRun),
          () -> doVerifyInjected(targetPackage, pluginDex, pluginLib, pluginClass, param1, param2));
    } catch (Throwable e) {
      /* 复核自己超时/异常：结论只能是"未知"，绝不能折成失败或成功 */
      Log.w(TAG, "注入结果复核未完成: " + e);
      return Verify.unknown();
    }
  }

  private static Verify doVerifyInjected(String targetPackage, String pluginDex, String pluginLib,
                                         String pluginClass, String param1, int param2) {
    PluginConnection conn = connectionForVerify();
    if (conn == null)
      return Verify.unknown();
    int pid;
    try {
      pid = conn.getProcessPid(targetPackage);
    } catch (Throwable e) {
      Log.w(TAG, "复核 pid 查询失败: " + e);
      return Verify.unknown();
    }
    if (pid <= 0) {
      /* 查不到 pid：进程已退出（注入随之消失）就是未注入；但连接同时坏了的话这次
       * 查询可能根本没到服务端，不能当结论。 */
      return new Verify(conn.isAlive() ? InjectVerdict.VERIFIED_NOT_INJECTED
          : InjectVerdict.VERIFY_UNKNOWN, InjectVerdict.PROBE_NOT_RUN);
    }
    String address;
    try {
      address = conn.getInjectAddress(pid);
    } catch (Throwable e) {
      /* 老根服务没有 get_address / 连接坏：无法复核 */
      Log.w(TAG, "复核 get_address 失败: " + e);
      return Verify.unknown();
    }
    if (address == null || address.isEmpty()) {
      return new Verify(conn.isAlive() ? InjectVerdict.VERIFIED_NOT_INJECTED
          : InjectVerdict.VERIFY_UNKNOWN, InjectVerdict.PROBE_NOT_RUN);
    }
    /* agent 在。ack 丢失时插件可能还在加载或已经失败——用 loadPlugin 探针确认
     * （幂等：已加载只回 DEX_ALREADY_LOAD，不会重跑插件 load/装钩）。 */
    Verify probed = probePluginLoaded(conn, pid, pluginDex, pluginLib, pluginClass, param1, param2);
    if (probed != null)
      return probed;
    /* 探针没结论：只证到 agent 在，插件加载未确认（不是成功） */
    return new Verify(InjectVerdict.VERIFIED_INJECTED, InjectVerdict.PROBE_NOT_RUN);
  }

  /**
   * 插件加载探针：把 loadPlugin 原样再发一次（见 {@link PluginConnection#probePluginLoaded}）。
   *
   * @return 有结论时返回 {@link Verify}；null 表示没跑出结论（没有插件参数 / 超时 /
   * 传输层又失败 / 根服务拒绝），调用方按"插件加载未确认"处理
   */
  private static Verify probePluginLoaded(PluginConnection conn, int pid, String pluginDex, String pluginLib,
                                          String pluginClass, String param1, int param2) {
    if (conn == null || pluginDex == null || pluginDex.isEmpty())
      return null;
    int code;
    try {
      /* 单独一份预算：探针可能要排在目标进程里那次未完成的加载之后（agent 的 RPC
       * 是串行处理的）。给足时间又能保证 Manager 一次动作在上层 60s 预算内收尾。 */
      code = runRpcWithTimeout("verifyPluginProbe", VERIFY_PROBE_TIMEOUT_MS,
          () -> conn.probePluginLoaded(pid, pluginDex, pluginLib, pluginClass, param1, param2));
    } catch (Throwable e) {
      Log.w(TAG, "插件加载复核未完成: " + e);
      return null;
    }
    Log.i(TAG, "插件加载复核: pid=" + pid + " load_plugin 探针返回 " + code);
    if (code == InjectVerdict.DEX_LOAD_SUCCESS || code == InjectVerdict.DEX_ALREADY_LOAD)
      return new Verify(InjectVerdict.VERIFIED_PLUGIN_LOADED, code);
    if (code > 0)
      return new Verify(InjectVerdict.VERIFIED_PLUGIN_NOT_LOADED, code);
    /* 0 = 传输层又失败；负码 = 根服务在转发前拒绝（Java 侧多为 RpcCallException，
     * 已在上面的 catch 里）——都不能断言"插件没加载"。 */
    return null;
  }

  /**
   * 复核用的连接：现有连接健康就复用（服务端→目标进程超时不会毁掉 Manager↔服务端
   * 的连接），否则走现有重连路径拿新 fd。
   *
   * <p>**不要**在坏连接上重试：native 侧读失败会直接销毁 fd，之后的调用只会立刻
   * 返回 0/null（JNI 折成默认值），复核就永远拿不到真实状态。
   */
  private static PluginConnection connectionForVerify() {
    PluginDelegate current = instance;
    if (current != null && isConnectionAlive(current.connection))
      return current.connection;
    Context context = Albatross.currentApplication();
    if (context == null) {
      Log.w(TAG, "复核重连缺少 Context");
      return null;
    }
    disconnection();
    ServerDatabaseHelper dbHelper = ServerDatabaseHelper.getInstance(context);
    /* checkIsRunning 是现有的重连入口（服务重启后也走这里）：内部 create 新连接并
     * 全量重下发插件/规则。返回值在插件同步失败时也可能是 false，以 instance 为准。 */
    checkIsRunning(dbHelper, context);
    PluginDelegate fresh = instance;
    return fresh != null ? fresh.connection : null;
  }

  public boolean addSystemPlugin(String pluginApk, String pluginClass, String param1, int param2) {
    try {
      byte res = connection.loadSystemPlugin(pluginApk, pluginClass, param1, param2);
      return res == DEX_LOAD_SUCCESS;
    } catch (Throwable e) {
      e.printStackTrace();
      return false;
    }
  }


  public boolean addPlugin(int pluginId, String pluginApk, String pluginClass, String param1, int param2) {
    return addPlugin(pluginId, pluginApk, null, pluginClass, param1, param2);
  }

  public boolean addPlugin(int pluginId, String pluginApk, String pluginLib, String pluginClass,
                           String param1, int param2) {
    try {
      // 旧核心的 PluginConnection 只有 5 参版本：无 native 库时走旧签名，保持向后兼容
      byte res = pluginLib == null || pluginLib.isEmpty()
          ? connection.registerPlugin(pluginId, pluginApk, pluginClass, param1, param2)
          : connection.registerPlugin(pluginId, pluginApk, pluginLib, pluginClass, param1, param2);
      if (res == 0 || res == 1)
        return true;
    } catch (Throwable e) {
      e.printStackTrace();
    }
    return false;
  }

  /**
   * {@code modify_plugin} 的 effect 上界：1 + modifyClass + modifyParam + param2。
   * 服务端 {@code plugin_id} 不存在时返回 0；1..4 都是成功（见
   * {@code src/server/albatross_server_impl.cpp} 的 modifyPlugin）。
   * 本地 fail-closed 走负码 {@link Const#LOCAL_REJECT}，因此"成功"只能判 1..4——
   * 不能沿用旧的 {@code res == 0} 判失败：那样本地拒绝的 4 会被当成功。
   */
  static final byte MODIFY_EFFECT_MAX = 4;

  /** 服务端是否接受了 {@code modify_plugin}（effect 1..4）。 */
  static boolean modifySucceeded(byte res) {
    return res >= 1 && res <= MODIFY_EFFECT_MAX;
  }

  /**
   * {@code modifyPlugin} 是否要在本地拒绝下发（本地 fail-closed 的唯一判定点）。
   *
   * <p>只有"给了类名、改名命名空间里却拿不到映射"才拒绝：把 canonical 类名发给改名后的
   * 载荷必然加载失败。{@code pluginClass == null} 是"只改参数"（UI 的
   * {@code savePluginConfig(null, param1, param2)}），服务端对 null 类名会跳过
   * {@code modifyClass}（{@code albatross_server_impl.cpp} 的 {@code if (plugin_class)}），
   * 必须透传，否则整条「只改参数」保存都被本地挡掉。
   *
   * <p>放在这里而不是 {@link PluginConnection}：后者静态初始化引用 {@code :core} /
   * {@code :app_agent_lib} 的类（compileOnly），JVM 单测里加载不了；本函数是纯逻辑，
   * 和 {@link #modifySucceeded} 一样可直接单测。
   */
  static boolean shouldRejectModifyClass(String pluginClass, String mappedClass) {
    return pluginClass != null && mappedClass == null;
  }

  public boolean modifyPlugin(int pluginId, String pluginClass, String param1, int param2) {
    try {
      byte res = connection.modifyPlugin(pluginId, pluginClass, param1, param2);
      if (!modifySucceeded(res)) {
        if (res == Const.LOCAL_REJECT) {
          Log.e("PluginHandler", "modify plugin " + pluginId + " code=" + res
              + ": 本地拒绝（入口类没有命名空间映射，需要重连或重新注册插件）");
        } else {
          Log.e("PluginHandler", "get plugin fail: id=" + pluginId + " code=" + res);
        }
        return false;
      }
      return true;
    } catch (Throwable e) {
      e.printStackTrace();
    }
    return false;
  }

  public boolean deletePluginRule(int pluginId, String targetPkg) {
    try {
      return connection.deletePluginRule(pluginId, targetPkg);
    } catch (Throwable e) {
      e.printStackTrace();
      return false;
    }
  }

  public boolean addPluginRule(int pluginId, String targetPkg) {
    return addPluginRule(pluginId, targetPkg, null, null);
  }

  /**
   * 添加 launch 规则；processes/componentTypes 非空时携带进程名/组件类型过滤。
   * 过滤没下到 system_server（旧核心包/agent）时返回 false 并留日志，不静默全量注入。
   */
  public boolean addPluginRule(int pluginId, String targetPkg, String processes, String componentTypes) {
    try {
      if (isLsposedInjected) {
        Albatross.getMainHandler().post(() -> {
          Toast.makeText(Albatross.currentApplication(), "检测到lspoed注入了，无法使用launch模式，仅支持立即注入到lsposed未注入的app中", Toast.LENGTH_SHORT).show();
        });
        return false;
      }
      byte res = connection.addPluginRule(pluginId, targetPkg, processes, componentTypes);
      if (res == Const.SET_FILTER_ERR) {
        Albatross.log("add plugin for " + targetPkg + " fail: launch filter not applied "
            + "(old server/agent without add_plugin_rule_ex/set_intercept_filter?) processes="
            + processes + " types=" + componentTypes);
        return false;
      }
      /* SET_ALREADY(1) 是成功：规则已存在（add_plugin_rule_ex 的 ALREADY 路径仍会刷新并
       * 下发过滤规格）。旧实现把 1 当失败，会让"改已有规则的过滤"误报没下发。 */
      if (res != Const.SET_OK && res != Const.SET_ALREADY) {
        Albatross.log("add plugin for " + targetPkg + " fail:" + res);
        return false;
      }
      return true;
    } catch (Throwable e) {
      e.printStackTrace();
      return false;
    }
  }

  public byte deletePlugin(int pluginId) {
    try {
      return connection.deletePlugin(pluginId);
    } catch (Exception e) {
      return 0;
    }
  }

  public static boolean stopServer() {
    if (instance == null)
      return false;
    try {
      runRpcWithTimeout("stopServer", () -> {
        instance.connection.stopServer();
        return null;
      });
      instance = null;
      return true;
    } catch (Exception e) {
      Log.e("PluginHandler", "stop fail", e);
      disconnection();
    }
    instance = null;
    return false;

  }

  public static void disconnection() {
    final PluginDelegate old = instance;
    /* 先摘牌再关连接: close 可能阻塞在"已卡死的 native RPC 持有的客户端锁"上,
     * 在命令线程里同步关会把单线程执行器一起卡死(5554 OPEN_APP 超时后所有
     * 广播排队超时)。关连接挪到看门狗线程, 命令线程立即走 su/kill 回退路径。 */
    instance = null;
    if (old != null) {
      try {
        RPC_GUARD.execute(() -> {
          try {
            old.connection.disconnection();
          } catch (Throwable ignore) {
          }
        });
      } catch (Throwable ignore) {
      }
    }
  }

  public boolean freezeApp(String packageName) {
    try {
      ShellExecResult result = connection.shell("pm disable " + packageName);
      if (result != null) {
        return result.exitCode == 0;
      }
    } catch (DisconnectException e) {
      disconnection();
    }

    return false;
  }

  public boolean unfreezeApp(String packageName) {
    try {
      ShellExecResult result = connection.shell("pm enable " + packageName);
      if (result != null) {
        return result.exitCode == 0;
      }
    } catch (DisconnectException e) {
      disconnection();
    }

    return false;
  }

  /**
   * 通过服务端(root)执行 shell 命令
   */
  public String shell(String command) {
    ShellExecResult result = execShell(command);
    return result == null ? null : result.stdout;
  }

  /**
   * 通过服务端(root)执行 shell 命令，返回完整结果（退出码/stdout/stderr）。
   * 连接已断或 RPC 失败时返回 null，调用方据此决定是否回退本机 su。
   */
  public ShellExecResult execShell(String command) {
    if (connection == null) {
      return null;
    }
    try {
      /* OPEN_APP 走这里；连接半死时 RPC 会无限阻塞，单线程命令执行器随之卡死
       * （5554 上表现为 OPEN_APP 超时、后续所有广播排队超时）。统一加看门狗。 */
      return runRpcWithTimeout("shell", () -> connection.shell(command));
    } catch (DisconnectException e) {
      disconnection();
      return null;
    } catch (Throwable e) {
      // 老服务端没有 shell handler 时会抛 UnsatisfiedLinkError 等；断开连接让调用方回退本机 su
      Log.e(TAG, "服务端 shell 执行失败: " + command, e);
      disconnection();
      return null;
    }
  }

  public boolean forceStopApp(String packageName) {
    ShellExecResult result;
    try {
      result = connection.shell("am force-stop " + packageName);
      if (result != null) {
        return result.exitCode == 0;
      }
    } catch (DisconnectException e) {
      disconnection();
    }
    return false;
  }

  public String getAppProcesses(String packageName) throws PackageManager.NameNotFoundException {
    return connection.getPackageProcess(packageName);
  }


}
