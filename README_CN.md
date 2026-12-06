# AlbatrossManager

Albatross Hook 插件生态的管理应用。该应用用于在已 Root 的 Android 设备上管理 Albatross Hook 插件的安装、启用和配置。应用依赖核心库与插件 APK 才能正常工作。

插件开发可参考示例项目：`https://github.com/AlbatrossHook/HideApp`。

## 概览

- 最低支持：Min SDK 26（Android 8.0+）
- 目标版本：Target SDK 34
- 编译版本：Compile SDK 36
- 语言/工具链：Java 17、AndroidX、AGP 8.x
- 核心依赖：`lib/albatross.jar`（以 `compileOnly` 方式提供）
- 设备要求：需要root权限，对root方式没有要求，但和lsposed有冲突，必须关闭lsposed模块

## 演示

- 查看运行演示：[AlbatrossManager.mp4](AlbatrossManager.mp4)

<video src="AlbatrossManager.mp4" controls preload="metadata" style="max-width: 100%; height: auto;">
  当前环境不支持内嵌播放，请点击上方链接下载观看。
</video>

## 环境与前置条件

- 一台已 Root 的 Android 设备
- Android Studio（建议使用最新版稳定版）或 Gradle 8.x
- 本地 Java 17 环境
- 已构建或获取的插件 APK（符合 Albatross 插件规范）

## 构建步骤

项目使用 Gradle Version Catalog 与 AGP：

1) 使用 Android Studio 打开工程并等待同步；或使用命令行构建：

```bash
./gradlew :app:assembleDebug
```

生成的 APK 位于 `app/build/outputs/apk/`。

### Release 构建与签名

`release` 构建类型从 `local.properties` 或环境变量读取签名参数：

支持的键（在 `local.properties` 或作为环境变量）：
- `RELEASE_STORE_FILE`（或 env `RELEASE_STORE_FILE`）—— 默认为仓库根目录下 `qing.jks`
- `RELEASE_STORE_PASSWORD`
- `RELEASE_KEY_ALIAS`
- `RELEASE_KEY_PASSWORD`

然后执行：

```bash
./gradlew :app:assembleRelease
```

`RELEASE_STORE_FILE` 既支持仓库根目录下的文件名，也支持绝对路径。

没有可用 keystore 时 `assembleRelease` 不会失败，而是回退用 debug 签名产物并打印告警——
这样全新 checkout 也能跑通本地打包/测试链路（`script/pack_release.py`、矩阵的
`open-pack` 层）；对外发布必须配置真实 keystore。

### 打包核心与面具模块

设备端运行资产（agent dex + 各 ABI 的 native 库）由 `AlbatrossServer` 仓库维护。
把 `AlbatrossServer` 与本项目放在同一级目录后执行：

```bash
./script/pack_release.py \
    --keystore /path/to/qing.jks \
    --store-password "$RELEASE_STORE_PASSWORD" \
    --key-alias "$RELEASE_KEY_ALIAS" \
    --key-password "$RELEASE_KEY_PASSWORD"
```

脚本会构建签名的 release APK，从 `../AlbatrossServer/resource` 打包
`core_open_<version>_<date>.zip`，并组装
`albatross_open_module_v<core>-<manager>_<date>.zip`，产物在 `build/open_source_pack/`。
加 `--test-device <serial>` 可在设备上安装并验证 release 构建（本脚本不测试 debug 变体）。

核心版本取 `../AlbatrossServer/VERSION`；`description` 自动从
`../AlbatrossServer/Changelog_CN.md` 对应 `version ...` 小节提取（`--changelog <file>` /
`--no-changelog` 可覆盖）。打包前先用框架的资源更新脚本刷新
`../AlbatrossServer/resource`。

面具模块**复用原始 Albatross 运行环境模块模板**（`script/magisk_module`，含 `webroot/`），
只按本次构建生成 `module.prop`、`module_info.sh` 和 config 默认值。用 `--template-dir <dir>`
可以直接从另一份模板打包；`--no-plugin` 不内置插件，`--plugin-apk <apk>` 指定其它插件。

WebUI 只在 **KernelSU / APatch** 的模块页面显示；Magisk 不支持模块 WebUI，
`webroot/index.html` 在 Magisk 上不会出现，但 `action.sh` 仍可通过 adb 使用。

## 安装与运行

1) 确保设备已 Root。
2) 安装所需的插件 APK（见下文“插件”章节）。
3) 安装管理器 APK：

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

如为 release 版本，请安装已签名的 `app-release.apk`。

## 运行权限与查询

应用声明以下权限：
- `android.permission.QUERY_ALL_PACKAGES`：用于枚举设备上安装的应用，以便管理插件目标。
- `android.permission.REQUEST_INSTALL_PACKAGES`：用于辅助安装插件 APK。

