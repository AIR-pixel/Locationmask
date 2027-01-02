#!/usr/bin/env python3
"""无需 Gradle 构建 GnssCrashGuard APK（JDK javac + SDK aapt/d8/zipalign/apksigner）。

默认只产出纯 v2 签名包（与已装版本兼容）。若未指定 --keystore，会在 build/ 下生成本地测试密钥库；
对外发布时请传入正式 --keystore 以便覆盖升级。

示例：
  python gnssguard/build.py --keystore path/to/gnssguard.keystore --storepass gnssguard --keypass gnssguard
"""
from __future__ import annotations

import argparse
import glob
import hashlib
import os
from pathlib import Path
import re
import shutil
import struct
import subprocess
import sys
import zipfile

HERE = Path(__file__).resolve().parent
REPO = HERE.parent

STUBS = {
    "de/robv/android/xposed/IXposedHookLoadPackage.java": """package de.robv.android.xposed;
import de.robv.android.xposed.callbacks.XC_LoadPackage;
public interface IXposedHookLoadPackage { void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) throws Throwable; }
""",
    "de/robv/android/xposed/callbacks/XC_LoadPackage.java": """package de.robv.android.xposed.callbacks;
public class XC_LoadPackage {
    public static class LoadPackageParam {
        public String packageName;
        public ClassLoader classLoader;
    }
}
""",
    "de/robv/android/xposed/XC_MethodHook.java": """package de.robv.android.xposed;
public class XC_MethodHook {
    protected void beforeHookedMethod(MethodHookParam param) throws Throwable {}
    protected void afterHookedMethod(MethodHookParam param) throws Throwable {}
    public static class Unhook {}
    public static class MethodHookParam {
        public Object thisObject;
        public Object[] args;
        public void setResult(Object result) {}
    }
}
""",
    "de/robv/android/xposed/XposedBridge.java": """package de.robv.android.xposed;
import java.lang.reflect.Member;
public class XposedBridge {
    public static Object invokeOriginalMethod(Member method, Object thisObject, Object[] args) throws Throwable { return null; }
    public static XC_MethodHook.Unhook hookMethod(Member hookMethod, XC_MethodHook callback) { return null; }
    public static void log(String text) {}
    public static void log(Throwable t) {}
}
""",
    "de/robv/android/xposed/XposedHelpers.java": """package de.robv.android.xposed;
public class XposedHelpers {
    public static Class<?> findClass(String className, ClassLoader classLoader) { return null; }
}
""",
}


def run(cmd: list[str], cwd: Path | None = None) -> str:
    p = subprocess.run(cmd, cwd=str(cwd) if cwd else None, capture_output=True,
                       text=True, encoding="utf-8", errors="replace")
    if p.returncode != 0:
        raise RuntimeError(f"命令失败 ({p.returncode}): {' '.join(map(str, cmd))}\n{p.stdout}\n{p.stderr}")
    return (p.stdout or "") + (p.stderr or "")


def read_dex_class_names(data: bytes) -> list[str]:
    string_ids_size, string_ids_off = struct.unpack_from("<II", data, 56)
    type_ids_size, type_ids_off = struct.unpack_from("<II", data, 64)
    class_defs_size, class_defs_off = struct.unpack_from("<II", data, 96)
    names = []
    for i in range(class_defs_size):
        class_idx = struct.unpack_from("<I", data, class_defs_off + i * 32)[0]
        assert class_idx < type_ids_size
        string_idx = struct.unpack_from("<I", data, type_ids_off + class_idx * 4)[0]
        assert string_idx < string_ids_size
        str_off = struct.unpack_from("<I", data, string_ids_off + string_idx * 4)[0]
        p = str_off
        while data[p] & 0x80:  # skip uleb128 utf16 length
            p += 1
        p += 1
        end = data.index(b"\x00", p)
        names.append(data[p:end].decode("utf-8", errors="replace"))
    return names


