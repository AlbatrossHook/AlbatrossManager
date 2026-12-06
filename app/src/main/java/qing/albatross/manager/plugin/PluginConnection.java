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

import static qing.albatross.manager.client.Const.MISS_INFO;

import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Build;

import qing.albatross.app.agent.AppInjectAgent;
import qing.albatross.core.Albatross;
import qing.albatross.manager.client.Const;
import qing.albatross.manager.client.DisconnectException;
import qing.albatross.manager.client.ServerClient;
import qing.albatross.manager.client.ShellExecResult;
import qing.albatross.manager.utils.NamespaceConfig;

/**
 * Manager 侧到根服务的 RPC 连接。
 *
 * <p>只在 Manager 进程里使用（{@link PluginDelegate} 持有）：agent dex 不再包含这类
 * 客户端代码，payload 的 dex 面因此不含根服务 API 的方法名与 register func 串。
 */
public class PluginConnection {

  public static final String SYSTEM_SERVER_ENTRY = "qing.albatross.android.system_server.SystemServerInjectAgent";

  /* 注入载荷使用的类名/路径。canonical 核心就是 Manager 自己的 canonical 类；
   * 非 canonical 核心由根服务 prepare_core 在设备上改写后覆盖。
   *
   * 这些静态配置在 create() 里一次写入（持有 PluginConnection.class 锁），之后被
   * UI/命令线程/后台同步线程读取；改成 volatile 是为了让"连接建立完成"对其他线程
   * 可见（否则可能读到 connect 之前的 canonical 默认值，把改名载荷按 canonical 名
   * 注入）。 */
  static volatile String namespace = NamespaceConfig.CANONICAL;
  /* 不要在静态初始化里取 Albatross/AppInjectAgent 的 Class：它们是 agent dex 里的
   * 类，Manager 自己的 dex 没有（compileOnly），本进程还没 patchClassLoader 时
   * <clinit> 会失败并把本类永久钉成 erroneous（之后再 LOAD_CORE 也救不回来）。
   * Manager 被系统回收后由广播拉起、任何组件在 LOAD_CORE 之前碰
   * PluginDelegate.isServerRunning() 时就是这个形态（x86 API30 实测：后续所有
   * 动作连锁 NoClassDefFoundError）。真实值在 createLocked 配置命名空间成功后写入。 */
  static volatile String albatrossClassName;
  static volatile String agentClassName;
  static volatile String systemInitClassName = SYSTEM_SERVER_ENTRY;

  /* Android 17 (API 37) 起 ART 的 JIT 缓存 memfd 属于新 object class memfd_file，
   * 且 system_server 看到的这份 memfd 标签是 system_server_startup（启动域创建），
   * 只有启动域被放行 execute；稳态 system_server 域对 JIT 代码页做 mprotect(RWX)
   * 会被 avc 拒（EACCES），拦截器随后直写只读页 → system_server SIGSEGV 重启。
   * 基础 selinux_patch_policy 表里没有这条（类只在 A17+ 存在），必须连上服务后动态补。
   * 详见 doc/framework_feedback/bug-jit-cache-mprotect-selinux-memfd-20261013.md。 */
  private static final int ANDROID_17_SDK = 37;


  ServerClient client;
  /**
   * 全局连接。写入发生在 create()（持锁）与 stopServer/disconnection（置 null），
   * 读取发生在任意线程（UI/命令执行器/后台同步）——必须 volatile，否则另一个线程
   * 可能永远看不到"已建立"，于是又建一条连接（两个 fd 指向同一个根服务）。
   */
  static volatile PluginConnection instance;

  static volatile String appApgAgentDex;
  static volatile String systemAppAgentDex;
  static volatile int albatrossInitFlags = 0;
  static volatile int injectFlags = Const.INJECT_DEFAULT;

  /**
   * 插件入口类（canonical）→ 设备端改写后的类名；register/inject 时写入。
   */
  private final java.util.concurrent.ConcurrentHashMap<String, String> pluginClassMap =
      new java.util.concurrent.ConcurrentHashMap<>();

  private PluginConnection(ServerClient client) {
    this.client = client;
  }

  /**
   * 设置注入目标进程时使用的 albatross init flags（如 FLAG_DISABLE_JIT、FLAG_ANTI_DETECTION）。
   * 只影响之后创建的连接与之后发起的注入。
   */
  public static void setInitFlags(int flags) {
    albatrossInitFlags = flags;
  }

