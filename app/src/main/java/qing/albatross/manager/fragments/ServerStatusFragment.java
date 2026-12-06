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
package qing.albatross.manager.fragments;

import android.content.Context;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.fragment.app.Fragment;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import com.google.android.material.color.MaterialColors;

import qing.albatross.manager.R;
import qing.albatross.manager.activity.MainActivity;
import qing.albatross.manager.data.ConfigManager;
import qing.albatross.manager.data.ServerDatabaseHelper;
import qing.albatross.manager.plugin.PluginDelegate;
import qing.albatross.manager.utils.CoreBootstrap;
import qing.albatross.manager.utils.RuntimeOptions;
import qing.albatross.manager.utils.SELinuxManager;
import qing.albatross.manager.utils.ServerManager;
import qing.albatross.manager.utils.SystemServerStaleDetector;
import qing.albatross.manager.utils.SystemUtils;

public class ServerStatusFragment extends Fragment {

  private TextView serverStatusText;
  private TextView coreStatusText;
  private TextView engineFeature;
  private TextView tvServerCost;
  private TextView tvRuntimeOptions;
  private Button toggleServerButton;
  private Button checkCoreButton;
  private Button restartSystemServerButton;
  private TextView systemServerStaleText;
  private ProgressBar serverProgress;
  private TextView tvDeviceModel;
  private boolean isServerRunning = false;
  private boolean autoStartTriggered = false;
  private final SystemServerRestartState restartState = new SystemServerRestartState();

  /**
   * system_server 重启按钮的进行中状态与代次计数（主线程调用）。
   *
   * <p>原先 {@code restartingSystemServer = false} 写在 {@code if (!isAdded()) return;}
   * 之后：fragment 在后台重启期间 detach 后，回调早退导致标志永久卡死为 {@code true}，
   * 再次 attach 后按钮永远不可用。拆出代次状态机后：回调先按代次复位状态再检查
   * {@code isAdded()/getView()}，{@code onDetach()} 也立即复位并递增代次，使在飞的旧
   * 回调失效（防止二次 attach 发起新一轮重启时被旧回调误清）。
   */
  static final class SystemServerRestartState {
    private boolean restarting = false;
    private int generation = 0;

    boolean isRestarting() {
      return restarting;
    }

    /** 开始一次重启并返回本次代次；若已在进行中返回 -1。 */
    int tryBegin() {
      if (restarting) {
        return -1;
      }
      restarting = true;
      return ++generation;
    }

    /**
     * 后台重启回调回到主线程时调用（无论当前是否 attached）。
     *
     * @return true 仅当本次回调对应当前活跃请求（可继续更新 UI）；false 表示已被
     *         detach/新请求作废，调用方应忽略 UI 更新。
     */
    boolean finish(int requestId) {
      if (requestId != generation) {
        return false;
      }
      restarting = false;
      return true;
    }

    /** fragment detach 时复位进行中状态并递增代次，使在飞回调失效。 */
    void onDetach() {
      generation++;
      restarting = false;
    }
  }

  private ServerManager serverManager;
  ExecutorService executor = Executors.newSingleThreadExecutor();
  ServerDatabaseHelper dbHelper;

  Handler handler = new Handler(Looper.getMainLooper());

