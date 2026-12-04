"""
Drive a real Quadruple Recorder recording on the phone over USB and check the result.
    python field_run.py [seconds] [--set="yost.hz=100;phone.rate=500"] [--no-install] [--no-scan]
                        [--repeat=N] [--gap=S] [--wait-ready=S] [--lag] [--screen-off] [--marks=10,20]

Installs the debug APK, grants the permissions, closes the QRing app (it holds the ring), opens the
app, scans, connects, waits until every taking-part device is ready, presses Record for [seconds]
(run-only duration), follows the app log, waits for the save, pulls Documents/<folder>/<session> to
..\\phone_runs and runs check_session.py on it. --set writes settings first (saved in the app).
--marks: press Mark at these seconds after every device records (see synced/markers.csv).
"""
import os, re, subprocess, sys, threading, time

HERE = os.path.dirname(os.path.abspath(__file__))
APK = os.path.join(HERE, "..", "app", "build", "outputs", "apk", "debug", "app-debug.apk")
OUT = os.path.join(HERE, "..", "phone_runs")
PKG = "triple.recorder"
ACT = PKG + "/.MainActivity"
os.environ["MSYS_NO_PATHCONV"] = "1"


def opt(name, default=None):
    return next((a.split("=", 1)[1] for a in sys.argv[1:] if a.startswith(f"--{name}=")), default)


args = [a for a in sys.argv[1:] if not a.startswith("--")]
seconds = int(args[0]) if args else 30
repeat = int(opt("repeat", 1))
gap = float(opt("gap", 10))
wait_ready = float(opt("wait-ready", 180))
lines = []


def find_adb():
    import shutil
    if os.environ.get("ADB"):
        return os.environ["ADB"]
    exe = "adb.exe" if os.name == "nt" else "adb"
    props = os.path.join(HERE, "..", "local.properties")
    if os.path.exists(props):
        for line in open(props, encoding="utf-8"):
            if line.startswith("sdk.dir="):
                p = os.path.join(line.split("=", 1)[1].strip().replace("\\:", ":"), "platform-tools", exe)
                if os.path.exists(p):
                    return p
    return shutil.which("adb") or "adb"


ADB = find_adb()


def adb(*a, check=True):
    subprocess.run([ADB, "wait-for-device"], capture_output=True)
    r = subprocess.run([ADB, *a], capture_output=True, text=True, encoding="utf-8", errors="replace")
    if check and r.returncode != 0:
        raise SystemExit(f"adb {' '.join(a)} failed: {r.stderr.strip() or r.stdout.strip()}")
    return r.stdout.strip()


def say(m):
    print(time.strftime("[%H:%M:%S] ") + m, flush=True)


def follow():
    since = []
    while True:
        p = subprocess.Popen([ADB, "logcat", "-v", "brief", *since, "TRIPLE:I", "RING:I", "TSS3:I", "AndroidRuntime:E", "*:S"],
                             stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True, encoding="utf-8", errors="replace")
        for line in p.stdout:
            line = line.rstrip()
            if not line or line.startswith("-"):
                continue
            lines.append(line)
            if "[STATUS]" not in line:
                print("   phone| " + re.sub(r"^./\w+\(\s*\d+\):\s*", "", line), flush=True)
        p.wait()
        say("phone log stopped (unplugged?); waiting for the phone")
        subprocess.run([ADB, "wait-for-device"], capture_output=True)
        since = ["-T", time.strftime("%m-%d %H:%M:%S.000")]


def wait_for(pattern, timeout, since=0):
    t0 = time.time()
    rx = re.compile(pattern)
    while time.time() - t0 < timeout:
        for line in lines[since:]:
            if rx.search(line):
                return line
        time.sleep(0.3)
    return None


def cmd(c, **extra):
    a = ["shell", "am", "start", "-n", ACT, "--es", "cmd", c]
    for k, v in extra.items():
        a += ["--es", k, "'" + str(v) + "'"]          # quoted for the phone's shell (values may hold ';')
    adb(*a, check=False)


