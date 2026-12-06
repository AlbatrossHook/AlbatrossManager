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

import static qing.albatross.manager.data.Const.ALBATROSS_PLUGIN_AUTHOR;
import static qing.albatross.manager.data.Const.ALBATROSS_PLUGIN_CLASS;
import static qing.albatross.manager.data.Const.ALBATROSS_PLUGIN_DESCRIPTION;
import static qing.albatross.manager.data.Const.ALBATROSS_PLUGIN_KEY;
import static qing.albatross.manager.data.Const.ALBATROSS_PLUGIN_NAME;
import static qing.albatross.manager.data.Const.ALBATROSS_PLUGIN_SUPPORT_APPS;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipException;

import qing.albatross.manager.data.Plugin;
import qing.albatross.manager.data.PluginDatabaseHelper;
import qing.albatross.manager.data.PluginRuleDatabaseHelper;
import qing.albatross.manager.data.ServerDatabaseHelper;

/**
 * 从本地文件安装插件（界面 SAF 选择 / 广播给路径）。
 *
 * <p>按内容而非扩展名识别三种输入：
 * <ul>
 *   <li><b>插件 APK</b>：manifest 带 {@code albatross_plugin=true}（{@code force} 可绕过）；
 *       <b>不 pm install</b>，复制到 Manager 私有目录并从副本加载（参考 AlbatrossContainer）；</li>
 *   <li><b>标准插件 bundle</b>（{@code schema=albatross-plugin/1}，与 {@code albatross plugin
 *       publish}、插件仓库同格式）：复用仓库的校验/解包，apk 产物同样按副本处理；</li>
 *   <li><b>AlbatrossContainer legacy zip</b>（自己的 plugin.json：{@code id/version/entryClass/
 *       apk/classes.dex/lib}）：apk 成员按 APK 处理，否则按裸 dex 注册成 {@code repo:<id>}。</li>
 * </ul>
 *
 * <p>存储分两层：canonical 副本在 Manager 私有目录（写入不需要 root），目标进程可读的镜像
 * 在 {@link PluginArtifacts#deviceDir} 下（需要 root/服务端）。镜像下发失败时导入仍然成功，
 * 由 {@link PluginArtifacts#materializePending} 在连上服务端后补下发。
 */
public final class PluginFileInstaller {

  private static final String TAG = "PluginFileInstaller";
  private static final int MAX_ENTRIES = 512;
  private static final long MAX_ENTRY_BYTES = 32L * 1024 * 1024;
  private static final long MAX_TOTAL_BYTES = 96L * 1024 * 1024;
  private static final long MAX_LIB_BYTES = 64L * 1024 * 1024;
  private static final long MAX_MANIFEST_BYTES = 1024L * 1024;
  private static final Pattern PLUGIN_CLASS_PATTERN =
      Pattern.compile("^[A-Za-z_$][A-Za-z0-9_$.]*$");
  /** APK 包名（会比插件名宽一些：允许更长、段内下划线）。 */
  private static final Pattern PACKAGE_PATTERN = Pattern.compile("^[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+$");
  private static final Pattern DEX_ENTRY_PATTERN = Pattern.compile("^classes\\d*\\.dex$");
  /** legacy zip 的解包根（{@link #extractLegacy} 的成员都解到 {@code staging/content} 下）。 */
  static final String LEGACY_CONTENT_DIR = "content";

  private PluginFileInstaller() {
  }

  public enum Format {
    /** 系统插件 APK（zip 里有 AndroidManifest.xml）。 */
    APK,
    /** 标准插件 bundle（plugin.json schema=albatross-plugin/1）。 */
    BUNDLE,
    /** AlbatrossContainer 的 legacy plugin.zip。 */
    LEGACY_ZIP,
    UNKNOWN
  }

  /** 裸 APK 导入的可覆盖元数据；为 null 的字段从 APK manifest / 磁盘读取。 */
  public static final class ApkOptions {
    public String name;
    public String version;
    public String pluginClass;
    public String description;
    public String author;
    public String support;
    public String sha256;
    public String origin;
    /** 允许没有 albatross_plugin 元数据的 APK（界面/广播的「强制添加」）。 */
    public boolean force;
    /**
     * legacy zip 随附的 native so（staging 里的绝对路径）。与 {@link #libRelative} 同时非空时
     * 优先于 APK 内嵌的同 ABI so：先复制到插件私有目录再随主产物下发。
     */
    File libSource;
    /** 该 so 相对插件私有目录的落点（{@code lib/<abi>/<name>.so}）。 */
    String libRelative;
  }

  /** 安装一个本地文件；content URI 需先由调用方落成临时文件。 */
  public static PluginInstallResult install(Context context, File file, String sourceLabel,
                                           List<String> targets, boolean enable, boolean force,
                                           String overrideClass) {
    if (file == null || !file.isFile()) {
      return PluginInstallResult.failure("文件不存在: " + file);
    }
    try {
      Format format = detect(file);
      Log.i(TAG, "install " + file + " format=" + format + " source=" + sourceLabel);
      switch (format) {
        case APK: {
          ApkOptions options = new ApkOptions();
          options.pluginClass = overrideClass;
          options.force = force;
          options.origin = originOf(sourceLabel);
          return importApk(context, file, options, targets, enable);
        }
        case BUNDLE:
          return importBundle(context, file, sourceLabel, targets, enable);
        case LEGACY_ZIP:
          return importLegacyZip(context, file, sourceLabel, targets, enable, force, overrideClass);
        default:
          return PluginInstallResult.failure(
              "无法识别的插件文件（需要插件 apk 或包含 plugin.json 的 zip）: " + file.getName());
      }
    } catch (Throwable e) {
      Log.e(TAG, "install failed: " + file, e);
      String message = e.getMessage() == null ? e.toString() : e.getMessage();
      return PluginInstallResult.failure(message);
    }
  }