  public static int getInitFlags() {
    return albatrossInitFlags;
  }

  /**
   * 设置注入方式flag（INJECT_KEEP/INJECT_UNIX/INJECT_MEMFD），同时下发给服务端作为后续
   * launch(规则)注入的默认值。只影响之后发起的注入。
   */
  public static void setInjectFlags(int flags) {
    injectFlags = flags;
  }

  public static int getInjectFlags() {
    return injectFlags;
  }

  public static PluginConnection create(String serverPath, String secondLibrary, String agentDex, String systemAgent) {
    return create(serverPath, secondLibrary, agentDex, systemAgent, agentDex);
  }

  /**
   * @param agentDex       共享根目录里的 app_agent.dex（注入时下发的就是它）
   * @param configAgentDex 核心包版本目录里的 app_agent.dex：namespace.json 在它的父目录，
   *                       不能拿共享根路径去读（否则永远读不到 manager_namespace，
   *                       改名载荷会被当成 canonical 静默跳过 prepare_core）。
   */
  public static PluginConnection create(String serverPath, String secondLibrary, String agentDex,
                                       String systemAgent, String configAgentDex) {
    /* 双检 + 类锁：两个线程同时首次连接时不能各建一条（根服务会看到两个 client，
     * 注入/插件表分到不同会话上）。建立过程本身发若干同步 RPC，串行是既有调用点
     * 已接受的语义（checkIsRunning 只在"没连上"时进来）。 */
    PluginConnection current = instance;
    if (current != null)
      return current;
    synchronized (PluginConnection.class) {
      if (instance != null)
        return instance;
      return createLocked(serverPath, secondLibrary, agentDex, systemAgent, configAgentDex);
    }
  }

  /** {@link #create} 的临界区；成功时发布到 volatile {@link #instance}。 */
  private static PluginConnection createLocked(String serverPath, String secondLibrary, String agentDex,
                                               String systemAgent, String configAgentDex) {
    ServerClient client1 = new ServerClient();
    if (client1.createClient(serverPath, true) == null)
      return null;
    PluginConnection connection = new PluginConnection(client1);
    boolean ok = false;
    try {
      if (secondLibrary != null) {
        client1.set_2ndArchLib(secondLibrary);
      }
      client1.patchSelinux();
      addAndroid17SelinuxRules(client1);
      try {
        //旧服务端可能没有该 handler，注册失败时该 native 方法不可调用，不能影响连接建立
        client1.setInjectFlags(injectFlags, null);
      } catch (Throwable e) {
        Albatross.log("set inject flags fail:" + e);
      }
      String ns = NamespaceConfig.read(configAgentDex != null ? configAgentDex : agentDex);
      boolean configured;
      if (NamespaceConfig.CANONICAL.equals(ns)) {
        namespace = ns;
        appApgAgentDex = agentDex;
        systemAppAgentDex = systemAgent;
        albatrossClassName = Albatross.class.getName();
        agentClassName = AppInjectAgent.class.getName();
        systemInitClassName = SYSTEM_SERVER_ENTRY;
        configured = true;
      } else {
        // 非 canonical 核心必须有 prepare_core；否则目标进程里找不到 canonical 类。
        configured = prepareCore(client1, ns, agentDex, systemAgent);
        if (!configured)
          Albatross.log("prepare core namespace " + ns + " failed");
      }
      if (configured) {
        client1.setAppAgent(appApgAgentDex, null, albatrossClassName, agentClassName,
            "albatross_load_init",
            Albatross.FLAG_INJECT | Albatross.FLAG_INIT_RPC | albatrossInitFlags);
        client1.setSystemServerAgent(systemAppAgentDex, systemInitClassName, "system_server",
            albatrossInitFlags, null, 3);
        ok = client1.getTid() > 0;
      }
    } catch (Throwable e) {
      /* 初始化中途失败（RPC 超时/旧服务端缺 handler 等）：连接不能留在 instance 里，
       * 否则下一次 create 会直接把半配置/已关闭的连接还回去。 */
      Albatross.log("connect fail: " + e);
    }
    if (!ok) {
      try {
        client1.close();
      } catch (Throwable ignore) {
      }
      return null;
    }
    instance = connection;
    return connection;
  }

