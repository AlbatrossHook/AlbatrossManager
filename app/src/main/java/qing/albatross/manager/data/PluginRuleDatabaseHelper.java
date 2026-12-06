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

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import java.util.ArrayList;
import java.util.List;

import qing.albatross.manager.plugin.PluginDelegate;

/**
 * 插件生效应用规则数据库
 * 存储插件在哪些应用上生效的配置（v2 起带 launch 进程名/组件类型过滤）
 */
public class PluginRuleDatabaseHelper extends SQLiteOpenHelper {
  private static final String DATABASE_NAME = "plugin_rules.db";
  private static final int DATABASE_VERSION = 2;
  private static PluginRuleDatabaseHelper instance;

  // 规则表
  public static final String TABLE_RULES = "plugin_rules";
  public static final String COLUMN_ID = "_id";
  public static final String COLUMN_PLUGIN_PACKAGE = "plugin_package";
  public static final String COLUMN_TARGET_PACKAGE = "target_package";
  /** launch 二级过滤：逗号分隔的进程名规格（main/:remote/glob/! 排除），空 = 不限制 */
  public static final String COLUMN_PROCESSES = "processes";
  /** launch 二级过滤：逗号分隔的组件类型（activity/service/broadcast/provider/restart...） */
  public static final String COLUMN_COMPONENT_TYPES = "component_types";
  public Context context;

  /** 一条规则的只读快照（重放/UI 用）。 */
  public static final class Rule {
    public final String targetPackage;
    public final String processes;
    public final String componentTypes;

    public Rule(String targetPackage, String processes, String componentTypes) {
      this.targetPackage = targetPackage;
      this.processes = processes;
      this.componentTypes = componentTypes;
    }

    public boolean hasFilter() {
      return (processes != null && !processes.isEmpty())
          || (componentTypes != null && !componentTypes.isEmpty());
    }
  }

  private PluginRuleDatabaseHelper(Context context) {
    super(context, DATABASE_NAME, null, DATABASE_VERSION);
    this.context = context;
  }

  public static synchronized PluginRuleDatabaseHelper getInstance(Context context) {
    if (instance == null) {
      instance = new PluginRuleDatabaseHelper(context.getApplicationContext());
    }
    return instance;
  }

  @Override
  public void onCreate(SQLiteDatabase db) {
    // 创建规则表
    String createTable = "CREATE TABLE " + TABLE_RULES + " (" +
        COLUMN_ID + " INTEGER PRIMARY KEY AUTOINCREMENT, " +
        COLUMN_PLUGIN_PACKAGE + " TEXT NOT NULL, " +
        COLUMN_TARGET_PACKAGE + " TEXT NOT NULL, " +
        COLUMN_PROCESSES + " TEXT, " +
        COLUMN_COMPONENT_TYPES + " TEXT, " +
        "UNIQUE(" + COLUMN_PLUGIN_PACKAGE + ", " + COLUMN_TARGET_PACKAGE + ") ON CONFLICT REPLACE)";
    db.execSQL(createTable);
  }