  public static Format detect(File file) throws IOException {
    ZipFile zip;
    try {
      zip = new ZipFile(file);
    } catch (ZipException e) {
      throw new IOException("不是 zip/apk 文件: " + file.getName(), e);
    }
    try {
      if (zip.getEntry("AndroidManifest.xml") != null) {
        return Format.APK;
      }
      ZipEntry manifestEntry = zip.getEntry("plugin.json");
      if (manifestEntry == null) {
        return Format.UNKNOWN;
      }
      JSONObject manifest = readJson(zip, manifestEntry);
      if (PluginRepositoryClient.PLUGIN_SCHEMA.equals(manifest.optString("schema"))) {
        return Format.BUNDLE;
      }
      if (!manifest.isNull("entryClass")) {
        return Format.LEGACY_ZIP;
      }
      return Format.UNKNOWN;
    } finally {
      try {
        zip.close();
      } catch (IOException ignore) {
      }
    }
  }

  // ---------------------------------------------------------------- APK 副本

  /**
   * 导入插件 APK 的副本（不 pm install）。
   *
   * <p>身份用 APK 自己的包名；同名包已存在时整行改成副本形态（副本优先：导入什么就加载什么）。
   * 插件自带的配置 Activity 需要系统安装包才能启动，副本形态下不可用。
   */
  public static PluginInstallResult importApk(Context context, File apk, ApkOptions options,
                                              List<String> targets, boolean enable) {
    PackageManager packageManager = context.getPackageManager();
    PackageInfo archive;
    try {
      archive = packageManager.getPackageArchiveInfo(apk.getAbsolutePath(),
          PackageManager.GET_META_DATA);
    } catch (Throwable e) {
      return PluginInstallResult.failure("无法解析 APK: " + e);
    }
    if (archive == null || archive.applicationInfo == null || archive.packageName == null) {
      return PluginInstallResult.failure("无法解析 APK: " + apk.getName());
    }
    ApplicationInfo applicationInfo = archive.applicationInfo;
    Bundle metaData = applicationInfo.metaData;
    String packageName = archive.packageName;
    if (!isValidPackageName(packageName)) {
      return PluginInstallResult.failure("APK 包名非法: " + packageName);
    }
    boolean isPlugin = metaData != null && metaData.getBoolean(ALBATROSS_PLUGIN_KEY, false);
    String declaredClass = options.pluginClass;
    if (declaredClass == null || declaredClass.trim().isEmpty()) {
      declaredClass = metaData == null ? null : metaData.getString(ALBATROSS_PLUGIN_CLASS);
    }
    // bundle 里的 plugin.json 是权威声明，可以给没有 albatross_plugin 元数据的 APK 指定入口类
    boolean declaredByCaller = declaredClass != null && !declaredClass.trim().isEmpty();
    if (!isPlugin && !options.force && !declaredByCaller) {
      return PluginInstallResult.failure(packageName
          + " 不是 Albatross 插件（缺少 albatross_plugin 元数据）");
    }
    String pluginClass;
    if (declaredByCaller) {
      pluginClass = declaredClass.trim();
    } else if (options.force) {
      pluginClass = "unknown";
    } else {
      return PluginInstallResult.failure("APK 未声明 plugin_class（可用 class 参数指定）");
    }
    if (!"unknown".equals(pluginClass) && !isValidPluginClass(pluginClass)) {
      return PluginInstallResult.failure("plugin_class 非法: " + pluginClass);
    }
    String version = options.version != null && !options.version.trim().isEmpty()
        ? options.version.trim()
        : versionFromArchive(archive);
    if (!PluginRepositoryClient.isValidVersion(version)) {
      return PluginInstallResult.failure("APK 版本号非法: " + version);
    }
    if (!"unknown".equals(pluginClass) && !apkContainsEntryClass(apk, pluginClass)) {
      return PluginInstallResult.failure("APK 的 classes*.dex 里找不到入口类 " + pluginClass);
    }
    String name = firstNonEmpty(options.name,
        metaData == null ? null : metaData.getString(ALBATROSS_PLUGIN_NAME));
    if (name == null) {
      name = labelOf(packageManager, applicationInfo);
    }
    String description = firstNonEmpty(options.description,
        metaData == null ? null : metaData.getString(ALBATROSS_PLUGIN_DESCRIPTION));
    String author = firstNonEmpty(options.author,
        metaData == null ? null : metaData.getString(ALBATROSS_PLUGIN_AUTHOR));
    String support = firstNonEmpty(options.support,
        metaData == null ? null : metaData.getString(ALBATROSS_PLUGIN_SUPPORT_APPS));
    String requestedLib = metaData == null ? null : metaData.getString("plugin_lib");

    File privateDir = PluginArtifacts.privateDir(context, packageName, version);
    File canonicalApk = new File(privateDir, "plugin.apk");
    try {
      copyFile(apk, canonicalApk);
    } catch (IOException e) {
      return PluginInstallResult.failure("复制 APK 失败: " + e.getMessage());
    }
    String sha256 = options.sha256;
    if (sha256 == null || sha256.trim().isEmpty()) {
      try {
        sha256 = PluginRepositoryClient.sha256(canonicalApk);
      } catch (IOException e) {
        return PluginInstallResult.failure("计算 APK 摘要失败: " + e.getMessage());
      }
    }
    String relativeLib = null;
    if (hasLibrary(options)) {
      /* legacy zip 声明的 so 是权威来源：落到本插件的私有目录（与 dex 形态同一落点），
       * 后面随主产物一起下发。P1-B：曾经整条丢弃 ⇒ 插件加载后 JNI 符号缺失且导入仍报成功。 */
      try {
        copyFile(options.libSource, new File(privateDir, options.libRelative));
      } catch (IOException e) {
        return PluginInstallResult.failure("复制 native lib 失败: " + e.getMessage());
      }
      relativeLib = options.libRelative;
    } else {
      try {
        relativeLib = extractNativeLibs(canonicalApk, new File(privateDir, "lib"), requestedLib);
      } catch (IOException e) {
        Log.w(TAG, "APK native lib 解包失败: " + e);
      }
    }
    String remoteDir = PluginArtifacts.deviceDir(context, packageName, version);
    List<Publish> plan = publishPlan(privateDir, remoteDir, canonicalApk, relativeLib);
    boolean published;
    try {
      for (Publish item : plan) {
        RootFileWriter.publish(context, item.local, item.remote);
      }
      published = true;
    } catch (Throwable e) {
      // 没有 root / 服务端时导入仍然生效（私有副本已落盘），连上后自动补下发
      Log.w(TAG, "APK 已导入但产物未下发（需要 root 或运行中的服务端）: " + e);
      published = false;
    }
    String remoteApk = plannedRemote(plan, Publish.ROLE_MAIN);
    /* 与 dex 形态一致：下发失败时不记录 so 的设备路径（注入链路会把 lib_path 原样传给目标
     * 进程，指向不存在的文件会让插件加载失败）。 */
    String remoteLib = published ? plannedRemote(plan, Publish.ROLE_LIB) : null;
    PluginInstallResult result = saveRow(context, packageName, name, version, pluginClass,
        description, author, support, firstNonEmpty(options.origin, originOf(apk.getName())),
        sha256, remoteApk, remoteLib, targets, enable, PluginArtifacts.KIND_APK_FILE);
    if (!result.ok) {
      return result;
    }
    result.pluginName = name;
    result.packageName = packageName;
    result.version = version;
    result.kind = PluginArtifacts.KIND_APK_FILE;
    result.published = published;
    return result;
  }

