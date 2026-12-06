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
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;

/**
 * 静态插件仓库客户端：拉取 index.json、下载 bundle、校验 SHA-256 并安全解包。
 *
 * <p>协议与 Python CLI（albatross plugin/repo）一致：仓库目录是
 * {@code index.json + plugins/<name>/<version>/<bundle>.zip}；bundle 内必须
 * 有 plugin.json，并且至少包含 plugin.dex 或 plugin.apk。解包只接受白名单条目，
 * 每个产物都按 manifest 里的 sha256/size 复核。
 */
public final class PluginRepositoryClient {

  public static final String REPO_SCHEMA = "albatross-plugin-repo/1";
  public static final String PLUGIN_SCHEMA = "albatross-plugin/1";
  private static final String TAG = "PluginRepositoryClient";
  private static final int MAX_INDEX_BYTES = 8 * 1024 * 1024;
  private static final int MAX_BUNDLE_BYTES = 64 * 1024 * 1024;
  private static final int MAX_ENTRY_BYTES = 32 * 1024 * 1024;
  private static final int MAX_ENTRIES = 64;
  private static final long CACHE_TTL_MS = 5 * 60 * 1000;
  private static final Pattern NAME_PATTERN =
      Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$");
  private static final Pattern VERSION_PATTERN =
      Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._+-]{0,63}$");
  private static final Pattern SHA256_PATTERN = Pattern.compile("^[0-9a-f]{64}$");
  private static final Pattern LIB_PATTERN = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,127}\\.so$");
  private static final String[] ABIS = {"arm64-v8a", "armeabi-v7a", "x86_64", "x86"};

  private PluginRepositoryClient() {
  }

  /** 插件名/版本号的合法性（本地文件安装复用同一套规则，避免两处漂移）。 */
  public static boolean isValidName(String name) {
    return name != null && NAME_PATTERN.matcher(name).matches();
  }

  public static boolean isValidVersion(String version) {
    return version != null && VERSION_PATTERN.matcher(version).matches();
  }

  public static final class Entry {
    public String name;
    public String version;
    public String pluginClass;
    public String description = "";
    public String author = "";
    public String support = "";
    public int minApi = 26;
    public final List<String> targets = new ArrayList<>();
    public String bundleUrl;
    public String bundleSha256;
    public long bundleSize;
    public String indexUrl;
    public String repo = "";

    public String label() {
      return name + "@" + version;
    }
  }

  public static final class Bundle {
    public String name;
    public String version;
    public String pluginClass;
    public String description = "";
    public String author = "";
    public String support = "";
    public int minApi = 26;
    public final List<String> targets = new ArrayList<>();
    public File root;
    public File dex;
    public File apk;
    public File sidecar;
    public final Map<String, File> libs = new LinkedHashMap<>();
  }

  public static List<Entry> list(Context context, String repoUrls, boolean refresh)
      throws IOException {
    List<String> urls = splitUrls(repoUrls);
    if (urls.isEmpty()) {
      throw new IOException("no plugin repository configured");
    }
    List<Entry> result = new ArrayList<>();
    IOException last = null;
    for (String url : urls) {
      try {
        result.addAll(fetchIndex(context, normalizeIndexUrl(url), refresh));
      } catch (IOException e) {
        last = e;
        Log.w(TAG, "repository " + url + " failed: " + e.getMessage());
      }
    }
    if (result.isEmpty() && last != null) {
      throw last;
    }
    Collections.sort(result, (left, right) -> {
      int byName = left.name.compareTo(right.name);
      if (byName != 0) {
        return byName;
      }
      return compareVersions(right.version, left.version);
    });
    return result;
  }

  public static List<Entry> fetchIndex(Context context, String indexUrl, boolean refresh)
      throws IOException {
    if (!indexUrl.startsWith("http://") && !indexUrl.startsWith("https://")) {
      throw new IOException("repository url must be http(s): " + indexUrl);
    }
    File cache = new File(context.getCacheDir(),
        "plugin-repo/index-" + sha1(indexUrl.getBytes()) + ".json");
    JSONObject cached = readCache(cache);
    long now = System.currentTimeMillis();
    if (!refresh && cached != null
        && now - cached.optLong("fetched_at", 0) < CACHE_TTL_MS) {
      try {
        return parseIndex(cached.getJSONObject("index"), indexUrl);
      } catch (JSONException | IOException ignore) {
        // fall through to a network refresh
      }
    }
    String etag = cached != null ? cached.optString("etag", null) : null;
    Response response;
    try {
      response = httpGet(indexUrl, etag, MAX_INDEX_BYTES);
    } catch (IOException e) {
      if (cached != null) {
        Log.w(TAG, "using cached " + indexUrl + ": " + e.getMessage());
        try {
          return parseIndex(cached.getJSONObject("index"), indexUrl);
        } catch (JSONException ignored) {
        }
      }
      throw e;
    }
    if (response.body == null) {
      if (cached == null) {
        throw new IOException(indexUrl + " returned not-modified without a cached index");
      }
      try {
        return parseIndex(cached.getJSONObject("index"), indexUrl);
      } catch (JSONException e) {
        throw new IOException("cached index is corrupted", e);
      }
    }
    JSONObject root;
    try {
      root = new JSONObject(new String(response.body, "UTF-8"));
    } catch (Exception e) {
      throw new IOException(indexUrl + ": invalid JSON", e);
    }
    List<Entry> entries = parseIndex(root, indexUrl);
    try {
      JSONObject holder = new JSONObject();
      holder.put("fetched_at", now);
      if (response.etag != null) {
        holder.put("etag", response.etag);
      }
      holder.put("index", root);
      writeFile(cache, holder.toString().getBytes("UTF-8"));
    } catch (Exception e) {
      Log.w(TAG, "cannot cache index: " + e.getMessage());
    }
    return entries;
  }

  public static File download(Entry entry, File destinationDir) throws IOException {
    URL url;
    if (entry.bundleUrl.contains("://")) {
      // The bundle may live outside the repository (releases/CDN): an index.json kept in
      // git then only carries URLs, and the absolute URL is used as-is.
      url = new URL(entry.bundleUrl);
      String protocol = url.getProtocol();
      if (!"http".equals(protocol) && !"https".equals(protocol)) {
        throw new IOException(entry.label() + ": unsupported bundle protocol " + protocol);
      }
    } else {
      if (entry.bundleUrl.startsWith("/") || entry.bundleUrl.contains("..")) {
        throw new IOException(entry.label() + ": bundle url must be a relative path");
      }
      url = new URL(new URL(entry.indexUrl), entry.bundleUrl);
      if (!"http".equals(url.getProtocol()) && !"https".equals(url.getProtocol())) {
        throw new IOException(entry.label() + ": unsupported bundle protocol " + url.getProtocol());
      }
    }
    if (!destinationDir.exists() && !destinationDir.mkdirs()) {
      throw new IOException("cannot create " + destinationDir);
    }
    File destination = File.createTempFile("plugin-", ".zip", destinationDir);
    File temporary = new File(destinationDir, destination.getName() + ".part");
    HttpURLConnection connection = null;
    boolean downloaded = false;
    try {
      connection = (HttpURLConnection) url.openConnection();
      connection.setConnectTimeout(15000);
      connection.setReadTimeout(30000);
      connection.setInstanceFollowRedirects(true);
      connection.setRequestProperty("User-Agent", "albatross-manager");
      int status = connection.getResponseCode();
      if (status != 200) {
        throw new IOException("HTTP " + status + " for " + url);
      }
      long declared = connection.getContentLengthLong();
      if (declared > MAX_BUNDLE_BYTES) {
        throw new IOException("bundle is too large (" + declared + " bytes)");
      }
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      long total = 0;
      try (InputStream input = new BufferedInputStream(connection.getInputStream());
           OutputStream output = new FileOutputStream(temporary)) {
        byte[] buffer = new byte[64 * 1024];
        while (true) {
          int read = input.read(buffer);
          if (read < 0) {
            break;
          }
          total += read;
          if (total > MAX_BUNDLE_BYTES) {
            throw new IOException("bundle exceeds " + MAX_BUNDLE_BYTES + " bytes");
          }
          digest.update(buffer, 0, read);
          output.write(buffer, 0, read);
        }
      }
      String sha256 = hex(digest.digest());
      if (entry.bundleSize > 0 && total != entry.bundleSize) {
        throw new IOException(entry.label() + ": bundle size mismatch (expected "
            + entry.bundleSize + ", got " + total + ")");
      }
      if (!sha256.equalsIgnoreCase(entry.bundleSha256)) {
        throw new IOException(entry.label() + ": bundle sha256 mismatch; refusing to install");
      }
      replaceTemp(temporary, destination);
      downloaded = true;
      return destination;
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IOException("sha256 unavailable", e);
    } finally {
      if (connection != null) {
        connection.disconnect();
      }
      if (temporary.exists()) {
        //noinspection ResultOfMethodCallIgnored
        temporary.delete();
      }
      if (!downloaded) {
        //noinspection ResultOfMethodCallIgnored
        destination.delete();
      }
    }
  }

  /** Download a single bundle URL (no index entry): trust the URL, verify its manifest. */
  public static File downloadUrl(String url, File destinationDir) throws IOException {
    if (!url.startsWith("http://") && !url.startsWith("https://")) {
      throw new IOException("plugin url must be http(s): " + url);
    }
    if (!destinationDir.exists() && !destinationDir.mkdirs()) {
      throw new IOException("cannot create " + destinationDir);
    }
    File destination = File.createTempFile("plugin-", ".zip", destinationDir);
    File temporary = new File(destinationDir, destination.getName() + ".part");
    HttpURLConnection connection = null;
    boolean downloaded = false;
    try {
      connection = (HttpURLConnection) new URL(url).openConnection();
      connection.setConnectTimeout(15000);
      connection.setReadTimeout(30000);
      connection.setInstanceFollowRedirects(true);
      connection.setRequestProperty("User-Agent", "albatross-manager");
      int status = connection.getResponseCode();
      if (status != HttpURLConnection.HTTP_OK) {
        throw new IOException("HTTP " + status + " for " + url);
      }
      long declared = connection.getContentLengthLong();
      if (declared > MAX_BUNDLE_BYTES) {
        throw new IOException("plugin bundle is too large (" + declared + " bytes)");
      }
      long total = 0;
      try (InputStream input = new BufferedInputStream(connection.getInputStream());
           OutputStream output = new FileOutputStream(temporary)) {
        byte[] buffer = new byte[64 * 1024];
        while (true) {
          int read = input.read(buffer);
          if (read < 0) {
            break;
          }
          total += read;
          if (total > MAX_BUNDLE_BYTES) {
            throw new IOException("plugin bundle exceeds " + MAX_BUNDLE_BYTES + " bytes");
          }
          output.write(buffer, 0, read);
        }
      }
      replaceTemp(temporary, destination);
      downloaded = true;
      return destination;
    } finally {
      if (connection != null) {
        connection.disconnect();
      }
      if (temporary.exists()) {
        //noinspection ResultOfMethodCallIgnored
        temporary.delete();
      }
      if (!downloaded) {
        //noinspection ResultOfMethodCallIgnored
        destination.delete();
      }
    }
  }

  private static void replaceTemp(File temporary, File destination) throws IOException {
    if (destination.exists() && !destination.delete()) {
      throw new IOException("cannot replace " + destination);
    }
    if (!temporary.renameTo(destination)) {
      throw new IOException("cannot rename " + temporary + " to " + destination);
    }
  }

  /** Build an Entry from a bundle's own plugin.json (single-URL install). */
  public static Entry entryFromBundle(File bundleFile, String origin) throws IOException {
    JSONObject manifest = readManifestFromZip(bundleFile);
    if (!PLUGIN_SCHEMA.equals(manifest.optString("schema"))) {
      throw new IOException("unsupported plugin.json schema");
    }
    Entry entry = new Entry();
    entry.name = manifest.optString("name", "");
    entry.version = manifest.optString("version", "");
    if (!NAME_PATTERN.matcher(entry.name).matches()
        || !VERSION_PATTERN.matcher(entry.version).matches()) {
      throw new IOException("plugin bundle has an invalid name/version");
    }
    entry.pluginClass = manifest.isNull("plugin_class") ? null
        : manifest.optString("plugin_class", null);
    entry.minApi = manifest.optInt("min_api", 26);
    entry.description = manifest.optString("description", "");
    entry.author = manifest.optString("author", "");
    entry.support = manifest.optString("support", "");
    copyTargets(entry.targets, manifest.optJSONArray("targets"));
    entry.bundleSha256 = sha256(bundleFile);
    entry.bundleSize = bundleFile.length();
    entry.repo = "url";
    entry.indexUrl = origin;
    return entry;
  }

  private static JSONObject readManifestFromZip(File bundleFile) throws IOException {
    try (ZipFile archive = new ZipFile(bundleFile)) {
      ZipEntry item = archive.getEntry("plugin.json");
      if (item == null) {
        throw new IOException("not a plugin bundle (missing plugin.json)");
      }
      if (item.getSize() > MAX_ENTRY_BYTES) {
        throw new IOException("plugin.json is too large");
      }
      ByteArrayOutputStream output = new ByteArrayOutputStream();
      try (InputStream input = archive.getInputStream(item)) {
        byte[] buffer = new byte[16 * 1024];
        int read;
        while ((read = input.read(buffer)) > 0) {
          output.write(buffer, 0, read);
          if (output.size() > MAX_ENTRY_BYTES) {
            throw new IOException("plugin.json is too large");
          }
        }
      }
      return new JSONObject(new String(output.toByteArray(), "UTF-8"));
    } catch (JSONException e) {
      throw new IOException("invalid plugin.json", e);
    } catch (java.util.zip.ZipException e) {
      throw new IOException("not a plugin bundle: " + bundleFile, e);
    }
  }

  public static Bundle extract(Context context, File bundleFile, Entry entry) throws IOException {
    File root = new File(context.getCacheDir(),
        "plugin-repo/extract/" + entry.name + "-" + entry.version + "-" + System.currentTimeMillis());
    PluginArtifacts.deleteRecursive(root);
    if (!root.mkdirs()) {
      throw new IOException("cannot create " + root);
    }
    try {
      unzip(bundleFile, root);
      JSONObject manifest = readManifest(new File(root, "plugin.json"));
      if (!PLUGIN_SCHEMA.equals(manifest.optString("schema"))) {
        throw new IOException("unsupported plugin.json schema");
      }
      String name = manifest.optString("name", "");
      String version = manifest.optString("version", "");
      if (!entry.name.equals(name) || !entry.version.equals(version)) {
        throw new IOException("bundle metadata does not match the index (" + name + "@"
            + version + " vs " + entry.label() + ")");
      }
      Bundle bundle = new Bundle();
      bundle.name = name;
      bundle.version = version;
      bundle.root = root;
      String pluginClass = manifest.isNull("plugin_class") ? null
          : manifest.optString("plugin_class", null);
      bundle.pluginClass = pluginClass != null && !pluginClass.isEmpty()
          ? pluginClass : entry.pluginClass;
      if (bundle.pluginClass == null || bundle.pluginClass.isEmpty()) {
        throw new IOException(entry.label() + ": bundle has no plugin_class");
      }
      bundle.minApi = manifest.optInt("min_api", entry.minApi);
      bundle.description = manifest.optString("description", entry.description);
      bundle.author = manifest.optString("author", entry.author);
      bundle.support = manifest.optString("support", entry.support);
      copyTargets(bundle.targets, manifest.optJSONArray("targets"));
      if (bundle.targets.isEmpty()) {
        bundle.targets.addAll(entry.targets);
      }
      JSONObject artifacts = manifest.optJSONObject("artifacts");
      if (artifacts == null) {
        throw new IOException(entry.label() + ": plugin.json has no artifacts");
      }
      bundle.dex = verifyArtifact(root, artifacts.optJSONObject("dex"), "plugin.dex");
      bundle.apk = verifyArtifact(root, artifacts.optJSONObject("apk"), "plugin.apk");
      if (bundle.dex == null && bundle.apk == null) {
        throw new IOException(entry.label() + ": bundle needs plugin.dex or plugin.apk");
      }
      bundle.sidecar = new File(root, "plugin.dex.json");
      if (!bundle.sidecar.isFile()) {
        bundle.sidecar = null;
      }
      JSONArray libs = artifacts.optJSONArray("libs");
      if (libs != null) {
        for (int index = 0; index < libs.length(); index++) {
          JSONObject item = libs.optJSONObject(index);
          if (item == null) {
            continue;
          }
          String abi = item.optString("abi", "");
          if (!isAbi(abi)) {
            throw new IOException(entry.label() + ": unsupported abi " + abi);
          }
          File library = verifyArtifact(root, item, "lib/" + abi + "/");
          if (library != null) {
            bundle.libs.put(abi, library);
          }
        }
      }
      return bundle;
    } catch (IOException e) {
      PluginArtifacts.deleteRecursive(root);
      throw e;
    }
  }

  public static int compareVersions(String left, String right) {
    String[] a = left.split("\\+", 2)[0].split("[._-]");
    String[] b = right.split("\\+", 2)[0].split("[._-]");
    int common = Math.min(a.length, b.length);
    for (int index = 0; index < common; index++) {
      boolean numericA = a[index].matches("\\d+");
      boolean numericB = b[index].matches("\\d+");
      if (numericA && numericB) {
        int compared = Long.compare(Long.parseLong(a[index]), Long.parseLong(b[index]));
        if (compared != 0) {
          return compared;
        }
      } else if (numericA != numericB) {
        return numericA ? 1 : -1;
      } else {
        int compared = a[index].compareTo(b[index]);
        if (compared != 0) {
          return compared;
        }
      }
    }
    if (a.length == b.length) {
      return 0;
    }
    String[] longer = a.length > b.length ? a : b;
    boolean extraPrerelease = false;
    for (int index = common; index < longer.length; index++) {
      if (!longer[index].matches("\\d+")) {
        extraPrerelease = true;
        break;
      }
    }
    if (extraPrerelease) {
      return a.length > b.length ? -1 : 1;
    }
    return a.length > b.length ? 1 : -1;
  }

  // ---------------------------------------------------------------------
  // internals

  private static final class Response {
    final byte[] body;
    final String etag;

    Response(byte[] body, String etag) {
      this.body = body;
      this.etag = etag;
    }
  }

  private static Response httpGet(String url, String etag, int limit) throws IOException {
    HttpURLConnection connection = null;
    try {
      connection = (HttpURLConnection) new URL(url).openConnection();
      connection.setConnectTimeout(10000);
      connection.setReadTimeout(20000);
      connection.setInstanceFollowRedirects(true);
      connection.setRequestProperty("User-Agent", "albatross-manager");
      connection.setRequestProperty("Accept", "application/json");
      if (etag != null && !etag.isEmpty()) {
        connection.setRequestProperty("If-None-Match", etag);
      }
      int status = connection.getResponseCode();
      if (status == HttpURLConnection.HTTP_NOT_MODIFIED) {
        return new Response(null, etag);
      }
      if (status != HttpURLConnection.HTTP_OK) {
        throw new IOException("HTTP " + status + " for " + url);
      }
      long declared = connection.getContentLengthLong();
      if (declared > limit) {
        throw new IOException("response is too large (" + declared + " bytes)");
      }
      ByteArrayOutputStream output = new ByteArrayOutputStream();
      try (InputStream input = new BufferedInputStream(connection.getInputStream())) {
        byte[] buffer = new byte[64 * 1024];
        while (true) {
          int read = input.read(buffer);
          if (read < 0) {
            break;
          }
          output.write(buffer, 0, read);
          if (output.size() > limit) {
            throw new IOException("response exceeds " + limit + " bytes");
          }
        }
      }
      return new Response(output.toByteArray(), connection.getHeaderField("ETag"));
    } finally {
      if (connection != null) {
        connection.disconnect();
      }
    }
  }

  private static JSONObject readCache(File cache) {
    if (!cache.isFile() || cache.length() > MAX_INDEX_BYTES) {
      return null;
    }
    try (InputStream input = new FileInputStream(cache)) {
      ByteArrayOutputStream output = new ByteArrayOutputStream();
      byte[] buffer = new byte[16 * 1024];
      int read;
      while ((read = input.read(buffer)) > 0) {
        output.write(buffer, 0, read);
        if (output.size() > MAX_INDEX_BYTES) {
          return null;
        }
      }
      return new JSONObject(new String(output.toByteArray(), "UTF-8"));
    } catch (Exception e) {
      return null;
    }
  }

  private static List<Entry> parseIndex(JSONObject root, String indexUrl)
      throws IOException {
    if (!REPO_SCHEMA.equals(root.optString("schema"))) {
      throw new IOException(indexUrl + ": unsupported schema " + root.optString("schema"));
    }
    JSONArray plugins = root.optJSONArray("plugins");
    if (plugins == null) {
      throw new IOException(indexUrl + ": plugins must be an array");
    }
    String repo = root.optString("name", "");
    if (repo.isEmpty()) {
      try {
        repo = new URL(indexUrl).getHost();
      } catch (Exception e) {
        repo = indexUrl;
      }
    }
    List<Entry> entries = new ArrayList<>();
    for (int pluginIndex = 0; pluginIndex < plugins.length(); pluginIndex++) {
      JSONObject plugin = plugins.optJSONObject(pluginIndex);
      if (plugin == null) {
        continue;
      }
      String name = plugin.optString("name", "");
      if (!NAME_PATTERN.matcher(name).matches()) {
        throw new IOException(indexUrl + ": invalid plugin name " + name);
      }
      JSONArray versions = plugin.optJSONArray("versions");
      if (versions == null) {
        continue;
      }
      for (int versionIndex = 0; versionIndex < versions.length(); versionIndex++) {
        JSONObject item = versions.optJSONObject(versionIndex);
        if (item == null) {
          continue;
        }
        Entry entry = new Entry();
        entry.name = name;
        entry.version = item.optString("version", "");
        if (!VERSION_PATTERN.matcher(entry.version).matches()) {
          throw new IOException(indexUrl + ": invalid version " + entry.version);
        }
        entry.pluginClass = item.isNull("plugin_class") ? null
            : item.optString("plugin_class", null);
        entry.minApi = item.optInt("min_api", 26);
        entry.description = item.optString("description", plugin.optString("description", ""));
        entry.author = item.optString("author", plugin.optString("author", ""));
        entry.support = item.optString("support", "");
        copyTargets(entry.targets, item.optJSONArray("targets"));
        JSONObject artifacts = item.optJSONObject("artifacts");
        if (artifacts == null
            || (artifacts.optJSONObject("dex") == null && artifacts.optJSONObject("apk") == null)) {
          throw new IOException(indexUrl + ": " + entry.label() + " needs dex or apk");
        }
        JSONObject bundle = item.optJSONObject("bundle");
        if (bundle == null) {
          throw new IOException(indexUrl + ": " + entry.label() + " is missing bundle");
        }
        entry.bundleUrl = bundle.optString("url", "");
        entry.bundleSha256 = bundle.optString("sha256", "");
        entry.bundleSize = bundle.optLong("size", 0);
        if (entry.bundleUrl.isEmpty() || !SHA256_PATTERN.matcher(entry.bundleSha256).matches()) {
          throw new IOException(indexUrl + ": " + entry.label() + " has an invalid bundle");
        }
        entry.indexUrl = indexUrl;
        entry.repo = repo;
        entries.add(entry);
      }
    }
    return entries;
  }

  private static void copyTargets(List<String> target, JSONArray array) {
    if (array == null) {
      return;
    }
    for (int index = 0; index < array.length(); index++) {
      String value = array.optString(index, "").trim();
      if (!value.isEmpty()) {
        target.add(value);
      }
    }
  }

  private static void unzip(File bundleFile, File root) throws IOException {
    String canonicalRoot = root.getCanonicalPath() + File.separator;
    int count = 0;
    long total = 0;
    try (ZipInputStream zip = new ZipInputStream(
        new BufferedInputStream(new FileInputStream(bundleFile)))) {
      ZipEntry item;
      while ((item = zip.getNextEntry()) != null) {
        if (item.isDirectory()) {
          continue;
        }
        String name = item.getName().replace('\\', '/');
        if (!allowedEntry(name)) {
          throw new IOException("unexpected bundle entry " + name);
        }
        if (++count > MAX_ENTRIES) {
          throw new IOException("bundle has too many entries");
        }
        byte[] data = readEntry(zip, MAX_ENTRY_BYTES);
        total += data.length;
        if (total > (long) MAX_BUNDLE_BYTES * 2) {
          throw new IOException("bundle expands beyond the size limit");
        }
        File target = new File(root, name);
        if (!target.getCanonicalPath().startsWith(canonicalRoot)) {
          throw new IOException("bundle entry escapes the target directory: " + name);
        }
        File parent = target.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
          throw new IOException("cannot create " + parent);
        }
        try (OutputStream output = new FileOutputStream(target)) {
          output.write(data);
        }
      }
    }
  }

  private static boolean allowedEntry(String name) {
    if ("plugin.json".equals(name) || "plugin.dex".equals(name)
        || "plugin.dex.json".equals(name) || "plugin.apk".equals(name)
        || "plugin.apk.json".equals(name)) {
      return true;
    }
    if (!name.startsWith("lib/")) {
      return false;
    }
    String[] parts = name.split("/");
    if (parts.length != 3 || !isAbi(parts[1])) {
      return false;
    }
    return LIB_PATTERN.matcher(parts[2]).matches();
  }

  private static boolean isAbi(String abi) {
    for (String item : ABIS) {
      if (item.equals(abi)) {
        return true;
      }
    }
    return false;
  }

  private static byte[] readEntry(InputStream input, int limit) throws IOException {
    ByteArrayOutputStream output = new ByteArrayOutputStream();
    byte[] buffer = new byte[64 * 1024];
    while (true) {
      int read = input.read(buffer);
      if (read < 0) {
        break;
      }
      output.write(buffer, 0, read);
      if (output.size() > limit) {
        throw new IOException("bundle entry exceeds " + limit + " bytes");
      }
    }
    return output.toByteArray();
  }

  private static JSONObject readManifest(File manifest) throws IOException {
    if (!manifest.isFile()) {
      throw new IOException("bundle is missing plugin.json");
    }
    try (InputStream input = new FileInputStream(manifest)) {
      ByteArrayOutputStream output = new ByteArrayOutputStream();
      byte[] buffer = new byte[16 * 1024];
      int read;
      while ((read = input.read(buffer)) > 0) {
        output.write(buffer, 0, read);
        if (output.size() > MAX_ENTRY_BYTES) {
          throw new IOException("plugin.json is too large");
        }
      }
      return new JSONObject(new String(output.toByteArray(), "UTF-8"));
    } catch (JSONException e) {
      throw new IOException("invalid plugin.json", e);
    }
  }

  private static File verifyArtifact(File root, JSONObject artifact, String expectedPath)
      throws IOException {
    if (artifact == null) {
      return null;
    }
    String path = artifact.optString("path", "");
    String sha256 = artifact.optString("sha256", "");
    long size = artifact.optLong("size", -1);
    if (path.isEmpty() || !SHA256_PATTERN.matcher(sha256).matches() || size < 0) {
      throw new IOException("invalid artifact entry " + path);
    }
    if (!path.startsWith(expectedPath)) {
      throw new IOException("artifact " + path + " does not match " + expectedPath);
    }
    File file = new File(root, path);
    if (!file.isFile() || file.length() != size) {
      throw new IOException("artifact " + path + " is missing or truncated");
    }
    if (!sha256(file).equalsIgnoreCase(sha256)) {
      throw new IOException("artifact " + path + " sha256 mismatch");
    }
    return file;
  }

  public static String sha256(File file) throws IOException {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      try (InputStream input = new BufferedInputStream(new FileInputStream(file))) {
        byte[] buffer = new byte[64 * 1024];
        int read;
        while ((read = input.read(buffer)) > 0) {
          digest.update(buffer, 0, read);
        }
      }
      return hex(digest.digest());
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IOException("sha256 unavailable", e);
    }
  }

  private static String sha1(byte[] data) {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-1");
      return hex(digest.digest(data));
    } catch (java.security.NoSuchAlgorithmException e) {
      return "index";
    }
  }

  private static String hex(byte[] data) {
    StringBuilder builder = new StringBuilder(data.length * 2);
    for (byte item : data) {
      builder.append(String.format(Locale.US, "%02x", item & 0xff));
    }
    return builder.toString();
  }

  private static String normalizeIndexUrl(String url) {
    String trimmed = url.trim();
    if (trimmed.endsWith(".json")) {
      return trimmed;
    }
    while (trimmed.endsWith("/")) {
      trimmed = trimmed.substring(0, trimmed.length() - 1);
    }
    return trimmed + "/index.json";
  }

  private static List<String> splitUrls(String value) {
    List<String> result = new ArrayList<>();
    if (value == null) {
      return result;
    }
    for (String item : value.split("[,\\s]+")) {
      String trimmed = item.trim();
      if (!trimmed.isEmpty()) {
        result.add(trimmed);
      }
    }
    return result;
  }

  private static void writeFile(File file, byte[] data) throws IOException {
    File parent = file.getParentFile();
    if (parent != null && !parent.exists() && !parent.mkdirs()) {
      throw new IOException("cannot create " + parent);
    }
    try (OutputStream output = new FileOutputStream(file)) {
      output.write(data);
    }
  }
}
