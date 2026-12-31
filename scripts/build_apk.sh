#!/data/data/com.termux/files/usr/bin/bash
# 小白 Xposed 模块 —— 无 Android SDK 环境直接打包
# 只依赖：JDK(javac/java/keytool) + aapt2 + apksigner + python3 + 两个 jar(android.jar / api-82.jar / r8.jar)
#
# 用法：
#   bash scripts/build_apk.sh
#   ANDROID_JAR=/path/android.jar XPOSED_JAR=/path/api-82.jar R8_JAR=/path/r8.jar KS_PASS=<密码> bash scripts/build_apk.sh
#
# 产物：dist/xiaobai-${VERSION_NAME}.apk（默认 dist/xiaobai-1.10.apk）
#   VERSION_NAME=1.10 bash scripts/build_apk.sh 可换输出名

# 允许用 `sh scripts/build_apk.sh` 调用：sh 可能是 dash，没有 pipefail，自动切到 bash 重跑自己
if [ -z "${BASH_VERSION:-}" ] && command -v bash >/dev/null 2>&1; then
  exec bash "$0" "$@"
fi

set -euo pipefail

# ---------- 路径参数（可用环境变量覆盖） ----------
PROJECT_DIR="${PROJECT_DIR:-$(cd "$(dirname "$0")/.." && pwd)}"
ANDROID_JAR="${ANDROID_JAR:?请设置 ANDROID_JAR 指向 android.jar}"
XPOSED_JAR="${XPOSED_JAR:?请设置 XPOSED_JAR 指向 api-82.jar}"      # Xposed API 82
R8_JAR="${R8_JAR:?请设置 R8_JAR 指向 r8.jar}"                  # r8/d8，用于 class -> dex
MIN_SDK="${MIN_SDK:-26}"
TARGET_SDK="${TARGET_SDK:-28}"
KS="${KS:-$PROJECT_DIR/keystore/xiaobai.jks}"   # 放 build/ 之外，避免 rm -rf build 丢签名
KS_ALIAS="${KS_ALIAS:-xiaobai}"
KS_PASS="${KS_PASS:?请先 export KS_PASS=<你的keystore密码>}"
JDK_DNAME="${JDK_DNAME:-CN=Xiaobai}"
VERSION_NAME="${VERSION_NAME:-1.10}"
OUT_APK_NAME="${OUT_APK_NAME:-xiaobai-$VERSION_NAME.apk}"

# Termux 工具链默认位置（存在就加进 PATH）
for d in "$HOME/bin" /usr/local/bin /usr/bin \
         /data/data/com.termux/files/usr/bin; do
  [ -d "$d" ] && export PATH="$d:$PATH"
done

cd "$PROJECT_DIR"
BUILD="$PROJECT_DIR/build"
DIST="$PROJECT_DIR/dist"
mkdir -p "$BUILD/gen" "$BUILD/classes" "$BUILD/dex" "$DIST"

T0=$(date +%s%N)
log() { printf '\n== %s  [t=%ds]\n' "$*" "$((($(date +%s%N)-T0)/1000000000))"; }

# ---------- 1. aapt2 compile ----------
log "1/7 aapt2 compile 资源"
aapt2 compile --dir app/src/main/res -o "$BUILD/res.zip"

# ---------- 2. aapt2 link（同时生成 R.java，并把 assets 打进去） ----------
log "2/7 aapt2 link 生成 base.apk + R.java"
rm -rf "$BUILD/gen"; mkdir -p "$BUILD/gen"
aapt2 link -I "$ANDROID_JAR" \
  --manifest app/src/main/AndroidManifest.xml \
  -A app/src/main/assets \
  --java "$BUILD/gen" \
  --min-sdk-version "$MIN_SDK" \
  --target-sdk-version "$TARGET_SDK" \
  -o "$BUILD/base.apk" \
  "$BUILD/res.zip"