  // ------------------------------------------------------------ 标准插件 bundle

  private static PluginInstallResult importBundle(Context context, File bundleFile, String sourceLabel,
                                                  List<String> targets, boolean enable)
      throws IOException {
    PluginRepositoryClient.Entry entry =
        PluginRepositoryClient.entryFromBundle(bundleFile, "file:" + sourceLabel);
    PluginRepositoryClient.Bundle bundle =
        PluginRepositoryClient.extract(context, bundleFile, entry);
    try {
      if (bundle.apk != null) {
        ApkOptions options = new ApkOptions();
        options.name = bundle.name;
        options.version = bundle.version;
        options.pluginClass = bundle.pluginClass;
        options.description = bundle.description;
        options.author = bundle.author;
        options.support = bundle.support;
        options.origin = originOf(sourceLabel);
        options.force = true;
        List<String> effective = targets != null ? targets : bundle.targets;
        return importApk(context, bundle.apk, options, effective, enable);
      }
      File privateDir = PluginArtifacts.privateDir(context, bundle.name, bundle.version);
      copyFile(bundle.dex, new File(privateDir, "plugin.dex"));
      for (Map.Entry<String, File> item : bundle.libs.entrySet()) {
        File libDir = new File(privateDir, "lib/" + item.getKey());
        if (!libDir.exists() && !libDir.mkdirs()) {
          Log.w(TAG, "cannot create " + libDir);
        }
        copyFile(item.getValue(), new File(libDir, item.getValue().getName()));
      }
      String deviceDir = PluginArtifacts.deviceDir(context, bundle.name, bundle.version);
      PluginBundleInstaller.Result result =
          PluginBundleInstaller.installDex(context, bundle, entry, targets, enable, deviceDir, true);
      if (result.ok) {
        result.pluginName = bundle.name;
        result.version = bundle.version;
        result.kind = PluginArtifacts.KIND_DEX;
      }
      return result;
    } finally {
      if (bundle.root != null) {
        PluginArtifacts.deleteRecursive(bundle.root);
      }
    }
  }

  // -------------------------------------------------- AlbatrossContainer legacy

  private static PluginInstallResult importLegacyZip(Context context, File zipFile, String sourceLabel,
                                                     List<String> targets, boolean enable,
                                                     boolean force, String overrideClass)
      throws IOException {
    File staging = new File(context.getCacheDir(),
        "plugin-import/legacy-" + System.nanoTime());
    try {
      LegacyPackage legacy = extractLegacy(zipFile, staging);
      if (legacy.apk != null) {
        ApkOptions options = apkOptionsForLegacy(sourceLabel, legacy, force, overrideClass);
        List<String> effective = targets != null ? targets : legacy.targets;
        return importApk(context, legacy.apk, options, effective, enable);
      }
      if (legacy.dex == null) {
        return PluginInstallResult.failure("legacy zip 里没有 classes.dex 或 apk");
      }
      String entryClass = firstNonEmpty(overrideClass, legacy.entryClass);
      if (entryClass == null || !isValidPluginClass(entryClass)) {
        return PluginInstallResult.failure("legacy zip 缺少合法的 entryClass");
      }
      if (!"unknown".equals(entryClass) && !dexContainsEntryClass(legacy.dex, entryClass)) {
        return PluginInstallResult.failure("classes.dex 里找不到入口类 " + entryClass);
      }
      String packageName = PluginArtifacts.packageForName(legacy.id);
      File privateDir = PluginArtifacts.privateDir(context, legacy.id, legacy.version);
      File canonicalDex = new File(privateDir, "plugin.dex");
      copyFile(legacy.dex, canonicalDex);
      String sha256 = legacy.sha256;
      if (sha256 == null || sha256.trim().isEmpty()) {
        sha256 = PluginRepositoryClient.sha256(canonicalDex);
      }
      String relativeLib = legacy.libRelative;
      if (relativeLib != null) {
        /* 源是 staging/content/lib/<abi>/<name>（extractLegacy 的解包根），不是 staging 根。
         * P1-A：这里曾经按 staging 根拼路径 ⇒ 随附 so 永远"不存在"⇒ 导入必失败。 */
        copyFile(legacy.libSource, new File(privateDir, relativeLib));
      }
      String remoteDir = PluginArtifacts.deviceDir(context, legacy.id, legacy.version);
      List<Publish> plan = publishPlan(privateDir, remoteDir, canonicalDex, relativeLib);
      boolean published;
      try {
        for (Publish item : plan) {
          RootFileWriter.publish(context, item.local, item.remote);
        }
        published = true;
      } catch (Throwable e) {
        Log.w(TAG, "legacy dex 已导入但产物未下发（需要 root 或运行中的服务端）: " + e);
        published = false;
      }
      String remoteDex = plannedRemote(plan, Publish.ROLE_MAIN);
      String remoteLib = published ? plannedRemote(plan, Publish.ROLE_LIB) : null;
      List<String> effective = targets != null ? targets : legacy.targets;
      PluginInstallResult result = saveRow(context, packageName, legacy.name, legacy.version,
          entryClass, legacy.description, legacy.author, legacy.support, originOf(sourceLabel),
          sha256, remoteDex, remoteLib, effective, enable, PluginArtifacts.KIND_DEX);
      if (!result.ok) {
        return result;
      }
      result.pluginName = legacy.name;
      result.packageName = packageName;
      result.version = legacy.version;
      result.kind = PluginArtifacts.KIND_DEX;
      result.published = published;
      return result;
    } finally {
      PluginArtifacts.deleteRecursive(staging);
    }
  }

