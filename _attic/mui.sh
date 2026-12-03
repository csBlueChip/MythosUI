#!/bin/bash
set -e

[[ -n $1 ]] || {
    echo "number?"
    exit 1
}

v=$1
wget "http://`cat myip`/mythosui ($v).zip"
unzip -o "mythosui ($v).zip" -d .

cd MythosUI/
./build.sh
cd ..

printf -v ver "%06d"  $(( 10#${v}       ))
printf -v maj "%d"    $(( 10#${ver:0:2} ))
printf -v min "%d"    $(( 10#${ver:2:2} ))
printf -v sub "%02d"  $(( 10#${ver:4:2} ))
FN="MythosUI/app/build/outputs/apk/release/MythosUI-${maj}.${min}.${sub}.apk"

echo "=================================================================="
echo "Version ${maj}.${min}.${sub} - see CHANGELOG.txt"
echo "\`\`\`"
echo "sha256sum ${FN}"
sha256sum ${FN}
echo ""
echo "\$ANDROID_HOME/build-tools/34.0.0/apksigner verify --print-certs ${FN} | grep SHA-256"
$ANDROID_HOME/build-tools/34.0.0/apksigner verify --print-certs ${FN} | grep SHA-256
echo "\`\`\`"
echo "=================================================================="

adb install -r ${FN}
