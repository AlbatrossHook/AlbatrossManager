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

/**
 * inject 结果码 → 用户可见文案 的映射（纯函数，不碰 Android/RPC，便于 JVM 单测）。
 *
 * <p>为什么要单独分类：{@code PluginConnection.doInject} 的返回值里，**0 有两个来源**
 * —— 服务端明确的 {@code DEX_SEND_ERR}（没注入实例 / 服务端→目标进程发送失败）与
 * Manager↔根服务这条 RPC 自己的读超时/发送失败（native 侧 {@code UnixRpcClient::call}
 * 读失败即销毁连接并无异常返回 0，见 src/server/unix_client.h 的 call()）。真机上
 * "注入其实已经成功、只是 loadPlugin 的回复没在预算内回来"就表现为 0，旧实现把它
 * 映射成"注入失败:0"，与事实相反。所以 0 不能直接当失败：先复核目标进程（见
 * {@code PluginDelegate.verifyInjected}），再按复核结果给文案。
 *
 * <p>复核分两级（2026-11-14 补）：先是 {@code get_address(pid)}——只证明 agent 在目标
 * 进程里跑着；再用同一个 loadPlugin RPC 当探针，看插件**是否真的加载完了**
 * （{@link #VERIFIED_PLUGIN_LOADED} / {@link #VERIFIED_PLUGIN_NOT_LOADED}）。只有探针
 * 明确回 20/21 才报成功，只证到 agent 在时一律"插件加载未确认"
 * （{@link #MSG_PLUGIN_UNCONFIRMED}），不再把"ack 丢失 + 插件加载失败"误报成成功。
 *
 * <p>返回码来源（src/injector/injector.h 的 DexLoadResult / src/server/albatross_server_impl.cpp）：
 * <ul>
 *   <li>20/21 {@code DEX_LOAD_SUCCESS/DEX_ALREADY_LOAD}：目标进程明确回了成功；</li>
 *   <li>1..10/22：目标进程明确回了失败（DEX_NOT_EXIT/DEX_INIT_FAIL/DEX_NEED_RESTART 等）；</li>
 *   <li>-121：根服务在"发到目标进程之前"就拒绝了（目标未注入/已退出，HANDLE_EXCEPTION）；</li>
 *   <li>-1：{@code injectAlbatross} 明确失败（InjectResult < 0，INJECT_FAIL/CREATE_FAIL 等）；</li>
 *   <li>-2：{@code doInject} 自己产生的"找不到进程"（pid 查询返回 0）；</li>
 *   <li>0：如上，传输层失败/超时与服务端 DEX_SEND_ERR 同码，**不可信**。</li>
 * </ul>
 */
public final class InjectVerdict {

  /** 没有做复核：原结果本身是明确的（或复核不需要）。 */
  public static final int VERIFY_NOT_ATTEMPTED = 0;
  /** 复核确认目标进程已注入（agent 实例可达）。 */
  public static final int VERIFIED_INJECTED = 1;
  /** 复核确认目标进程未注入。 */
  public static final int VERIFIED_NOT_INJECTED = 2;
  /** 复核没做成（重连失败 / get_address 不可用 / 复核自身超时），无法判断。 */
  public static final int VERIFY_UNKNOWN = 3;
  /**
   * 复核确认插件确实在目标进程里加载了（loadPlugin 探针回了 20/21）。
   *
   * <p>比 {@link #VERIFIED_INJECTED} 强一层：{@link #VERIFIED_INJECTED} 只证明
   * agent 在目标进程里跑着，**不证明这次要加载的插件加载完了**——ack 丢失时插件
   * 可能还在加载、也可能加载失败（旧实现把这种形态一律当成功）。
   */
  public static final int VERIFIED_PLUGIN_LOADED = 4;
  /**
   * 复核确认插件**没有**加载成功：探针带着明确失败码回来（DEX_INIT_FAIL /
   * DEX_NEED_RESTART 等），失败码由调用方随 probeResult 一起传进来。
   */
  public static final int VERIFIED_PLUGIN_NOT_LOADED = 5;

  /** 插件加载探针没有结论（没走 / 超时 / 传输层又失败）。 */
  public static final int PROBE_NOT_RUN = Integer.MIN_VALUE;

  /** 与 src/injector/injector.h 的 DexLoadResult 对齐。 */
  public static final int DEX_SEND_ERR = 0;
  public static final int DEX_LOAD_SUCCESS = 20;
  public static final int DEX_ALREADY_LOAD = 21;
  /** doInject 自己产生的"目标进程不存在"。 */
  public static final int NO_PROCESS = -2;

