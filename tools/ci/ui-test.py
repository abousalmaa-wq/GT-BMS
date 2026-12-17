#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Drives the debug app on a fresh emulator: the offline range, report rows, and the app lock.
All data is invented here. Screenshots go to ./shots. Usage: ui-test.py app-debug.apk"""
import json, os, re, sqlite3, subprocess, sys, time
import xml.etree.ElementTree as ET

PKG = "com.gnutux.gtbms"
BAT = "AA:BB:CC:00:11:22"
os.makedirs("shots", exist_ok=True)
failures = []


def adb(*a, check=False, raw=False):
    r = subprocess.run(["adb", *a], capture_output=True, timeout=120)
    if check and r.returncode: raise SystemExit(f"adb {a}: {r.stderr.decode()}")
    return r.stdout if raw else r.stdout.decode(errors="replace")


def sh(c): return adb("shell", c)
def shot(n): open(f"shots/{n}.png", "wb").write(adb("exec-out", "screencap", "-p", raw=True))


def nodes():
    for _ in range(4):
        sh("uiautomator dump /sdcard/u.xml")
        try: return list(ET.fromstring(adb("exec-out", "cat", "/sdcard/u.xml")).iter("node"))
        except ET.ParseError: time.sleep(1)
    return []


def box(n): return list(map(int, re.findall(r"\d+", n.get("bounds"))))
def texts(): return [n.get("text").replace("\u00a0", " ") for n in nodes() if n.get("text")]


def has(t, secs=10):
    end = time.time() + secs
    while True:
        if any(t in x for x in texts()): return True
        if time.time() > end: return False
        time.sleep(1)


def tap(t, scrolls=0, wait=1.5):
    for i in range(scrolls + 1):
        every = nodes()
        # The whole text first, and the last of them (bottom bar, dialog buttons), else any text containing it
        m = [n for n in every if n.get("text") == t][::-1] or [n for n in every if t in n.get("text", "")]
        if m:
            a = box(m[0]); sh(f"input tap {(a[0]+a[2])//2} {(a[1]+a[3])//2}"); time.sleep(wait); return True
        if i < scrolls: sh("input swipe 500 1500 500 800 300"); time.sleep(1)
    check(f"find “{t}”", False); return False


def tap_desc(t, wait=2):
    """By its spoken description (icons without text)."""
    for _ in range(3):
        m = [n for n in nodes() if t in n.get("content-desc", "")]
        if m: a = box(m[0]); sh(f"input tap {(a[0]+a[2])//2} {(a[1]+a[3])//2}"); time.sleep(wait); return True
        time.sleep(1)
    check(f"find the icon “{t}”", False); return False


def finger(n): adb("emu", "finger", "touch", str(n)); time.sleep(.6); adb("emu", "finger", "remove"); time.sleep(1.2)


def enrol():
    """One fingerprint (number 1) in the phone's own settings; its screens differ, so press on until it is done."""
    sh("am start -a android.settings.FINGERPRINT_ENROLL"); time.sleep(4)
    for _ in range(45):
        t = texts()
        if any("PIN" in x for x in t) and not any("fingerprint added" in x.lower() for x in t): sh("input text 1234"); sh("input keyevent 66"); time.sleep(3); continue
        if any("added" in x.lower() for x in t) or "done" in [x.lower() for x in t]: break
        b = next((x for x in t if x.lower() in ("i agree", "agree", "more", "next", "start", "continue", "ok")), None)
        if b: tap(b)
        else: finger(1)
    d = next((x for x in texts() if x.lower() == "done"), None)
    if d: tap(d)
    out = sh("dumpsys fingerprint"); return '"count":1' in out or "count: 1" in out


def check(name, ok):
    print(("ok    " if ok else "FAIL  ") + name, flush=True)
    if not ok: failures.append(name); shot(f"fail-{len(failures)}"); print("      on screen:", texts()[:25])