  @Override
  public View onCreateView(LayoutInflater inflater, ViewGroup container,
                           Bundle savedInstanceState) {
    View view = inflater.inflate(R.layout.fragment_server_status, container, false);

    serverStatusText = view.findViewById(R.id.server_status_text);
    coreStatusText = view.findViewById(R.id.tv_server_status);
    toggleServerButton = view.findViewById(R.id.toggle_server_button);
    checkCoreButton = view.findViewById(R.id.check_core_button);
    systemServerStaleText = view.findViewById(R.id.tv_system_server_stale);
    restartSystemServerButton = view.findViewById(R.id.restart_system_server_button);
    restartSystemServerButton.setOnClickListener(v -> confirmRestartSystemServer());
    restartSystemServerButton.setEnabled(!restartState.isRestarting());
    TextView engineVersionText = view.findViewById(R.id.tv_engine_version);
    engineFeature = view.findViewById(R.id.tv_engine_support);
    tvServerCost = view.findViewById(R.id.tv_server_cost);
    tvRuntimeOptions = view.findViewById(R.id.tv_runtime_options);
    serverProgress = view.findViewById(R.id.server_progress);
    tvDeviceModel = view.findViewById(R.id.tv_device_model);
    dbHelper = ServerDatabaseHelper.getInstance(requireContext());
    serverManager = ServerManager.getInstance(getContext());
    tvRuntimeOptions.setText(getString(R.string.option_state_title) + " " + RuntimeOptions.describe(
        requireContext(), getString(R.string.state_on), getString(R.string.state_off)));

    String currentVersion = dbHelper.getCurrentServerVersion();
    if (currentVersion != null) {
      engineVersionText.setText(currentVersion);
      checkCoreButton.setOnClickListener(v -> checkCoreAvailability());
      toggleServerButton.setOnClickListener(v -> toggleServerStatus());
    } else {
      engineVersionText.setText(getString(R.string.core_not_available));
      engineVersionText.setTextColor(MaterialColors.getColor(engineVersionText, androidx.appcompat.R.attr.colorError));
      checkCoreButton.setText(getString(R.string.core_no_modules));
    }
    if (ConfigManager.getInstance(getContext()).getCoreState()) {
      checkCoreAvailability();
    }
    // 初始化状态显示
    coreStatusText.setText(getString(R.string.checking));
    serverStatusText.setText(getString(R.string.checking));
    MainActivity mainActivity = (MainActivity) getActivity();
    assert mainActivity != null;
    mainActivity.setOnRefreshListener(() -> checkServerStatus(true));
    loadDeviceInfo(view);

    return view;
  }

  private void checkServerStatus(boolean sync) {
    /* executor 里不能用 requireContext()：任务执行前 fragment 可能已 detach，
     * requireContext() 抛 IllegalStateException；executor 线程的未捕获异常没有
     * 兜底，会直接打死 Manager 进程（2026-11-25 审核 P2）。UI 线程取好
     * application context 再提交（它不随 fragment 生命周期失效）。 */
    Context context = getContext();
    if (context == null) {
      return;
    }
    Context appContext = context.getApplicationContext();

    executor.execute(() -> {
      isServerRunning = serverManager.checkServerRunning();
      if (isServerRunning && sync) {
        isServerRunning = PluginDelegate.sync(dbHelper, appContext);
      }
      // system_server 是否还在跑注入时的旧库：换核心后这里为 true，界面提示
      // 并给出显式重启入口（绝不自动重启）。
      SystemServerStaleDetector.Result staleResult =
          SystemServerStaleDetector.check(appContext, false);
      handler.post(() -> {
        if (!isAdded()) {
          return;
        }
        if (isServerRunning) {
          serverStatusText.setText(getString(R.string.server_running));
          serverStatusText.setTextColor(MaterialColors.getColor(serverStatusText, R.attr.colorSuccess));
          toggleServerButton.setText(getString(R.string.stop_server));
          long cost = serverManager.getLastStartCostMs();
          if (cost > 0) {
            tvServerCost.setText(getString(R.string.server_start_cost_format, cost / 1000f));
            tvServerCost.setVisibility(View.VISIBLE);
          }
        } else {
          serverStatusText.setText(getString(R.string.server_not_running));
          serverStatusText.setTextColor(MaterialColors.getColor(serverStatusText, androidx.appcompat.R.attr.colorError));
          toggleServerButton.setText(getString(R.string.start_server));
          tvServerCost.setVisibility(View.GONE);
        }
        updateSystemServerStale(staleResult.isStale());
        autoStartServerIfNeeded();
      });
    });
  }

