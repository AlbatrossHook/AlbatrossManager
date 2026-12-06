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

/**
 * Manager 侧对 launch 过滤规格的轻量校验。
 *
 * <p>语法与 system_server agent 的 {@code LaunchFilter} 一致；这里先挡一道，避免把 agent
 * 会拒绝的规格写进 rules DB（写进去之后每次重放都会被拒，规则看起来「配了却没生效」）。
 * 真正的匹配语义只在 agent 里实现。
 */
public final class LaunchFilterSpec {
  private LaunchFilterSpec() {
  }

  /** @return 错误提示；null 表示两个规格都合法（空 = 不限制）。 */
  public static String validate(String processes, String componentTypes) {
    String error = check(processes, false, "进程名");
    if (error != null)
      return error;
    return check(componentTypes, true, "组件类型");
  }

  private static String check(String spec, boolean allowSpace, String label) {
    if (spec == null || spec.trim().isEmpty())
      return null;
    if (spec.length() > 512)
      return label + "规格太长（上限 512 字符）";
    String[] parts = spec.split(",", -1);
    if (parts.length > 32)
      return label + "项太多（上限 32 项）";
    for (String raw : parts) {
      String token = raw.trim();
      if (token.isEmpty())
        return label + "里有空项（用英文逗号分隔）";
      String body = token.charAt(0) == '!' ? token.substring(1).trim() : token;
      if (body.isEmpty())
        return label + "里有单独的 !";
      for (int i = 0; i < body.length(); i++) {
        char c = body.charAt(i);
        boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
            || c == '.' || c == ':' || c == '_' || c == '-' || c == '*' || c == '?'
            || (allowSpace && c == ' ');
        if (!ok)
          return label + "里有非法字符: " + c;
      }
    }
    return null;
  }
}
