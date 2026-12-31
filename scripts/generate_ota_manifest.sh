#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
REPO_SLUG="${OTA_REPO_SLUG:-aos2458/launcher-driver-os}"
RELEASE_TAG="${OTA_RELEASE_TAG:-v1.3.H16}"
LAUNCHER_APK="${1:-$ROOT_DIR/DriveOS-Launcher-CarStereo-v1.3-android7.1+.apk}"
STANDARD_APK="${2:-$ROOT_DIR/DriveOS-Launcher-Standard-v1.3-android7.1+.apk}"
BRIDGE_APK="${3:-$ROOT_DIR/DriveOS-Phone-Bridge-v1.3-android7.1+.apk}"
OUT_JSON="${4:-$ROOT_DIR/ota.json}"

LAUNCHER_CHANGELOG="${OTA_LAUNCHER_CHANGELOG:-v1.3.H16 (Car Stereo Edition): แก้ 5 บั๊กสำคัญพร้อมกัน — (1) แก้รูปปกอัลบั้มไม่ขึ้นในแอพสตรีมมิ่ง: รองรับ redirect ข้าม http/https + TLS fallback + retry โหลดปกอัตโนมัติ (+0.9s/+2.2s) + คัดกรองปกตามชื่อเพลงไม่ให้ค้างปกเก่า (2) แก้แถบเวลาเพลงเลื่อนไม่ตรง/ค้างจบเพลง: เพิ่มตัวจับ timestamp เก่าข้ามเพลง + รีเซ็ตเวลา 0:00 ตอนเปลี่ยนเพลง + Seek Grace 2.2 วินาทีไม่เด้งกลับ + อัปเดตทุก 500ms (3) สภาพอากาศ Realtime: ซิงค์อัตโนมัติทุก 5 นาที และอัปเดตทันทีเมื่อขับเคลื่อนย้ายตำแหน่งเกิน 2 กม. (หยุดเมื่อดับเครื่อง/ปิดจอ) (4) แบตเตอรี่ตรงและ Realtime: ยกสิทธิ์ค่าแบตละเอียด 1% (Phone Bridge / +BIEV / BLE GATT) เหนือค่าหยาบ HFP + รีเฟรชสดทุก 8 วิ (5) แก้ GPS ความเร็วค้างเลข 5 ตอนจอด: ปลด minDistance เป็น 0m + แยก GPS จาก Network + กรอง Doppler/ระยะเคลื่อนที่ความเร็วต่ำ + Watchdog 3 วินาทีลง 0 ทันทีเมื่อหยุดนิ่ง}"
STANDARD_CHANGELOG="${OTA_STANDARD_CHANGELOG:-v1.3.H16 (Standard Android Edition): แก้ 5 บั๊กสำคัญพร้อมกัน — (1) แก้รูปปกอัลบั้มไม่ขึ้นในแอพสตรีมมิ่ง (Spotify, YouTube Music, Apple Music, JOOX ฯลฯ): รองรับ redirect ข้าม http/https + retry โหลดปกอัตโนมัติ + ตรงชื่อเพลง (2) แก้แถบเวลาเพลงเลื่อนไม่ตรง/ค้างจบเพลง: ตรวจจับ timestamp เก่าข้ามเพลง + Seek Grace 2.2 วินาที + อัปเดตทุก 500ms (3) สภาพอากาศ Realtime: อัปเดตทุก 5 นาที และอัปเดตทันทีเมื่อขับย้ายตำแหน่งเกิน 2 กม. (4) แบตเตอรี่ตรงและ Realtime 100%: อ่านค่าตรงจาก BatteryManager.BATTERY_PROPERTY_CAPACITY ตรงแถบสถานะ Android + รีเฟรชสดทุก 5 วิ (5) แก้ GPS ความเร็วค้างเลข 5 ตอนจอด: minDistance=0m + แยก GPS จาก Network + กรองสัญญาณรบกวนความเร็วต่ำ + Watchdog 3 วินาทีลง 0 ทันทีเมื่อหยุดนิ่ง}"
BRIDGE_CHANGELOG="${OTA_BRIDGE_CHANGELOG:-v1.3.H16: อ่านแบตตรงจาก BatteryManager.BATTERY_PROPERTY_CAPACITY 1:1 กับแถบสถานะมือถือ + ส่งข้อมูลไวขึ้น (150ms debounce / 12s keepalive) เพื่อแสดงแบต Realtime บนจอติดรถ}"