  /**
   * 补 Android 17 的 memfd_file execute 规则（背景见 {@link #ANDROID_17_SDK}）。
   * 老服务端没有 add_selinux_rule handler 时该 native 方法不会被替换成 RPC stub，
   * 调用会抛 UnsatisfiedLinkError；与 setInjectFlags 同口径：只记日志，不阻断连接。
   */
  /**
   * 根服务在设备上把核心包的 canonical agent/system_server dex 改写到目标
   * namespace，并返回改写后的路径与派生类名（5 行）。
   */
  private static boolean prepareCore(ServerClient client, String ns, String agentDex,
                                     String systemAgent) {
    try {
      Object value = client.callDynamic("prepare_core", ns, agentDex, systemAgent);
      if (!(value instanceof String))
        return false;
      String[] lines = ((String) value).split("\n", -1);
      if (lines.length != 5 || lines[0].isEmpty() || lines[1].isEmpty())
        return false;
      namespace = ns;
      appApgAgentDex = lines[0];
      systemAppAgentDex = lines[1];
      albatrossClassName = lines[2];
      agentClassName = lines[3];
      systemInitClassName = lines[4];
      Albatross.log("prepare core namespace " + ns + " agent=" + lines[0]);
      return true;
    } catch (Throwable e) {
      Albatross.log("prepare core fail: " + e);
      return false;
    }
  }

  /**
   * 插件 dex 改写到核心 namespace；返回 (dex, 入口类)。canonical 核心直接返回
   * 原值。非 canonical 且服务端改写失败返回 null（调用方记 -3，不静默注入原 dex）。
   *
   * <p>dex 可以是裸 dex、也可以是插件 APK（server 端按 dex_archive 解出全部
   * classes*.dex 再改写，输出单路径 zip）。成功时把入口类的级联映射记下来，
   * 供只带类名的 {@link #modifyPlugin} 复用。
   */
  private String[] rewritePluginDex(String pluginDex, String pluginLib, String pluginClass) {
    if (pluginDex == null || pluginDex.isEmpty() || pluginClass == null)
      return new String[]{pluginDex, pluginClass};
    if (NamespaceConfig.CANONICAL.equals(namespace))
      return new String[]{pluginDex, pluginClass};
    String own = "";
    int dot = pluginClass.lastIndexOf('.');
    if (dot > 0)
      own = pluginClass.substring(0, dot);
    int flags = (pluginLib == null || pluginLib.isEmpty()) ? 1 : 0;
    try {
      Object value = client.callDynamic("dex_namespace_rewrite", pluginDex, namespace, 1,
          flags, "", own, pluginClass);
      if (value instanceof String) {
        String[] lines = ((String) value).split("\n", -1);
        if (lines.length >= 2 && !lines[0].isEmpty()) {
          if (lines[1].isEmpty()) {
            /* flags=1：插件 own 类名也改了，server 没给出映射类名说明入口类没命中
             * （空 entry/映射失败）；继续拿 canonical 类名去 load 必然失败，
             * 这里 fail-closed。flags=0 时 own 类名不变，回退原值是正确语义。 */
            if (flags != 0) {
              Albatross.log("rewrite plugin dex: empty mapped entry for " + pluginClass);
              return null;
            }
            pluginClassMap.put(pluginClass, pluginClass);
            return new String[]{lines[0], pluginClass};
          }
          String mapped = lines[1];
          pluginClassMap.put(pluginClass, mapped);
          return new String[]{lines[0], mapped};
        }
      }
    } catch (Throwable e) {
      Albatross.log("rewrite plugin dex fail: " + e);
    }
    return null;
  }

  /**
   * 插件入口类（canonical）→ 设备上改写后的类名。
   *
   * <p>{@code modifyPlugin} 只带类名、不带 dex（不能重新改写），所以复用
   * {@link #rewritePluginDex} 改写时记下的映射。非 canonical 且没有映射（插件
   * 尚未注册/改写失败）返回 null——不能把 canonical 类名发给改名后的载荷。
   * canonical 核心恒等返回原值。
   */
  private String mapPluginClass(String pluginClass) {
    if (pluginClass == null || NamespaceConfig.CANONICAL.equals(namespace))
      return pluginClass;
    return pluginClassMap.get(pluginClass);
  }

