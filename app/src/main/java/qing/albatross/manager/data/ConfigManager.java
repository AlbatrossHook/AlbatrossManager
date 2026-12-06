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
package qing.albatross.manager.data;

import android.content.Context;
import android.content.SharedPreferences;


public class ConfigManager {

  public static final String APP_AGENT_FILE = "app_agent.dex";
  public static final String SYSTEM_AGENT_FILE = "system_server.dex";
  public static final String LIB32_DIR_NAME = "32bit";
  public static final String LIB_NAME = "libalbatross_base.so";

  private static final String PREFERENCES_NAME = "albatross_manager";
  private static final String KEY_SU_FILE_PATH = "su_file_path";
  private static final String KEY_SERVER_ADDRESS = "server_address";
  private static final String KEY_SERVER_FILE_NAME = "server_file_name";

  private static final String KEY_SERVER_RUNNING_STATE = "server_running_state";
  private static final String KEY_CORE_AVAIL_STATE = "core_availability";
  private static final String KEY_LAST_SERVER_UPDATE = "last_server_update";

  private static final String KEY_JIT_ENABLED = "jit_enabled";
  private static final String KEY_ANTI_DETECTION = "anti_detection";
  private static final String KEY_MEMFD_INJECT = "memfd_inject";
  private static final String KEY_AUTO_START_SERVER = "auto_start_server";
  private static final String KEY_KPM_HIDE_STATE = "kpm_hide_state";
  private static final String KEY_PLUGIN_REPO_URL = "plugin_repo_url";

  private static ConfigManager instance;
  private final SharedPreferences sharedPreferences;