并声明 `qing.albatross.PluginConfig` 的查询，以发现兼容的插件。

## Root 与核心

- Hook 相关能力依赖 Root；若设备未 Root，管理器界面可启动，但插件操作不会生效。
- 应用以 `compileOnly` 链接核心 `lib/albatross.jar`。请确保运行环境具备 Albatross 所需的核心/服务组件。

## 使用插件

1) 构建或获取声明了 `qing.albatross.PluginConfig` 动作的插件 APK。
2) 在设备上安装该插件。
3) 打开 AlbatrossManager，查看插件列表与详情。
4) 按需启用或配置插件功能。

插件开发参考实现：`https://github.com/AlbatrossHook/HideApp`。

## 脚本自动化（adb 广播）

`ManagerCommandReceiver` 把界面上的操作暴露成广播，供脚本调用。该 receiver 是 exported 的，但要求调用方持有 `android.permission.DUMP`，因此只有 adb shell/root 能触发。包名用 release 版 `qing.albatross.manager`（debug 版为 `qing.albatross.manager.debug`）。

```bash
# 核心包生命周期
adb shell am broadcast -a qing.albatross.manager.action.INSTALL_CORE -p qing.albatross.manager --es path /data/local/tmp/core.zip
adb shell am broadcast -a qing.albatross.manager.action.LOAD_CORE -p qing.albatross.manager
adb shell am broadcast -a qing.albatross.manager.action.START_SERVER -p qing.albatross.manager

# 运行选项：jit / anti_detection / memfd_inject / auto_start
adb shell am broadcast -a qing.albatross.manager.action.SET_OPTION -p qing.albatross.manager --es key anti_detection --ez value true

# 插件规则与注入
adb shell am broadcast -a qing.albatross.manager.action.INSTALL_PLUGIN -p qing.albatross.manager --es package com.example.plugin --es targets com.example.app
adb shell am broadcast -a qing.albatross.manager.action.INJECT -p qing.albatross.manager --es target com.example.app

# 状态快照
adb shell am broadcast -a qing.albatross.manager.action.STATUS -p qing.albatross.manager
```

命令异步执行，结果输出到 logcat（tag：`AlbManagerAction`）：

```bash
adb logcat -s AlbManagerAction:I
# MANAGER_ACTION success: action=STATUS, serverRunning=false, ...
# MANAGER_ACTION failed: action=..., error=...
```

其余动作：`STOP_SERVER`、`SELECT_CORE` / `DELETE_CORE`、`SET_ROOT_PATH`、`SET_SERVER_ADDRESS`、`SET_SU_PATH`、`KERNEL_HIDE`、`SET_PLUGIN_ENABLED` / `DELETE_PLUGIN` / `SET_PLUGIN_PARAMS` / `SYNC_PLUGINS`、`SET_RULE`、`OPEN_APP` / `FORCE_STOP_APP` / `FREEZE_APP` / `UNFREEZE_APP`、`APP_INFO`；各动作接收的 extras 见 `ManagerCommandReceiver`。

### launch 过滤（`SET_RULE`）

`SET_RULE` 在包名/进程对之外还接受两个可选 extra：

- `processes`：逗号分隔的进程规格，`main`、`:remote`、`com.foo*`（glob）、`!:push`（排除）。
- `component_types`：逗号分隔的进程创建原因，`activity`、`service`、`broadcast`、`provider`、`restart`。

过滤项存在规则库里（schema v2，升级保留旧规则），插件启用时重新下发。被过滤掉的进程不会
注入 —— system_server agent 在广播前就判定，因此没有 ack、也没有 `removeIntercept` 副作用。
回包里出现 `filterErrors=...` 表示过滤已保存但没下发：核心包/agent 比本 Manager 旧（没有
`add_plugin_rule_ex` / `set_intercept_filter`），更新核心包即可。`system_server` 是立即加载、
不走 launch 拦截，因此不接受过滤。

### 插件仓库

`SET_PLUGIN_REPO`（URL）设置静态仓库，`PLUGIN_REPO_LIST` 列出条目，`INSTALL_PLUGIN_FROM_REPO`
按 `name[@version]` 安装，`INSTALL_PLUGIN_FROM_URL` 安装单个 bundle URL。仓库条目可以指向
仓库之外的 bundle：`bundle.url` 支持绝对 `http(s)://` URL（仍校验 sha256），所以放在 git 里
的仓库可以只有一个 `index.json`。App 内的仓库页使用同一组动作。

## 常见问题

- 未发现插件：确认插件已安装且正确声明了MetaData。
- 功能不生效：确认设备已 Root，且核心服务已就绪。
- 签名报错：检查 `local.properties` 或环境变量中的签名配置是否完整。

## 许可协议

请参见仓库中的 `LICENSE` 文件。