  private static void addAndroid17SelinuxRules(ServerClient client) {
    if (Build.VERSION.SDK_INT < ANDROID_17_SDK)
      return;
    try {
      int res = client.addSelinuxRule("system_server", "system_server_startup", "memfd_file", "execute");
      Albatross.log("add selinux rule system_server system_server_startup:memfd_file execute -> " + res);
    } catch (Throwable e) {
      Albatross.log("add selinux rule fail:" + e);
    }
  }

  public int doInject(String pkg, String pluginDex, String pluginClass, String param1, int param2) {
    return doInject(pkg, pluginDex, null, pluginClass, param1, param2);
  }

  public int doInject(String pkg, String pluginDex, String pluginLib, String pluginClass,
                      String param1, int param2) {
    int pid = client.getProcessPid(pkg);
    if (pid > 0) {
      String tempDir = null;
      if ((injectFlags & Const.INJECT_MEMFD) != 0) {
        //memfd 注入需要临时目录名，由服务端在目标进程内创建
        tempDir = appApgAgentDex != null ? appApgAgentDex.substring(0, appApgAgentDex.lastIndexOf('/') + 1) : null;
      }
      int ret = client.injectAlbatross(pid, injectFlags, tempDir);
      if (ret < 0)
        return -1;
      String[] rewritten = rewritePluginDex(pluginDex, pluginLib, pluginClass);
      if (rewritten == null)
        return -3;
      return client.loadPlugin(pid, appApgAgentDex, null, albatrossClassName,
          agentClassName, "albatross_load_init", albatrossInitFlags,
          null, rewritten[0], pluginLib, rewritten[1], param1, param2);
    }
    return -2;
  }

  /** 目标进程 pid（根服务 find_process_by_name）；<=0 = 没找到或连接不可用。 */
  public int getProcessPid(String pkg) {
    return client.getProcessPid(pkg);
  }

  /**
   * 连接存活探测：根服务 worker 线程 tid，0 = 连接已坏。
   *
   * <p>native 侧 {@code UnixRpcClient::call} 读超时/发送失败会直接销毁 fd 并返回
   * false（JNI 层把返回值折成 0/null，不抛异常），所以"RPC 超时"在 Java 层没有
   * 异常可抓；要判断连接是否还能用只能再发一个轻量 RPC。
   */
  public boolean isAlive() {
    try {
      return client.getTid() > 0;
    } catch (Throwable e) {
      return false;
    }
  }

  /** get_address 的 wire 签名："sI" = String f(int pid)（见 DynamicRpcCodec）。 */
  private static final String GET_ADDRESS_SIGNATURE = "sI";

  /**
   * 根服务 {@code get_address(pid)}：目标进程已注入时返回 agent 的 fifo 地址，未注入
   * 返回 null。用于 RPC 超时后复核"注入是否真的发生了"。
   *
   * <p>走动态调用而不是往 {@link ServerApi} 加方法：老根服务没有该 handler 时这里抛
   * {@code RpcCallException(NO_HANDLE)}（调用方按"无法复核"处理），不会在客户端注册
   * 阶段留下 "rpc method missing on server" 的噪声日志（Manager 回归按该串判失败）。
   */
  public String getInjectAddress(int pid) {
    Object value = client.callDynamicWithSignature("get_address", GET_ADDRESS_SIGNATURE, pid);
    return value instanceof String ? (String) value : null;
  }

  /**
   * 插件加载复核（不改协议）：把 {@link #doInject} 末段的 loadPlugin 原样再发一次，
   * 返回 DexLoadResult 码（20/21 成功，1..10/22 明确失败，0 传输层又失败）。
   *
   * <p>为什么"再发一次"能当查询用：目标进程里 agent 已加载时，native
   * {@code android_load_plugin} 直接短路到 {@code android_add_plugin}，而
   * {@code DynamicPluginManager.appendPlugin} 对 pluginCache 里已有的
   * (dex, class) 只做 {@code enable = true} + 参数刷新并返回
   * {@code DEX_ALREADY_LOAD(21)}，**不会**重跑插件的 load()/装钩；dex 内容没变时
   * 连 define 都跳过（DexFileUnchanged）。所以：
   * <ul>
   *   <li>20/21 ⇒ 插件确实已加载（就是"ack 丢了但其实成功"那种形态）；</li>
   *   <li>其它正码 ⇒ 这次真去加载并失败了，是明确的失败（含 22 DEX_NEED_RESTART：
   *       同 pid 换插件代码必须重启进程）；</li>
   *   <li>0 ⇒ 传输层又失败，仍无从判断。</li>
   * </ul>
   *
   * <p>**不重新 injectAlbatross**（那是 doInject 的前半段，重复注入不是幂等操作），
   * 也不改任何跨仓协议。要彻底解决"这个插件在不在目标进程里"这个查询，应在 RPC 面
   * 加一个 get_loaded_plugins（根服务→agent 返回 pluginCache 的 dex/class 列表），
   * 见 doc/architecture/inject-and-rpc.md 的建议一节。
   */
  public int probePluginLoaded(int pid, String pluginDex, String pluginLib, String pluginClass,
                               String param1, int param2) {
    String[] rewritten = rewritePluginDex(pluginDex, pluginLib, pluginClass);
    if (rewritten == null)
      return -3;
    return client.loadPlugin(pid, appApgAgentDex, null, albatrossClassName,
        agentClassName, "albatross_load_init", albatrossInitFlags, null,
        rewritten[0], pluginLib, rewritten[1], param1, param2);
  }

