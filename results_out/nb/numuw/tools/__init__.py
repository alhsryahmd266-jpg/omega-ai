"""Tool registry + built-in tools for numuw.

Every tool is a function `run(args: dict) -> str`. Tools never raise: the
registry catches exceptions and returns "ERROR: ..." so the model can read the
failure and try something else.

The agent can add tools at runtime: modules in numuw/tools/generated/*.py that
define `run(args)` and `HELP`. They are loaded on startup and by `reload()`.
"""

import html
import importlib.util
import json
import os
import re
import subprocess
import sys
import urllib.parse
import urllib.request

_STATE = {"blocked": set(), "default": None}
_CRAFT = {"bin": os.environ.get("NUMUW_CRAFT_BIN",
                                "/tmp/ca/craft-anything-0.7.0-linux-x86_64/bin/craft-anything-cli")}

UA = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120 Safari/537.36"

# commands the shell tool refuses, no matter who asks
DANGER = [
    r"\brm\s+(-[a-z]*\s+)*/(\s|$)", r"\bmkfs\b", r"\bdd\s+if=", r":\(\)\s*\{",
    r"\bshutdown\b", r"\breboot\b", r"\bsudo\b", r"\bpasswd\b", r"\bchmod\s+777\s+/",
    r"\b(curl|wget)\b[^|]*\|\s*(sh|bash|zsh)\b", r">\s*/dev/sd", r"\bkill\s+-9\s+1\b",
]


API_LIKE = re.compile(r"https?://[^\s]*(api\.|/api/|/v\d+/)|https?://[^\s]+\.json(\?|$)")


class Ctx:
    """Shared handles a tool may need."""

    def __init__(self, workdir, memory=None, llm=None, cycle=0):
        self.workdir = os.path.abspath(workdir)
        self.memory = memory
        self.llm = llm
        self.cycle = cycle

    def path(self, p):
        p = (p or "").strip().lstrip("/")
        full = os.path.abspath(os.path.join(self.workdir, p))
        if not full.startswith(self.workdir):
            raise ValueError("path escapes the workspace: %s" % p)
        return full


