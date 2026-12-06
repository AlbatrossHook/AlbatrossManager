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
package qing.albatross.manager.adapter;

import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import java.util.List;

import qing.albatross.manager.R;
import qing.albatross.manager.plugin.PluginRepositoryClient;

/**
 * 插件仓库列表：每个插件显示最新版本、来源仓库与安装/更新状态。
 */
public class RepoPluginAdapter extends RecyclerView.Adapter<RepoPluginAdapter.Holder> {

  public static class Item {
    public final PluginRepositoryClient.Entry entry;
    public final String installedVersion;
    public boolean installing;

    public Item(PluginRepositoryClient.Entry entry, String installedVersion) {
      this.entry = entry;
      this.installedVersion = installedVersion;
    }
  }

  public interface Listener {
    void onInstall(Item item);
  }

  private final List<Item> items;
  private final Listener listener;

  public RepoPluginAdapter(List<Item> items, Listener listener) {
    this.items = items;
    this.listener = listener;
  }

  @NonNull
  @Override
  public Holder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
    View view = LayoutInflater.from(parent.getContext())
        .inflate(R.layout.item_repo_plugin, parent, false);
    return new Holder(view);
  }

  @Override
  public void onBindViewHolder(@NonNull Holder holder, int position) {
    Item item = items.get(position);
    PluginRepositoryClient.Entry entry = item.entry;
    holder.name.setText(entry.name);
    StringBuilder meta = new StringBuilder("v").append(entry.version);
    if (entry.repo != null && !entry.repo.isEmpty()) {
      meta.append(" · ").append(entry.repo);
    }
    if (entry.pluginClass != null && !entry.pluginClass.isEmpty()) {
      meta.append(" · ").append(entry.pluginClass);
    }
    holder.meta.setText(meta.toString());
    holder.description.setText(entry.description == null || entry.description.isEmpty()
        ? entry.author : entry.description);
    holder.description.setVisibility(
        holder.description.getText().length() == 0 ? View.GONE : View.VISIBLE);
    boolean current = item.installedVersion != null && item.installedVersion.equals(entry.version);
    boolean update = item.installedVersion != null && !current;
    if (item.installing) {
      holder.action.setText(R.string.plugin_repo_downloading);
      holder.action.setEnabled(false);
    } else if (current) {
      holder.action.setText(R.string.plugin_repo_installed_short);
      holder.action.setEnabled(false);
    } else if (update) {
      holder.action.setText(R.string.plugin_repo_update);
      holder.action.setEnabled(true);
    } else {
      holder.action.setText(R.string.plugin_repo_install);
      holder.action.setEnabled(true);
    }
    holder.action.setOnClickListener(v -> {
      if (listener != null && !item.installing) {
        listener.onInstall(item);
      }
    });
  }

  @Override
  public int getItemCount() {
    return items.size();
  }

  static class Holder extends RecyclerView.ViewHolder {
    final TextView name;
    final TextView meta;
    final TextView description;
    final Button action;

    Holder(@NonNull View itemView) {
      super(itemView);
      name = itemView.findViewById(R.id.tv_repo_name);
      meta = itemView.findViewById(R.id.tv_repo_meta);
      description = itemView.findViewById(R.id.tv_repo_desc);
      action = itemView.findViewById(R.id.btn_repo_install);
    }
  }
}
