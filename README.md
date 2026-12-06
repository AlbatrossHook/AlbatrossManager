# AlbatrossManager

[中文版本](README_CN.md)
----------------

Android manager app for the Albatross hook plugin ecosystem. This app manages the lifecycle of Albatross hook plugins on rooted devices. It requires the core library and plugin APKs to be installed on the device to function properly.

If you are developing a plugin, see the reference project: `https://github.com/AlbatrossHook/HideApp`.

## Overview

- Min SDK: 26 (Android 8.0+)
- Target SDK: 34
- Compile SDK: 36
- Language/Tooling: Java 17 (AGP 8.x), AndroidX
- Core dependency: `lib/albatross.jar` (provided as `compileOnly`)
- Device requirements: Root permission is required, there is no requirement for root mode, but it conflicts with lspose and the lspose module must be closed

## Demo

- Watch the demo: [AlbatrossManager.mp4](AlbatrossManager.mp4)

<video src="AlbatrossManager.mp4" controls preload="metadata" style="max-width: 100%; height: auto;">
  Your browser does not support the video tag. You can download it from the link above.
</video>

## Requirements

- Android device with root access
- Android Studio (latest stable) or Gradle 8.x
- Java 17 toolchain
- Plugin APKs built against the Albatross plugin spec

## Build

The project uses Gradle Version Catalogs and AGP.

1) Open in Android Studio and let it sync; or build via CLI:

```bash
./gradlew :app:assembleDebug
```

Artifacts are in `app/build/outputs/apk/`.

### Release build and signing

The `release` buildType expects keystore configuration from `local.properties` or environment variables:

Supported keys (either in `local.properties` or as env vars):
- `RELEASE_STORE_FILE` (or env `RELEASE_STORE_FILE`) – defaults to `qing.jks` at repo root
- `RELEASE_STORE_PASSWORD`
- `RELEASE_KEY_ALIAS`
- `RELEASE_KEY_PASSWORD`

Then build:

```bash
./gradlew :app:assembleRelease
```

`RELEASE_STORE_FILE` accepts an absolute path as well as a file name relative to the repo root.

If no usable keystore is configured, `assembleRelease` still succeeds and signs the APK with
the debug key (a warning is printed). That keeps the local packaging/test chain
(`script/pack_release.py`, the matrix `open-pack` layer) working from a fresh checkout;
publishable builds must configure a real keystore.

### Packaging the core and Magisk module

The device-side runtime assets (agent dex + native libraries for all ABIs) are maintained in the
`AlbatrossServer` repository. With `AlbatrossServer` checked out next to this project:

```bash
./script/pack_release.py \
    --keystore /path/to/qing.jks \
    --store-password "$RELEASE_STORE_PASSWORD" \
    --key-alias "$RELEASE_KEY_ALIAS" \
    --key-password "$RELEASE_KEY_PASSWORD"
```

The script builds the signed release APK, packs `core_open_<version>_<date>.zip` from
`../AlbatrossServer/resource`, and assembles
`albatross_open_module_v<core>-<manager>_<date>.zip` under `build/open_source_pack/`.
Add `--test-device <serial>` to install and verify the release build on a device
(the debug variant is not tested by this script).

The core version comes from `../AlbatrossServer/VERSION`; its `description` is taken
from the matching `version ...` section of `../AlbatrossServer/Changelog_CN.md`
(`--changelog <file>` / `--no-changelog` override this). Refresh
`../AlbatrossServer/resource` with the framework resource-update script before packing.

The Magisk module **reuses the original Albatross runtime module template**
(`script/magisk_module`, including `webroot/`); only `module.prop`, `module_info.sh` and
the config defaults are generated per build. Use `--template-dir <dir>` to package from
another copy of the template, `--no-plugin` to omit the bundled plugin, and
`--plugin-apk <apk>` to bundle a different plugin.

The WebUI is shown on the **KernelSU / APatch** module page. Magisk has no module WebUI
support, so `webroot/index.html` has no effect there; `action.sh` still works from adb.

## Install

1) Ensure the device is rooted.
2) Install Albatross plugins required by your scenario (see Plugin section below).
3) Install the manager APK:

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

For release builds, install the `app-release.apk` that you signed.

## Runtime permissions and queries

The app requests:
- `android.permission.QUERY_ALL_PACKAGES` – enumerate installed apps to manage plugin targets.
- `android.permission.REQUEST_INSTALL_PACKAGES` – assist installing plugin APKs.

It also declares a package query for the action `qing.albatross.PluginConfig` to discover compatible plugins.

## Root & Core