  /**
   * 在已建立的连接上重新下发 agent/flags，不重连（运行选项变化时用；
   * 服务端只在路径变化时才重新注入 system_server）。
   */
  public void pushFlags() {
    client.setAppAgent(appApgAgentDex, null, albatrossClassName, agentClassName,
        "albatross_load_init", Albatross.FLAG_INJECT | Albatross.FLAG_INIT_RPC | albatrossInitFlags);
    client.setSystemServerAgent(systemAppAgentDex, systemInitClassName, "system_server",
        albatrossInitFlags, null, 3);
    try {
      client.setInjectFlags(injectFlags, null);
    } catch (Throwable e) {
      Albatross.log("set inject flags fail:" + e);
    }
  }

  /**
   * 内核模块隐藏（rwbp）：隐藏 agent dex/lib 等路径并对 libart/libc 做 smaps 归零。
   * 需要设备已加载 rwbp.ko，开启后不可撤销，返回是否可用。
   */
  public boolean supportExtendKpm() {
    return client.supportExtendKpm();
  }

  /**
   * 下发注入方式flag到服务端（作为后续 launch 注入的默认值），返回服务端是否接受
   */
  public boolean pushInjectFlags(int flags, String tempPath) {
    injectFlags = flags;
    return client.setInjectFlags(flags, tempPath);
  }


  public byte loadSystemPlugin(String pluginDex, String pluginClass, String param1, int param2) {
    String[] rewritten = rewritePluginDex(pluginDex, null, pluginClass);
    if (rewritten == null)
      return Const.DATA_ERR;
    return client.loadSystemPlugin(rewritten[0], null, rewritten[1], param1, param2);
  }


  public byte registerPlugin(int pluginId, String pluginDex, String pluginClass, String param1, int param2) {
    return registerPlugin(pluginId, pluginDex, null, pluginClass, param1, param2);
  }

  public byte registerPlugin(int pluginId, String pluginDex, String pluginLib, String pluginClass,
                             String param1, int param2) {
    /* 注册进插件表的是 launch 注入要用的路径/入口类：非 canonical 核心必须先
     * 改写到目标 namespace，否则按需启动时加载的是 canonical 插件 dex（找不到
     * 改名后的框架类）。 */
    String[] rewritten = rewritePluginDex(pluginDex, pluginLib, pluginClass);
    if (rewritten == null)
      return Const.DATA_ERR;
    return client.registerPlugin(pluginId, rewritten[0], pluginLib, rewritten[1], param1, param2);
  }

  public byte modifyPlugin(int pluginId, String pluginClass, String param1, int param2) {
    String mapped = mapPluginClass(pluginClass);
    if (PluginDelegate.shouldRejectModifyClass(pluginClass, mapped)) {
      /* 本地拒绝必须返回负码：modify_plugin 的 effect 合法区间是 0..4，DATA_ERR(4)
       * 正好是"class/param1/param2 三项都改成功"，用 4 表示拒绝会被上层当成功。 */
      Albatross.log("modify plugin " + pluginId + " rejected locally: no namespace mapping for "
          + pluginClass + " (需要重连或重新注册插件)");
      return Const.LOCAL_REJECT;
    }
    return client.modifyPlugin(pluginId, mapped, param1, param2);
  }

