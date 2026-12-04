"""
Write synced/all_data.csv for a Quadruple Recorder session made before the app wrote it (before 1.3.4).
    python make_all_data.py <session folder> [<session folder> ...] [--force]

all_data.csv puts every column of every device file in synced/ side by side, on the same rows:
sample, t_s, then <file>_<column> for each device file (yost_YL-TSS-0711_qw, yost_YL-TSS-0711_cGx,
phone_gyro_x_rad_s, ring_x_g ...). The values are copied as written, exactly as the app does it, so the
result is the same file the app writes. The device files are taken in the order synced/info.txt lists
them (only those). An all_data.csv that is already there is kept unless --force is given. Needs only Python 3.
check_session.py uses expected_lines() to check the app's all_data.csv against the device files.
"""
import glob, os, sys

# the folder's own files: not device files
OWN = {"all_accel.csv", "all_data.csv", "markers.csv"}


def device_files(synced):
    """The device files of synced/, in the order the app merges them (the 'files:' line of info.txt)."""
    present = {os.path.basename(f) for f in glob.glob(os.path.join(synced, "*.csv"))} - OWN
    order = []
    info = os.path.join(synced, "info.txt")
    if os.path.exists(info):
        for line in open(info, encoding="utf-8", errors="replace"):
            if line.startswith("files: "):
                order = [n.strip() for n in line[len("files: "):].split(",")]
    if order:
        # exactly the device files the app wrote, in its order; any other CSV in the folder is not the app's
        listed = [n for n in order if n.endswith(".csv") and n not in OWN]
        missing = [n for n in listed if n not in present]
        if missing:
            raise ValueError("device file(s) listed in info.txt are missing: " + ", ".join(missing))
        return listed
    # no info.txt (it was removed by hand): Yost, ring, then the phone in the app's stream order
    phone = ["phone_accel.csv", "phone_gyro.csv", "phone_orientation.csv", "phone_mag.csv"]
    rank = lambda n: (0, n) if n.startswith("yost_") else (1, n) if n.startswith("ring") else \
        (2, f"{phone.index(n):02d}" if n in phone else n) if n.startswith("phone_") else (3, n)
    return sorted(present, key=rank)


def unique_names(names):
    """As the app: a repeated name gets _2, _3 ..."""
    seen, out = set(), []
    for nm in names:
        o, c = nm, 1
        while o in seen:
            c += 1
            o = f"{nm}_{c}"
        seen.add(o)
        out.append(o)
    return out


def key_end(line):
    """The end of the 'sample,t_s' part of a synced line: its second comma, or the line's end."""
    a = line.find(",")
    if a < 0:
        return len(line)
    b = line.find(",", a + 1)
    return len(line) if b < 0 else b


def expected_lines(synced):
    """all_data.csv line by line (without line ends), built from the device files of [synced]."""
    names = device_files(synced)
    if not names:
        raise ValueError("no device files in " + synced)
    files = [open(os.path.join(synced, n), encoding="ascii", newline="") for n in names]
    try:
        heads = [f.readline().rstrip("\r\n").split(",") for f in files]
        for n, h in zip(names, heads):
            if h[:2] != ["sample", "t_s"]:
                raise ValueError(f"{n} does not start with sample,t_s")
        cols = unique_names([n[:-len(".csv")] + "_" + c for n, h in zip(names, heads) for c in h[2:]])
        yield ",".join(["sample", "t_s"] + cols)
        row = 0
        while True:
            lines = [f.readline() for f in files]
            ended = [not l for l in lines]
            if all(ended):
                return
            if any(ended):
                raise ValueError(f"the device files end at different rows ({names[ended.index(True)]} after row {row})")
            lines = [l.rstrip("\r\n") for l in lines]
            key = key_end(lines[0])
            out = lines[0][:key]
            for n, l in zip(names, lines):
                if key_end(l) != key or l[:key] != lines[0][:key]:
                    raise ValueError(f"{n} and {names[0]} differ in sample or time at row {row}")
                out += l[key:]
            yield out
            row += 1
    finally:
        for f in files:
            f.close()


def make(root, force=False):
    synced = os.path.join(root, "synced") if os.path.isdir(os.path.join(root, "synced")) else root
    target = os.path.join(synced, "all_data.csv")
    if os.path.exists(target) and not force:
        print(f"{root}: all_data.csv is already there (--force writes it again)")
        return True
    tmp = target + ".incomplete"
    rows = cols = 0
    try:
        with open(tmp, "w", encoding="ascii", newline="\n") as w:
            for i, line in enumerate(expected_lines(synced)):
                if i == 0:
                    cols = line.count(",") + 1
                else:
                    rows += 1
                w.write(line + "\n")
        os.replace(tmp, target)
    except (OSError, ValueError) as e:
        if os.path.exists(tmp):
            os.remove(tmp)
        print(f"{root}: all_data.csv not written: {e}")
        return False
    print(f"{root}: all_data.csv written, {rows} rows, {cols} columns ({', '.join(device_files(synced))})")
    return True


def main():
    args = [a for a in sys.argv[1:] if not a.startswith("--")]
    if not args:
        raise SystemExit(__doc__)
    ok = all([make(a, "--force" in sys.argv) for a in args])
    sys.exit(0 if ok else 1)


if __name__ == "__main__":
    main()