  // 私有构造函数，确保单例
  private ConfigManager(Context context) {
    sharedPreferences = context.getApplicationContext()
        .getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE);
  }

  // 获取单例实例
  public static synchronized ConfigManager getInstance(Context context) {
    if (instance == null) {
      instance = new ConfigManager(context);
    }
    return instance;
  }

  /**
   * 保存SU文件路径
   */
  public void saveSuFilePath(String path) {
    sharedPreferences.edit().putString(KEY_SU_FILE_PATH, path).apply();
  }

  /**
   * 获取SU文件路径
   * 如果未设置，返回默认路径
   */
  public String getSuFilePath() {
    return sharedPreferences.getString(KEY_SU_FILE_PATH, null);
  }



  public String getServerAddress() {
    return sharedPreferences.getString(KEY_SERVER_ADDRESS, "albatross_manager");
  }

  public void saveServerAddress(String address) {
    sharedPreferences.edit().putString(KEY_SERVER_ADDRESS, address).apply();
  }

  /**
   * 插件仓库地址（index.json URL，可用逗号分隔多个仓库）。
   */
  public String getPluginRepoUrl() {
    return sharedPreferences.getString(KEY_PLUGIN_REPO_URL, "");
  }

  public void savePluginRepoUrl(String url) {
    sharedPreferences.edit().putString(KEY_PLUGIN_REPO_URL, url == null ? "" : url).apply();
  }

  public void saveCoreState(boolean available) {
    sharedPreferences.edit().putBoolean(KEY_CORE_AVAIL_STATE, available).apply();
  }

  public boolean getCoreState() {
    return sharedPreferences.getBoolean(KEY_CORE_AVAIL_STATE, false);
  }

  /**
   * 保存服务运行状态
   */
  public void saveServerRunningState(boolean isRunning) {
    sharedPreferences.edit().putBoolean(KEY_SERVER_RUNNING_STATE, isRunning).apply();
  }

  /**
   * 获取保存的服务运行状态
   * 注意：这只是最后保存的状态，实际状态需要通过ServerManager检查
   */
  public boolean getSavedServerRunningState() {
    return sharedPreferences.getBoolean(KEY_SERVER_RUNNING_STATE, false);
  }

  /**
   * 保存服务最后更新时间
   */
  private void saveLastServerUpdateTime(long timestamp) {
    sharedPreferences.edit().putLong(KEY_LAST_SERVER_UPDATE, timestamp).apply();
  }
  /**
   * 获取服务最后更新时间
   */
  public long getLastServerUpdateTime() {
    return sharedPreferences.getLong(KEY_LAST_SERVER_UPDATE, 0);
  }

  /**
   * 目标进程是否启用 JIT 优化编译，关闭后注入的进程走解释执行
   */
  public boolean isJitEnabled() {
    return sharedPreferences.getBoolean(KEY_JIT_ENABLED, true);
  }

  public void setJitEnabled(boolean enabled) {
    sharedPreferences.edit().putBoolean(KEY_JIT_ENABLED, enabled).apply();
  }

  /**
   * 反检测（对抗）模式：隐藏注入的 libalbatross_base，代码走 memfd，dex 内存加载
   */
  public boolean isAntiDetectionEnabled() {
    return sharedPreferences.getBoolean(KEY_ANTI_DETECTION, false);
  }

  public void setAntiDetectionEnabled(boolean enabled) {
    sharedPreferences.edit().putBoolean(KEY_ANTI_DETECTION, enabled).apply();
  }

  /**
   * 内存注入：注入过程不落盘
   */
  public boolean isMemfdInjectEnabled() {
    return sharedPreferences.getBoolean(KEY_MEMFD_INJECT, false);
  }

  public void setMemfdInjectEnabled(boolean enabled) {
    sharedPreferences.edit().putBoolean(KEY_MEMFD_INJECT, enabled).apply();
  }

  /**
   * 打开应用时自动拉起服务
   */
  public boolean isAutoStartServerEnabled() {
    return sharedPreferences.getBoolean(KEY_AUTO_START_SERVER, false);
  }

  public void setAutoStartServerEnabled(boolean enabled) {
    sharedPreferences.edit().putBoolean(KEY_AUTO_START_SERVER, enabled).apply();
  }

  /**
   * 上次内核隐藏的结果，仅用于界面展示
   */
  public boolean getKpmHideState() {
    return sharedPreferences.getBoolean(KEY_KPM_HIDE_STATE, false);
  }

  public void setKpmHideState(boolean hidden) {
    sharedPreferences.edit().putBoolean(KEY_KPM_HIDE_STATE, hidden).apply();
  }

  /**
   * 运行选项的 key 名称与界面/广播命令共用
   */
  public static final String OPTION_JIT = "jit";
  public static final String OPTION_ANTI_DETECTION = "anti_detection";
  public static final String OPTION_MEMFD_INJECT = "memfd_inject";
  public static final String OPTION_AUTO_START = "auto_start";

  /**
   * 按名字设置运行选项，名字非法返回 false
   */
  public boolean setOptionByKey(String key, boolean value) {
    if (OPTION_JIT.equals(key)) {
      setJitEnabled(value);
    } else if (OPTION_ANTI_DETECTION.equals(key)) {
      setAntiDetectionEnabled(value);
    } else if (OPTION_MEMFD_INJECT.equals(key)) {
      setMemfdInjectEnabled(value);
    } else if (OPTION_AUTO_START.equals(key)) {
      setAutoStartServerEnabled(value);
    } else {
      return false;
    }
    return true;
  }

  public boolean getOptionByKey(String key) {
    if (OPTION_JIT.equals(key)) {
      return isJitEnabled();
    } else if (OPTION_ANTI_DETECTION.equals(key)) {
      return isAntiDetectionEnabled();
    } else if (OPTION_MEMFD_INJECT.equals(key)) {
      return isMemfdInjectEnabled();
    } else if (OPTION_AUTO_START.equals(key)) {
      return isAutoStartServerEnabled();
    }
    return false;
  }

  /**
   * 清除所有配置
   */
  public void clearAllConfig() {
    sharedPreferences.edit().clear().apply();
  }

  /**
   * 清除服务相关配置
   */
  public void clearServerConfig() {
    sharedPreferences.edit()
        .remove(KEY_SERVER_ADDRESS)
        .remove(KEY_SERVER_FILE_NAME)
        .remove(KEY_LAST_SERVER_UPDATE)
        .remove(KEY_SERVER_RUNNING_STATE)
        .remove(KEY_CORE_AVAIL_STATE)
        .apply();
  }
}
    