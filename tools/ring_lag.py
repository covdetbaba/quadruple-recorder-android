"""
Arrival-lag check for a ring accel.csv: lag = rx_t_s - seq / rate (rate = the chip's, about 99.79 Hz).
    python ring_lag.py <accel.csv> [rate_hz]

What it shows: the floor of the lag in 3 s windows. With a healthy link the floor stays near its
minimum (the link latency). A backlog (the ring's send queue filling while the link is starved) lifts
it; draining the backlog brings it back down. A lost lap of the ring's 82-slot buffer would lift the
floor for good by about 0.82 s per lap (seq keeps stepping by one, the samples are newer than their
numbers say). So: a floor that ends well above where it started, or a lag over ~2.5 s (the queue's
capacity), is a warning sign; a flat floor and small lags mean nothing was lost.
"""
import csv, sys

import numpy as np

rows = list(csv.DictReader(open(sys.argv[1])))
rate = float(sys.argv[2]) if len(sys.argv) > 2 else 99.79
seq = np.array([int(r["seq"]) for r in rows])
rx = np.array([float(r["rx_t_s"]) for r in rows])
lag = rx - seq / rate
lag -= lag.min()
win = 300                                   # 3 s windows
floors = [lag[a:a + win].min() for a in range(0, len(lag) - win // 2, win)]
pauses = np.diff(rx)
print("floor per 3 s: " + " ".join(f"{f:.2f}" for f in floors))
start, end = floors[0], min(floors[-3:]) if len(floors) >= 3 else floors[-1]
warn = []
if lag.max() > 2.5:
    warn.append(f"lag reached {lag.max():.2f} s (over the ring's ~2.5 s queue: samples may have been lost)")
if end - start > 0.6:
    warn.append(f"floor ended {end - start:.2f} s above its start (a lost lap lifts it ~0.82 s)")
print(f"{len(rows)} samples, seq {seq[0]}..{seq[-1]}, arrival {rx[0]:.2f}..{rx[-1]:.2f} s, "
      f"arrival pauses > 0.5 s: {int(np.sum(pauses > 0.5))}, longest {pauses.max():.2f} s, "
      f"lag max {lag.max():.2f} s -> " + ("; ".join(warn) if warn else "healthy link, nothing lost"))
