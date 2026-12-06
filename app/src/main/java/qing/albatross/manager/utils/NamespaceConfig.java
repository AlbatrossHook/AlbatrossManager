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

import org.json.JSONObject;

import java.io.File;

/**
 * 核心包的目标命名空间（{@code <versionDir>/namespace.json}）。
 *
 * <p>核心包里的 agent/system_server dex 始终是 canonical 的；Manager 自己加载
 * canonical dex，注入载荷由根服务在设备上改写到这个 namespace。没有该文件的老包
 * 按 canonical 处理（与旧行为一致）。
 */
public final class NamespaceConfig {

  public static final String CANONICAL = "qing.albatross";

  private NamespaceConfig() {
  }

  /** agent dex 路径（{@code <versionDir>/agent/app_agent.dex}）-> versionDir。 */
  public static String versionDir(String agentDexPath) {
    if (agentDexPath == null)
      return null;
    File agent = new File(agentDexPath);
    File agentDir = agent.getParentFile();
    File versionDir = agentDir != null ? agentDir.getParentFile() : null;
    return versionDir != null ? versionDir.getAbsolutePath() : null;
  }

  public static String read(String agentDexPath) {
    String versionDir = versionDir(agentDexPath);
    if (versionDir == null)
      return CANONICAL;
    File file = new File(versionDir, "namespace.json");
    if (!file.isFile())
      return CANONICAL;
    String text = FileUtils.readFileToString(file);
    if (text == null || text.trim().isEmpty())
      return CANONICAL;
    try {
      JSONObject manifest = new JSONObject(text);
      // 新核心包：manager_namespace 是注入目标，namespace 仍是载荷自身的命名空间
      // （canonical）。老包只有 namespace，按它处理。
      String ns = manifest.optString("manager_namespace", "");
      if (ns.isEmpty())
        ns = manifest.optString("namespace", CANONICAL);
      return ns == null || ns.isEmpty() ? CANONICAL : ns;
    } catch (Throwable e) {
      return CANONICAL;
    }
  }
}