class Registry:
    def __init__(self, ctx):
        self.ctx = ctx
        self.tools = {}
        self.generated = {}
        self._register_builtins()
        self.reload()

    # ------------------------------------------------------------- registration
    def add(self, name, fn, help_text, args_hint="", generated=False):
        self.tools[name] = {"fn": fn, "help": help_text, "args": args_hint, "generated": generated}

    def reload(self):
        """(Re)load agent-written tools from numuw/tools/generated."""
        gen_dir = os.environ.get("NUMUW_TOOL_DIR") or os.path.join(
            os.path.dirname(os.path.abspath(__file__)), "generated")
        os.makedirs(gen_dir, exist_ok=True)
        for fname in sorted(os.listdir(gen_dir)):
            if not fname.endswith(".py") or fname.startswith("_"):
                continue
            name = fname[:-3]
            path = os.path.join(gen_dir, fname)
            try:
                spec = importlib.util.spec_from_file_location("numuw_gen_" + name, path)
                mod = importlib.util.module_from_spec(spec)
                spec.loader.exec_module(mod)
                fn = getattr(mod, "run")
                help_text = getattr(mod, "HELP", "agent-made tool")
                self.add(name, lambda args, _f=fn: _f(args), help_text, "input", generated=True)
                self.generated[name] = path
            except Exception as exc:  # a broken generated tool must not kill the agent
                self.add(name, lambda args, e=exc: "ERROR: generated tool is broken: %s" % e,
                         "broken agent-made tool", "input", generated=True)
                self.generated[name] = path

    def names(self):
        return sorted(self.tools)

    def catalogue(self):
        """Compact list for the prompt: one line per tool."""
        lines = []
        for name in self.names():
            t = self.tools[name]
            lines.append("- %s(%s): %s" % (name, t["args"] or "args", t["help"]))
        return "\n".join(lines)

    def call(self, name, args):
        if name not in self.tools:
            return "ERROR: no tool named %r. Available: %s" % (name, ", ".join(self.names()))
        if not isinstance(args, dict):
            return "ERROR: args must be a json object"
        try:
            out = self.tools[name]["fn"](args)
        except Exception as exc:
            out = "ERROR: %s: %s" % (type(exc).__name__, exc)
        out = "" if out is None else str(out)
        if self.ctx.memory is not None and self.tools[name]["generated"]:
            self.ctx.memory.record_tool_use(name, not out.startswith("ERROR"))
        return out[:6000]

    # ------------------------------------------------------------- builtins
    def _register_builtins(self):
        ctx = self.ctx

        def shell(args):
            cmd = str(args.get("command") or args.get("cmd") or "").strip()
            if not cmd:
                return "ERROR: shell needs a command"
            for pat in DANGER:
                if re.search(pat, cmd):
                    return "ERROR: refused, that command is blocked by the sandbox rules"
            try:
                p = subprocess.run(cmd, shell=True, cwd=ctx.workdir, capture_output=True,
                                   text=True, timeout=60)
                out = (p.stdout or "") + (("\n[stderr] " + p.stderr) if p.stderr else "")
                return (out.strip() or "[no output]") + "\n[exit %s]" % p.returncode
            except subprocess.TimeoutExpired:
                return "ERROR: command timed out after 60s"

        def py(args):
            code = str(args.get("code") or "")
            if not code.strip():
                return "ERROR: python needs code"
            path = os.path.join(ctx.workdir, ".numuw_tmp.py")
            with open(path, "w") as fh:
                fh.write(_repl_ify(code))
            try:
                p = subprocess.run([sys.executable, path], cwd=ctx.workdir, capture_output=True,
                                   text=True, timeout=60)
                out = (p.stdout or "") + (("\n[stderr] " + p.stderr) if p.stderr else "")
                body = out.strip()
                if not body:
                    return "the code ran and printed nothing. Put the value you want to see in print(...)."
                return body + "\n[exit %s]" % p.returncode
            except subprocess.TimeoutExpired:
                return "ERROR: python timed out after 60s"

        def http_get(args):
            url = str(args.get("url") or "")
            if not url.startswith("http"):
                return "ERROR: url must start with http"
            if API_LIKE.search(url):
                return ("ERROR: that is a JSON API, not a page. Call json_get with url=%s and a path "
                        "naming the field you want, for example path=name. That returns the exact value."
                        % url)
            return _fetch_text(url)

        def web_search(args):
            q = str(args.get("query") or args.get("q") or "").strip()
            if not q:
                return "ERROR: web_search needs a query"
            text, tried = _web_search(q, ctx.memory)
            if ctx.memory is not None:
                ctx.memory.db.execute("INSERT INTO mem_fts(body, kind, ref) VALUES (?,?,?)",
                                      ("search " + q, "search", "0")) if ctx.memory.has_fts else None
                ctx.memory.db.commit()
            return text

        def fetch_page(args):
            url = str(args.get("url") or "")
            if not url.startswith("http"):
                return "ERROR: url must start with http"
            return _fetch_text(url, timeout=25, limit=int(args.get("limit") or 6000))

        def wiki(args):
            q = str(args.get("query") or args.get("title") or "").strip()
            if not q:
                return "ERROR: wiki needs a query"
            return _wiki(q)

        def read_file(args):
            p = ctx.path(str(args.get("path") or ""))
            if not os.path.exists(p):
                return "ERROR: no such file %s" % args.get("path")
            with open(p, "r", errors="replace") as fh:
                return fh.read()[:8000]

        def write_file(args):
            p = ctx.path(str(args.get("path") or ""))
            os.makedirs(os.path.dirname(p), exist_ok=True)
            content = args.get("content")
            if content is None:
                return "ERROR: write_file needs content"
            with open(p, "w") as fh:
                fh.write(str(content))
            return "wrote %s (%d bytes)" % (args.get("path"), len(str(content).encode()))

        def list_files(args):
            p = ctx.path(str(args.get("path") or "."))
            if not os.path.isdir(p):
                return "ERROR: not a directory: %s" % args.get("path")
            rows = []
            for name in sorted(os.listdir(p))[:60]:
                full = os.path.join(p, name)
                rows.append("%s%s  %s" % (name, "/" if os.path.isdir(full) else "",
                                          os.path.getsize(full) if os.path.isfile(full) else ""))
            return "\n".join(rows) or "[empty]"

        def memory_search(args):
            q = str(args.get("query") or "")
            if ctx.memory is None:
                return "ERROR: memory not attached"
            hit = ctx.memory.recall(q, k=4)
            parts = []
            for r in hit["lessons"]:
                parts.append("LESSON: " + r["text"])
            for r in hit["facts"]:
                parts.append("FACT %s: %s" % (r["subject"], r["text"]))
            for r in hit["episodes"]:
                parts.append("EPISODE: %s -> %s" % (r["goal"][:80], "ok" if r["success"] else "fail"))
            return "\n".join(parts) or "nothing relevant in memory yet"

        def memory_write(args):
            if ctx.memory is None:
                return "ERROR: memory not attached"
            kind = str(args.get("kind") or "fact")
            text = str(args.get("text") or "")
            if kind == "lesson":
                ctx.memory.add_lesson(ctx.cycle, str(args.get("subject") or "general"), text,
                                      source="agent")
                return "lesson stored"
            ctx.memory.add_fact(ctx.cycle, str(args.get("subject") or "note"), text, source="agent")
            return "fact stored"

        def json_get(args):
            url = str(args.get("url") or "")
            path = str(args.get("path") or "")
            if not url.startswith("http"):
                return "ERROR: url must start with http"
            body = _fetch_text(url, timeout=25, limit=400000)
            if body.startswith("ERROR"):
                return body
            try:
                data = json.loads(body)
            except Exception:
                return "ERROR: response is not json: %s" % body[:200]
            node = data
            for part in [p for p in path.strip(".").split(".") if p]:
                if isinstance(node, list):
                    try:
                        node = node[int(part)]
                    except Exception:
                        return "ERROR: %r is a list, cannot index %r" % (path, part)
                elif isinstance(node, dict) and part in node:
                    node = node[part]
                else:
                    return "ERROR: %r not found at %r" % (part, path)
            return json.dumps(node, ensure_ascii=False)[:2000]

        self.add("json_get", json_get,
                 "fetch a json API and return exactly one field (no guessing)", "url,path")
        def _bl():
            import binary_lab
            return binary_lab

        def binary_analyze(args):
            return json.dumps(_bl().analyze(str(args.get("path") or "")), indent=1)[:3000]

        def apk_patch_string(args):
            return json.dumps(_bl().apk_patch_resource_string(
                str(args.get("apk")), str(args.get("old")), str(args.get("new")),
                str(args.get("out") or (str(args.get("apk")) + ".patched.apk"))), indent=1)[:2000]

        def elf_patch_string(args):
            return json.dumps(_bl().patch_bytes(
                str(args.get("path")), str(args.get("old")), str(args.get("new")),
                str(args.get("out") or (str(args.get("path")) + ".patched"))), indent=1)

        def apk_sign(args):
            return json.dumps(_bl().sign_apk(str(args.get("apk"))), indent=1)[:1200]

        def apk_verify(args):
            return json.dumps(_bl().verify_apk(str(args.get("apk"))), indent=1)[:800]

        def apk_decode(args):
            return json.dumps(_bl().apk_decode(str(args.get("apk")), str(args.get("out")), ), indent=1)[:800]

        def apk_build(args):
            return json.dumps(_bl().apk_build(str(args.get("dir")), str(args.get("out"))), indent=1)[:900]

        def craft_analyze(args):
            """Craft Anything (storytold/craft-anything) as a tool."""
            bin_path = os.environ.get("NUMUW_CRAFT_BIN") or _CRAFT.get("bin")
            if not bin_path or not os.path.exists(bin_path):
                return "ERROR: craft-anything-cli not installed. Set NUMUW_CRAFT_BIN to its path."
            target = str(args.get("path") or "")
            sub = str(args.get("command") or "triage")
            fmt = str(args.get("format") or "text")
            if not os.path.exists(target):
                return "ERROR: no such file: %s" % target
            cmd = [bin_path, "--deep", "--format", fmt, sub, target]
            try:
                p = subprocess.run(cmd, capture_output=True, text=True, timeout=110,
                                   env=dict(os.environ, PATH=os.path.expanduser("~/.local/bin") + ":" + os.environ.get("PATH", "")))
                out = (p.stdout or "") + (p.stderr or "")
                return out[:5000] or "[no output]"
            except subprocess.TimeoutExpired:
                return "ERROR: craft-anything timed out after 110s"

        def _bw():
            import browser as _b
            if not hasattr(ctx, "_browser"):
                ctx._browser = _b.Browser(shots_dir="/downloads")
            return ctx._browser

        def browser_open(args):
            return _bw().open(str(args.get("url") or ""))

        def browser_read(args):
            return _bw().read(int(args.get("limit") or 4000))

        def browser_click(args):
            return _bw().click(str(args.get("target") or ""))

        def browser_type(args):
            return _bw().type(str(args.get("selector") or ""), str(args.get("text") or ""),
                               bool(args.get("enter")))

        def skill_list(args):
            import glob, json as _j, os as _o
            here = _o.path.join(_o.path.dirname(_o.path.dirname(_o.path.dirname(_o.path.abspath(__file__)))), "skills")
            rows = []
            for f in sorted(glob.glob(_o.path.join(here, "*.json"))):
                d = _j.load(open(f))
                rows.append("- %s: %s (inputs: %s)" % (d["id"], d["goal"],
                            ", ".join(d.get("inputs", {}).keys())))
            return "\n".join(rows) or "no skills"

        def skill_run(args):
            import json as _j
            import skills_run as _sr
            sid = str(args.get("skill") or "")
            if not sid:
                return "ERROR: skill_run needs a skill id (see skill_list)"
            inputs = args.get("inputs") or {}
            if not isinstance(inputs, dict):
                return "ERROR: inputs must be a json object"
            until = args.get("until")
            try:
                out = _sr.run_skill(sid, inputs, until=int(until) if until else None)
            except SystemExit as exc:
                return "ERROR: %s" % exc
            brief = {"skill": out["skill"], "result": out["result"],
                     "steps": [{k: v for k, v in st.items() if k in ("n", "action", "status", "verify")}
                               for st in out["steps"]],
                     "screenshots": out["screenshots"]}
            return _j.dumps(brief, ensure_ascii=False)[:4000]

        def browser_screenshot(args):
            return "screenshot saved: " + _bw().screenshot(str(args.get("name") or "shot"))

        def _unattended_refusal(tool):
            """Security tools refuse to run in any unsupervised context.

            The scheduled workflow sets NUMUW_UNATTENDED=1, so an offensive tool
            that ever slips into an automated runner fails closed instead of
            scanning something at 3am with nobody watching.
            """
            if os.environ.get("NUMUW_UNATTENDED") == "1":
                return ("ERROR: %s is a security tool and this run is unattended "
                        "(NUMUW_UNATTENDED=1). Security evaluation is manual, on 127.0.0.1 only."
                        % tool)
            return None

        def sec_lab_run(args):
            blocked = _unattended_refusal("sec_lab_run")
            if blocked:
                return blocked
            import security_lab as _s
            return json.dumps(_s.run_all(int(args.get("port") or 8899)), indent=1)[:3500]

        def sec_scan(args):
            blocked = _unattended_refusal("sec_scan")
            if blocked:
                return blocked
            import security_lab as _s
            return json.dumps(_s.nmap_scan(int(args.get("port") or 8899),
                                           str(args.get("host") or "127.0.0.1")), indent=1)[:1200]

        def sec_ffuf(args):
            blocked = _unattended_refusal("sec_ffuf")
            if blocked:
                return blocked
            import security_lab as _s
            words = args.get("words") or ["admin", "login", "backup", "invoice", "search", "api"]
            return json.dumps(_s.ffuf_dirs(str(args.get("base") or "http://127.0.0.1:8899"), words),
                              indent=1)[:1200]

        def sec_sqlmap(args):
            blocked = _unattended_refusal("sec_sqlmap")
            if blocked:
                return blocked
            import security_lab as _s
            return json.dumps(_s.sqlmap_scan(str(args.get("url")), str(args.get("data")),
                                             str(args.get("param") or "user")), indent=1)[:1500]

        def sec_yara(args):
            blocked = _unattended_refusal("sec_yara")
            if blocked:
                return blocked
            import security_lab as _s
            return json.dumps(_s.yara_scan(str(args.get("path")), str(args.get("rule"))), indent=1)[:1200]

        def binary_tools(args):
            return json.dumps(_bl().optional_status(), indent=1)[:1200]

        self.add("sec_lab_run", sec_lab_run, "start the local vulnerable lab and solve its three labs", "port")
        self.add("sec_scan", sec_scan, "nmap scan a lab host (localhost only)", "port,host")
        self.add("sec_ffuf", sec_ffuf, "directory brute force a lab with ffuf", "base,words")
        self.add("sec_sqlmap", sec_sqlmap, "run sqlmap against a lab endpoint", "url,data,param")
        self.add("sec_yara", sec_yara, "scan a file with a yara rule", "path,rule")
        self.add("browser_open", browser_open, "open a page in a headless browser and read it", "url")
        self.add("browser_read", browser_read, "read the current page as text", "limit")
        self.add("browser_click", browser_click, "click a selector or visible text", "target")
        self.add("browser_type", browser_type, "type into a field (optionally press Enter)", "selector,text,enter")
        self.add("browser_screenshot", browser_screenshot, "save a full-page screenshot", "name")
        self.add("skill_list", skill_list, "list the executable recipes in skills/", "")
        self.add("skill_run", skill_run, "run a skill from skills/ with inputs and stop rules", "skill, inputs, until")
        self.add("binary_analyze", binary_analyze,
                 "analyse an APK or ELF: type, arch, stripped, packed?, permissions, dex, strings, entropy",
                 "path")
        self.add("apk_patch_string", apk_patch_string,
                 "patch a resource string inside an APK (same byte length), rezip and sign it", "apk,old,new,out")
        self.add("elf_patch_string", elf_patch_string,
                 "patch a same-length string inside a native binary", "path,old,new,out")
        self.add("apk_sign", apk_sign, "zipalign and sign an APK (v1/v2/v3)", "apk")
        self.add("apk_verify", apk_verify, "verify an APK signature and alignment", "apk")
        self.add("apk_decode", apk_decode, "decode an APK to smali + resources with apktool", "apk,out")
        self.add("apk_build", apk_build, "rebuild a decoded APK directory with apktool + aapt2", "dir,out")
        self.add("craft_analyze", craft_analyze,
                 "Craft Anything: triage or any of its ~320 tools on a binary or app (commands: triage, "
                 "android_package_show, native_functions_list, ...)", "path,command,format")
        self.add("binary_tools", binary_tools,
                 "which reverse-engineering tools are installed, and what is missing", "")
        self.add("shell", shell, "run a shell command in the workspace", "command")
        self.add("python", py, "run python code and see stdout", "code")
        self.add("http_get", http_get, "fetch a URL as text", "url")
        self.add("web_search", web_search,
                 "search the web. Use it when you do not know something or a tool failed; returns titles and urls",
                 "query")
        self.add("fetch_page", fetch_page,
                 "fetch a page and return clean text (html and scripts stripped), so you can read the actual answer",
                 "url,limit")
        self.add("wiki", wiki, "wikipedia summary for a topic", "query")
        self.add("read_file", read_file, "read a file from the workspace", "path")
        self.add("write_file", write_file, "write a file in the workspace", "path,content")
        self.add("list_files", list_files, "list a directory", "path")
        self.add("memory_search", memory_search, "search my own memory", "query")
        self.add("memory_write", memory_write, "store a fact or lesson", "kind,subject,text")



