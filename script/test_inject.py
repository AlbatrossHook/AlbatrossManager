#!/usr/bin/env python3
"""模拟器注入测试：通过 AlbatrossManager 的广播接口注入 plugin_demo 插件。

流程与界面操作一致：
  1. 安装 release Manager、导入核心、启动 albatross_server、LOAD_CORE
  2. 安装 plugin_demo 插件 APK
  3. 启动目标应用，注册插件并设置目标规则（INSTALL_PLUGIN / SET_RULE）
  4. 发送 INJECT，让 Manager 调服务端注入目标进程
  5. 校验目标进程确实映射了 Manager 安装的核心库（按 sha256 比对内容，不依赖库文件名
     ——随机名部署同样是正确注入）；app_agent.dex 允许两种形态：文件映射（旧装载
     路径）或内存 dex（零 ClassLoader 装载，maps 里没有文件映射，按日志确认）；
     再校验 Albatross 日志出现 DemoPlugin，并用 albatross-python 连接被注入进程的
     RPC（get_package_name/getuid）

参考 AlbatrossServer/test/launch_fast_test.py 的注入与客户端校验方式。

用法：
  ./script/test_inject.py --device emulator-5560
  ./script/test_inject.py --device emulator-5560 --target qing.albatross.demo
  ./script/test_inject.py --device emulator-5560 --skip-setup   # 复用已就绪的 Manager/服务
"""

import argparse
import re
import shlex
import sys
import time
import zipfile
from pathlib import Path

SCRIPT_DIR = Path(__file__).resolve().parent
MANAGER_ROOT = SCRIPT_DIR.parent
sys.path.insert(0, str(SCRIPT_DIR))
import pack_release as pr  # noqa: E402

DEFAULT_PLUGIN = (MANAGER_ROOT.parent / "AlbatrossServer" / "albatross-java" / "plugin_demo"
                  / "build" / "outputs" / "apk" / "debug" / "plugin_demo-debug.apk")
DEFAULT_PLUGIN_PKG = "qing.albatross.injector"
DEFAULT_TARGET = "qing.albatross.demo"


def read_core_version(core_zip):
    with zipfile.ZipFile(core_zip) as zf:
        return zf.read("resource/version").decode("utf-8").strip()


def find_manager_apk(manager_root):
    out = manager_root / "app" / "build" / "outputs" / "apk" / "release"
    apks = sorted(out.glob("AlbatrossManager-*.apk"), key=lambda p: p.stat().st_mtime)
    if not apks:
        pr.die("找不到 release APK: %s（先运行 script/pack_release.py 构建）" % out)
    return apks[-1]


def find_core_zip(manager_root):
    out = manager_root / "build" / "open_source_pack"
    cores = sorted(out.glob("core_open_*.zip"), key=lambda p: p.stat().st_mtime)
    if not cores:
        pr.die("找不到核心包: %s（先运行 script/pack_release.py）" % out)
    return cores[-1]


def target_component(serial, target):
    out = pr.adb_shell(serial, "cmd package resolve-activity --brief %s | tail -1" % target,
                       check=False).stdout or ""
    for line in reversed(out.splitlines()):
        line = line.strip()
        if "/" in line and " " not in line:
            return line
    return None


def start_target(serial, target):
    component = target_component(serial, target)
    if not component:
        pr.die("目标应用没有可启动的 Activity: %s" % target)
    pr.adb_shell(serial, "am force-stop %s" % target, check=False)
    pr.adb_shell(serial, "am start -W -n %s" % component, check=False)
    deadline = time.time() + 20
    while time.time() < deadline:
        pid = (pr.adb_shell(serial, "pidof %s" % target, check=False).stdout or "").strip()
        if pid:
            return pid.split()[0]
        time.sleep(1)
    pr.die("目标应用启动后没有进程: %s" % target)


