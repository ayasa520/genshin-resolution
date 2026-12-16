#!/usr/bin/env python3
"""Use Genshin's built-in render resolution grades through a root-authorized ADB shell."""

import argparse
import json
import shlex
import subprocess

HELPER = "io.rikka.genshinresolution"
PACKAGES = {
    "global": "com.miHoYo.GenshinImpact",
    "cn": "com.miHoYo.Yuanshen",
    "bilibili": "com.miHoYo.ys.bilibili",
}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("-s", "--serial", help="ADB 设备序列号")
    parser.add_argument("--game", choices=PACKAGES, default="global", help="所选原神版本")
    actions = parser.add_subparsers(dest="action", required=True)
    actions.add_parser("status", help="读取当前保存的渲染精度")
    apply = actions.add_parser("apply", help="应用档位并重启原神")
    apply.add_argument("grade", type=int, choices=range(1, 6))
    actions.add_parser("restore", help="恢复首次应用前的设置并重启原神")
    args = parser.parse_args()
    adb = ["adb"] + (["-s", args.serial] if args.serial else [])

    def shell(*command):
        result = subprocess.run(adb + ["shell", "-T", shlex.join(command)],
                                capture_output=True, text=True)
        if result.returncode:
            raise RuntimeError((result.stderr or result.stdout).strip() or "ADB 命令失败")
        return result.stdout.strip()

    try:
        pkg = PACKAGES[args.game]
        user = shell("am", "get-current-user")
        paths = shell("pm", "path", "--user", user, HELPER).splitlines()
        apk = next((p.removeprefix("package:") for p in paths if p.startswith("package:") and p.endswith("/base.apk")), None)
        if not apk:
            raise RuntimeError("请先安装原神渲染精度助手 APK")
        if args.action != "status":
            launch = shell("cmd", "package", "resolve-activity", "--brief", "--user", user,
                           "-a", "android.intent.action.MAIN", "-c", "android.intent.category.LAUNCHER",
                           "-p", pkg).splitlines()
            component = next((line for line in launch if line.startswith(pkg + "/")), None)
            if not component:
                raise RuntimeError("找不到所选游戏的启动入口")
        fields = ["app_process", "/system/bin", HELPER + ".GradeWorker", pkg, user, args.action]
        if args.action == "apply":
            fields.append(str(args.grade))
        su = shell("sh", "-c", "command -v su || { test -x /sbin/su && echo /sbin/su; } || true")
        if not su:
            raise RuntimeError("未找到 su，请检查 ADB 的 Root 授权")
        raw = shell(su, "-c", "CLASSPATH=" + shlex.quote(apk) + " " + shlex.join(fields))
        line = next((s for s in raw.splitlines() if s.startswith("GENSHIN_RESULT ")), None)
        if not line:
            raise RuntimeError("Root 文件助手未返回结果，请检查 ADB 的 Root 授权")
        data = json.loads(line.removeprefix("GENSHIN_RESULT "))
        if "error" in data:
            raise RuntimeError(data["error"])
        grade = data["grade"]
        selection = f"第 {grade} 档" if grade else "随整体画质"
        print(f"{pkg} · {selection}（共 {data['count']} 档）")
        if data["changed"]:
            print("设置已写入")
            started = shell("am", "start", "-W", "--user", user, "-n", component)
            if "Status: ok" not in started:
                raise RuntimeError("设置已写入，请手动启动游戏：" + started)
    except (OSError, ValueError, RuntimeError) as exc:
        parser.exit(1, str(exc) + "\n")


if __name__ == "__main__":
    main()