  /** legacy zip 的 apk 形态 → importApk 的元数据（含随附的 native so，见 {@link ApkOptions}）。 */
  static ApkOptions apkOptionsForLegacy(String sourceLabel, LegacyPackage legacy, boolean force,
                                        String overrideClass) {
    ApkOptions options = new ApkOptions();
    options.name = legacy.name;
    options.version = legacy.version;
    options.pluginClass = firstNonEmpty(overrideClass, legacy.entryClass);
    options.description = legacy.description;
    options.author = legacy.author;
    options.support = legacy.support;
    options.sha256 = legacy.apkSha256;
    options.origin = originOf(sourceLabel);
    options.force = force;
    // P1-B：apk 形态也要带上声明/校验过的 so，否则随附 so 被静默丢弃
    options.libSource = legacy.libSource;
    options.libRelative = legacy.libRelative;
    return options;
  }

  static final class LegacyPackage {
    String id;
    String name;
    String version;
    String entryClass;
    String description;
    String author;
    String support;
    String sha256;
    String apkSha256;
    /** 主 so 相对插件私有目录的路径（{@code lib/<abi>/<name>.so}），没有 so 时为 null。 */
    String libRelative;
    /** 主 so 在 staging 里的绝对路径（{@link #legacyContentFile} 解析），没有 so 时为 null。 */
    File libSource;
    File apk;
    File dex;
    final List<String> targets = new ArrayList<>();
  }

  /**
   * legacy zip 成员名校验：拒绝 zip-slip 形态与重复条目（安全相关的输入一律 fail-closed）。
   *
   * <p>旧实现把含 {@code ..} 的条目直接 {@code continue} 跳过：zip-slip 尝试被静默容忍，
   * 而"声明的 apk/so 找不到"会退化成莫名其妙的导入失败；重复条目更糟——解包结果取决于
   * zip 顺序（后写覆盖前写），同一个包在两台设备上可能装出不同内容。
   *
   * <p>目录条目允许（正常 zip 都带），但同样拒绝 {@code ..}/绝对路径/反斜杠分隔。
   */
  static void validateLegacyEntries(ZipFile zip) throws IOException {
    Set<String> seen = new HashSet<>();
    java.util.Enumeration<? extends ZipEntry> entries = zip.entries();
    while (entries.hasMoreElements()) {
      ZipEntry entry = entries.nextElement();
      String name = entry.getName();
      if (name.contains("..") || name.startsWith("/") || name.indexOf('\\') >= 0) {
        throw new IOException("legacy zip 成员名非法（zip-slip/绝对路径）: " + name);
      }
      if (!entry.isDirectory() && !seen.add(name)) {
        throw new IOException("legacy zip 有重复条目: " + name);
      }
    }
  }

