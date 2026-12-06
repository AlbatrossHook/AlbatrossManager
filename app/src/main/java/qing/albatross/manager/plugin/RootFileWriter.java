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
import android.util.Base64;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import qing.albatross.manager.utils.ServerManager;

/**
 * 通过服务端 shell / 本机 su 把文件写到目标进程可读的位置。
 *
 * <p>Manager 自己写不了 /data/local/tmp 下的文件（app 沙箱），而目标进程又读不了
 * Manager 的私有目录，所以 dex / apk / so 必须先以 root 身份落到
 * /data/local/tmp/albatross/plugins/&lt;name&gt;/&lt;version&gt;/。命令长度受
 * execve 限制，内容按 32 KiB 分块 base64 传输，写完用 sha256sum 复核。
 */
public final class RootFileWriter {

  private static final String TAG = "RootFileWriter";
  private static final int CHUNK = 32 * 1024;
  private static final long MAX_FILE = 64L * 1024 * 1024;
  private static final Pattern SHA256_PATTERN = Pattern.compile("\\b([0-9a-fA-F]{64})\\b");
  private static final Pattern NUMBER_PATTERN = Pattern.compile("(\\d+)");

  private RootFileWriter() {
  }

  public static String publish(Context context, File source, String remotePath) throws IOException {
    byte[] data = readAll(source);
    ServerManager manager = ServerManager.getInstance(context);
    String directory = parent(remotePath);
    if (directory == null) {
      throw new IOException("bad remote path: " + remotePath);
    }
    // Write a sibling temp file and rename over the target: an interrupted
    // upgrade must not destroy the currently registered plugin artifact.
    String temporary = remotePath + ".new-" + System.nanoTime();
    if (!manager.runSuChecked("mkdir -p '" + escape(directory) + "'")) {
      throw new IOException("cannot create " + directory + " (root required)");
    }
    if (!manager.runSuChecked("rm -f '" + escape(temporary) + "'")) {
      throw new IOException("cannot replace " + temporary);
    }
    boolean published = false;
    try {
      if (data.length == 0) {
        if (!manager.runSuChecked(": > '" + escape(temporary) + "'")) {
          throw new IOException("cannot create empty " + temporary);
        }
      }
      String encoder = "base64 -d";
      for (int offset = 0; offset < data.length; offset += CHUNK) {
        int length = Math.min(CHUNK, data.length - offset);
        String encoded = Base64.encodeToString(data, offset, length, Base64.NO_WRAP);
        String redirect = offset == 0 ? ">" : ">>";
        if (writeChunk(manager, encoded, encoder, redirect, temporary)) {
          continue;
        }
        if (offset == 0) {
          encoder = "toybox base64 -d";
          if (writeChunk(manager, encoded, encoder, redirect, temporary)) {
            continue;
          }
        }
        throw new IOException("write failed at offset " + offset + ": " + temporary);
      }
      manager.runSuChecked("chmod 644 '" + escape(temporary) + "'");
      verify(manager, temporary, data);
      if (!manager.runSuChecked("mv -f '" + escape(temporary) + "' '"
          + escape(remotePath) + "'")) {
        throw new IOException("cannot replace " + remotePath);
      }
      published = true;
      return remotePath;
    } finally {
      if (!published) {
        manager.runSuChecked("rm -f '" + escape(temporary) + "'");
      }
    }
  }

  public static boolean delete(Context context, String remotePath) {
    try {
      return ServerManager.getInstance(context)
          .runSuChecked("rm -rf '" + escape(remotePath) + "'");
    } catch (Throwable e) {
      Log.w(TAG, "delete " + remotePath + " failed", e);
      return false;
    }
  }

  private static boolean writeChunk(ServerManager manager, String encoded, String encoder,
                                    String redirect, String remotePath) {
    String command = "echo '" + encoded + "' | " + encoder + " " + redirect + " '"
        + escape(remotePath) + "'";
    return manager.runSuChecked(command);
  }

  private static void verify(ServerManager manager, String remotePath, byte[] data)
      throws IOException {
    String actual = sha256Remote(manager, remotePath);
    if (actual != null) {
      if (!actual.equals(sha256(data))) {
        throw new IOException("sha256 mismatch after writing " + remotePath);
      }
      return;
    }
    String sizeText = manager.runSuCommand("wc -c < '" + escape(remotePath) + "'");
    Long size = lastNumber(sizeText);
    if (size == null || size != data.length) {
      throw new IOException("size mismatch after writing " + remotePath);
    }
    Log.w(TAG, "sha256sum unavailable; verified " + remotePath + " by size only");
  }

  private static String sha256Remote(ServerManager manager, String remotePath) {
    for (String tool : new String[]{"sha256sum", "toybox sha256sum", "busybox sha256sum"}) {
      String output = manager.runSuCommand(tool + " '" + escape(remotePath) + "'");
      if (output == null) {
        continue;
      }
      Matcher matcher = SHA256_PATTERN.matcher(output);
      if (matcher.find()) {
        return matcher.group(1).toLowerCase(Locale.US);
      }
    }
    return null;
  }

  private static Long lastNumber(String text) {
    if (text == null) {
      return null;
    }
    Matcher matcher = NUMBER_PATTERN.matcher(text);
    Long value = null;
    while (matcher.find()) {
      try {
        value = Long.parseLong(matcher.group(1));
      } catch (NumberFormatException ignore) {
      }
    }
    return value;
  }

  private static byte[] readAll(File source) throws IOException {
    long size = source.length();
    if (size > MAX_FILE) {
      throw new IOException(source + " is too large (" + size + " bytes)");
    }
    byte[] data = new byte[(int) size];
    try (InputStream input = new FileInputStream(source)) {
      int offset = 0;
      while (offset < data.length) {
        int read = input.read(data, offset, data.length - offset);
        if (read < 0) {
          break;
        }
        offset += read;
      }
      if (offset != data.length) {
        throw new IOException("short read from " + source);
      }
    }
    return data;
  }

  private static String sha256(byte[] data) throws IOException {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      byte[] hash = digest.digest(data);
      StringBuilder builder = new StringBuilder(hash.length * 2);
      for (byte item : hash) {
        builder.append(String.format(Locale.US, "%02x", item & 0xff));
      }
      return builder.toString();
    } catch (Exception e) {
      throw new IOException("sha256 unavailable", e);
    }
  }

  private static String parent(String path) {
    int index = path.lastIndexOf('/');
    return index > 0 ? path.substring(0, index) : null;
  }

  private static String escape(String value) {
    return value.replace("'", "'\\''");
  }
}