  public boolean deletePluginRule(int pluginId, String pkg) {
    try {
      if (Const.PKG_SYSTEM_SERVER.equals(pkg))
        return client.deletePluginRule(pluginId, Const.SYSTEM_UID);
      PackageInfo packageInfo = Albatross.currentApplication().getPackageManager().getPackageInfo(pkg, 0);
      int uid = packageInfo.applicationInfo.uid;
      return client.deletePluginRule(pluginId, uid);
    } catch (PackageManager.NameNotFoundException e) {
      return false;
    }
  }

  public byte addPluginRule(int pluginId, String pkg) {
    return addPluginRule(pluginId, pkg, null, null);
  }

  /**
   * 添加 launch 规则；processes/types 非空时携带进程名/组件类型过滤。
   *
   * <p>过滤规格由 target 包统一挂靠（共享 uid 下按包区分）。旧根服务没有
   * {@code add_plugin_rule_ex} 时返回 {@link Const#SET_FILTER_ERR}，绝不静默按 uid 全量注入。
   */
  public byte addPluginRule(int pluginId, String pkg, String processes, String types) {
    try {
      boolean filtered = !isEmpty(processes) || !isEmpty(types);
      if (Const.PKG_SYSTEM_SERVER.equals(pkg)) {
        /* system_server 伪目标是「立即加载进 system_server」，不走 launch 拦截，过滤无意义 */
        if (filtered)
          return Const.SET_FILTER_ERR;
        return client.addPluginRule(pluginId, Const.SYSTEM_UID, null);
      } else {
        ApplicationInfo applicationInfo = Albatross.currentApplication().getPackageManager().getApplicationInfo(pkg, 0);
        int uid = applicationInfo.uid;
        String processArg = Const.SYSTEM_UID == uid ? pkg : null;
        byte res;
        try {
          /* 总是走扩展入口：空规格表示「该 (uid,pkg) 无过滤」，会显式清掉 agent 上的旧过滤
           * （否则「先配了过滤、后又取消」会留下一条永远生效的旧规则）。
           * 旧根服务没有这个 RPC 时它不会被替换成 RPC stub，调用直接抛 UnsatisfiedLinkError
           * （getApiSignature 对根服务自身的 CMD_AUTO 方法返回 null，不能用来判存在）。
           * 只接这个错误：其它异常（连接断开等）照常抛给调用方，别吞掉真实故障。 */
          res = client.addPluginRuleEx(pluginId, uid, processArg, pkg, processes, types);
        } catch (UnsatisfiedLinkError e) {
          if (filtered) {
            /* 根服务太旧：没有带过滤的 RPC，明确失败（调用方提示更新核心包） */
            Albatross.log("add_plugin_rule_ex missing on server: " + e);
            return Const.SET_FILTER_ERR;
          }
          res = client.addPluginRule(pluginId, uid, processArg);
        }
        if (res == MISS_INFO) {
          PackageInfo packageInfo = Albatross.currentApplication().getPackageManager().getPackageInfo(pkg, 0);
          int versionCode = packageInfo.versionCode;
          String extraInfo = pkg + ":" + versionCode;
          client.setAppInfo(applicationInfo.uid, extraInfo);
          res = 0;
        }
        return res;
      }
    } catch (PackageManager.NameNotFoundException e) {
      return 0;
    }
  }

  private static boolean isEmpty(String value) {
    return value == null || value.isEmpty();
  }


  public byte deletePlugin(int pluginId) {
    return client.deletePlugin(pluginId, false);
  }

  public void setAppInfo(int uid, String extraInfo) {
    client.setAppInfo(uid, extraInfo);
  }

  public void stopServer() {
    client.stop();
    client.close();
    instance = null;
  }

  public boolean isClosed() {
    return client.isClosed();
  }

  public ShellExecResult shell(String command) throws DisconnectException {
    return client.execShell(command);
  }

  public String getPackageProcess(String targetPackage) throws PackageManager.NameNotFoundException {
    ApplicationInfo applicationInfo = null;
    int uid;
    if (Const.PKG_SYSTEM_SERVER.equals(targetPackage))
      uid = Const.SYSTEM_UID;
    else {
      applicationInfo = Albatross.currentApplication().getPackageManager().getApplicationInfo(targetPackage, 0);
      uid = applicationInfo.uid;
    }
    return client.uidProcesses(uid, false);
  }

  public void disconnection() {
    client.close();
    instance = null;
  }

  public boolean isLsposedInjected() {
    return client.isLsposedInjected();
  }

}
