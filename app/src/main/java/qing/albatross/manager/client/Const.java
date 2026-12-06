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
package qing.albatross.manager.client;

public class Const {

  public static final byte SET_OK = 0;
  public static final byte SET_ALREADY = 1;
  public static final byte NOT_EXISTS = 2;
  public static final byte SYSTEM_CRASHED = 3;
  /**
   * Manager 侧"本地数据不完整"错误码。只在成功值域不含 4 的 RPC 上使用
   * （{@code load_system_plugin} 成功=20、{@code register_plugin} 成功=0/1）。
   *
   * <p><b>不能</b>用它表示 {@code modify_plugin} 的本地拒绝：该 RPC 的返回值是
   * effect，合法区间 0..4（0=插件 id 不存在；1 + modifyClass + modifyParam + param2），
   * 4 就是"三项全改成功"。本地拒绝见 {@link #LOCAL_REJECT}。
   */
  public static final byte DATA_ERR = 4;
  public static final byte PKG_NOT_INSTALL = 5;
  public static final byte MISS_INFO = 6;
  /**
   * 本地 fail-closed 专用码（负值，只出现在 Manager 侧，不上线）：服务端返回的 effect
   * 恒 ≥0，所以负码与"服务端成功/失败"都不会混淆。典型场景是非 canonical 核心下
   * 插件入口类没有命名空间映射（{@link qing.albatross.manager.plugin.PluginConnection}
   * 的 mapPluginClass 返回 null）——此时 DB 与设备可能分叉，上层必须看到失败。
   */
  public static final byte LOCAL_REJECT = -4;
  /* launch 过滤规格没下到 system_server（旧 agent 没有 set_intercept_filter / 根服务没有
   * add_plugin_rule_ex，或 agent 拒绝了规格）：明确失败，不静默按 uid 全量注入。 */
  public static final byte SET_FILTER_ERR = 7;

  public static final String PKG_SYSTEM_SERVER = "system_server";
  public static final int SYSTEM_UID = 1000;

  //注入flag，与 src/server/pipe.h 的 InjectFlag 保持一致
  public static final int INJECT_KEEP = 0x10;
  public static final int INJECT_UNIX = 0x20;
  public static final int INJECT_MEMFD = 0x80;
  public static final int INJECT_DEFAULT = INJECT_UNIX | INJECT_KEEP;

}