def _repl_ify(code):
    """If the last statement is a bare expression, print its value.

    Small models write `hashlib.sha256(b'x').hexdigest()` and expect to see the
    result. A REPL would show it; a script does not. So we make the last
    expression print itself.
    """
    import ast
    try:
        tree = ast.parse(code)
    except SyntaxError:
        return code
    if not tree.body or not isinstance(tree.body[-1], ast.Expr):
        return code
    last = tree.body[-1]
    if isinstance(last.value, ast.Call) and getattr(last.value.func, "id", "") in ("print", "exit", "quit"):
        return code
    body = ast.unparse(ast.Module(body=tree.body[:-1], type_ignores=[]))
    value = ast.unparse(last.value)
    return "%s\n_numuw_val = (%s)\nprint(_numuw_val if _numuw_val is not None else '')\n" % (body, value)

# --------------------------------------------------------------------- http
def _fetch_text(url, timeout=25, limit=12000, raw=False):
    req = urllib.request.Request(url, headers={"User-Agent": UA, "Accept": "*/*"})
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = resp.read(600000)
            ctype = resp.headers.get("Content-Type", "")
    except Exception as exc:
        return "ERROR: fetch failed: %s" % exc
    text = raw.decode("utf-8", "replace")
    if "html" in ctype.lower() or text.lstrip().lower().startswith("<!doctype html"):
        try:
            from bs4 import BeautifulSoup
            soup = BeautifulSoup(text, "html.parser")
            for tag in soup(["script", "style", "noscript"]):
                tag.decompose()
            text = soup.get_text("\n")
        except Exception:
            text = re.sub(r"<[^>]+>", " ", text)
    text = html.unescape(text)
    text = re.sub(r"\n{3,}", "\n\n", re.sub(r"[ \t]{2,}", " ", text)).strip()
    return text[:limit]


