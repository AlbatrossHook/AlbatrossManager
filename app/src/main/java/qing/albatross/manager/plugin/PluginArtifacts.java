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
import android.content.pm.PackageManager;
import android.util.Log;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import qing.albatross.manager.data.Plugin;
import qing.albatross.manager.data.PluginDatabaseHelper;
import qing.albatross.manager.data.ServerDatabaseHelper;

/**
 * 解析插件的注入产物：包名插件用已安装 APK 的 sourceDir，仓库安装的 dex 插件用
 * plugins.db 里记录的设备路径。仓库插件以 {@code repo:<name>} 作为插件身份
 * （package_name 列），因此规则、启用状态等既有逻辑无需区分两种形态。
 */
public final class PluginArtifacts {

  private static final String TAG = "PluginArtifacts";
  public static final String PACKAGE_PREFIX = "repo:";
  public static final String PLUGINS_DIR = "plugins";
  /** 已安装包插件：dex_path 为空，注入时取已安装 APK 的 sourceDir。 */
  public static final String KIND_APK = "apk";
  /** 从本地 APK 导入的副本：不装包，注入时直接读设备上的 plugin.apk。 */
  public static final String KIND_APK_FILE = "apk-file";
  /** 裸 dex 产物（仓库 dex 插件 / bundle dex / 容器 legacy zip）。 */
  public static final String KIND_DEX = "dex";
  private static final ExecutorService CLEANUP = Executors.newSingleThreadExecutor();
  private static final AtomicBoolean MATERIALIZING = new AtomicBoolean();
  /**
   * 等待"当前这一轮补下发结束"的回调（{@link #materializeAsync(Context, Runnable)}）。
   * 补下发完成前插件产物还读不到，注册循环必须先跳过、之后在这里重试。
   */
  private static final List<Runnable> MATERIALIZE_CALLBACKS = new ArrayList<>();

  private PluginArtifacts() {
  }

  public static String packageForName(String name) {
    return PACKAGE_PREFIX + name;
  }

  public static String nameForPackage(String packageName) {
    if (packageName != null && packageName.startsWith(PACKAGE_PREFIX)) {
      return packageName.substring(PACKAGE_PREFIX.length());
    }
    return packageName;
  }

  public static boolean isDexPlugin(Plugin plugin) {
    return plugin != null && plugin.isDexPlugin();
  }

  /**
   * @throws PackageManager.NameNotFoundException 包名插件未安装、或 dex 文件已丢失
   */
  public static String dexPath(Context context, Plugin plugin)
      throws PackageManager.NameNotFoundException {
    if (plugin == null) {
      throw new PackageManager.NameNotFoundException("plugin is null");
    }
    if (plugin.isDexPlugin()) {
      File file = new File(plugin.getDexPath());
      if (!file.isFile()) {
        throw new PackageManager.NameNotFoundException(
            "plugin dex missing: " + plugin.getDexPath());
      }
      return file.getAbsolutePath();
    }
    return context.getPackageManager().getPackageInfo(plugin.getPackageName(), 0)
        .applicationInfo.sourceDir;
  }

  public static String libPath(Plugin plugin) {
    if (plugin == null || plugin.getLibPath() == null || plugin.getLibPath().isEmpty()) {
      return null;
    }
    File file = new File(plugin.getLibPath());
    return file.isFile() ? file.getAbsolutePath() : null;
  }

  /** Manager 私有目录里保留一份解包产物，设备上的副本丢失时可重新下发。 */
  public static File bundleCacheDir(Context context, String name, String version) {
    File dir = new File(context.getFilesDir(), "plugin-repo/" + name + "/" + version);
    if (!dir.exists() && !dir.mkdirs()) {
      Log.w(TAG, "cannot create " + dir);
    }
    return dir;
  }

  /** 目标进程可读的插件目录（/data/local/tmp/albatross/plugins/）。 */
  public static String devicePluginsRoot(Context context) {
    String root = null;
    try {
      root = ServerDatabaseHelper.getInstance(context).getRootPath();
    } catch (Throwable ignore) {
    }
    if (root == null || root.isEmpty()) {
      root = "/data/local/tmp/albatross/";
    }
    if (!root.endsWith("/")) {
      root += "/";
    }
    return root + PLUGINS_DIR + "/";
  }