STATUS_BROADCAST_TIMEOUT = 120
# maps 行：地址段 权限 偏移 设备 inode 路径
MAP_LINE = re.compile(r"^[0-9a-f]+-[0-9a-f]+\s+(?P<perms>\S+)\s+\S+\s+\S+\s+\d+\s+(?P<path>/\S.*)$")


def manager_status(serial):
    ok, line = pr.broadcast(serial, "STATUS", timeout=STATUS_BROADCAST_TIMEOUT)
    if not ok:
        pr.die("STATUS 失败: %s" % line)
    return line


def mapped_paths(serial, pid):
    """目标进程 maps 里实际映射的文件（去重；去掉 " (deleted)" 后缀）。"""
    out = pr.su_read(serial, "cat /proc/%s/maps" % pid)
    if not out.strip():
        pr.die("读不到 /proc/%s/maps（进程已退出？）" % pid)
    paths = []
    for line in out.splitlines():
        m = MAP_LINE.match(line)
        if not m:
            continue
        path = m.group("path").split(" (deleted)")[0].strip()
        # 只关心能承载"核心库/agent dex"的文件；ART 的 oat/vdex/art 不参与比对
        if path.startswith("/data/") and path.endswith((".so", ".dex", ".jar")):
            if path not in paths:
                paths.append(path)
    return paths


def device_file_sizes(serial, paths):
    if not paths:
        return {}
    script = ('for f in ' + " ".join(shlex.quote(p) for p in paths) +
              '; do [ -f "$f" ] && stat -c "%s|%n" "$f"; done')
    sizes = {}
    for line in pr.su_read(serial, script).splitlines():
        size, _, path = line.partition("|")
        if size.strip().isdigit() and path.strip():
            sizes[path.strip()] = int(size)
    return sizes


def device_file_shas(serial, paths):
    if not paths:
        return {}
    out = pr.su_read(serial, "sha256sum " + " ".join(shlex.quote(p) for p in paths),
                     timeout=180)
    shas = {}
    for line in out.splitlines():
        parts = line.split()
        if len(parts) >= 2 and len(parts[0]) == 64:
            shas[parts[-1].strip()] = parts[0]
    return shas


def map_candidates_detail(serial, sizes, shas, want_sizes):
    """maps 里按大小最接近期望的候选（连同 sha256），用于失败诊断。"""
    near = [p for p, _ in sorted(
        sizes.items(), key=lambda kv: min(abs(kv[1] - s) for s in want_sizes))[:5]]
    need = [p for p in near if p not in shas]
    if need:
        shas.update(device_file_shas(serial, need))
    return "\n".join("  %s  size=%s sha256=%s" % (p, sizes[p], shas.get(p, "?"))
                     for p in near) or "  (maps 里没有 /data/ 下的 .so/.dex/.jar 文件)"