# ---------- 3. javac ----------
log "3/7 javac 编译 java"
rm -rf "$BUILD/classes"; mkdir -p "$BUILD/classes"
find build/gen app/src/main/java -name '*.java' > "$BUILD/sources.txt"
javac -source 8 -target 8 -encoding UTF-8 -nowarn \
  -cp "$ANDROID_JAR:$XPOSED_JAR" \
  -d "$BUILD/classes" "@$BUILD/sources.txt"

# ---------- 4. d8：class -> classes.dex ----------
log "4/7 d8 转 dex"
rm -rf "$BUILD/dex"; mkdir -p "$BUILD/dex"
find "$BUILD/classes" -name '*.class' > "$BUILD/classes.txt"
# 注意：d8 在 /storage(noexec) 下无法直接 java -jar，故用 java -cp 调主类
java -Xmx1g -cp "$R8_JAR" com.android.tools.r8.D8 \
  --min-api "$MIN_SDK" \
  --lib "$ANDROID_JAR" \
  --lib "$XPOSED_JAR" \
  --output "$BUILD/dex" \
  $(cat "$BUILD/classes.txt")

# ---------- 5. 合并 classes.dex 进 base.apk（python zipfile，保留原条目压缩方式） ----------
log "5/7 合并 classes.dex -> unsigned.apk"
python3 - "$BUILD/base.apk" "$BUILD/dex/classes.dex" "$BUILD/unsigned.apk" <<'PY'
import sys, zipfile
base, dex, out = sys.argv[1], sys.argv[2], sys.argv[3]
zin = zipfile.ZipFile(base)
zout = zipfile.ZipFile(out, 'w', zipfile.ZIP_DEFLATED)
for i in zin.infolist():
    data = zin.read(i.filename)
    ct = zipfile.ZIP_STORED if i.filename == 'resources.arsc' else zipfile.ZIP_DEFLATED
    zout.writestr(zipfile.ZipInfo(i.filename, date_time=i.date_time), data, compress_type=ct)
zout.write(dex, 'classes.dex', compress_type=zipfile.ZIP_DEFLATED)
zout.close()
# 自检：必须有的 8 个成员
z = zipfile.ZipFile(out)
need = ['classes.dex', 'AndroidManifest.xml', 'resources.arsc', 'assets/xposed_init',
        'assets/js/extract.js', 'assets/js/click.js', 'assets/js/fill.js',
        'assets/js/next.js', 'assets/js/option_point.js']
missing = [n for n in need if n not in z.namelist()]
if missing:
    sys.exit('missing in apk: ' + repr(missing))
print('OK entries =', len(z.namelist()), ' dex size =', z.getinfo('classes.dex').file_size)
PY

# ---------- 6. 密钥库（没有就生成） ----------
log "6/7 keystore"
mkdir -p "$(dirname "$KS")"
if [ ! -f "$KS" ]; then
  keytool -genkeypair -keystore "$KS" -storetype PKCS12 -alias "$KS_ALIAS" \
    -keyalg RSA -keysize 2048 -validity 3650 \
    -storepass "$KS_PASS" -keypass "$KS_PASS" -dname "$JDK_DNAME"
fi

# ---------- 7. 签名 + 校验 ----------
log "7/7 apksigner sign + verify"
rm -f "$DIST/$OUT_APK_NAME" "$DIST/$OUT_APK_NAME.idsig"
apksigner sign --ks "$KS" --ks-key-alias "$KS_ALIAS" \
  --ks-pass "pass:$KS_PASS" --key-pass "pass:$KS_PASS" \
  --out "$DIST/$OUT_APK_NAME" "$BUILD/unsigned.apk"
apksigner verify --verbose "$DIST/$OUT_APK_NAME"

printf '\n=== 产物 ===\n'
printf "APK: dist/%s  (versionName=%s)\n" "$OUT_APK_NAME" "$VERSION_NAME"
ls -l "$DIST/$OUT_APK_NAME"
sha256sum "$DIST/$OUT_APK_NAME"