  /**
   * 解包 AlbatrossContainer 的 plugin.zip：只接受 plugin.json / classes.dex / 声明的 apk /
   * lib/&lt;device-abi&gt;/*.so，并做 zip-slip、条目数、单条与总量上限检查。
   */
  private static LegacyPackage extractLegacy(File zipFile, File staging) throws IOException {
    File content = new File(staging, LEGACY_CONTENT_DIR);
    if (!content.mkdirs() && !content.isDirectory()) {
      throw new IOException("cannot create " + content);
    }
    LegacyPackage legacy = new LegacyPackage();
    long total = 0;
    int count = 0;
    try (ZipFile zip = new ZipFile(zipFile)) {
      ZipEntry manifestEntry = zip.getEntry("plugin.json");
      if (manifestEntry == null) {
        throw new IOException("legacy zip 缺少 plugin.json");
      }
      JSONObject manifest = readJson(zip, manifestEntry);
      legacy.id = requiredComponent(manifest, "id");
      legacy.version = requiredComponent(manifest, "version");
      legacy.name = firstNonEmpty(manifest.optString("name", null), legacy.id);
      legacy.entryClass = manifest.optString("entryClass", null);
      legacy.description = manifest.optString("description", "");
      legacy.support = supportOf(manifest);
      legacy.sha256 = emptyToNull(manifest.optString("sha256", null));
      legacy.targets.addAll(targetsOf(manifest.optJSONArray("pluginSupport")));
      int minSdk = manifest.optInt("minAndroidSdk", 0);
      if (minSdk > Build.VERSION.SDK_INT) {
        throw new IOException("插件要求 Android SDK " + minSdk + "，当前是 " + Build.VERSION.SDK_INT);
      }
      String apkMember = emptyToNull(manifest.optString("apk", null));
      /* 成员名先整体校验再解包：`..`/绝对路径/重复条目一律拒绝，不能"跳过算数"。
       * 旧实现只 `continue`：zip-slip 尝试被静默容忍，而声明成员找不到时会退化成
       * 莫名其妙的"缺少 apk/so"失败；重复条目则让解包结果取决于 zip 顺序。 */
      validateLegacyEntries(zip);
      List<String> abis = new ArrayList<>();
      List<String> deviceAbis = new ArrayList<>();
      java.util.Enumeration<? extends ZipEntry> entries = zip.entries();
      while (entries.hasMoreElements()) {
        ZipEntry entry = entries.nextElement();
        String name = entry.getName();
        if (entry.isDirectory()) {
          continue;
        }
        String[] parts = name.split("/");
        if (parts.length == 3 && "lib".equals(parts[0]) && parts[2].endsWith(".so")) {
          if (!abis.contains(parts[1])) {
            abis.add(parts[1]);
          }
          if (isDeviceAbi(parts[1]) && !deviceAbis.contains(parts[1])) {
            deviceAbis.add(parts[1]);
          }
        }
      }
      String chosenAbi = deviceAbis.isEmpty() ? null : pickDeviceAbi(deviceAbis);
      if (!abis.isEmpty() && chosenAbi == null) {
        throw new IOException("插件只带 " + abis + " 的 so，设备 ABI 是 "
            + Arrays.toString(Build.SUPPORTED_ABIS));
      }
      if (chosenAbi != null) {
        String requested = null;
        JSONObject nativeLibs = manifest.optJSONObject("nativeLibs");
        if (nativeLibs != null && !nativeLibs.isNull(chosenAbi)) {
          requested = new File(nativeLibs.optString(chosenAbi, "")).getName();
        }
        List<String> libNames = new ArrayList<>();
        entries = zip.entries();
        while (entries.hasMoreElements()) {
          ZipEntry entry = entries.nextElement();
          String name = entry.getName();
          String[] parts = name.split("/");
          if (entry.isDirectory() || parts.length != 3 || !"lib".equals(parts[0])
              || !chosenAbi.equals(parts[1]) || !parts[2].endsWith(".so")) {
            continue;
          }
          File target = legacyContentFile(staging, name);
          total = extractEntry(zip, entry, target, total, ++count);
          libNames.add(parts[2]);
        }
        Collections.sort(libNames);
        String chosen = chooseLib(libNames, requested);
        legacy.libRelative = "lib/" + chosenAbi + "/" + chosen;
        legacy.libSource = legacyContentFile(staging, legacy.libRelative);
      }
      if (apkMember != null) {
        ZipEntry entry = zip.getEntry(apkMember);
        if (entry == null) {
          throw new IOException("legacy zip 里缺少声明的 apk: " + apkMember);
        }
        File target = legacyContentFile(staging, "plugin.apk");
        total = extractEntry(zip, entry, target, total, ++count);
        legacy.apk = target;
        legacy.apkSha256 = legacy.sha256;
      } else {
        ZipEntry entry = zip.getEntry("classes.dex");
        if (entry == null) {
          throw new IOException("legacy zip 缺少 classes.dex");
        }
        File target = legacyContentFile(staging, "classes.dex");
        total = extractEntry(zip, entry, target, total, ++count);
        legacy.dex = target;
        if (legacy.sha256 != null) {
          String actual = PluginRepositoryClient.sha256(target);
          if (!legacy.sha256.equalsIgnoreCase(actual)) {
            throw new IOException("classes.dex 摘要与 plugin.json 不一致");
          }
        }
      }
      return legacy;
    }
  }

  // -------------------------------------------------------------------- DB

  /**
   * 重新导入一行已在库里的插件时**沿用它的启用状态**：导入（选文件/广播）的 {@code enable}
   * 只是"新行默认是否启用"，不能把用户已禁用的插件悄悄打开（重新导入通常只是换版本/换代
   * 副本）。新行按请求（调用方通常传 true）。
   */
  static boolean resolveEnabled(Plugin existing, boolean requested) {
    return existing != null ? existing.isEnabled() : requested;
  }

  private static PluginInstallResult saveRow(Context context, String packageName, String name,
                                             String version, String className, String description,
                                             String author, String support, String origin,
                                             String sha256, String dexPath, String libPath,
                                             List<String> targets, boolean enable, String kind) {
    PluginDatabaseHelper pluginDb = PluginDatabaseHelper.getInstance(context);
    PluginRuleDatabaseHelper ruleDb = PluginRuleDatabaseHelper.getInstance(context);
    Plugin plugin = pluginDb.getPluginByPackage(packageName);
    boolean enabled = resolveEnabled(plugin, enable);
    String safeDescription = description == null ? "" : description;
    String safeAuthor = author == null ? "" : author;
    String safeSupport = support == null ? "" : support;
    if (plugin == null) {
      plugin = new Plugin();
      plugin.setPackageName(packageName);
      plugin.setName(name);
      plugin.setClassName(className);
      plugin.setDescription(safeDescription);
      plugin.setAuthor(safeAuthor);
      plugin.setSupportApps(safeSupport);
      plugin.setParams("");
      plugin.setFlags(0);
      plugin.setEnabled(enabled);
      plugin.setDexPath(dexPath);
      plugin.setLibPath(libPath);
      plugin.setVersion(version);
      plugin.setSha256(sha256);
      plugin.setOrigin(origin);
      plugin.setArtifactKind(kind);
      long id = pluginDb.addPlugin(plugin);
      if (id < 0) {
        return PluginInstallResult.failure("插件保存失败: " + name);
      }
      plugin.setId(id);
    } else {
      pluginDb.updatePluginMetadata(plugin, name, safeDescription, safeAuthor, safeSupport);
      plugin.setDexPath(dexPath);
      plugin.setLibPath(libPath);
      plugin.setVersion(version);
      plugin.setSha256(sha256);
      plugin.setOrigin(origin);
      plugin.setArtifactKind(kind);
      pluginDb.updatePluginArtifactInfo(plugin);
      pluginDb.updatePluginSchedule(plugin, className, plugin.getParams(), plugin.getFlags(),
          enabled);
    }
    if (targets != null) {
      ruleDb.deleteAllRulesForPlugin(packageName);
      for (String target : targets) {
        String trimmed = target == null ? "" : target.trim();
        if (!trimmed.isEmpty()) {
          ruleDb.addRule(plugin, trimmed);
        }
      }
    }
    int targetCount = ruleDb.getTargetPackages(packageName).size();
    PluginDelegate.SyncReport report = new PluginDelegate.SyncReport();
    boolean synced = PluginDelegate.sync(ServerDatabaseHelper.getInstance(context), context, null,
        report);
    PluginInstallResult result = new PluginInstallResult();
    result.ok = true;
    result.pluginId = plugin.getId();
    result.targets = targetCount;
    result.synced = synced;
    result.registered = report.registered;
    return result;
  }