def verify_maps(serial, pid, agent_logs=None):
    """校验目标进程真的加载了 Manager 这一版核心——按内容，不按库文件名。

    注入库在目标 maps 里的名字不是稳定的判据：albatross-python 的部署会把核心
    库复制成 /data/dalvik-cache/<abi>/lib<随机>.so，并通过 RPC set_arch_lib
    让服务端注入这个名字（反检测设计，见 device.py 的 lib_name random）。
    只 grep "libalbatross" 既会漏掉这种正确注入，也拦不住"注入了旧库"——
    所以这里拿 Manager 安装目录里的核心库/agent dex 的 sha256，与 maps 里
    实际映射的文件逐个比对（文件大小先做廉价过滤）。
    """
    status = manager_status(serial)
    version = pr.status_field(status, "coreVersion")
    if not version:
        pr.die("STATUS 里没有 coreVersion，无法确定期望的核心版本: %s" % status)
    core_dir = "/data/data/%s/files/servers/%s" % (pr.MANAGER_PKG, version)
    # 主库 +（64 位设备上）32 位库都属于本版本核心，目标进程只会加载其中一份。
    lib_candidates = []
    for label, path in (("核心库", core_dir + "/libalbatross_base.so"),
                        ("核心库(32 位)", core_dir + "/32bit/libalbatross_base.so")):
        size = pr.su_stat_size(serial, path)
        if size is None:
            if label.endswith("(32 位)"):
                continue
            pr.die("读不到 Manager 安装的核心库: %s" % path)
        sha = pr.su_sha256(serial, path)
        if not sha:
            pr.die("读不到 Manager 安装的核心库: %s" % path)
        lib_candidates.append((label, path, size, sha))
    dex_path = core_dir + "/agent/app_agent.dex"
    dex_size = pr.su_stat_size(serial, dex_path)
    dex_sha = pr.su_sha256(serial, dex_path)
    if dex_size is None or not dex_sha:
        pr.die("读不到 Manager 安装的 app_agent.dex: %s" % dex_path)

    sizes = device_file_sizes(serial, mapped_paths(serial, pid))
    want_sizes = {c[2] for c in lib_candidates} | {dex_size}
    exact = [p for p, size in sizes.items() if size in want_sizes]
    shas = device_file_shas(serial, exact)

    lib_hit = None
    for label, src, _, sha in lib_candidates:
        hits = [p for p, s in shas.items() if s == sha]
        if hits:
            lib_hit = (label, src, hits[0])
            break
    if not lib_hit:
        detail = map_candidates_detail(serial, sizes, shas, want_sizes)
        expect = "\n".join("  %s: %s（size=%s sha256=%s）" % (label, src, size, sha)
                           for label, src, size, sha in lib_candidates)
        pr.die("目标进程 %s 的 maps 里没有与 Manager 安装核心一致的核心库：\n"
               "  期望以下任一：\n%s\n"
               "maps 中的候选（按大小接近排序）:\n%s\n"
               "若候选是随机名（lib<随机>.so）但 sha256 不同，说明注入的是别的"
               "部署/旧版本的核心库（常见原因：设备上残留的旧 albatross_server "
               "被 Manager 连上，并 set_arch_lib 指向了旧库）。"
               % (pid, expect, detail))
    pr.info("maps 校验通过（%s）: %s（与安装核心 %s 内容一致）"
            % (lib_hit[0], lib_hit[2], lib_hit[1]))

    dex_hits = [p for p, s in shas.items() if s == dex_sha]
    if not dex_hits:
        # 零 ClassLoader 装载（Route A）：agent dex 被读进内存、按类 define 进既有
        # loader（或旧路径的 InMemoryDexClassLoader），进程里**没有**该 dex 的文件
        # 映射 —— maps 里查不到是预期形态，不是注入失败。此时用 agent 自己的日志确认：
        # AppInjectAgent 已在该 pid 里完成 attach（日志行由 agent 打印，跑完 init 才有）。
        if agent_logs and ("AppInjectAgent attach:" in agent_logs
                           or "AppInjectAgent init" in agent_logs):
            pr.info("app_agent.dex 以内存 dex 装载（零 ClassLoader），maps 里没有文件映射；"
                    "按 agent 日志确认已加载: %s" % dex_path)
            return True
        detail = map_candidates_detail(serial, sizes, shas, want_sizes)
        pr.die("目标进程 %s 的 maps 里没有加载 Manager 安装的 app_agent.dex，"
               "也没有找到 agent attach 日志（内存 dex 装载形态）：\n"
               "  期望 %s（size=%s sha256=%s）\n"
               "maps 中的候选（按大小接近排序）:\n%s"
               % (pid, dex_path, dex_size, dex_sha, detail))
    pr.info("maps 校验通过（app_agent.dex）: %s（与安装核心 %s 内容一致）"
            % (dex_hits[0], dex_path))
    return True


def collect_plugin_logs(serial, timeout=15):
    """抓 DemoPlugin 加载日志（注入返回后插件回调是异步的，轮询等一会儿）。

    必须在 verify_maps 之前抓：STATUS 广播会 logcat -c，晚读就什么都没有了。
    """
    deadline = time.time() + timeout
    out = ""
    hits = []
    while time.time() < deadline:
        out = pr.adb_shell(serial, "logcat -d -s Albatross:V", check=False).stdout or ""
        hits = [l for l in out.splitlines() if "DemoPlugin" in l]
        if hits:
            break
        time.sleep(1)
    return hits, out