ANDROID_SDK="${ANDROID_HOME:-/opt/android-sdk}"
AAPT2="$ANDROID_SDK/build-tools/35.0.0/aapt2"

for f in "$LAUNCHER_APK" "$STANDARD_APK" "$BRIDGE_APK"; do
    if [[ ! -f "$f" ]]; then
        echo "ERROR: APK not found: $f"
        exit 1
    fi
done
if [[ ! -x "$AAPT2" ]]; then
    echo "ERROR: aapt2 not found at $AAPT2"
    exit 1
fi

python3 - "$AAPT2" "$REPO_SLUG" "$RELEASE_TAG" "$LAUNCHER_APK" "$STANDARD_APK" "$BRIDGE_APK" "$OUT_JSON" "$LAUNCHER_CHANGELOG" "$STANDARD_CHANGELOG" "$BRIDGE_CHANGELOG" <<'PY'
import datetime
import hashlib
import json
import os
import re
import subprocess
import sys
import urllib.parse

(
    aapt2,
    repo_slug,
    release_tag,
    launcher_apk,
    standard_apk,
    bridge_apk,
    out_json,
    launcher_log,
    standard_log,
    bridge_log,
) = sys.argv[1:11]


def inspect_apk(apk_path: str, changelog: str) -> dict:
    badging = subprocess.check_output([aapt2, "dump", "badging", apk_path], text=True, stderr=subprocess.STDOUT)
    m_code = re.search(r"versionCode='(\d+)'", badging)
    m_name = re.search(r"versionName='([^']+)'", badging)
    m_sdk = re.search(r"sdkVersion:'(\d+)'", badging)
    if not m_code or not m_name:
        raise RuntimeError(f"Failed to parse version metadata from {apk_path}")

    version_code = int(m_code.group(1))
    version_name = m_name.group(1)
    min_sdk = int(m_sdk.group(1)) if m_sdk else 25

    h = hashlib.sha256()
    with open(apk_path, "rb") as f:
        for chunk in iter(lambda: f.read(65536), b""):
            h.update(chunk)
    sha256_hex = h.hexdigest().lower()
    size_bytes = os.path.getsize(apk_path)
    apk_name = os.path.basename(apk_path)
    encoded_name = urllib.parse.quote(apk_name, safe="-._~")
    apk_url = f"https://github.com/{repo_slug}/releases/download/{release_tag}/{encoded_name}"

    return {
        "versionCode": version_code,
        "versionName": version_name,
        "minSdk": min_sdk,
        "apkName": apk_name,
        "apkUrl": apk_url,
        "sha256": sha256_hex,
        "sizeBytes": size_bytes,
        "changelog": changelog,
    }


manifest = {
    "schema": 1,
    "channel": "unified",
    "releaseTag": release_tag,
    "publishedAt": datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
    "launcher": inspect_apk(launcher_apk, launcher_log),
    "standard": inspect_apk(standard_apk, standard_log),
    "phone_bridge": inspect_apk(bridge_apk, bridge_log),
}

with open(out_json, "w", encoding="utf-8", newline="\n") as f:
    json.dump(manifest, f, ensure_ascii=False, indent=2)
    f.write("\n")

print(f"Generated unified 3-app OTA manifest: {out_json}")
print(json.dumps(manifest, ensure_ascii=False, indent=2))
PY