def status():
    mark = len(lines)
    cmd("status")
    wait_for(r"\[STATUS\] last|\[STATUS\] PHONE", 5, mark)
    time.sleep(0.5)
    return [l for l in lines[mark:] if "[STATUS]" in l]


say(f"phone: {adb('shell', 'getprop', 'ro.product.model')}, Android {adb('shell', 'getprop', 'ro.build.version.release')}")
if "--no-install" not in sys.argv:
    say("installing " + os.path.basename(APK))
    adb("install", "-r", "-g", APK)
for perm in ["android.permission.BLUETOOTH_SCAN", "android.permission.BLUETOOTH_CONNECT", "android.permission.POST_NOTIFICATIONS"]:
    adb("shell", "pm", "grant", PKG, perm, check=False)
adb("shell", "svc", "bluetooth", "enable", check=False)
for p in adb("shell", "pm", "list", "packages").splitlines():
    name = p.replace("package:", "")
    if re.search(r"qring|cq.ring", name, re.I) or name in ("colmi.recorder", "tss3.recorder", "modal.field"):
        say(f"closing {name} so it lets go of its devices")
        adb("shell", "am", "force-stop", name, check=False)

adb("logcat", "-c", check=False)
threading.Thread(target=follow, daemon=True).start()
if "--no-install" not in sys.argv:
    adb("shell", "am", "force-stop", PKG)
adb("shell", "am", "start", "-n", ACT)
time.sleep(2)
if opt("set"):
    cmd("set", values=opt("set"))
    time.sleep(1)
if "--no-scan" not in sys.argv:
    say("scanning 8 s")
    cmd("scan", seconds=8)
    time.sleep(9)
say("connecting")
cmd("connect")
t0 = time.time()
while True:
    st = status()
    nr = next((l for l in st if "phase=" in l), "")
    for l in st:
        if re.search(r"\[STATUS\]\s{3}", l):
            print("   dev| " + re.sub(r"^.*\[STATUS\]\s+", "", l))
    if "notReady=null" in nr:
        say("every taking-part device is ready")
        break
    if time.time() - t0 > wait_ready:
        raise SystemExit("not ready: " + nr)
    say("not ready yet: " + re.sub(r"^.*notReady=", "", nr))
    time.sleep(5)


def pull(session, folder):
    os.makedirs(OUT, exist_ok=True)
    adb("pull", f"/sdcard/Documents/{folder}/{session}", OUT)
    root = os.path.join(OUT, session)
    say("files in " + os.path.abspath(root))
    subprocess.run([sys.executable, os.path.join(HERE, "check_session.py"), root] + (["--lag"] if "--lag" in sys.argv else []))


for run in range(1, repeat + 1):
    if run > 1:
        say(f"waiting {gap:.0f} s before the next Record")
        time.sleep(gap)
    say(f"Record {run}/{repeat}: {seconds} s")
    mark = len(lines)
    cmd("record", duration=seconds)
    first = wait_for(r"Record refused|Session ", 30, mark)
    if not first or "refused" in first:
        raise SystemExit("Record refused: " + str(first))
    if "--screen-off" in sys.argv:
        time.sleep(2)
        say("screen off")
        adb("shell", "input", "keyevent", "223", check=False)
    marks = [float(x) for x in opt("marks", "").split(",") if x.strip()]
    if marks:
        every = wait_for(r"Every device is recording", 60, mark)
        t_all = time.time()
        for i, m_s in enumerate(sorted(marks)):
            time.sleep(max(0.0, t_all + m_s - time.time()))
            cmd("mark", label=f"test{i + 1}")
    saved = wait_for(r"Saved to Documents/(\S+)/(\S+) \(|Could not copy", seconds + 1800, mark)
    if not saved or "Saved" not in saved:
        raise SystemExit("not saved: " + str(saved))
    if "--screen-off" in sys.argv:
        adb("shell", "input", "keyevent", "224", check=False)
    m = re.search(r"Saved to Documents/(\S+)/(\S+) \(", saved)
    pull(m.group(2), m.group(1))
