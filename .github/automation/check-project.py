from pathlib import Path
import re
import subprocess
import xml.etree.ElementTree as ET

android = "{http://schemas.android.com/apk/res/android}"
root = ET.parse("app/src/main/AndroidManifest.xml").getroot()
permissions = {entry.get(android + "name") for entry in root.findall("uses-permission")}
expected = {
    "android.permission.WAKE_LOCK",
    "android.permission.SCHEDULE_EXACT_ALARM",
    "android.permission.ACCESS_COARSE_LOCATION",
    "android.permission.ACCESS_FINE_LOCATION",
    "android.permission.INTERNET",
    "android.permission.ACCESS_NETWORK_STATE",
    "android.permission.POST_NOTIFICATIONS",
    "android.permission.FOREGROUND_SERVICE",
    "android.permission.FOREGROUND_SERVICE_SPECIAL_USE",
    "android.permission.FOREGROUND_SERVICE_LOCATION",
}
assert permissions == expected
assert root.find("application").get(android + "allowBackup") == "false"
assert root.find("application").get(android + "usesCleartextTraffic") == "false"
service = root.find("./application/service")
assert service.get(android + "exported") == "false"
assert service.get(android + "foregroundServiceType") == "specialUse|location"
assert service.find("property").get(android + "name") == "android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE"

files = subprocess.check_output(["git", "ls-files", "--cached", "--others", "--exclude-standard", "-z"]).decode().split("\0")
secret = re.compile(
    rb"-----BEGIN (?:OPENSSH |RSA |EC |ENCRYPTED )?PRIVATE KEY-----|"
    rb"(?:gh[pousr]_[A-Za-z0-9]{30,}|github_pat_[A-Za-z0-9_]{35,})|"
    rb"(?<![A-Za-z0-9])[0-9]{8,12}:[A-Za-z0-9_-]{33,}"
)
for filename in filter(None, files):
    path = Path(filename)
    assert path.suffix not in {".jks", ".keystore", ".p12", ".pem"}, filename
    assert not path.name.startswith(".env"), filename
    if path.is_file() and path.suffix != ".jar":
        assert not secret.search(path.read_bytes()), f"Credential pattern in {filename}"

build = Path("app/build.gradle.kts").read_text()
assert 'applicationId = "dev.weatherauto.app"' in build
assert not re.search(r'["\x27][^"\x27\s]*:(?:[^"\x27\s]*\+|latest\.[^"\x27\s]+)["\x27]', build)
print("Manifest, stable app ID, dependency pins, and secret patterns verified.")
