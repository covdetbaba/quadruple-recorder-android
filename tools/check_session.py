"""
Check a Quadruple Recorder session folder (pulled from the phone) for completeness and timing.
    python check_session.py <session folder> [--lag]

For every CSV: rows, time span, median step, measured rate, gaps (steps over 1.5x the median for
Yost and ring, 1.8x for the phone and the watch), the longest step. Then the window all devices cover together.
--lag: estimate the time offset between devices from the acceleration magnitude (works when the
devices were moved together, e.g. held in one hand and shaken or tapped): cross-correlation of the
high-passed |a| on a common 200 Hz grid. A correct shared clock gives offsets of a few ms.
Exit code 1 if anything was lost.
"""
import csv, glob, math, os, re, sys

import numpy as np


def read(path):
    with open(path, newline="", encoding="utf-8") as f:
        r = csv.reader(f)
        head = next(r)
        rows = [row for row in r if row]
    return head, rows


def col(head, rows, name):
    i = head.index(name)
    return np.array([float(r[i]) for r in rows])


def steps(t, factor):
    if len(t) < 3:
        return None
    d = np.diff(t)
    med = float(np.median(d))
    gaps = int(np.sum(d > factor * med))
    return med, gaps, float(d.max()), float(d.min())


def describe(label, t, factor):
    s = steps(t, factor)
    if s is None:
        print(f"  {label}: {len(t)} rows (too few)")
        return False, None
    med, gaps, longest, shortest = s
    rate = (len(t) - 1) / (t[-1] - t[0]) if t[-1] > t[0] else float("nan")
    flag = "OK " if gaps == 0 else "GAP"
    print(f"  [{flag}] {label}: {len(t)} rows, t {t[0]:.3f} .. {t[-1]:.3f} s, {rate:.3f} Hz, "
          f"median step {1000 * med:.2f} ms, longest {1000 * longest:.1f} ms, shortest {1000 * shortest:.2f} ms, gaps {gaps}")
    return gaps == 0, (t[0], t[-1])


def magnitude(head, rows, names):
    cols = [col(head, rows, n) for n in names]
    return np.sqrt(sum(c * c for c in cols))


def sync_section(root):
    """The SYNCHRONIZED FILES section of session.txt: (switched on?, its lines)."""
    st = os.path.join(root, "session.txt")
    if not os.path.exists(st):
        return None, []
    text = open(st, encoding="utf-8").read()
    on = None
    m = re.search(r"^synchronized files: (on|off)", text, re.M)
    if m:
        on = m.group(1) == "on"
    sec = re.search(r"^SYNCHRONIZED FILES.*?\n(.*?)(?:\n\S|\Z)", text, re.M | re.S)
    return on, (sec.group(1).splitlines() if sec else [])


def check_all_data(d):
    """synced/all_data.csv (app 1.3.4 on): every column of every device file side by side. It must equal, line for
    line and character for character, what make_all_data.py builds from the device files."""
    f = os.path.join(d, "all_data.csv")
    info = os.path.join(d, "info.txt")
    text = open(info, encoding="utf-8", errors="replace").read() if os.path.exists(info) else ""
    expected = "all_data.csv puts every column" in text
    if not os.path.exists(f):
        if "all_data.csv not written" in text:
            # the app left it out (a full phone) and said so; the device files are complete
            print("  [NaN] synced: all_data.csv not written, as info.txt says (tools/make_all_data.py writes it)")
            return True
        if expected:
            print("  [BAD] synced: info.txt describes all_data.csv but the file is missing")
            return False
        print("  synced| no all_data.csv (made before 1.3.4; tools/make_all_data.py writes it)")
        return True
    sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
    from make_all_data import device_files, expected_lines
    rows = 0
    try:
        with open(f, encoding="ascii", newline="") as got:
            for i, want in enumerate(expected_lines(d)):
                line = got.readline()
                if line.rstrip("\r\n") != want or not line.endswith("\n"):
                    print(f"  [BAD] synced all_data.csv: line {i + 1} differs from the device files side by side")
                    return False
                rows = i
            if got.readline():
                print(f"  [BAD] synced all_data.csv: more lines than the device files ({rows} rows)")
                return False
            got.seek(0)
            cols = got.readline().count(",") + 1
    except (OSError, ValueError, UnicodeDecodeError) as e:
        print(f"  [BAD] synced all_data.csv: {e}")
        return False
    print(f"  synced| all_data.csv: {cols} columns, {rows} rows, every row equals the {len(device_files(d))} device files side by side")
    return True


