import glob, json
for f in glob.glob("out/*.log"):
    raw = open(f).read()
    try:
        ev = json.loads(raw)
    except Exception:
        ev = []
    txt = "".join(e.get("data", "") for e in ev if e.get("stream_name") == "stdout") or raw
    open("/tmp/o/stdout_all.txt", "w").write(txt[-60000:])
    i = txt.rfind('{\n  "model"')
    open("/tmp/o/final_json.txt", "w").write(txt[i:] if i >= 0 else txt[-15000:])
