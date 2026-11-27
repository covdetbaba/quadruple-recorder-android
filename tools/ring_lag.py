"""
Hidden-loss check for a ring accel.csv: the ring numbers samples in an 82-slot buffer, so losing a
whole lap (82 samples) leaves no jump in seq. The arrival lag (rx_t_s - seq / rate) shows it: with
no loss its lower edge stays flat (the link latency); a lost lap moves it DOWN by about 0.82 s.
    python ring_lag.py <accel.csv> [rate_hz]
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
edges = [(seq[a], rx[a], lag[a:a + win].min()) for a in range(0, len(lag) - win // 2, win)]
drops = 0.0
prev = None
for s, t, m in edges:
    if prev is not None and m < prev - 0.6:     # a lost lap is 82 samples = 0.82 s; smaller dips are burst timing
        drops += prev - m
        print(f"  lag fell {prev - m:.2f} s near rx {t:.1f} s (seq {s}): about {round((prev - m) * rate)} samples lost")
    prev = m
pauses = np.diff(rx)
print(f"{len(rows)} samples, seq {seq[0]}..{seq[-1]}, arrival {rx[0]:.2f}..{rx[-1]:.2f} s, "
      f"arrival pauses > 0.5 s: {int(np.sum(pauses > 0.5))}, longest {pauses.max():.2f} s, "
      f"lag range {lag.min():.2f}..{lag.max():.2f} s, hidden loss about {round(drops * rate)} samples")