def draw(*dots):
    """The pattern square is the biggest empty square view on screen."""
    best = None
    for n in nodes():
        a = box(n); w, h = a[2] - a[0], a[3] - a[1]
        if n.get("class") == "android.view.View" and abs(w - h) < 4 and w > 300 and (best is None or w < best[2] - best[0]): best = a
    if not best: return check("find the pattern", False)
    s = (best[2] - best[0]) / 6
    p = [(int(best[0] + s * (d % 3 * 2 + 1)), int(best[1] + s * (d // 3 * 2 + 1))) for d in dots]
    sh(";".join([f"input motionevent DOWN {p[0][0]} {p[0][1]}"] + [f"input motionevent MOVE {x} {y}" for x, y in p] + [f"input motionevent UP {p[-1][0]} {p[-1][1]}"]))
    time.sleep(2)


def start(): sh(f"am start -n {PKG}/com.vanaccess.bms.ui.MainActivity"); time.sleep(6)
def stop(): sh(f"am force-stop {PKG}")


def data():
    now = int(time.time() * 1000); H = 3_600_000
    db = sqlite3.connect("t.db")
    db.executescript("""CREATE TABLE sessions(id INTEGER PRIMARY KEY AUTOINCREMENT, type TEXT NOT NULL, start_ms INTEGER NOT NULL, end_ms INTEGER NOT NULL, battery TEXT, data TEXT NOT NULL);
      CREATE TABLE points(session_id INTEGER NOT NULL, t_ms INTEGER NOT NULL, v REAL, i REAL, soc INTEGER, speed REAL, lat REAL, lon REAL);
      PRAGMA user_version=1;""")
    for d in range(20):                      # 25 Wh/km lately, 20 before: consumption that went up
        km, use = 8.0, 25.0 if d < 4 else 20.0
        t = now - (d + 1) * 24 * H
        db.execute("INSERT INTO sessions(type,start_ms,end_ms,battery,data) VALUES('trip',?,?,?,?)", (t, t + H // 2, BAT, json.dumps(dict(
            distance_km=km, wh=km * use, ah=km * use / 72, wh_per_km=use, gap_s=0, max_speed=45, avg_speed=16, soc_start=80, soc_end=70, max_v=73, min_v=70,
            regen_v=2, regen_wh=6.0, regen_ah=.08, regen_n=4, regen_s=30, throttle_shocks=1))))
    db.execute("INSERT INTO sessions(type,start_ms,end_ms,battery,data) VALUES('charge',?,?,?,?)", (now - 5 * H, now - 2 * H, BAT, json.dumps(dict(
        ah=15.8, wh=1235, soc_start=38, soc_end=90, avg_current=5.0, max_v=79.4, max_cell_v=3.463, max_cell_idx=17, stop_soc=90, stop_v=79.4, gap_s=0,
        stop_max_cell=3.463, stop_max_idx=16, stop_min_cell=3.44, stop_min_idx=14, stop_delta_mv=23))))
    db.commit(); db.close()
    json.dump(dict(v=1, address=BAT, time=now - H, pack_v=72.0, current=0.0, remain=30.0, full=33.0, cycles=12, soc=90, cell_count=20, temps=[22.0], chg_fet=True, dsg_fet=True,
        protect=0, balance=0, sw="", mfg="", source="", alarms=None, mos=None, soh=None, mos_all=[], heating=None, cells=[3.6] * 20), open("last_reading.json", "w"))
    open("gt_bms_prefs.xml", "w").write(f"""<?xml version='1.0' encoding='utf-8' standalone='yes' ?><map>
      <string name="selected_device_address">{BAT}</string><string name="selected_device_name">TEST</string><string name="battery_type">jk</string>
      <boolean name="per_battery_v17" value="true" /><string name="vehicle_type@{BAT}">emoto</string></map>""")


adb("install", "-r", sys.argv[1], check=True)
for p in "BLUETOOTH_SCAN BLUETOOTH_CONNECT BLUETOOTH_ADVERTISE POST_NOTIFICATIONS ACCESS_FINE_LOCATION ACCESS_COARSE_LOCATION".split(): sh(f"pm grant {PKG} android.permission.{p}")
data()
for f in ("t.db", "last_reading.json", "gt_bms_prefs.xml"): adb("push", f, "/data/local/tmp/", check=True)
sh("chmod 644 /data/local/tmp/*")
sh(f"run-as {PKG} sh -c 'mkdir -p databases shared_prefs files; cp /data/local/tmp/t.db databases/gt_bms_reports.db; cp /data/local/tmp/gt_bms_prefs.xml shared_prefs/; cp /data/local/tmp/last_reading.json files/'")
start()
for _ in range(3):                      # the questions asked once, one per start
    t = texts()
    for no in ("Later", "Not now"):
        if no in t: tap(no)
    stop(); start()

# 1. The range out of reach uses the trips (about 21 Wh/km: over 80 km), not the vehicle's usual 35 (under 60 km)
r = [int(m.group(1)) for x in texts() for m in [re.search(r"≈ (\d+) km", x)] if m]
shot("01-live"); print("range:", r); check("range out of reach comes from the trips", bool(r) and r[0] >= 75)
stop(); start(); r2 = [int(m.group(1)) for x in texts() for m in [re.search(r"≈ (\d+) km", x)] if m]
check("the same range after a restart", r == r2)

# 1b. Will I make it: about 85 km of range
check("no dBm in the header", not any("dBm" in x for x in texts()))
tap("Will I make it?", scrolls=2)
def distance(km): tap_field(); sh("input keyevent 123"); sh(";".join(["input keyevent 67"] * 5)); sh(f"input text {km}"); time.sleep(1.5)
def tap_field():
    a = box(next(n for n in nodes() if n.get("class") == "android.widget.EditText")); sh(f"input tap {(a[0]+a[2])//2} {(a[1]+a[3])//2}"); time.sleep(1)
distance(20); check("near: yes", has("Yes, comfortably", 3)); shot("01b-reach-yes")
tap("There and back"); distance(60); sh("input keyevent 4"); time.sleep(1); check("60 km and back: one way only", has("Enough to get there only", 3)); shot("01c-reach-one-way")
tap("One way"); distance(400); sh("input keyevent 4"); time.sleep(1); check("400 km: no", has("No, not enough", 3)); tap("Close")

# 2. Reports
tap("Battery"); tap("Reports"); tap("Consumption"); time.sleep(2); shot("02-consumption")
t = " ".join(texts()); check("recovered distance", bool(re.search(r"≈ \d+\.\d km", t))); check("tyre pressure", "Tyre pressure" in t); check("rising consumption noticed", "low tyre pressure" in t)
tap("Charges"); time.sleep(1); sh("input tap 540 720"); time.sleep(2); sh("input swipe 540 1500 540 700 300"); time.sleep(1); shot("03-charge")
sh("input keyevent 4"); time.sleep(1)
def chip(t):
    """A filter that may be off the row's end."""
    for i in range(4):
        if any(t == x for x in texts()): return tap(t)
        y = box(next(n for n in nodes() if n.get("text") in ("Charges", "Trips", "Daily", "Consumption", "Levels")))[1] + 20; sh(f"input swipe 900 {y} 300 {y} 300"); time.sleep(1)
    check(f"find the filter {t}", False)
chip("Levels"); time.sleep(2)
for _ in range(4):
    if has("Health over time", 0): break
    sh("input swipe 500 1500 500 800 300"); time.sleep(1)
shot("03b-health"); check("health over time", has("First measurements", 3))
chip("Maintenance"); time.sleep(1); shot("03c-maintenance"); check("maintenance checks", has("Tyre pressure", 3) and has("In 14 days", 1))
tap("Log work", scrolls=3); tap("Brakes"); tap("Note (optional)"); sh("input text pads"); sh("input keyevent 4"); time.sleep(1); tap("Save")
for _ in range(4):
    if has("pads", 0): break
    sh("input swipe 500 1500 500 700 300"); time.sleep(1)
check("work logged", has("pads", 1)); shot("03d-log")
for _ in range(2): y = box(next(n for n in nodes() if n.get("text") == "Levels"))[1] + 20; sh(f"input swipe 900 {y} 300 {y} 300"); time.sleep(1)
tap_desc("Export reports"); tap("Battery report (PDF)"); check("PDF made", has("The report is ready", 15)); tap("Share"); time.sleep(2); shot("03e-pdf-share"); sh("input keyevent 4"); time.sleep(1)
pdf = sh(f"run-as {PKG} ls cache/exports").split()
if pdf: open("shots/report-en.pdf", "wb").write(adb("exec-out", "run-as", PKG, "cat", "cache/exports/" + pdf[-1], raw=True))
check("PDF file", bool(pdf) and os.path.getsize("shots/report-en.pdf") > 5000)

# 2b. Automatic encrypted backup
tap("Settings"); tap("Backup", scrolls=3); shot("04b-backup-off"); tap("Turn on")
def two(pw):
    for i in (-2, -1):   # read again each time: the keyboard moves the window
        a = box([n for n in nodes() if n.get("class") == "android.widget.EditText"][i])
        sh(f"input tap {(a[0]+a[2])//2} {(a[1]+a[3])//2}"); time.sleep(1.5); sh(f"input text {pw}"); time.sleep(.5)
two("abc"); tap("Save"); check("short password refused", has("Too short", 3)); tap("Cancel"); tap("Turn on"); two("secret1"); tap("Save"); check("first backup", has("1 copy saved", 20)); shot("04c-backup-on")
tap("Back up now", wait=4); check("two copies counted", has("2 copies saved", 10))
tap("Keep:"); tap("the last 3"); [tap("Back up now", wait=4) for _ in range(2)]; check("the oldest deleted by itself", has("3 copies saved", 10)); check("three files", sh(f"run-as {PKG} ls files/backups").count(".gtbms") == 3)
first = sh(f"run-as {PKG} ls files/backups").split()[0]; head = adb("exec-out", "run-as", PKG, "cat", "files/backups/" + first, raw=True)
check("encrypted file", head[:8] == b"GTBMSENC" and b"PK\x03\x04" not in head[:64]); print("      ", first, head[:12])
tap("Delete", scrolls=2); time.sleep(1); tap("Delete"); time.sleep(2)
for _ in range(3): sh("input swipe 500 700 500 1500 300")
time.sleep(1); check("one deleted by hand", has("2 copies saved", 5)); shot("04d-backups")
a = box(next(n for n in nodes() if n.get("text") == "Restore")); sh(f"input tap {(a[0]+a[2])//2} {(a[1]+a[3])//2}"); time.sleep(2); check("restoring asks first", has("Restore this backup?", 8)); tap("Restore", wait=8); start(); check("the app is back after restoring", has("Settings", 10))
tap("Battery"); tap("Reports"); tap("Charges"); check("reports still there", has("90%", 5))
tap("Info"); shot("04-info"); check("signal strength row", has("Signal strength", 3))

# 3. The lock
def security(): tap("Settings"); tap("Protection", scrolls=3)
security(); shot("05-security-off")
tap("Set a pattern"); draw(0, 3, 6, 7); draw(0, 3, 6, 8); check("two different patterns refused", has("do not match", 3))
time.sleep(1); draw(0, 3, 6, 7); draw(0, 3, 6, 7); check("pattern set", has("Protected by a pattern")); shot("06-security-on")
sh("input keyevent 3"); time.sleep(2); start(); check("no question within the minute", has("Protected by a pattern", 4))
stop(); start(); shot("07-locked"); check("locked after a restart", has("Draw the pattern")); check("nothing of the app shown", not has("Protected by a pattern", 0))
for _ in range(4): draw(0, 1, 2, 5); time.sleep(1.5)
check("a wrong pattern is refused", has("Wrong", 3)); draw(0, 3, 6, 7); check("the right one opens", has("Settings", 8))
stop(); start()
for _ in range(5): draw(0, 1, 2, 5); time.sleep(1.5)
check("five wrong tries make a wait", has("Too many wrong", 4)); shot("08-wait")
stop(); start(); check("a restart does not shorten it", has("Too many wrong", 5)); draw(0, 3, 6, 7); check("the right pattern waits too", has("Too many wrong", 2))
time.sleep(62); draw(0, 3, 6, 7); check("opens after the wait", has("Settings", 8))

# 4. One operation, once the minute is over
tap("Battery"); tap("Reports"); tap("Trips"); time.sleep(62); sh("input tap 540 720"); time.sleep(2); tap("Delete"); tap("Delete"); shot("09-delete")
check("deleting asks first", has("Protected operation", 4)); tap("Cancel")

# 5. Forgotten: the phone's own lock removes it
sh("locksettings set-pin 1234"); stop(); start(); tap("Forgot"); time.sleep(3); shot("10-phone-lock")
sh("input text 1234"); sh("input keyevent 66"); time.sleep(3); shot("11-recovered"); check("removed with the phone's lock", has("Settings", 8) and not has("Draw the pattern", 0))
stop(); start(); check("no lock any more", not has("Draw the pattern", 2))

# 6. A password
security(); tap("Set a password"); sh("input text abcd"); sh("input keyevent 61"); sh("input text abcd"); time.sleep(1); tap("Save"); check("password set", has("Protected by a password")); shot("12-password")
stop(); start(); shot("13-password-lock"); tap("Password"); sh("input text abcd"); sh("input keyevent 66"); check("password opens", has("Settings", 8))

# 6b. The fingerprint: GT-BMS's own design, no window of Android's
if enrol():
    start(); tap("Password") if has("Enter the password", 2) else None
    if has("Enter the password", 0): sh("input text abcd"); sh("input keyevent 66"); time.sleep(3)
    security()
    if has("Protected operation", 2): tap("Password"); sh("input text abcd"); sh("input keyevent 66"); time.sleep(3)
    tap("Fingerprint", wait=2); shot("13b-finger-on"); check("turning on asks for a finger", has("Touch the sensor", 3)); finger(1); time.sleep(1)
    stop(); start(); shot("13c-finger-lock"); check("the lock waits for a finger", has("Touch the sensor", 5)); check("the password stays there too", has("Enter the password", 1))
    finger(2); shot("13d-finger-miss"); finger(1); check("the finger opens", has("Settings", 8) and not has("Enter the password", 0))
else: print("fingerprint not set up on this emulator, left out:", sh("dumpsys fingerprint")[:600]); shot("13b-no-finger")

# 7. Arabic, larger letters: the rows as most users see them
sh("settings put system font_scale 1.3"); sh(f"cmd locale set-app-locales {PKG} --locales ar-MA"); time.sleep(4); stop(); start()
tap("كلمة المرور"); sh("input text abcd"); sh("input keyevent 66"); time.sleep(3)
tap("البطارية"); tap("التقارير"); tap("الشحن"); time.sleep(1); sh("input tap 540 760"); time.sleep(2); shot("14-ar-charge-a"); sh("input swipe 540 1500 540 600 300"); time.sleep(1); shot("15-ar-charge-b")
sh("input keyevent 4"); time.sleep(1)
if not any("تصدير التقارير" in n.get("content-desc", "") for n in nodes()):
    y = box(next(n for n in nodes() if n.get("text") in ("اليومي", "الشحن")))[1] + 20
    for _ in range(3): sh(f"input swipe 300 {y} 900 {y} 300"); time.sleep(1)
tap_desc("تصدير التقارير"); tap("تقرير البطارية (PDF)"); time.sleep(6); sh("input keyevent 4"); time.sleep(1)
pdf = sh(f"run-as {PKG} ls -t cache/exports").split()
if pdf: open("shots/report-ar.pdf", "wb").write(adb("exec-out", "run-as", PKG, "cat", "cache/exports/" + pdf[0], raw=True))
sh("input tap 540 2170"); time.sleep(2); shot("16-ar-live")
if has("هل أصل؟", 1): tap("هل أصل؟"); time.sleep(1); shot("17-ar-reach"); tap("إغلاق")
tap("الإعدادات"); tap("النسخ الاحتياطي", scrolls=3); time.sleep(2); shot("18-ar-backup")

crash = adb("logcat", "-d", "-b", "crash")
check("no crash", PKG not in crash)
if PKG in crash: print(crash[-4000:])
print(f"{len(failures)} failure(s)"); sys.exit(1 if failures else 0)
