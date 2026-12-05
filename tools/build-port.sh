#!/usr/bin/env bash
# 用法: build-port.sh <apktool工程> <libwander_native.so> <keystore> <alias> [版本名] [版本号] [源APK]
# 说明: 重新打包 → 注入 .so → 补 META-INF/xposed → zipalign → apksigner
set -euo pipefail

PROJECT=${1:?apktool 工程目录}
LIB=${2:?libwander_native.so}
KEYSTORE=${3:?keystore 路径}
ALIAS=${4:?key alias}
VERSION_NAME=${5:-}
VERSION_CODE=${6:-}
SOURCE_APK=${7:-}

OUT=${OUT:-out}
mkdir -p "$OUT"

if [ -n "$VERSION_NAME" ]; then
  sed -i "s/versionName: .*/versionName: $VERSION_NAME/" "$PROJECT/apktool.yml"
fi
if [ -n "$VERSION_CODE" ]; then
  sed -i "s/versionCode: '.*'/versionCode: '$VERSION_CODE'/" "$PROJECT/apktool.yml"
fi

mkdir -p "$PROJECT/lib/arm64-v8a"
cp "$LIB" "$PROJECT/lib/arm64-v8a/libwander_native.so"

apktool b "$PROJECT" -o "$OUT/raw.apk" --use-aapt2

python3 - "$OUT/raw.apk" "$OUT/fixed.apk" "$SOURCE_APK" <<'PY'
import sys, zipfile
raw, out, source = sys.argv[1], sys.argv[2], sys.argv[3]
zin = zipfile.ZipFile(raw)
extra = {}
if source:
    xin = zipfile.ZipFile(source)
    for name in ('META-INF/xposed/java_init.list', 'META-INF/xposed/module.prop', 'META-INF/xposed/scope.list'):
        try:
            extra[name] = xin.read(name)
        except KeyError:
            pass
with zipfile.ZipFile(out, 'w') as z:
    for item in zin.infolist():
        name = item.filename
        if name.startswith('META-INF/xposed/'):
            continue
        if name.startswith('META-INF/') and name.upper().endswith(('.SF', '.RSA', '.DSA', '.EC', 'MANIFEST.MF')):
            continue
        info = zipfile.ZipInfo(name, date_time=item.date_time)
        info.compress_type = item.compress_type
        info.external_attr = item.external_attr
        info.create_system = 0
        z.writestr(info, zin.read(name))
    for name, data in extra.items():
        info = zipfile.ZipInfo(name, date_time=(2026, 1, 1, 0, 0, 0))
        info.compress_type = zipfile.ZIP_STORED
        z.writestr(info, data)
PY

zipalign -p -f 4 "$OUT/fixed.apk" "$OUT/aligned.apk"
apksigner sign --ks "$KEYSTORE" --ks-key-alias "$ALIAS" --out "$OUT/signed.apk" "$OUT/aligned.apk"
apksigner verify "$OUT/signed.apk"
aapt dump badging "$OUT/signed.apk" | head -1
echo "完成: $OUT/signed.apk"
