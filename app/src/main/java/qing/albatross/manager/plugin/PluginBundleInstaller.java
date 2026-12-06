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
import android.os.Build;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import qing.albatross.manager.data.Plugin;
import qing.albatross.manager.data.PluginDatabaseHelper;
import qing.albatross.manager.data.PluginRuleDatabaseHelper;
import qing.albatross.manager.data.ServerDatabaseHelper;

/**
 * 把仓库 bundle 落到设备并注册成插件。
 *
 * <p>APK 形态复用既有的 pm install + PluginInstaller 链路（完整插件能力）；
 * dex 形态把产物放到 /data/local/tmp/albatross/plugins/&lt;name&gt;/&lt;version&gt;/
 * 后以 {@code repo:<name>} 为身份写入 plugins.db（纯 hook 能力，不支持插件自带的
 * Activity/资源）。
 */
public final class PluginBundleInstaller {

  private static final String TAG = "PluginBundleInstaller";

  private PluginBundleInstaller() {
  }

  /**
   * 仓库/本地文件安装共用的结果（字段定义见 {@link PluginInstallResult}）。
   * {@code published} 表示产物是否已下发到目标进程可读的设备目录。
   */
  public static final class Result extends PluginInstallResult {

    public static Result failure(String message) {
      Result result = new Result();
      result.ok = false;
      result.error = message;
      return result;
    }
  }

  public static Result install(Context context, PluginRepositoryClient.Entry entry,
                               List<String> targets, boolean enable) throws IOException {
    File downloads = new File(context.getCacheDir(), "plugin-repo/download");
    File bundleFile = PluginRepositoryClient.download(entry, downloads);
    try {
      return installBundle(context, bundleFile, entry, targets, enable);
    } finally {
      //noinspection ResultOfMethodCallIgnored
      bundleFile.delete();
    }
  }

  /** Install a single bundle URL (no index): metadata comes from its plugin.json. */
  public static Result installUrl(Context context, String url, List<String> targets,
                                  boolean enable) throws IOException {
    File downloads = new File(context.getCacheDir(), "plugin-repo/download");
    File bundleFile = PluginRepositoryClient.downloadUrl(url, downloads);
    try {
      PluginRepositoryClient.Entry entry =
          PluginRepositoryClient.entryFromBundle(bundleFile, url);
      return installBundle(context, bundleFile, entry, targets, enable);
    } finally {
      //noinspection ResultOfMethodCallIgnored
      bundleFile.delete();
    }
  }

  public static Result installBundle(Context context, File bundleFile,
                                     PluginRepositoryClient.Entry entry,
                                     List<String> targets, boolean enable) throws IOException {
    PluginRepositoryClient.Bundle bundle =
        PluginRepositoryClient.extract(context, bundleFile, entry);
    try {
      File privateDir = PluginArtifacts.bundleCacheDir(context, bundle.name, bundle.version);
      copy(bundle.dex, new File(privateDir, "plugin.dex"));
      copy(bundle.apk, new File(privateDir, "plugin.apk"));
      for (Map.Entry<String, File> item : bundle.libs.entrySet()) {
        File libDir = new File(privateDir, "lib/" + item.getKey());
        if (!libDir.exists() && !libDir.mkdirs()) {
          Log.w(TAG, "cannot create " + libDir);
        }
        copy(item.getValue(), new File(libDir, item.getValue().getName()));
      }
      String deviceDir = PluginArtifacts.deviceDir(context, bundle.name, bundle.version);
      if (bundle.apk != null) {
        return installApk(context, bundle, entry, targets, enable, deviceDir);
      }
      return installDex(context, bundle, entry, targets, enable, deviceDir, false);
    } finally {
      // The private copy above is authoritative; the extracted cache is disposable.
      if (bundle.root != null) {
        PluginArtifacts.deleteRecursive(bundle.root);
      }
    }
  }

  private static Result installApk(Context context, PluginRepositoryClient.Bundle bundle,
                                   PluginRepositoryClient.Entry entry, List<String> targets,
                                   boolean enable, String deviceDir) throws IOException {
    String remote = deviceDir + "plugin.apk";
    RootFileWriter.publish(context, bundle.apk, remote);
    List<String> effective = targets != null ? targets : bundle.targets;
    PluginInstaller.Result installed = PluginInstaller.install(
        context, null, remote, bundle.pluginClass, null, 0, effective, enable, true);
    if (!installed.ok) {
      return Result.failure(installed.error != null ? installed.error : "install failed");
    }
    PluginDatabaseHelper db = PluginDatabaseHelper.getInstance(context);
    Plugin plugin = db.getPluginByPackage(installed.packageName);
    if (plugin != null) {
      db.updatePluginMetadata(plugin, bundle.name, bundle.description, bundle.author,
          bundle.support);
      plugin.setVersion(bundle.version);
      plugin.setSha256(entry.bundleSha256);
      plugin.setOrigin(originOf(entry));
      plugin.setArtifactKind(PluginArtifacts.KIND_APK);
      db.updatePluginArtifactInfo(plugin);
    }
    Result result = new Result();
    result.ok = true;
    result.pluginName = bundle.name;
    result.packageName = installed.packageName;
    result.version = bundle.version;
    result.kind = PluginArtifacts.KIND_APK;
    result.pluginId = installed.pluginId;
    result.targets = installed.targetCount;
    result.synced = installed.synced;
    result.registered = installed.registered;
    return result;
  }