# --------------------------------------------------------------------- search
PROVIDERS = [
    ("bing", "https://www.bing.com/search?q=%s"),
    ("ddg-lite", "https://lite.duckduckgo.com/lite/?q=%s"),
    ("mojeek", "https://www.mojeek.com/search?q=%s"),
    ("marginalia", "https://search.marginalia.nu/search?query=%s"),
    ("searx", "https://searx.be/search?q=%s"),
    ("startpage", "https://www.startpage.com/sp/search?query=%s"),
]


def _parse_results(provider, page):
    """Return [(title, url)] for whichever provider produced the page."""
    hits = []
    if provider == "bing":
        for m in re.finditer(r'<li class="b_algo".*?<h2><a[^>]+href="(http[^"]+)"[^>]*>(.*?)</a>', page, re.S):
            hits.append((re.sub(r"<[^>]+>", "", m.group(2)).strip(), m.group(1)))
    elif provider == "ddg-lite":
        for m in re.finditer(r'<a[^>]+class="result-link"[^>]+href="([^"]+)"[^>]*>(.*?)</a>', page, re.S):
            hits.append((re.sub(r"<[^>]+>", "", m.group(2)).strip(), m.group(1)))
    elif provider == "mojeek":
        for m in re.finditer(r'<a class="ob"[^>]+href="([^"]+)"[^>]*>(.*?)</a>', page, re.S):
            hits.append((re.sub(r"<[^>]+>", "", m.group(2)).strip(), m.group(1)))
    else:  # searx / startpage / marginalia / generic
        for m in re.finditer(r'<a[^>]+href="(https?://[^"]+)"[^>]*>(.*?)</a>', page, re.S):
            title = re.sub(r"<[^>]+>", "", m.group(2)).strip()
            if len(title) > 12 and "marginalia" not in m.group(1) and "searx" not in m.group(1):
                hits.append((title, m.group(1)))
    if not hits:
        # some engines (bing lite) answer with a text-only page: pull urls and the words around them
        text = re.sub(r"<script.*?</script>", " ", page, flags=re.S)
        text = html.unescape(re.sub(r"<[^>]+>", " ", text))
        text = re.sub(r"\s+", " ", text)
        for m in re.finditer(r"(https?://[^\s>]+)", text):
            url = m.group(1).rstrip(".,)")
            if any(bad in url for bad in ("bing.com", "microsoft.com", "msn.com", "go.microsoft")):
                continue
            start = max(0, m.start() - 120)
            ctx = text[start:m.start()].strip()
            title = ctx.split("  ")[-1].strip() if ctx else url
            hits.append((title[-90:], url))
    seen, out = set(), []
    for title, url in hits:
        if url in seen or not title:
            continue
        seen.add(url)
        out.append((html.unescape(title), url))
    return out[:6]