- Hook functionality requires root; without root, the manager UI may start but plugin actions will not take effect.
- The app links against the core `lib/albatross.jar` as `compileOnly`. Ensure your runtime environment includes the corresponding native/service components required by Albatross.

## Using plugins

1) Build or obtain plugin APKs that expose the intent action `qing.albatross.PluginConfig`.
2) Install the plugin(s) on the device.
3) Open AlbatrossManager and verify the plugin list and details.
4) Enable/configure plugin behavior per your needs.

For plugin development and reference implementation, see: `https://github.com/AlbatrossHook/HideApp`.

## Automating the manager (adb broadcast)

`ManagerCommandReceiver` exposes the UI operations as broadcasts for scripts. It is exported but protected by `android.permission.DUMP`, so only adb shell/root can call it. Use the release package name `qing.albatross.manager` (debug builds: `qing.albatross.manager.debug`).

```bash
# Core package lifecycle
adb shell am broadcast -a qing.albatross.manager.action.INSTALL_CORE -p qing.albatross.manager --es path /data/local/tmp/core.zip
adb shell am broadcast -a qing.albatross.manager.action.LOAD_CORE -p qing.albatross.manager
adb shell am broadcast -a qing.albatross.manager.action.START_SERVER -p qing.albatross.manager

# Runtime options: jit / anti_detection / memfd_inject / auto_start
adb shell am broadcast -a qing.albatross.manager.action.SET_OPTION -p qing.albatross.manager --es key anti_detection --ez value true

# Plugin rules and injection
adb shell am broadcast -a qing.albatross.manager.action.INSTALL_PLUGIN -p qing.albatross.manager --es package com.example.plugin --es targets com.example.app
adb shell am broadcast -a qing.albatross.manager.action.INJECT -p qing.albatross.manager --es target com.example.app

# Status snapshot
adb shell am broadcast -a qing.albatross.manager.action.STATUS -p qing.albatross.manager
```

Commands run asynchronously; results are written to logcat under the tag `AlbManagerAction`:

```bash
adb logcat -s AlbManagerAction:I
# MANAGER_ACTION success: action=STATUS, serverRunning=false, ...
# MANAGER_ACTION failed: action=..., error=...
```

Other actions: `STOP_SERVER`, `SELECT_CORE` / `DELETE_CORE`, `SET_ROOT_PATH`, `SET_SERVER_ADDRESS`, `SET_SU_PATH`, `KERNEL_HIDE`, `SET_PLUGIN_ENABLED` / `DELETE_PLUGIN` / `SET_PLUGIN_PARAMS` / `SYNC_PLUGINS`, `SET_RULE`, `OPEN_APP` / `FORCE_STOP_APP` / `FREEZE_APP` / `UNFREEZE_APP`, `APP_INFO`. See `ManagerCommandReceiver` for the extras each action accepts.

### Launch filter (`SET_RULE`)

`SET_RULE` accepts two optional extras on top of the package/process pair:

- `processes` — comma-separated process specs: `main`, `:remote`, `com.foo*` (glob), `!:push` (exclude).
- `component_types` — comma-separated process creation reasons: `activity`, `service`, `broadcast`, `provider`, `restart`.

The filter is stored in the rule database (schema v2; the upgrade keeps existing rules) and
re-sent whenever the plugin is enabled. A filtered-out process is never injected — the
system_server agent evaluates the spec before broadcasting, so there is no ack and no
`removeIntercept` side effect. When a reply carries `filterErrors=...`, the filter was saved
but could not be delivered: the core package/agent is older than this Manager (no
`add_plugin_rule_ex` / `set_intercept_filter`); update the core package. `system_server` is
always loaded immediately and never goes through launch interception, so it accepts no filter.

### Plugin repository

`SET_PLUGIN_REPO` (URL) sets the static repository, `PLUGIN_REPO_LIST` returns the entries,
`INSTALL_PLUGIN_FROM_REPO` installs by `name[@version]` and `INSTALL_PLUGIN_FROM_URL` installs a
single bundle URL. Repository entries may point at a bundle hosted elsewhere: `bundle.url`
accepts an absolute `http(s)://` URL (sha256 is still verified), so a git-hosted repository can
contain only `index.json`. The repository page in the app uses the same actions.

## Troubleshooting

- No plugins detected: ensure your plugin declares the discovery intent action,meta data and is installed.
- Actions not taking effect: confirm device is rooted and core services are available.
- Build fails on signing: check `local.properties` or env variables for release keystore config.

## License

This project is distributed under the license specified in `LICENSE`.
