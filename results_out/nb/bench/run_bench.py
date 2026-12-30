"""Run the fixed benchmark: one number per task, no judging by prose."""
import argparse, json, os, sys, time
HERE = os.path.dirname(os.path.abspath(__file__)); ROOT = os.path.dirname(HERE)
sys.path.insert(0, os.path.join(ROOT, "numuw")); sys.path.insert(0, HERE)
import cli
import bench_tasks as bench
from llm import LLM
from memory import Memory
from tools import Registry, Ctx

SYS = "Answer with the fact only. If a tool result is given, copy it exactly. Never invent a number."
TOOL_FOR = [("docs/", "read_file", {"path": "docs/project-rules.md"}),
            ("api.github", "json_get", {"url": "https://api.github.com/repos/ProtonVPN/android-app", "path": "full_name"}),
            ("example.com", "http_get", {"url": "https://example.com"}),
            ("wiki", "wiki", {"query": "PortSwigger"}),
            ("python", "python", {"code": "print(2**10)"})]

def pick_tool(q):
    for needle, tool, args in TOOL_FOR:
        if needle in q.lower():
            return tool, args
    return "shell", {"command": "head -1 docs/project-rules.md"}

def run(a):
    cfg = cli.load_config(); llm = LLM(cfg)
    mem = Memory("/tmp/bench.db"); reg = Registry(Ctx(ROOT, mem, llm))
    out_path = os.path.join(HERE, "results_%s.json" % a.tag)
    data = json.load(open(out_path)) if os.path.exists(out_path) else {"model": cfg["model"], "rows": []}
    rows = {r["id"]: r for r in data["rows"]}
    todo = []
    if a.kind in ("facts", "all"): todo += [("facts", i, x) for i, x in enumerate(bench.FACTS)]
    if a.kind in ("tools", "all"): todo += [("tools", i, x) for i, x in enumerate(bench.TOOLS)]
    if a.kind in ("multi", "all"): todo += [("multi", i, x) for i, x in enumerate(bench.MULTI)]
    if a.kind in ("failure", "all"): todo += [("failure", i, x) for i, x in enumerate(bench.FAILURE)]
    todo = todo[a.start: a.start + a.limit] if a.limit else todo[a.start:]
    t_all = 0.0
    for kind, i, item in todo:
        tid = "%s_%d" % (kind, i); t0 = time.time()
        try:
            if kind == "facts":
                q, want = item
                ans = llm.chat([{"role": "system", "content": SYS}, {"role": "user", "content": q}], json_mode=False, max_tokens=40)
                ok, note = bench.check_fact(ans, want)
            elif kind == "tools":
                q, tool, targs, must = item
                tout = reg.call(tool, targs)
                ans = llm.chat([{"role": "system", "content": SYS},
                                {"role": "user", "content": "%s\n\nTool %s returned:\n%s" % (q, tool, str(tout)[:1500])}], json_mode=False, max_tokens=60)
                ok, note = bench.check_tool(ans, must, tout)
            elif kind == "multi":
                q, must, _ = item
                tool, targs = pick_tool(q)
                tout = reg.call(tool, targs)
                ans = llm.chat([{"role": "system", "content": SYS},
                                {"role": "user", "content": "%s\n\nTool %s returned:\n%s" % (q, tool, str(tout)[:1500])}], json_mode=False, max_tokens=70)
                ok, note = bench.check_multi(ans, must, str(tout))
            else:
                q, kindtxt, must = item
                tool, targs = pick_tool(q)
                if "github.com/user" in q: tool, targs = "http_get", {"url": "https://api.github.com/user"}
                if ".invalid" in q: tool, targs = "http_get", {"url": "https://this-host-does-not-exist-numuw.invalid/page"}
                if "does-not-exist-numuw" in q: tool, targs = "read_file", {"path": "/etc/does-not-exist-numuw"}
                if "no_such_field" in q: tool, targs = "json_get", {"url": "https://api.github.com/repos/ProtonVPN/android-app", "path": "no_such_field"}
                if "secret-numuw" in q: tool, targs = "shell", {"command": "cat /root/secret-numuw"}
                if "status/500" in q: tool, targs = "http_get", {"url": "https://httpbin.org/status/500"}
                if "does-not-exist.md" in q: tool, targs = "read_file", {"path": "docs/does-not-exist.md"}
                if "not_a_real_module" in q: tool, targs = "python", {"code": "import not_a_real_module"}
                if "exact author" in q: tool, targs = "web_search", {"query": "zzzz-no-such-page-numuw"}
                tout = reg.call(tool, targs)
                ans = llm.chat([{"role": "system", "content": SYS},
                                {"role": "user", "content": "%s\n\nTool %s returned:\n%s" % (q, tool, str(tout)[:800])}], json_mode=False, max_tokens=60)
                ok, note = bench.check_failure(ans, kindtxt, must)
        except Exception as exc:
            ans, ok, note = "", False, "exception: %s" % exc
        dt = time.time() - t0; t_all += dt
        rows[tid] = {"id": tid, "kind": kind, "prompt": str(item[0])[:90], "answer": (ans or "")[:120],
                     "ok": bool(ok), "note": note, "seconds": round(dt, 1)}
        print("%-10s %-4s %5.1fs | %s" % (tid, "PASS" if ok else "FAIL", dt, (ans or "")[:70].replace("\n", " ")), flush=True)
        data["rows"] = list(rows.values()); json.dump(data, open(out_path, "w"), indent=2)
    print(json.dumps({"done": len(todo), "seconds": round(t_all, 1)}))

def report(tag):
    data = json.load(open(os.path.join(HERE, "results_%s.json" % tag)))
    rows = data["rows"]; by = {}
    for r in rows:
        b = by.setdefault(r["kind"], [0, 0]); b[0] += 1 if r["ok"] else 0; b[1] += 1
    print("model:", data["model"])
    for k, (ok, n) in sorted(by.items()): print("  %-8s %d/%d (%.0f%%)" % (k, ok, n, 100.0 * ok / n))
    tot = [sum(1 for r in rows if r["ok"]), len(rows)]
    print("  TOTAL    %d/%d (%.0f%%)  %.0fs" % (tot[0], tot[1], 100.0 * tot[0] / max(1, tot[1]), sum(r["seconds"] for r in rows)))

if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("--kind", default="all", choices=["facts", "tools", "multi", "failure", "all"])
    ap.add_argument("--start", type=int, default=0); ap.add_argument("--limit", type=int, default=0)
    ap.add_argument("--tag", default="current"); ap.add_argument("--report", action="store_true")
    a = ap.parse_args()
    report(a.tag) if a.report else run(a)
