"""Config shim: the only thing run_bench needs from numuw/cli.py."""
import json, os
ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
DEFAULTS = {"backend": "llamacpp", "base_url": "http://127.0.0.1:8099", "model": "local.gguf",
            "model_path": "", "llama_dir": "", "ctx": 4096, "threads": 4, "temperature": 0.2,
            "max_tokens": 320, "max_steps": 6, "max_repairs": 1, "workdir": "state/workspace",
            "memory": "state/memory.db", "runs": "state/runs"}


def load_config(path=None):
    cfg = dict(DEFAULTS)
    for p in [os.path.join(ROOT, "config.json"), path]:
        if p and os.path.exists(p):
            with open(p) as fh:
                cfg.update(json.load(fh))
    for env, key in (("NUMUW_BASE_URL", "base_url"), ("NUMUW_MODEL", "model"),
                     ("NUMUW_BACKEND", "backend")):
        if os.environ.get(env):
            cfg[key] = os.environ[env]
    for key in ("model_path", "llama_dir", "workdir", "memory", "runs"):
        if cfg.get(key) and not os.path.isabs(cfg[key]):
            cfg[key] = os.path.join(ROOT, cfg[key])
    return cfg
