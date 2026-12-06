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
 * 插件安装（仓库 / 本地文件）共用的结果类型。
 *
 * <p>{@link PluginBundleInstaller.Result} 继承它，因此广播与界面可以用同一个
 * 组装函数处理两条安装链路。{@code published} 表示产物是否已经下发到
 * 目标进程可读的设备目录（没有 root / 服务端时为 false，连上后自动补下发）。
 */
public class PluginInstallResult {

  public boolean ok;
  public String error;
  public String pluginName;
  public String packageName;
  public String version;
  public String kind;
  public int pluginId;
  public int targets;
  /** 与服务端的同步往返是否走完（{@link PluginDelegate.SyncReport#transportOk}）。 */
  public boolean synced;
  /**
   * 同步时真正注册成功的插件数。{@code synced=true, registered=0} 是合法组合
   * （产物还没落盘 ⇒ 插件被跳过），调用方不能只看 {@link #synced} 报"已生效"。
   */
  public int registered;
  public boolean published = true;

  public static PluginInstallResult failure(String message) {
    PluginInstallResult result = new PluginInstallResult();
    result.ok = false;
    result.error = message;
    return result;
  }
}