  public static String deviceDir(Context context, String name, String version) {
    return devicePluginsRoot(context) + name + "/" + version + "/";
  }

  /**
   * 导入产物的 canonical 副本目录（Manager 私有目录，写入不需要 root）。
   * 设备上的副本丢失/换根路径/导入时没有 root 都会从这里重新下发。
   */
  public static File privateDir(Context context, String name, String version) {
    return bundleCacheDir(context, name, version);
  }

  /** canonical 副本里的插件主产物（plugin.apk / plugin.dex / classes.dex）。 */
  public static File canonicalArtifact(Context context, Plugin plugin) {
    if (plugin == null || !plugin.isDexPlugin()) {
      return null;
    }
    String fileName = new File(plugin.getDexPath()).getName();
    if (fileName.isEmpty()) {
      return null;
    }
    File dir = privateDir(context, nameForPackage(plugin.getPackageName()), versionOf(plugin));
    return new File(dir, fileName);
  }

  /** canonical 副本里记录的 native so（在 lib/&lt;abi&gt;/ 下按文件名查找）。 */
  public static File canonicalLibrary(Context context, Plugin plugin) {
    if (plugin == null || plugin.getLibPath() == null || plugin.getLibPath().isEmpty()) {
      return null;
    }
    File libRoot = new File(privateDir(context, nameForPackage(plugin.getPackageName()),
        versionOf(plugin)), "lib");
    File[] abis = libRoot.listFiles();
    if (abis == null) {
      return null;
    }
    String fileName = new File(plugin.getLibPath()).getName();
    for (File abi : abis) {
      File candidate = new File(abi, fileName);
      if (abi.isDirectory() && candidate.isFile()) {
        return candidate;
      }
    }
    return null;
  }

  /** 设备上的产物是否存在（dex_path 为空 = 已安装包插件，不走副本）。 */
  public static boolean isMaterialized(Plugin plugin) {
    return plugin != null && plugin.isDexPlugin() && new File(plugin.getDexPath()).isFile();
  }

  /**
   * 用 canonical 副本重建设备侧产物，成功后回写 dex_path/lib_path。
   *
   * <p>目标 app 进程读不到 Manager 私有目录，注入链路只认设备上可读的路径，
   * 所以这份镜像必须存在；写它需要 root（服务端 shell 优先、本机 su 兜底）。
   *
   * @return 是否下发成功
   */
  public static boolean materialize(Context context, Plugin plugin) {
    File canonical = canonicalArtifact(context, plugin);
    if (canonical == null || !canonical.isFile()) {
      return false;
    }
    String name = nameForPackage(plugin.getPackageName());
    String version = versionOf(plugin);
    String directory = deviceDir(context, name, version);
    try {
      String remote = directory + canonical.getName();
      RootFileWriter.publish(context, canonical, remote);
      String remoteLib = null;
      File library = canonicalLibrary(context, plugin);
      if (library != null) {
        remoteLib = directory + library.getName();
        RootFileWriter.publish(context, library, remoteLib);
      }
      plugin.setDexPath(remote);
      plugin.setLibPath(remoteLib);
      PluginDatabaseHelper.getInstance(context).updatePluginArtifactInfo(plugin);
      Log.i(TAG, "materialized " + plugin.getPackageName() + " -> " + remote
          + (remoteLib == null ? "" : " lib=" + remoteLib));
      return true;
    } catch (Throwable e) {
      Log.w(TAG, "materialize failed: " + plugin.getPackageName()
          + " (需要 root 或运行中的服务端)", e);
      return false;
    }
  }

  /** 补下发所有"有 canonical 副本但设备镜像缺失"的插件，返回成功条数。 */
  public static int materializePending(Context context) {
    int published = 0;
    List<Plugin> plugins;
    try {
      plugins = PluginDatabaseHelper.getInstance(context).getAllPlugins();
    } catch (Throwable e) {
      Log.w(TAG, "materializePending: cannot read plugins", e);
      return 0;
    }
    for (Plugin plugin : plugins) {
      if (!plugin.isDexPlugin() || isMaterialized(plugin)) {
        continue;
      }
      if (materialize(context, plugin)) {
        published++;
      }
    }
    return published;
  }