def verify_logs(hits, out):
    if not hits:
        pr.die("Albatross 日志里没有 DemoPlugin 加载记录:\n%s" % (out or "")[-3000:])
    for line in hits[-5:]:
        pr.info("logcat: %s" % line.strip())


def verify_rpc(serial, target, pid):
    """用 albatross-python 连被注入进程的 RPC，确认 agent/插件真的可用。

    注入实例登记在 Manager 启动的 albatross_server（抽象 socket，名字见 STATUS
    的 serverAddress）里。不能用 device.client：albatross-python 的 get_client
    默认连设备 TCP 19088，连不上会按进程名杀掉所有 albatross_server（包括
    Manager 的）再自起一个空实例——get_address 必然 None。这里绕过 get_client，
    直接 forward 到 Manager 的 server socket 查询。
    """
    server_root = MANAGER_ROOT.parent / "AlbatrossServer"
    py_root = server_root / "albatross-python"
    if not py_root.is_dir():
        pr.warn("找不到 albatross-python，跳过 RPC 校验: %s" % py_root)
        return
    sys.path.insert(0, str(py_root))
    try:
        import albatross
        from albatross.albatross_client import AlbatrossClient
        from albatross.app_client import AppClient
    except Exception as e:
        pr.warn("导入 albatross-python 失败，跳过 RPC 校验: %s" % e)
        return
    device = None
    server_client = None
    app_client = None
    server_port = None
    app_port = None
    try:
        st = manager_status(serial)
        addr = pr.status_field(st, "serverAddress")
        if not addr:
            pr.die("STATUS 里没有 serverAddress: %s" % st)
        device = albatross.get_device(serial)
        server_port = device.get_forward_port("localabstract:" + addr)
        server_client = AlbatrossClient(server_port, "127.0.0.1", "test-inject", 1500)
        address = server_client.get_address(int(pid))
        if not address:
            pr.die("服务端没有返回目标进程的 RPC 地址")
        app_port = device.get_forward_port("localabstract:" + address)
        app_client = AppClient(app_port, None, "%s:%s" % (target, pid))
        pkg = app_client.get_package_name()
        uid = app_client.getuid()
        if pkg != target:
            pr.die("RPC 返回包名不匹配: %s != %s" % (pkg, target))
        pr.info("RPC 校验通过: package=%s uid=%s address=%s" % (pkg, uid, address))
    finally:
        for closer in (app_client, server_client):
            try:
                if closer:
                    closer.close()
            except Exception:
                pass
        try:
            if device:
                for p in (server_port, app_port):
                    if p:
                        device.remove_forward_port(p)
        except Exception:
            pass
        try:
            if device:
                albatross.destroy()
        except Exception:
            pass