def find_jdk_tool(name: str) -> str:
    exe = f"{name}.exe" if os.name == "nt" else name
    home = os.environ.get("JAVA_HOME")
    candidates = []
    if home:
        candidates.append(Path(home) / "bin" / exe)
    if os.name == "nt":
        for pattern in (r"C:\Program Files\Microsoft\jdk-21*", r"C:\Program Files\Eclipse Adoptium\jdk-21*",
                        r"C:\Program Files\Java\jdk-21*", r"C:\Program Files\Android\Android Studio\jbr"):
            for d in sorted(glob.glob(pattern), reverse=True):
                candidates.append(Path(d) / "bin" / exe)
    candidates.append(Path(shutil.which(name) or exe))
    for c in candidates:
        if c.exists():
            return str(c)
    raise FileNotFoundError(f"找不到 {name}，请安装 JDK 17/21 并设置 JAVA_HOME")


def find_sdk(arg_sdk: str | None) -> Path:
    if arg_sdk:
        return Path(arg_sdk)
    for env in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        if os.environ.get(env):
            return Path(os.environ[env])
    lp = REPO / "local.properties"
    if lp.exists():
        m = re.search(r"sdk\.dir=(.+)", lp.read_text(encoding="utf-8"))
        if m:
            return Path(m.group(1).strip().replace("\\:", ":").replace("\\\\", "\\"))
    default = Path.home() / "AppData/Local/Android/Sdk"
    if default.exists():
        return default
    raise FileNotFoundError("找不到 Android SDK，请传 --sdk 或在 local.properties 配置 sdk.dir")