  /**
   * 后台补下发：连上服务端 / 同步插件时调用。签发 su/RPC 可能阻塞，
   * 绝不能跑在主线程上；正在补下发时重复调用直接跳过。
   */
  public static void materializeAsync(Context context) {
    materializeAsync(context, null);
  }

  /**
   * 后台补下发；{@code onComplete} 在**这一轮补下发结束**后执行（仍在后台线程，
   * 可以发 su/RPC）。
   *
   * <p>"正在补下发时直接跳过"不能把回调一起丢掉：注册循环先跑、补下发后跑，正好是
   * 旧实现里"插件产物还缺 → 注册被跳过 → 同步却报成功"的竞态。所以回调登记在
   * {@link #MATERIALIZE_CALLBACKS} 里，由 {@link #runMaterializeCallbacks()} 在
   * 本轮末尾统一执行；若登记时上一轮已经结束（CAS 抢占成功）则新起一轮再执行。
   */
  public static void materializeAsync(Context context, Runnable onComplete) {
    final Context application = context.getApplicationContext();
    if (onComplete != null) {
      synchronized (MATERIALIZE_CALLBACKS) {
        MATERIALIZE_CALLBACKS.add(onComplete);
      }
    }
    if (!MATERIALIZING.compareAndSet(false, true)) {
      return;
    }
    CLEANUP.execute(() -> {
      try {
        int published = materializePending(application);
        if (published > 0) {
          Log.i(TAG, "materializeAsync: republished " + published + " plugin artifact(s)");
        }
      } finally {
        /* 先放开标志、再跑回调：这样回调登记与"本轮已结束但还没清空列表"之间不会
         * 出现既没被本轮执行、也没触发新一轮的孤儿（见方法注释）。 */
        MATERIALIZING.set(false);
        runMaterializeCallbacks();
      }
    });
  }

  /** 执行并清空本轮登记的补下发回调；单个回调失败不影响其它回调。 */
  static void runMaterializeCallbacks() {
    List<Runnable> callbacks;
    synchronized (MATERIALIZE_CALLBACKS) {
      callbacks = new ArrayList<>(MATERIALIZE_CALLBACKS);
      MATERIALIZE_CALLBACKS.clear();
    }
    for (Runnable callback : callbacks) {
      try {
        callback.run();
      } catch (Throwable e) {
        Log.w(TAG, "materialize callback failed", e);
      }
    }
  }

  private static String versionOf(Plugin plugin) {
    String version = plugin.getVersion();
    return version == null ? "" : version;
  }

  /** 删除仓库插件的设备副本与私有缓存（包名插件不受影响）。 */
  public static void cleanup(Context context, Plugin plugin) {
    if (plugin == null || !plugin.isDexPlugin()) {
      return;
    }
    String directory = parent(plugin.getDexPath());
    if (directory != null) {
      RootFileWriter.delete(context, directory);
    }
    File cache = new File(context.getFilesDir(),
        "plugin-repo/" + nameForPackage(plugin.getPackageName()));
    deleteRecursive(cache);
  }

  /**
   * 从 UI 删除插件时不能在主线程发 root shell（su/RPC 可能阻塞），
   * DB 行删除仍同步完成，文件清理丢到后台顺序执行。
   */
  public static void cleanupAsync(Context context, Plugin plugin) {
    if (plugin == null || !plugin.isDexPlugin()) {
      return;
    }
    Context application = context.getApplicationContext();
    CLEANUP.execute(() -> {
      try {
        // A quick delete+reinstall can re-create the row before this runs.
        if (PluginDatabaseHelper.getInstance(application)
            .getPluginByPackage(plugin.getPackageName()) != null) {
          return;
        }
      } catch (Throwable ignore) {
      }
      cleanup(application, plugin);
    });
  }

  public static void deleteRecursive(File file) {
    if (file == null || !file.exists()) {
      return;
    }
    File[] children = file.listFiles();
    if (children != null) {
      for (File child : children) {
        deleteRecursive(child);
      }
    }
    if (!file.delete()) {
      Log.w(TAG, "cannot delete " + file);
    }
  }

  private static String parent(String path) {
    if (path == null) {
      return null;
    }
    int index = path.lastIndexOf('/');
    return index > 0 ? path.substring(0, index) : null;
  }
}