  private static final String MSG_NOT_INJECTED =
      "注入失败（RPC 超时，复核确认目标进程未注入）";
  private static final String MSG_UNKNOWN =
      "注入结果未知（RPC 超时，进程内可能已生效，请按目标状态复核）";
  /**
   * 复核只做到"agent 已注入"这一层：ack 丢了，插件是否加载完成无从确认。
   *
   * <p>**这不是成功**：ack 丢失时插件也可能加载失败（失败码的 ack 一起丢）。
   * 现在用"再发一次 loadPlugin"当探针（见 PluginConnection.probePluginLoaded），
   * 只有探针明确回 20/21 才算成功，所以这条文案只在探针也没有结论时出现；
   * 要彻底解决需要在 RPC 面加 get_loaded_plugins 查询。
   */
  private static final String MSG_PLUGIN_UNCONFIRMED =
      "注入结果未知（agent 已注入，插件加载未确认）";

  private InjectVerdict() {
  }

  /** 失败文案：探针带回了明确的插件加载失败码。 */
  private static String msgPluginLoadFailed(int code) {
    return "注入失败（RPC 超时，插件加载失败:" + code + "）";
  }

  /**
   * 该结果码是否需要复核目标进程状态。
   *
   * <p>0 一定需要（传输失败与服务端 DEX_SEND_ERR 同码）。-2 在连接已坏时也不可信
   * （pid 查询本身超时同样返回 0），是否复核由调用方按连接健康度决定。
   */
  public static boolean needsVerify(int res) {
    return res == DEX_SEND_ERR || res == NO_PROCESS;
  }

  /**
   * 结果码 + 复核状态 → 文案（没有插件加载探针结论的旧调用形态）。
   *
   * @param res    doInject 的返回值
   * @param verify {@link #VERIFY_NOT_ATTEMPTED} / {@link #VERIFIED_INJECTED} /
   *               {@link #VERIFIED_NOT_INJECTED} / {@link #VERIFY_UNKNOWN}
   * @return null 表示注入成功；否则是给用户看的失败/未知文案
   */
  public static String mapInjectResult(int res, int verify) {
    return mapInjectResult(res, verify, PROBE_NOT_RUN);
  }

  /**
   * 结果码 + 复核状态 + 插件加载探针返回码 → 文案。
   *
   * @param res         doInject 的返回值
   * @param verify      复核结论（见各常量）
   * @param probeResult 探针（再发一次 loadPlugin）的返回码；{@link #PROBE_NOT_RUN}
   *                    表示没跑/没结论。只有 verify 是
   *                    {@link #VERIFIED_PLUGIN_NOT_LOADED} 时才会出现在文案里
   * @return null 表示注入成功；否则是给用户看的失败/未知文案
   */
  public static String mapInjectResult(int res, int verify, int probeResult) {
    switch (res) {
      case DEX_LOAD_SUCCESS:
      case DEX_ALREADY_LOAD:
        /* 目标进程明确回了成功：复核不改变结论（复核失败也不该把成功降级） */
        return null;
      case -1:
        return "注入失败";
      case NO_PROCESS:
        switch (verify) {
          case VERIFIED_NOT_INJECTED:
            /* 复核同样查不到目标（进程已退出，或进程在但没注入）——都是"没注入" */
            return MSG_NOT_INJECTED;
          case VERIFIED_INJECTED:
            /* 进程在、也已注入，但 -2 说明这次调用连 pid 都没查到（连接坏了）：
             * 本次注入是否执行过无法归因，不能报成功。 */
          case VERIFIED_PLUGIN_LOADED:
            /* 插件确实在进程里，但**这次调用**没执行过（没查到 pid）：
             * 归因不明，同样不报成功（插件可能是之前某次注入留下的）。 */
          case VERIFY_UNKNOWN:
            return MSG_UNKNOWN;
          default:
            /* 连接健康时的 -2：服务端明确说没这个进程 */
            return "找不到对应的进程";
        }
      case DEX_SEND_ERR:
        switch (verify) {
          case VERIFIED_PLUGIN_LOADED:
            /* agent 在、插件也确实加载了（探针回 20/21）：ack 丢了而已，报成功 */
            return null;
          case VERIFIED_PLUGIN_NOT_LOADED:
            /* agent 在、但插件没加载成功（探针带回明确失败码）：这是真失败 */
            if (probeResult == PROBE_NOT_RUN)
              /* 状态与码不一致（编排层不该这样传）：退回"未确认"，别把垃圾码打给用户 */
              return MSG_PLUGIN_UNCONFIRMED;
            return msgPluginLoadFailed(probeResult);
          case VERIFIED_INJECTED:
            /* 只证到 agent 在：插件加载完成与否没确认 ⇒ 不能报成功 */
            return MSG_PLUGIN_UNCONFIRMED;
          case VERIFIED_NOT_INJECTED:
            return MSG_NOT_INJECTED;
          case VERIFY_UNKNOWN:
          default:
            return MSG_UNKNOWN;
        }
      default:
        /* 其它正码 = 目标进程明确拒绝（DEX_INIT_FAIL 等）；其它负码 = 根服务拒绝
         * （-121 未注入/进程已退出）。照旧报失败，不因复核而改判。 */
        return "注入失败:" + res;
    }
  }
}