  /**
   * 换核心后 system_server 不会热重载库/agent：它继续跑注入时的旧 inode，
   * 直到 system_server 重启。警告与重启按钮只在检测到“映射已删除的库”时出现；
   * 重启必须由用户点确认，任何自动流程都不触发。
   */
  private void updateSystemServerStale(boolean stale) {
    if (stale) {
      systemServerStaleText.setText(getString(R.string.system_server_stale_warning));
      systemServerStaleText.setVisibility(View.VISIBLE);
      restartSystemServerButton.setVisibility(View.VISIBLE);
    } else {
      systemServerStaleText.setVisibility(View.GONE);
      restartSystemServerButton.setVisibility(View.GONE);
    }
  }

  private void confirmRestartSystemServer() {
    if (!isAdded() || restartState.isRestarting()) {
      return;
    }
    new AlertDialog.Builder(requireContext())
        .setTitle(R.string.system_server_restart_title)
        .setMessage(R.string.system_server_restart_confirm)
        .setNegativeButton(android.R.string.cancel, null)
        .setPositiveButton(R.string.system_server_restart_action,
            (dialog, which) -> doRestartSystemServer())
        .show();
  }

  private void doRestartSystemServer() {
    final int requestId = restartState.tryBegin();
    if (requestId < 0) {
      return;
    }
    restartSystemServerButton.setEnabled(false);
    serverProgress.setVisibility(View.VISIBLE);
    executor.execute(() -> {
      ServerManager.SystemServerRestartResult result = null;
      Throwable error = null;
      try {
        result = serverManager.restartSystemServer();
      } catch (Throwable t) {
        error = t;
      }
      final ServerManager.SystemServerRestartResult finalResult = result;
      final Throwable finalError = error;
      handler.post(() -> {
        /* 先按代次复位进行中状态，再做 isAdded()/getView() 守卫：
         * 避免 fragment 在后台重启期间 detach 或 view 销毁导致标志永久卡在 true。 */
        if (!restartState.finish(requestId)) {
          return;
        }
        if (!isAdded() || getView() == null) {
          return;
        }
        restartSystemServerButton.setEnabled(true);
        serverProgress.setVisibility(View.GONE);
        if (finalResult != null && finalResult.ok) {
          Toast.makeText(requireContext(),
              getString(R.string.system_server_restart_requested, finalResult.detail),
              Toast.LENGTH_LONG).show();
          // 框架可能正在重启（Manager 也可能被 stop 带走）；若还活着，稍后强制刷新
          handler.postDelayed(() -> {
            if (isAdded() && getView() != null) {
              checkServerStatus(false);
            }
          }, 8000);
        } else {
          String errMsg = finalResult != null ? finalResult.error : String.valueOf(finalError);
          Toast.makeText(requireContext(),
              getString(R.string.system_server_restart_failed, errMsg),
              Toast.LENGTH_LONG).show();
          SystemServerStaleDetector.invalidate();
          checkServerStatus(false);
        }
      });
    });
  }

  @Override
  public void onDetach() {
    super.onDetach();
    restartState.onDetach();
  }

  Boolean isCoreAvailable = null;

  private void checkCoreAvailability() {
    /* executor 里不能用 requireContext()：任务执行前 fragment 可能已 detach，
     * requireContext() 抛 IllegalStateException；executor 线程的未捕获异常没有
     * 兜底，会直接打死 Manager 进程（同 checkServerStatus，2026-11-25 审核 P2）。
     * UI 线程先取 application context 再提交（它不随 fragment 生命周期失效）。 */
    Context context = getContext();
    if (context == null) {
      return;
    }
    Context appContext = context.getApplicationContext();
    // 更新按钮状态，防止重复点击
    checkCoreButton.setEnabled(false);
    checkCoreButton.setText(getString(R.string.checking));
    executor.execute(() -> {
      CoreBootstrap.Result result = CoreBootstrap.load(appContext);
      isCoreAvailable = result.ok;
      if (result.ok && result.connected) {
        isServerRunning = true;
      }
      handler.post(() -> {
        if (!isAdded()) {
          return;
        }
        checkCoreButton.setText(getString(R.string.finish_core_availability));
        if (result.ok) {
          coreStatusText.setText(getString(R.string.core_available));
          coreStatusText.setTextColor(MaterialColors.getColor(coreStatusText, R.attr.colorSuccess));
          if (result.features != null) {
            engineFeature.setText(result.features);
          }
          checkServerStatus(false);
        } else {
          coreStatusText.setText(getString(R.string.core_not_supported));
          coreStatusText.setTextColor(MaterialColors.getColor(coreStatusText, androidx.appcompat.R.attr.colorError));
          Toast.makeText(requireContext(), getString(R.string.core_init_fail_format, result.error), Toast.LENGTH_LONG).show();
        }
      });
    });
  }