def check_synced(root, raw_ok):
    """synced/: every file starts at sample 0 / t 0, counts 0, 1, 2 ..., t = sample / rate, same rows.
    NaN is honest (a gap in a raw file, or a device that started late / ended early); it is accepted only
    when the raw files had a gap or session.txt names a problem."""
    d = os.path.join(root, "synced")
    on, lines = sync_section(root)
    problems = [l.strip() for l in lines if l.strip().startswith("problem:")]
    for l in problems:
        print("  synced| " + l)
    # all_data.csv repeats the device files: check_all_data compares it with them line by line (no second load)
    files = sorted(f for f in glob.glob(os.path.join(d, "*.csv")) if os.path.basename(f) not in ("markers.csv", "all_data.csv"))
    if not files:
        note = next((l.strip() for l in lines if "not written" in l), "")
        if on:
            print("  [BAD] synced: switched on but no synchronized files" + (f" ({note})" if note else ""))
            return False
        print("  synced| no synchronized files" + (f" ({note})" if note else ""))
        return True
    ok = True
    counts = set()
    rate = None
    nan_files = {}
    for f in files:
        head, rows = read(f)
        name = os.path.basename(f)
        if not rows or head[:2] != ["sample", "t_s"]:
            print(f"  [BAD] synced {name}: no rows or no sample,t_s header"); ok = False; continue
        k = np.array([float(r[0]) for r in rows])
        t = np.array([float(r[1]) for r in rows])
        if rate is None and len(t) > 1:
            rate = 1.0 / (t[1] - t[0])
        nan = sum(1 for r in rows for v in r[2:] if v.lower() == "nan")
        good = k[0] == 0 and t[0] == 0 and np.all(np.diff(k) == 1) and rate is not None and np.allclose(t, k / rate, atol=1e-6)
        counts.add(len(rows))
        if not good:
            print(f"  [BAD] synced {name}: first sample {k[0]:.0f} at {t[0]} s, or samples not k / rate"); ok = False
        if nan:             # its values are the device files' (checked below)
            nan_files[name] = nan
    if len(counts) > 1:
        print(f"  [BAD] synced files differ in rows: {sorted(counts)}"); ok = False
    for name, nan in sorted(nan_files.items()):
        expected = (not raw_ok) or bool(problems)
        print(f"  {'[NaN]' if expected else '[BAD]'} synced {name}: {nan} empty value(s)" +
              ("" if expected else " although every raw file is complete and no problem is named"))
        ok &= expected
    ok &= check_all_data(d)
    n = max(counts) if counts else 0
    if ok and rate:
        print(f"  synced| {len(files)} files, {n} rows each, sample 0 = 0.00 s, {rate:.0f} Hz, {(n - 1) / rate:.2f} s" +
              (", no empty values" if not nan_files else ""))
    m = os.path.join(d, "markers.csv")
    if os.path.exists(m):
        mh, mrows = read(m)
        for r in mrows:
            row = dict(zip(mh, r))
            inside = row.get("in_synced", "1") == "1"
            print(f"  synced| mark {row.get('mark')} ({row.get('label')}): session {float(row.get('t_s_session', 'nan')):.3f} s -> "
                  f"sample {row.get('sample')}" + ("" if inside else " (outside the synced files)"))
    return ok