  /**
   * bundle 的裸 dex 分支：本地文件安装（{@link PluginFileInstaller}）也复用这一段。
   *
   * @param tolerantPublish 产物下发失败时是否继续（本地文件导入：canonical 副本已落盘，
   *                        连上服务端后由 {@link PluginArtifacts#materializePending} 补下发）
   */
  static Result installDex(Context context, PluginRepositoryClient.Bundle bundle,
                           PluginRepositoryClient.Entry entry, List<String> targets,
                           boolean enable, String deviceDir, boolean tolerantPublish)
      throws IOException {
    String remoteDex = deviceDir + "plugin.dex";
    String remoteLib = null;
    File library = pickLibrary(bundle);
    boolean published = true;
    try {
      RootFileWriter.publish(context, bundle.dex, remoteDex);
      if (library != null) {
        remoteLib = deviceDir + library.getName();
        RootFileWriter.publish(context, library, remoteLib);
      }
    } catch (Throwable e) {
      if (!tolerantPublish) {
        if (e instanceof IOException) {
          throw (IOException) e;
        }
        throw new IOException(e.getMessage() == null ? e.toString() : e.getMessage(), e);
      }
      Log.w(TAG, bundle.name + " 产物未下发（需要 root 或运行中的服务端）: " + e);
      published = false;
    }
    String packageName = PluginArtifacts.packageForName(bundle.name);
    PluginDatabaseHelper db = PluginDatabaseHelper.getInstance(context);
    PluginRuleDatabaseHelper rules = PluginRuleDatabaseHelper.getInstance(context);
    Plugin plugin = db.getPluginByPackage(packageName);
    /* 与本地文件导入同一策略：已在库里的插件保留原启用状态（重新安装不能把用户禁用
     * 过的插件悄悄打开），新行按调用方请求。 */
    boolean enabled = PluginFileInstaller.resolveEnabled(plugin, enable);
    List<String> effective = targets != null ? targets : bundle.targets;
    if (plugin == null) {
      plugin = new Plugin();
      plugin.setPackageName(packageName);
      plugin.setName(bundle.name);
      plugin.setClassName(bundle.pluginClass);
      plugin.setDescription(bundle.description);
      plugin.setAuthor(bundle.author);
      plugin.setSupportApps(bundle.support);
      plugin.setParams("");
      plugin.setFlags(0);
      plugin.setEnabled(enabled);
      plugin.setDexPath(remoteDex);
      plugin.setLibPath(remoteLib);
      plugin.setVersion(bundle.version);
      plugin.setSha256(entry.bundleSha256);
      plugin.setOrigin(originOf(entry));
      plugin.setArtifactKind(PluginArtifacts.KIND_DEX);
      long id = db.addPlugin(plugin);
      if (id < 0) {
        return Result.failure("cannot save plugin " + bundle.name);
      }
      plugin.setId(id);
    } else {
      db.updatePluginMetadata(plugin, bundle.name, bundle.description, bundle.author,
          bundle.support);
      plugin.setDexPath(remoteDex);
      plugin.setLibPath(remoteLib);
      plugin.setVersion(bundle.version);
      plugin.setSha256(entry.bundleSha256);
      plugin.setOrigin(originOf(entry));
      plugin.setArtifactKind(PluginArtifacts.KIND_DEX);
      db.updatePluginArtifactInfo(plugin);
      db.updatePluginSchedule(plugin, bundle.pluginClass, plugin.getParams(),
          plugin.getFlags(), enabled);
    }
    int targetCount = rules.getTargetPackages(packageName).size();
    if (effective != null && (targets != null || targetCount == 0)) {
      rules.deleteAllRulesForPlugin(packageName);
      targetCount = 0;
      for (String target : effective) {
        String trimmed = target == null ? "" : target.trim();
        if (!trimmed.isEmpty() && rules.addRule(plugin, trimmed) > 0) {
          targetCount++;
        }
      }
    }
    PluginDelegate.SyncReport report = new PluginDelegate.SyncReport();
    boolean synced = PluginDelegate.sync(ServerDatabaseHelper.getInstance(context), context, null,
        report);
    Result result = new Result();
    result.ok = true;
    result.pluginName = bundle.name;
    result.packageName = packageName;
    result.version = bundle.version;
    result.kind = PluginArtifacts.KIND_DEX;
    result.pluginId = plugin.getId();
    result.targets = targetCount;
    result.synced = synced;
    result.registered = report.registered;
    result.published = published;
    return result;
  }

  private static File pickLibrary(PluginRepositoryClient.Bundle bundle) {
    if (bundle.libs.isEmpty()) {
      return null;
    }
    List<String> candidates = new ArrayList<>();
    if (Build.SUPPORTED_ABIS != null) {
      for (String abi : Build.SUPPORTED_ABIS) {
        candidates.add(abi);
      }
    }
    for (String abi : candidates) {
      File library = bundle.libs.get(abi);
      if (library != null) {
        return library;
      }
    }
    Log.w(TAG, bundle.name + " has no native library for " + candidates);
    return null;
  }

  private static String originOf(PluginRepositoryClient.Entry entry) {
    String repo = entry.repo == null || entry.repo.isEmpty() ? "repo" : entry.repo;
    return repo + " " + entry.indexUrl;
  }

  private static void copy(File source, File destination) throws IOException {
    if (source == null) {
      return;
    }
    File parent = destination.getParentFile();
    if (parent != null && !parent.exists() && !parent.mkdirs()) {
      throw new IOException("cannot create " + parent);
    }
    try (InputStream input = new FileInputStream(source);
         OutputStream output = new FileOutputStream(destination)) {
      byte[] buffer = new byte[64 * 1024];
      int read;
      while ((read = input.read(buffer)) > 0) {
        output.write(buffer, 0, read);
      }
    }
  }
}