def main():
    ap = argparse.ArgumentParser(description="通过 AlbatrossManager 注入 plugin_demo 并校验")
    ap.add_argument("--device", default="emulator-5560", help="模拟器 serial")
    ap.add_argument("--target", default=DEFAULT_TARGET, help="目标应用包名")
    ap.add_argument("--plugin-apk", type=Path, default=DEFAULT_PLUGIN,
                    help="已签名的 plugin_demo APK（默认用 debug 构建产物）")
    ap.add_argument("--plugin-package", default=DEFAULT_PLUGIN_PKG)
    ap.add_argument("--manager-apk", type=Path, help="release Manager APK（默认取最新构建）")
    ap.add_argument("--core", type=Path, help="核心包（默认取 build/open_source_pack 最新）")
    ap.add_argument("--skip-setup", action="store_true",
                    help="跳过 Manager/核心/服务安装（假定已就绪）")
    ap.add_argument("--no-rpc", action="store_true", help="跳过 albatross-python RPC 校验")
    ap.add_argument("--keep-running", action="store_true", help="测试后保留服务与目标进程")
    args = ap.parse_args()

    serial = args.device
    pr.ensure_device(serial)
    pr.wake(serial)
    apk = args.manager_apk or find_manager_apk(MANAGER_ROOT)
    core_zip = args.core or find_core_zip(MANAGER_ROOT)
    plugin = args.plugin_apk.resolve()
    if not plugin.is_file():
        pr.die("插件 APK 不存在: %s" % plugin)

    if not args.skip_setup:
        core = {"version": read_core_version(core_zip), "zip": core_zip}
        pr.info("准备 Manager + 核心 + 服务: apk=%s core=%s" % (apk.name, core_zip.name))
        pr.test_release(serial, core, {"zip": apk}, keep_running=True)

    pr.info("安装插件: %s" % plugin)
    pr.install_apk(serial, plugin)

    pid = start_target(serial, args.target)
    pr.info("目标进程: %s pid=%s" % (args.target, pid))
    pr.adb_shell(serial, "logcat -c", check=False)

    # 注入前确认监听 serverAddress 的就是 Manager 自己 rootPath 下的服务端。
    # 设备上残留的旧 albatross_server 会占住同名抽象 socket，Manager 的
    # START_SERVER 直接连上去（costMs=0），后续注入用的是那个进程
    # set_arch_lib 指向的旧核心库——症状是"INJECT 成功但 maps 里没有本次核心"。
    status = manager_status(serial)
    srv_addr = pr.status_field(status, "serverAddress")
    srv_root = pr.status_field(status, "rootPath")
    if srv_addr and srv_root:
        pr.verify_server_owner(serial, srv_addr, srv_root)
        pr.info("服务端身份校验通过: %s -> %s"
                % (srv_addr, srv_root.rstrip("/") + "/albatross_server"))

    ok, line = pr.broadcast(serial, "INSTALL_PLUGIN", [
        ("es", "package", args.plugin_package),
        ("es", "targets", args.target),
        ("ez", "enable", "true"),
    ], timeout=180)
    if not ok:
        pr.die("INSTALL_PLUGIN 失败: %s" % line)
    pr.info("INSTALL_PLUGIN: %s" % line)
    if "plugin=%s" % args.plugin_package not in line:
        pr.die("INSTALL_PLUGIN 结果里没有插件包名: %s" % line)

    ok, line = pr.broadcast(serial, "INJECT", [("es", "target", args.target)], timeout=240)
    if not ok:
        pr.die("INJECT 失败: %s" % line)
    pr.info("INJECT: %s" % line)
    if "inject %s" % args.target not in line:
        pr.die("INJECT 结果不符合预期: %s" % line)

    # 先抓日志快照（verify_maps 里的 STATUS 广播会 logcat -c），再按
    # "注入的确实是本次核心" → "插件真的跑起来"的顺序校验，前者是更精确的根因。
    plugin_logs, raw_logs = collect_plugin_logs(serial)
    verify_maps(serial, pid, raw_logs)
    verify_logs(plugin_logs, raw_logs)
    if not args.no_rpc:
        verify_rpc(serial, args.target, pid)

    if not pr.app_pid(serial):
        pr.die("测试过程中 Manager 进程退出")
    crash = pr.crash_tail(serial)
    if crash:
        pr.die("测试过程中出现 Java 崩溃:\n%s" % crash)

    if not args.keep_running:
        pr.broadcast(serial, "STOP_SERVER", timeout=60)
        pr.adb_shell(serial, "am force-stop %s" % args.target, check=False)
        pr.adb_shell(serial, "am force-stop %s" % pr.MANAGER_PKG, check=False)
    pr.info("==== 注入测试通过：%s <- %s ====" % (args.target, args.plugin_package))


if __name__ == "__main__":
    try:
        main()
    except pr.PackError as e:
        print("[inject-test] 错误: %s" % e, file=sys.stderr)
        sys.exit(1)