def _blocked(provider):
    """Providers that refused us this session (recorded in memory, not retried)."""
    return _STATE.get("blocked", set())


def _mark_blocked(provider, why, memory):
    _STATE.setdefault("blocked", set()).add(provider)
    if memory is not None:
        try:
            memory.add_fact(0, "blocked-provider: " + provider,
                            "%s refused this session (%s). Do not retry it in this session."
                            % (provider, why), source="provider probe", kind="obstacle")
        except Exception:
            pass


def _web_search(query, memory=None):
    """First provider that returns real results wins; the rest are fallbacks."""
    tried = []
    for name, tpl in PROVIDERS:
        if name in _blocked(name):
            continue
        url = tpl % urllib.parse.quote(query)
        page = _fetch_text(url, timeout=15, limit=400000, raw=True)
        if page.startswith("ERROR"):
            tried.append((name, page[:60]))
            if "403" in page or "429" in page or "202" in page:
                _mark_blocked(name, page[:40], memory)
            continue
        hits = _parse_results(name, page)
        tried.append((name, "%d results" % len(hits)))
        if hits:
            _STATE["default"] = name
            return "results from %s:\n%s" % (name, "\n".join(
                "%d. %s\n   %s" % (i + 1, t, u) for i, (t, u) in enumerate(hits))), tried
    # last resort: wikipedia search
    got = _wiki(query)
    tried.append(("wikipedia", "fallback"))
    return "no search provider answered, wikipedia instead:\n" + got, tried


def _wiki(query):
    q = urllib.parse.quote(query.replace(" ", "_"))
    for url in ("https://en.wikipedia.org/api/rest_v1/page/summary/" + q,
                "https://ar.wikipedia.org/api/rest_v1/page/summary/" + q):
        body = _fetch_text(url, timeout=20, limit=8000)
        if body.startswith("ERROR"):
            continue
        try:
            data = json.loads(body)
        except Exception:
            continue
        if data.get("extract"):
            return "%s\n%s" % (data.get("title", ""), data["extract"][:900])
    url = ("https://en.wikipedia.org/w/api.php?action=query&list=search&format=json&srlimit=3&srsearch="
           + urllib.parse.quote(query))
    body = _fetch_text(url, timeout=20, limit=20000)
    if body.startswith("ERROR"):
        return body
    try:
        rows = json.loads(body)["query"]["search"]
        return "\n".join("- %s" % r["title"] for r in rows) or "no wikipedia results"
    except Exception:
        return "no wikipedia results for %r" % query