def main():
    args = [a for a in sys.argv[1:] if not a.startswith("--")]
    if not args:
        raise SystemExit(__doc__)
    root = args[0]
    ok = True
    spans = {}
    mags = {}
    print(f"session {os.path.basename(os.path.normpath(root))}")
    st = os.path.join(root, "session.txt")
    # files as recorded: raw/<kind> since 1.3 (the session root before)
    raw = os.path.join(root, "raw") if os.path.isdir(os.path.join(root, "raw")) else root
    if os.path.exists(st):
        for line in open(st, encoding="utf-8"):
            if re.search(r"(?i)lossless|lost|not checked|every device|Stop pressed", line):
                print("  session| " + line.rstrip())

    for f in sorted(glob.glob(os.path.join(raw, "yost", "*.csv"))):
        head, rows = read(f)
        if not rows:
            print(f"  [GAP] yost {os.path.basename(f)}: no rows"); ok = False; continue
        t = col(head, rows, head[0])
        good, span = describe("yost " + os.path.basename(f), t, 1.5)
        ok &= good
        if span: spans["yost " + os.path.basename(f)] = span
        acc = [h for h in head if re.match(r"(?i)^c?A[xyz]$|accel", h)][:3]
        if len(acc) == 3:
            mags["yost " + os.path.basename(f)] = (t, magnitude(head, rows, acc))

    for f in sorted(glob.glob(os.path.join(raw, "ring", "*", "accel.csv"))):
        head, rows = read(f)
        name = os.path.basename(os.path.dirname(f))
        if not rows:
            print(f"  [GAP] ring {name}: no rows"); ok = False; continue
        t = col(head, rows, "t_s")
        good, span = describe("ring " + name, t, 1.5)
        ok &= good
        if span: spans["ring " + name] = span
        mags["ring " + name] = (t, magnitude(head, rows, ["x_g", "y_g", "z_g"]))
        if "seq" in head:
            seq = col(head, rows, "seq")
            jumps = int(np.sum(np.diff(seq) != 1))
            print(f"         ring sample numbers: {int(seq[0])} .. {int(seq[-1])}, jumps {jumps}")
            ok &= jumps == 0

    for name in ("accel", "gyro", "orientation", "mag"):
        f = os.path.join(raw, "phone", name + ".csv")
        if not os.path.exists(f):
            continue
        head, rows = read(f)
        if not rows:
            print(f"  [GAP] phone {name}: no rows"); ok = False; continue
        t = col(head, rows, "t_s")
        good, span = describe("phone " + name, t, 1.8)
        if name == "orientation":
            if not good:
                print("         (orientation is Android's sensor fusion: those are skipped updates, not lost measurements)")
        else:
            ok &= good
        if span: spans["phone " + name] = span
        if name == "accel":
            mags["phone accel"] = (t, magnitude(head, rows, ["x_g", "y_g", "z_g"]))

    # the Galaxy Watch (since 1.4): the same files and columns as the phone, in raw/watch/
    for name in ("accel", "gyro", "orientation"):
        f = os.path.join(raw, "watch", name + ".csv")
        if not os.path.exists(f):
            continue
        head, rows = read(f)
        if not rows:
            print(f"  [GAP] watch {name}: no rows"); ok = False; continue
        t = col(head, rows, "t_s")
        good, span = describe("watch " + name, t, 1.8)
        if name == "orientation":
            if not good:
                print("         (orientation is the watch's sensor fusion: those are skipped updates, not lost measurements)")
        else:
            ok &= good
        if span: spans["watch " + name] = span
        if name == "accel":
            mags["watch accel"] = (t, magnitude(head, rows, ["x_g", "y_g", "z_g"]))

    if spans:
        a = max(s[0] for s in spans.values())
        b = min(s[1] for s in spans.values())
        print(f"  common window of all files: {a:.3f} .. {b:.3f} s ({b - a:.2f} s)")

    ok &= check_synced(root, ok)

    if "--lag" in sys.argv and len(mags) >= 2:
        print("  time offsets from |a| cross-correlation (positive = this device's events appear later):")
        ref_name = "phone accel" if "phone accel" in mags else sorted(mags)[0]
        fs = 200.0
        a = max(m[0][0] for m in mags.values()); b = min(m[0][-1] for m in mags.values())
        grid = np.arange(a, b, 1 / fs)

        def prep(t, m):
            y = np.interp(grid, t, m)
            k = int(fs * 0.5)                      # 0.5 s moving average removed: keeps the motion events
            base = np.convolve(y, np.ones(k) / k, mode="same")
            y = y - base
            # the moving average is biased within k/2 samples of each end: drop those, or the two edges
            # (the same in every device) dominate a still recording and every offset reads 0
            y[:k] = 0.0
            y[-k:] = 0.0
            return (y - y.mean()) / (y.std() or 1)

        ref = prep(*mags[ref_name])
        maxlag = int(fs * 0.5)
        for name, (t, m) in sorted(mags.items()):
            if name == ref_name:
                continue
            y = prep(t, m)
            best, bestc = 0, -1e9
            for L in range(-maxlag, maxlag + 1):
                c = float(np.dot(ref[max(0, -L):len(ref) - max(0, L)], y[max(0, L):len(y) - max(0, -L)]))
                if c > bestc:
                    best, bestc = L, c
            corr = bestc / len(ref)
            # parabolic interpolation of the correlation peak: the offset to a fraction of the 5 ms grid step
            frac = 0.0
            if -maxlag < best < maxlag:
                def cc(L):
                    return float(np.dot(ref[max(0, -L):len(ref) - max(0, L)], y[max(0, L):len(y) - max(0, -L)]))
                c0, cm, cp = cc(best), cc(best - 1), cc(best + 1)
                den = cm - 2 * c0 + cp
                if den < 0:
                    frac = 0.5 * (cm - cp) / den
            print(f"    {name} vs {ref_name}: {1000 * (best + frac) / fs:+.1f} ms (correlation {corr:.2f})")

    print("RESULT: " + ("every file complete, no gaps" if ok else "SOMETHING WAS LOST (see GAP lines)"))
    sys.exit(0 if ok else 1)


if __name__ == "__main__":
    main()
