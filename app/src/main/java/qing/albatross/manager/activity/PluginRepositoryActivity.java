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
package qing.albatross.manager.activity;

import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import qing.albatross.manager.R;
import qing.albatross.manager.adapter.RepoPluginAdapter;
import qing.albatross.manager.data.ConfigManager;
import qing.albatross.manager.data.Plugin;
import qing.albatross.manager.data.PluginDatabaseHelper;
import qing.albatross.manager.plugin.PluginArtifacts;
import qing.albatross.manager.plugin.PluginBundleInstaller;
import qing.albatross.manager.plugin.PluginRepositoryClient;

/**
 * 插件仓库页：配置 index.json 地址、浏览可用插件、下载安装/更新。
 */
public class PluginRepositoryActivity extends AppCompatActivity {

  private EditText etUrl;
  private RecyclerView recyclerView;
  private ProgressBar progressBar;
  private TextView tvEmpty;
  private RepoPluginAdapter adapter;

  private final ExecutorService executor = Executors.newSingleThreadExecutor();
  private final Handler handler = new Handler(Looper.getMainLooper());
  private final List<RepoPluginAdapter.Item> items = new ArrayList<>();

  @Override
  protected void onCreate(@Nullable Bundle savedInstanceState) {
    super.onCreate(savedInstanceState);
    setContentView(R.layout.activity_plugin_repository);
    etUrl = findViewById(R.id.et_repo_url);
    recyclerView = findViewById(R.id.recycler_repo);
    progressBar = findViewById(R.id.progress_repo);
    tvEmpty = findViewById(R.id.tv_repo_empty);
    ImageButton back = findViewById(R.id.iv_back);
    back.setOnClickListener(v -> finish());
    Button save = findViewById(R.id.btn_save_repo);
    Button refresh = findViewById(R.id.btn_refresh_repo);
    etUrl.setText(ConfigManager.getInstance(this).getPluginRepoUrl());
    save.setOnClickListener(v -> {
      String url = etUrl.getText().toString().trim();
      ConfigManager.getInstance(this).savePluginRepoUrl(url);
      load(true);
    });
    refresh.setOnClickListener(v -> load(true));
    EditText etInstallUrl = findViewById(R.id.et_install_url);
    Button installUrl = findViewById(R.id.btn_install_url);
    installUrl.setOnClickListener(v -> {
      String url = etInstallUrl.getText().toString().trim();
      if (url.isEmpty()) {
        Toast.makeText(this, R.string.plugin_repo_url_required, Toast.LENGTH_SHORT).show();
        return;
      }
      installFromUrl(url, installUrl);
    });
    adapter = new RepoPluginAdapter(items, new RepoPluginAdapter.Listener() {
      @Override
      public void onInstall(RepoPluginAdapter.Item item) {
        install(item);
      }
    });
    recyclerView.setLayoutManager(new LinearLayoutManager(this));
    recyclerView.setAdapter(adapter);
    load(false);
  }

  @Override
  protected void onDestroy() {
    executor.shutdownNow();
    handler.removeCallbacksAndMessages(null);
    super.onDestroy();
  }

  private void load(boolean refresh) {
    final String url = etUrl.getText().toString().trim();
    if (url.isEmpty()) {
      items.clear();
      adapter.notifyDataSetChanged();
      tvEmpty.setText(R.string.plugin_repo_empty);
      tvEmpty.setVisibility(View.VISIBLE);
      return;
    }
    progressBar.setVisibility(View.VISIBLE);
    tvEmpty.setVisibility(View.GONE);
    executor.execute(() -> {
      try {
        List<PluginRepositoryClient.Entry> entries =
            PluginRepositoryClient.list(this, url, refresh);
        Map<String, PluginRepositoryClient.Entry> latest = new LinkedHashMap<>();
        for (PluginRepositoryClient.Entry entry : entries) {
          if (!latest.containsKey(entry.name)) {
            latest.put(entry.name, entry);
          }
        }
        PluginDatabaseHelper db = PluginDatabaseHelper.getInstance(this);
        List<Plugin> installedPlugins = db.getAllPlugins();
        List<RepoPluginAdapter.Item> rows = new ArrayList<>();
        for (PluginRepositoryClient.Entry entry : latest.values()) {
          rows.add(new RepoPluginAdapter.Item(entry, installedVersion(installedPlugins, entry)));
        }
        handler.post(() -> {
          items.clear();
          items.addAll(rows);
          adapter.notifyDataSetChanged();
          progressBar.setVisibility(View.GONE);
          tvEmpty.setText(R.string.plugin_repo_empty);
          tvEmpty.setVisibility(rows.isEmpty() ? View.VISIBLE : View.GONE);
        });
      } catch (IOException e) {
        handler.post(() -> {
          progressBar.setVisibility(View.GONE);
          tvEmpty.setText(getString(R.string.plugin_repo_install_failed, e.getMessage()));
          tvEmpty.setVisibility(View.VISIBLE);
        });
      }
    });
  }

  private static String installedVersion(List<Plugin> plugins, PluginRepositoryClient.Entry entry) {
    String packageName = PluginArtifacts.packageForName(entry.name);
    for (Plugin plugin : plugins) {
      if (packageName.equals(plugin.getPackageName())
          || entry.name.equals(plugin.getName())) {
        return plugin.getVersion();
      }
    }
    return null;
  }

  private void installFromUrl(String url, Button button) {
    button.setEnabled(false);
    executor.execute(() -> {
      try {
        PluginBundleInstaller.Result result =
            PluginBundleInstaller.installUrl(this, url, null, true);
        handler.post(() -> {
          button.setEnabled(true);
          if (result.ok) {
            Toast.makeText(this, getString(R.string.plugin_repo_installed, result.pluginName),
                Toast.LENGTH_SHORT).show();
            load(false);
          } else {
            Toast.makeText(this, getString(R.string.plugin_repo_install_failed, result.error),
                Toast.LENGTH_LONG).show();
          }
        });
      } catch (IOException e) {
        handler.post(() -> {
          button.setEnabled(true);
          Toast.makeText(this, getString(R.string.plugin_repo_install_failed, e.getMessage()),
              Toast.LENGTH_LONG).show();
        });
      }
    });
  }

  private void install(RepoPluginAdapter.Item item) {
    if (item.installing) {
      return;
    }
    item.installing = true;
    adapter.notifyDataSetChanged();
    executor.execute(() -> {
      try {
        PluginBundleInstaller.Result result =
            PluginBundleInstaller.install(this, item.entry, null, true);
        handler.post(() -> {
          item.installing = false;
          if (result.ok) {
            Toast.makeText(this, getString(R.string.plugin_repo_installed, result.pluginName),
                Toast.LENGTH_SHORT).show();
            load(false);
          } else {
            Toast.makeText(this, getString(R.string.plugin_repo_install_failed, result.error),
                Toast.LENGTH_LONG).show();
            adapter.notifyDataSetChanged();
          }
        });
      } catch (IOException e) {
        handler.post(() -> {
          item.installing = false;
          adapter.notifyDataSetChanged();
          Toast.makeText(this, getString(R.string.plugin_repo_install_failed, e.getMessage()),
              Toast.LENGTH_LONG).show();
        });
      }
    });
  }
}