def pick_platform(sdk: Path, prefer: str) -> tuple[Path, Path]:
    for api in (prefer, "android-35", "android-34", "android-37", "android-37.0"):
        jar = sdk / "platforms" / api / "android.jar"
        if jar.exists():
            bt_root = sdk / "build-tools"
            bts = sorted([d for d in bt_root.iterdir() if (d / "d8.bat" if os.name == "nt" else d / "d8").exists()],
                         key=lambda d: d.name)
            if bts:
                return jar, bts[-1]
    raise FileNotFoundError(f"SDK 下缺少 platform android.jar 或 build-tools: {sdk}")


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--sdk")
    ap.add_argument("--compile-sdk", default="android-35")
    ap.add_argument("--keystore")
    ap.add_argument("--alias", default="gnssguard")
    ap.add_argument("--storepass", default="gnssguard")
    ap.add_argument("--keypass", default="gnssguard")
    ap.add_argument("--out", default=str(HERE / "build" / "outputs" / "GnssCrashGuard-v1.1.apk"))
    args = ap.parse_args()

    javac = find_jdk_tool("javac")
    keytool = find_jdk_tool("keytool")
    # d8.bat / apksigner.bat 内部走 java：必须让 JAVA_HOME 与 PATH 指向 JDK 17+，避免落到系统 Java 8
    java_bin = str(Path(javac).resolve().parent)
    os.environ["JAVA_HOME"] = str(Path(java_bin).parent)
    os.environ["PATH"] = java_bin + os.pathsep + os.environ.get("PATH", "")
    sdk = find_sdk(args.sdk)
    android_jar, bt = pick_platform(sdk, args.compile_sdk)
    ext = ".bat" if os.name == "nt" else ""
    d8 = str(bt / ("d8.bat" if os.name == "nt" else "d8"))
    aapt = str(bt / ("aapt.exe" if os.name == "nt" else "aapt"))
    zipalign = str(bt / ("zipalign.exe" if os.name == "nt" else "zipalign"))
    apksigner = str(bt / ("apksigner.bat" if os.name == "nt" else "apksigner"))
    _ = ext

    work = HERE / "build" / "standalone"
    if work.exists():
        shutil.rmtree(work)
    stub_src = work / "stub_src"
    stub_cls = work / "stub_cls"
    classes = work / "classes"
    dex_dir = work / "dex"
    for d in (stub_src, stub_cls, classes, dex_dir):
        d.mkdir(parents=True, exist_ok=True)

    stub_files = []
    for rel, content in STUBS.items():
        p = stub_src / rel
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_text(content, encoding="utf-8")
        stub_files.append(str(p))

    run([javac, "-J-Duser.language=en", "-encoding", "UTF-8", "-source", "11", "-target", "11",
         "-d", str(stub_cls)] + stub_files)

    sources = sorted(str(p) for p in (HERE / "src/main/java").rglob("*.java"))
    run([javac, "-J-Duser.language=en", "-encoding", "UTF-8", "-source", "11", "-target", "11",
         "-cp", f"{android_jar}{os.pathsep}{stub_cls}", "-d", str(classes)] + sources)

    class_files = [str(p) for p in classes.rglob("*.class")]
    run([d8, "--min-api", "30", "--lib", str(android_jar), "--output", str(dex_dir)] + class_files)
    assert (dex_dir / "classes.dex").exists(), "d8 未生成 classes.dex"

    manifest_text = (HERE / "src/main/AndroidManifest.xml").read_text(encoding="utf-8")
    if " package=" not in manifest_text.split(">", 1)[0]:
        manifest_text = manifest_text.replace("<manifest ", '<manifest package="com.air.gnssguard" ', 1)
    tmp_manifest = work / "AndroidManifest.xml"
    tmp_manifest.write_text(manifest_text, encoding="utf-8")

    unsigned = work / "unsigned.apk"
    run([aapt, "package", "-f", "-M", str(tmp_manifest), "-S", str(HERE / "src/main/res"),
         "-A", str(HERE / "src/main/assets"), "-I", str(android_jar),
         "--min-sdk-version", "30", "--target-sdk-version", "35", "-F", str(unsigned)])

    # 把 d8 产出的 classes.dex 加入根目录（aapt add 保留压缩与对齐兼容）
    run([aapt, "add", str(unsigned), "classes.dex"], cwd=dex_dir)

    aligned = work / "aligned.apk"
    run([zipalign, "-f", "4", str(unsigned), str(aligned)])

    ks = Path(args.keystore) if args.keystore else work / "local-keystore" / "gnssguard.keystore"
    if not ks.exists():
        ks.parent.mkdir(parents=True, exist_ok=True)
        run([keytool, "-genkeypair", "-v", "-keystore", str(ks), "-alias", args.alias,
             "-keyalg", "RSA", "-keysize", "2048", "-validity", "3650",
             "-storepass", args.storepass, "-keypass", args.keypass,
             "-dname", "CN=GnssCrashGuard Local,O=local,C=CN"])
        print(f"[提示] 使用本地生成的测试密钥库：{ks}（正式分发请传 --keystore）")
    else:
        ks = ks.resolve()

    out = Path(args.out)
    out.parent.mkdir(parents=True, exist_ok=True)
    run([apksigner, "sign", "--ks", str(ks), "--ks-key-alias", args.alias,
         "--ks-pass", f"pass:{args.storepass}", "--key-pass", f"pass:{args.keypass}",
         "--min-sdk-version", "30", "--v1-signing-enabled", "false",
         "--v2-signing-enabled", "true", "--v3-signing-enabled", "false",
         "--out", str(out), str(aligned)])

    verify = run([apksigner, "verify", "--min-sdk-version", "30", "--print-certs", "-v", str(out)])
    assert "Verified using v2 scheme (APK Signature Scheme v2): true" in verify, f"v2 签名校验失败:\n{verify}"
    badging = run([aapt, "dump", "badging", str(out)])
    assert "sdkVersion:'30'" in badging and "targetSdkVersion:'35'" in badging, f"minSdk/targetSdk 错误:\n{badging}"
    with zipfile.ZipFile(out) as zf:
        entries = zf.namelist()
        assert "classes.dex" in entries and "assets/xposed_init" in entries
        dex_bytes = zf.read("classes.dex")
        defined_classes = read_dex_class_names(dex_bytes)
        assert not any(n.startswith("Lde/robv/") for n in defined_classes), \
            f"APK 内不应定义 Xposed 桩类: {defined_classes}"

    print(badging.splitlines()[0])
    print(f"APK 条目: {entries}")
    print(f"大小: {out.stat().st_size} bytes  SHA-256: {hashlib.sha256(out.read_bytes()).hexdigest()}")
    print(f"输出: {out.resolve()}")


if __name__ == "__main__":
    try:
        main()
    except Exception as e:
        print(f"构建失败: {e}", file=sys.stderr)
        sys.exit(1)