  @Override
  public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
    if (oldVersion < 2) {
      /* v1 -> v2 只加两列（不要 DROP：用户已有的目标应用规则要保留） */
      db.execSQL("ALTER TABLE " + TABLE_RULES + " ADD COLUMN " + COLUMN_PROCESSES + " TEXT");
      db.execSQL("ALTER TABLE " + TABLE_RULES + " ADD COLUMN " + COLUMN_COMPONENT_TYPES + " TEXT");
      return;
    }
    db.execSQL("DROP TABLE IF EXISTS " + TABLE_RULES);
    onCreate(db);
  }

  /**
   * 添加规则：插件对目标应用生效
   */
  public long addRule(Plugin plugin, String targetPackage) {
    return addRule(plugin, targetPackage, null, null);
  }

  /**
   * 添加规则并附带 launch 过滤规格（替换同一 (插件, 目标) 的旧行）。
   */
  public long addRule(Plugin plugin, String targetPackage, String processes, String componentTypes) {
    SQLiteDatabase db = this.getWritableDatabase();
    long id;
    String pluginPackageName = plugin.getPackageName();
    try {
      ContentValues values = new ContentValues();
      values.put(COLUMN_PLUGIN_PACKAGE, pluginPackageName);
      values.put(COLUMN_TARGET_PACKAGE, targetPackage);
      values.put(COLUMN_PROCESSES, emptyToNull(processes));
      values.put(COLUMN_COMPONENT_TYPES, emptyToNull(componentTypes));
      id = db.insert(TABLE_RULES, null, values);
    } catch (Exception e) {
      id = 0;
    }
    db.close();
    if (plugin.isEnabled() && id > 0) {
      PluginDelegate handler = PluginDelegate.get();
      if (handler != null) {
        handler.addPluginRule(plugin.getId(), targetPackage, processes, componentTypes);
      }
    }
    return id;
  }

  /**
   * 只更新过滤规格（不新增目标）；行不存在时补一条。插件启用时立即重下发规则。
   *
   * @return true = 已写入（服务在线时下发也成功；服务没跑则等下次 sync）；
   *         false = 已写入但**下发失败**（核心包/agent 太旧，SET_FILTER_ERR）。
   */
  public boolean updateRuleFilters(Plugin plugin, String targetPackage, String processes, String componentTypes) {
    SQLiteDatabase db = this.getWritableDatabase();
    ContentValues values = new ContentValues();
    values.put(COLUMN_PROCESSES, emptyToNull(processes));
    values.put(COLUMN_COMPONENT_TYPES, emptyToNull(componentTypes));
    int rows = db.update(TABLE_RULES, values,
        COLUMN_PLUGIN_PACKAGE + " = ? AND " + COLUMN_TARGET_PACKAGE + " = ?",
        new String[]{plugin.getPackageName(), targetPackage});
    db.close();
    if (rows == 0)
      return addRule(plugin, targetPackage, processes, componentTypes) > 0;
    boolean applied = true;
    if (plugin.isEnabled()) {
      PluginDelegate handler = PluginDelegate.get();
      /* isServerRunning() 在连接对象异常时会抛 RuntimeException，这里是从 UI 线程调的，
       * 不能让它把 Manager 崩掉；判不出来就按"服务没跑"处理（只写 DB，下次 sync 下发）。 */
      boolean serverRunning = false;
      if (handler != null) {
        try {
          serverRunning = PluginDelegate.isServerRunning();
        } catch (Throwable ignored) {
        }
      }
      if (serverRunning) {
        /* 服务在线时把结果带回去：旧核心包/旧 agent 会返回 false（SET_FILTER_ERR），
         * UI 必须提示"没下发"，不能显示"已保存"让人以为生效了。 */
        applied = handler.addPluginRule(plugin.getId(), targetPackage, processes, componentTypes);
      }
    }
    return applied;
  }

  /** 读取某条规则的过滤规格；行不存在返回 null。 */
  public Rule getRule(Plugin plugin, String targetPackage) {
    SQLiteDatabase db = this.getReadableDatabase();
    Cursor cursor = db.query(TABLE_RULES,
        new String[]{COLUMN_TARGET_PACKAGE, COLUMN_PROCESSES, COLUMN_COMPONENT_TYPES},
        COLUMN_PLUGIN_PACKAGE + " = ? AND " + COLUMN_TARGET_PACKAGE + " = ?",
        new String[]{plugin.getPackageName(), targetPackage}, null, null, null);
    Rule rule = null;
    if (cursor.moveToFirst())
      rule = readRule(cursor);
    cursor.close();
    db.close();
    return rule;
  }

  /**
   * 移除规则：插件对目标应用不生效
   */
  public int removeRule(Plugin plugin, String targetPackage) {
    String pluginPackage = plugin.getPackageName();
    SQLiteDatabase db = this.getWritableDatabase();
    int rowsDeleted = db.delete(
        TABLE_RULES,
        COLUMN_PLUGIN_PACKAGE + " = ? AND " + COLUMN_TARGET_PACKAGE + " = ?",
        new String[]{pluginPackage, targetPackage}
    );
    db.close();
    if (plugin.isEnabled() && rowsDeleted > 0) {
      PluginDelegate handler = PluginDelegate.get();
      if (handler != null) {
        handler.deletePluginRule(plugin.getId(), targetPackage);
      }
    }
    return rowsDeleted;
  }

  /**
   * 获取插件生效的所有应用包名
   */
  public List<String> getTargetPackages(String pluginPackage) {
    List<String> packages = new ArrayList<>();
    for (Rule rule : getRules(pluginPackage))
      packages.add(rule.targetPackage);
    return packages;
  }

  /** 获取插件的全部规则（含过滤规格），重放规则时用。 */
  public List<Rule> getRules(String pluginPackage) {
    List<Rule> rules = new ArrayList<>();
    SQLiteDatabase db = this.getReadableDatabase();
    Cursor cursor = db.query(
        TABLE_RULES,
        new String[]{COLUMN_TARGET_PACKAGE, COLUMN_PROCESSES, COLUMN_COMPONENT_TYPES},
        COLUMN_PLUGIN_PACKAGE + " = ?",
        new String[]{pluginPackage},
        null, null, null
    );
    if (cursor.moveToFirst()) {
      do {
        rules.add(readRule(cursor));
      } while (cursor.moveToNext());
    }
    cursor.close();
    db.close();
    return rules;
  }

  private static Rule readRule(Cursor cursor) {
    String target = cursor.getString(cursor.getColumnIndexOrThrow(COLUMN_TARGET_PACKAGE));
    String processes = cursor.getString(cursor.getColumnIndexOrThrow(COLUMN_PROCESSES));
    String componentTypes = cursor.getString(cursor.getColumnIndexOrThrow(COLUMN_COMPONENT_TYPES));
    return new Rule(target, processes, componentTypes);
  }

  private static String emptyToNull(String value) {
    return value == null || value.isEmpty() ? null : value;
  }

  /**
   * 删除插件的所有规则
   */
  public int deleteAllRulesForPlugin(String pluginPackage) {
    SQLiteDatabase db = this.getWritableDatabase();
    int rowsDeleted = db.delete(
        TABLE_RULES,
        COLUMN_PLUGIN_PACKAGE + " = ?",
        new String[]{pluginPackage}
    );
    db.close();
    return rowsDeleted;
  }
}
