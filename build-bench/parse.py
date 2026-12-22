import sys
from datetime import datetime
def t(l): return datetime.strptime(l[6:18], "%H:%M:%S.%f")
h = None; r = None
for l in sys.stdin:
    if "NeedleTrace: heard " in l:
        h = (t(l), l.split("heard ", 1)[1].strip()); r = None
    elif h and "NeedleTrace: " in l and " route " in l:
        r = t(l)
    elif h and ("✓" in l or "✗" in l):
        d = t(l)
        rm = int((r - h[0]).total_seconds() * 1000) if r else -1
        dm = int((d - h[0]).total_seconds() * 1000)
        msg = l.split("NeedleTrace: ")[1].strip()[:45]
        print(f"{h[1]:<22} route {rm:>5} ms  done {dm:>5} ms  {msg}")
        h = None