  // ------------------------------------------------------------- URI / 文件

  /** SAF/广播传进来文件展示名（content:// 走 OpenableColumns，没有就用路径末段）。 */
  public static String displayName(Context context, Uri uri) {
    if (uri == null) {
      return null;
    }
    String scheme = uri.getScheme();
    if ("content".equals(scheme)) {
      try (android.database.Cursor cursor = context.getContentResolver().query(uri,
          new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
        if (cursor != null && cursor.moveToFirst()) {
          String name = cursor.getString(0);
          if (name != null && !name.isEmpty()) {
            return name;
          }
        }
      } catch (Throwable ignore) {
      }
    }
    String path = uri.getLastPathSegment();
    if (path == null) {
      return null;
    }
    int slash = path.lastIndexOf('/');
    return slash >= 0 ? path.substring(slash + 1) : path;
  }

  /** 把 content:// / file:// 的内容落成临时文件（调用方负责删除）。 */
  public static File copyUri(Context context, Uri uri, File destination) throws IOException {
    File parent = destination.getParentFile();
    if (parent != null && !parent.exists() && !parent.mkdirs()) {
      throw new IOException("cannot create " + parent);
    }
    try (InputStream input = context.getContentResolver().openInputStream(uri)) {
      if (input == null) {
        throw new IOException("无法打开: " + uri);
      }
      try (OutputStream output = new FileOutputStream(destination)) {
        copyStream(input, output, MAX_TOTAL_BYTES);
      }
    }
    return destination;
  }

  /** 文件名清洗：去掉路径分隔符与控制字符，保留扩展名。 */
  public static String sanitizeFileName(String name, String fallback) {
    String candidate = name == null ? "" : name.trim();
    StringBuilder builder = new StringBuilder();
    for (int index = 0; index < candidate.length() && builder.length() < 96; index++) {
      char c = candidate.charAt(index);
      if (c == '/' || c == '\\' || c == ':' || c == 0 || Character.isISOControl(c)) {
        builder.append('_');
      } else {
        builder.append(c);
      }
    }
    String cleaned = builder.toString().trim();
    return cleaned.isEmpty() ? fallback : cleaned;
  }

  // -------------------------------------------------------------- 内部工具

  /**
   * legacy zip 成员在 staging 里的绝对路径。
   *
   * <p>成员解到 {@code staging/content} 下，所以任何相对路径都必须拼上这一层（P1-A：
   * 少了它会把 {@code staging/lib/<abi>/x.so} 当成源，而实际文件在
   * {@code staging/content/lib/<abi>/x.so}，导入必然抛 FileNotFoundException）。
   */
  static File legacyContentFile(File staging, String relative) {
    return new File(new File(staging, LEGACY_CONTENT_DIR), relative);
  }

  /** {@link ApkOptions} 里是否带 legacy zip 随附的 native so。 */
  static boolean hasLibrary(ApkOptions options) {
    return options != null && options.libSource != null && options.libRelative != null
        && !options.libRelative.isEmpty();
  }

  /** 导入产物的一条下发计划：本地文件 → 目标进程可读路径。 */
  static final class Publish {
    static final String ROLE_MAIN = "main";
    static final String ROLE_LIB = "lib";
    final String role;
    final File local;
    final String remote;

    Publish(String role, File local, String remote) {
      this.role = role;
      this.local = local;
      this.remote = remote;
    }
  }

  /**
   * 下发清单：canonical 主产物 + 可选的 native so。
   *
   * <p>设备侧 so 用扁平文件名（{@code remoteDir + libdemo.so}），与既有注入链路约定一致；
   * 本地 so 在 {@code privateDir/lib/<abi>/} 下（{@code relativeLib} 的相对基准是 privateDir）。
   * 纯函数（不做 IO、不依赖 Android），apk / dex 两条导入形态共用，单测钉住
   * "随附 so 必须进计划"（P1-B：apk 形态曾经整条丢弃）。
   */
  static List<Publish> publishPlan(File privateDir, String remoteDir, File mainFile,
                                   String relativeLib) {
    List<Publish> plan = new ArrayList<>(2);
    plan.add(new Publish(Publish.ROLE_MAIN, mainFile, remoteDir + mainFile.getName()));
    if (relativeLib != null && !relativeLib.isEmpty()) {
      File library = new File(privateDir, relativeLib);
      plan.add(new Publish(Publish.ROLE_LIB, library, remoteDir + library.getName()));
    }
    return plan;
  }

  /** 计划里某个角色的设备路径；没有该角色时返回 null。 */
  static String plannedRemote(List<Publish> plan, String role) {
    if (plan != null) {
      for (Publish item : plan) {
        if (item.role.equals(role)) {
          return item.remote;
        }
      }
    }
    return null;
  }

  private static String originOf(String sourceLabel) {
    return "file " + (sourceLabel == null ? "" : sourceLabel);
  }

  private static String versionFromArchive(PackageInfo archive) {
    String versionName = archive.versionName == null ? "" : archive.versionName.trim();
    if (PluginRepositoryClient.isValidVersion(versionName)) {
      return versionName;
    }
    return Long.toString(archive.getLongVersionCode());
  }

  private static String labelOf(PackageManager packageManager, ApplicationInfo applicationInfo) {
    try {
      CharSequence label = applicationInfo.loadLabel(packageManager);
      if (label != null && label.length() > 0) {
        return label.toString();
      }
    } catch (Throwable ignore) {
    }
    return applicationInfo.packageName;
  }

  private static boolean isValidPluginClass(String className) {
    return className != null && PLUGIN_CLASS_PATTERN.matcher(className).matches();
  }

  private static boolean isValidPackageName(String packageName) {
    return packageName != null && packageName.length() <= 127
        && PACKAGE_PATTERN.matcher(packageName).matches();
  }

  private static String firstNonEmpty(String first, String second) {
    if (first != null && !first.trim().isEmpty()) {
      return first.trim();
    }
    return emptyToNull(second);
  }

  private static String emptyToNull(String value) {
    return value == null || value.trim().isEmpty() ? null : value.trim();
  }

  private static String requiredComponent(JSONObject manifest, String key) throws IOException {
    String value = manifest.optString(key, null);
    if (value == null || value.trim().isEmpty()) {
      throw new IOException("plugin.json 缺少 " + key);
    }
    value = value.trim();
    boolean valid = "id".equals(key)
        ? (isValidPackageName(value) || PluginRepositoryClient.isValidName(value))
        : PluginRepositoryClient.isValidVersion(value);
    if (!valid) {
      throw new IOException("plugin.json 的 " + key + " 非法: " + value);
    }
    return value;
  }

  private static String supportOf(JSONObject manifest) {
    String support = manifest.optString("support", "");
    if (support != null && !support.isEmpty()) {
      return support;
    }
    JSONArray array = manifest.optJSONArray("pluginSupport");
    return array == null ? "" : String.join(",", targetsOf(array));
  }

  private static List<String> targetsOf(JSONArray array) {
    List<String> targets = new ArrayList<>();
    if (array == null) {
      return targets;
    }
    for (int index = 0; index < array.length(); index++) {
      String target = array.optString(index, "").trim();
      if (!target.isEmpty()) {
        targets.add(target);
      }
    }
    return targets;
  }

  private static JSONObject readJson(ZipFile zip, ZipEntry entry) throws IOException {
    if (entry.getSize() > MAX_MANIFEST_BYTES) {
      throw new IOException("plugin.json 过大: " + entry.getName());
    }
    ByteArrayOutputStream output = new ByteArrayOutputStream();
    try (InputStream input = zip.getInputStream(entry)) {
      byte[] buffer = new byte[16 * 1024];
      int read;
      while ((read = input.read(buffer)) > 0) {
        output.write(buffer, 0, read);
        if (output.size() > MAX_MANIFEST_BYTES) {
          throw new IOException("plugin.json 过大: " + entry.getName());
        }
      }
    }
    try {
      return new JSONObject(new String(output.toByteArray(), StandardCharsets.UTF_8));
    } catch (JSONException e) {
      throw new IOException("plugin.json 不是合法 JSON", e);
    }
  }

  /**
   * 解包插件 APK 里宿主 ABI 的 so，返回相对插件私有目录的主 so 路径
   * （{@code lib/<abi>/x.so}，与 legacy zip 的 lib 落点同一约定）。
   * 没有匹配 ABI 的 so 时返回 null（纯 Java 插件正常）。
   */
  private static String extractNativeLibs(File apk, File libRoot, String requested)
      throws IOException {
    Map<String, List<String>> byAbi = new LinkedHashMap<>();
    List<String> allAbis = new ArrayList<>();
    try (ZipFile zip = new ZipFile(apk)) {
      java.util.Enumeration<? extends ZipEntry> entries = zip.entries();
      while (entries.hasMoreElements()) {
        ZipEntry entry = entries.nextElement();
        if (entry.isDirectory()) {
          continue;
        }
        String[] parts = entry.getName().split("/");
        if (parts.length != 3 || !"lib".equals(parts[0]) || !parts[2].endsWith(".so")) {
          continue;
        }
        if (!allAbis.contains(parts[1])) {
          allAbis.add(parts[1]);
        }
        if (!isDeviceAbi(parts[1])) {
          continue;
        }
        List<String> names = byAbi.get(parts[1]);
        if (names == null) {
          names = new ArrayList<>();
          byAbi.put(parts[1], names);
        }
        if (!names.contains(parts[2])) {
          names.add(parts[2]);
        }
      }
      if (byAbi.isEmpty()) {
        if (!allAbis.isEmpty()) {
          Log.w(TAG, "插件 APK 只带 " + allAbis + " 的 so，设备 ABI 是 "
              + Arrays.toString(Build.SUPPORTED_ABIS) + "；跳过 native lib");
        }
        return null;
      }
      String abi = pickDeviceAbi(byAbi.keySet());
      List<String> names = byAbi.get(abi);
      Collections.sort(names);
      String chosen = chooseLib(names, requested);
      File abiDir = new File(libRoot, abi);
      if (!abiDir.exists() && !abiDir.mkdirs()) {
        throw new IOException("cannot create " + abiDir);
      }
      long total = 0;
      for (String name : names) {
        ZipEntry entry = zip.getEntry("lib/" + abi + "/" + name);
        File target = new File(abiDir, name);
        if (entry == null) {
          continue;
        }
        total += extractEntry(zip, entry, target, total, 0);
        if (total > MAX_TOTAL_BYTES) {
          throw new IOException("native lib 解包超过 " + MAX_TOTAL_BYTES + " 字节");
        }
      }
      // 与 legacy zip 同一相对约定（相对插件私有目录），便于共用下发计划
      return "lib/" + abi + "/" + chosen;
    }
  }

  /** 按设备的 ABI 偏好顺序挑一个 ABI。 */
  private static String pickDeviceAbi(java.util.Collection<String> abis) {
    for (String abi : Build.SUPPORTED_ABIS) {
      if (abis.contains(abi)) {
        return abi;
      }
    }
    for (String abi : abis) {
      return abi;
    }
    return null;
  }

  private static boolean isDeviceAbi(String abi) {
    for (String supported : Build.SUPPORTED_ABIS) {
      if (supported.equals(abi)) {
        return true;
      }
    }
    return false;
  }

  /**
   * 选主 so：{@code plugin_lib} 可写 {@code foo} / {@code libfoo} / {@code libfoo.so}，
   * 未指定时取字典序第一个。
   */
  private static String chooseLib(List<String> names, String requested) {
    String wanted = requested == null ? "" : requested.trim();
    if (!wanted.isEmpty()) {
      String bare = new File(wanted).getName();
      if (bare.endsWith(".so")) {
        bare = bare.substring(0, bare.length() - 3);
      }
      if (bare.startsWith("lib")) {
        bare = bare.substring(3);
      }
      for (String name : names) {
        String candidate = name.endsWith(".so") ? name.substring(0, name.length() - 3) : name;
        if (candidate.startsWith("lib")) {
          candidate = candidate.substring(3);
        }
        if (candidate.equals(bare)) {
          return name;
        }
      }
    }
    return names.get(0);
  }

  private static long extractEntry(ZipFile zip, ZipEntry entry, File target, long total, int count)
      throws IOException {
    if (count > MAX_ENTRIES) {
      throw new IOException("zip 条目超过 " + MAX_ENTRIES);
    }
    if (entry.getSize() > MAX_ENTRY_BYTES) {
      throw new IOException(entry.getName() + " 超过单条上限 " + MAX_ENTRY_BYTES + " 字节");
    }
    long limit = entry.getName().endsWith(".so") ? MAX_LIB_BYTES : MAX_ENTRY_BYTES;
    File parent = target.getParentFile();
    if (parent != null && !parent.exists() && !parent.mkdirs()) {
      throw new IOException("cannot create " + parent);
    }
    long written = 0;
    try (InputStream input = zip.getInputStream(entry);
         OutputStream output = new FileOutputStream(target)) {
      byte[] buffer = new byte[64 * 1024];
      int read;
      while ((read = input.read(buffer)) > 0) {
        written += read;
        total += read;
        if (written > limit) {
          throw new IOException(entry.getName() + " 超过 " + limit + " 字节");
        }
        if (total > MAX_TOTAL_BYTES) {
          throw new IOException("zip 解包超过 " + MAX_TOTAL_BYTES + " 字节");
        }
        output.write(buffer, 0, read);
      }
    } catch (IOException e) {
      // 不留半截产物
      //noinspection ResultOfMethodCallIgnored
      target.delete();
      throw e;
    }
    return total;
  }

  private static boolean apkContainsEntryClass(File apk, String className) {
    byte[] needle = descriptorOf(className);
    try (ZipFile zip = new ZipFile(apk)) {
      java.util.Enumeration<? extends ZipEntry> entries = zip.entries();
      while (entries.hasMoreElements()) {
        ZipEntry entry = entries.nextElement();
        if (entry.isDirectory() || !DEX_ENTRY_PATTERN.matcher(entry.getName()).matches()) {
          continue;
        }
        try (InputStream input = zip.getInputStream(entry)) {
          if (streamContains(input, needle)) {
            return true;
          }
        }
      }
    } catch (IOException e) {
      Log.w(TAG, "读取 APK dex 失败: " + e);
    }
    return false;
  }

  private static boolean dexContainsEntryClass(File dex, String className) {
    try (InputStream input = new FileInputStream(dex)) {
      return streamContains(input, descriptorOf(className));
    } catch (IOException e) {
      Log.w(TAG, "读取 dex 失败: " + e);
      return false;
    }
  }

  private static byte[] descriptorOf(String className) {
    return ("L" + className.replace('.', '/') + ";").getBytes(StandardCharsets.UTF_8);
  }

  /** 在流里按字面查描述符（ASCII 类名在 dex 的 MUTF-8 字符串区里就是原文）。 */
  private static boolean streamContains(InputStream input, byte[] needle) throws IOException {
    if (needle.length == 0) {
      return false;
    }
    byte[] buffer = new byte[64 * 1024 + needle.length];
    int carry = 0;
    while (true) {
      int read = input.read(buffer, carry, 64 * 1024);
      if (read < 0) {
        return false;
      }
      int length = carry + read;
      if (indexOf(buffer, length, needle) >= 0) {
        return true;
      }
      carry = Math.min(needle.length - 1, length);
      System.arraycopy(buffer, length - carry, buffer, 0, carry);
      if (read == 0) {
        return false;
      }
    }
  }

  private static int indexOf(byte[] haystack, int length, byte[] needle) {
    int limit = length - needle.length;
    for (int index = 0; index <= limit; index++) {
      boolean match = true;
      for (int offset = 0; offset < needle.length; offset++) {
        if (haystack[index + offset] != needle[offset]) {
          match = false;
          break;
        }
      }
      if (match) {
        return index;
      }
    }
    return -1;
  }

  /** 复制文件（父目录自动创建）；source 为 null 时什么都不做。包内可见供单测核对落点。 */
  static void copyFile(File source, File destination) throws IOException {
    if (source == null) {
      return;
    }
    File parent = destination.getParentFile();
    if (parent != null && !parent.exists() && !parent.mkdirs()) {
      throw new IOException("cannot create " + parent);
    }
    try (InputStream input = new FileInputStream(source);
         OutputStream output = new FileOutputStream(destination)) {
      copyStream(input, output, MAX_TOTAL_BYTES);
    }
  }

  private static void copyStream(InputStream input, OutputStream output, long limit)
      throws IOException {
    byte[] buffer = new byte[64 * 1024];
    long total = 0;
    int read;
    while ((read = input.read(buffer)) > 0) {
      total += read;
      if (total > limit) {
        throw new IOException("文件超过 " + limit + " 字节");
      }
      output.write(buffer, 0, read);
    }
  }
}