  private void toggleServerStatus() {
    toggleServerButton.setEnabled(false);
    boolean starting = !isServerRunning;
    toggleServerButton.setText(starting ? getString(R.string.server_starting) : getString(R.string.server_stopping));
    serverProgress.setVisibility(View.VISIBLE);
    executor.execute(() -> {
      if (starting) {
        serverManager.startServer();
      } else {
        serverManager.stopServer();
      }
      handler.post(() -> {
        if (!isAdded()) {
          return;
        }
        serverProgress.setVisibility(View.GONE);
        toggleServerButton.setEnabled(true);
        checkServerStatus(false);
      });
    });
  }

  /**
   * 打开应用且核心可用时按设置自动拉起服务，只自动执行一次，避免手动停止后又被拉起
   */
  private void autoStartServerIfNeeded() {
    if (autoStartTriggered || isServerRunning || !isAdded()) {
      return;
    }
    if (!ConfigManager.getInstance(requireContext()).isAutoStartServerEnabled()) {
      return;
    }
    autoStartTriggered = true;
    toggleServerStatus();
  }


  private void loadDeviceInfo(View view) {
    TextView tvAndroidVersion = view.findViewById(R.id.tv_android_version);
    // 显示Android版本（主线程直接获取）
    String androidVersion = "Android " + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ")";
    tvAndroidVersion.setText(androidVersion);
    // 显示手机型号（主线程直接获取）
    String deviceModel = Build.MANUFACTURER + " " + Build.MODEL;
    tvDeviceModel.setText(deviceModel);
    // 显示内核版本
//    String kernelVersion = SystemUtils.getKernelVersion();
//    tvKernelVersion.setText(kernelVersion);
    TextView tvCpuArchitecture = view.findViewById(R.id.tv_cpu_architecture);
    // 显示CPU架构
    String cpuArch = SystemUtils.getCpuArchitecture();
    tvCpuArchitecture.setText(cpuArch);
    TextView tvRootStatus = view.findViewById(R.id.tv_root_status);
    TextView tvSelinux = view.findViewById(R.id.tv_selinux_status);
    boolean enforcing = SELinuxManager.checkByRestrictedDirectories();
    tvSelinux.setText(enforcing ? getString(R.string.selinux_enforcing) : getString(R.string.selinux_permissive));
    tvSelinux.setTextColor(MaterialColors.getColor(tvSelinux, enforcing ? R.attr.colorSuccess : R.attr.colorWarning));
    // 显示引擎版本（假设从本地配置获取）
//    String engineVersion = getEngineVersion();
//    tvEngineVersion.setText(engineVersion);
    // 检查 root 能力（耗时操作，在子线程执行）：已连服务端时特权命令走服务端 shell，
    // 不再探测/申请 Manager 自己的 su，界面显示“由服务端提供”。
    executor.execute(() -> {
      boolean serverShell = serverManager.isServerShellAvailable();
      boolean isRooted = serverShell || serverManager.isDeviceRooted();
      /* requireActivity() 不能在 executor 线程上调（任务执行前 fragment 可能已
       * detach，抛 IllegalStateException 打死进程）；用主线程 handler + isAdded
       * 守卫，和文件里其它后台回调保持同一写法。 */
      handler.post(() -> {
        if (!isAdded()) {
          return;
        }
        int text = serverShell ? R.string.root_via_server
            : (isRooted ? R.string.root_obtained : R.string.root_not_obtained);
        tvRootStatus.setText(text);
        tvRootStatus.setTextColor(MaterialColors.getColor(tvRootStatus,
            isRooted ? R.attr.colorSuccess : androidx.appcompat.R.attr.colorError));
      });
    });
  }


}
