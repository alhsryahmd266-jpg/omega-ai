"""LLM backends for numuw.

One interface: LLM.chat(messages, json_mode=True) -> str

Supported backends (set in config.json):
  llamacpp   local llama.cpp server, OpenAI-compatible  (default)
  ollama     local Ollama daemon
  openai     any OpenAI-compatible endpoint (vLLM, LM Studio, OpenRouter, OpenAI...)

Everything is stdlib urllib so the repo needs no HTTP library.
"""

import json
import os
import time
import urllib.error
import urllib.request


class LLMError(RuntimeError):
    pass


class LLM:
    def __init__(self, cfg=None):
        cfg = cfg or {}
        self.backend = cfg.get("backend", "llamacpp")
        self.model = cfg.get("model", "qwen2.5-1.5b-instruct-q4_k_m.gguf")
        self.base_url = cfg.get("base_url", "http://127.0.0.1:8099")
        self.temperature = float(cfg.get("temperature", 0.2))
        self.max_tokens = int(cfg.get("max_tokens", 320))
        self.timeout = int(cfg.get("timeout", 300))
        self.api_key_env = cfg.get("api_key_env", "OPENAI_API_KEY")
        # bookkeeping for the run report
        self.calls = 0
        self.errors = 0
        self.total_s = 0.0
        self.last_meta = {}

    # ---------------------------------------------------------------- transport
    def _request(self, path, payload):
        url = self.base_url.rstrip("/") + path
        body = json.dumps(payload).encode("utf-8")
        req = urllib.request.Request(url, data=body, headers={"Content-Type": "application/json"})
        key = os.environ.get(self.api_key_env)
        if key:
            req.add_header("Authorization", "Bearer " + key)
        try:
            with urllib.request.urlopen(req, timeout=self.timeout) as resp:
                return json.loads(resp.read().decode("utf-8"))
        except urllib.error.HTTPError as exc:
            detail = exc.read()[:500].decode("utf-8", "replace")
            raise LLMError("HTTP %s from %s: %s" % (exc.code, url, detail))
        except Exception as exc:  # connection refused, timeout, bad json
            raise LLMError("backend %s not reachable (%s). Start it with: python -m numuw serve" % (url, exc))

    # ---------------------------------------------------------------- chat
    def chat(self, messages, json_mode=True, max_tokens=None, temperature=None, stop=None):
        """Return the assistant text. Raises LLMError if the backend fails twice."""
        max_tokens = max_tokens or self.max_tokens
        temperature = self.temperature if temperature is None else temperature
        started = time.time()
        last_err = None
        for attempt in range(2):
            try:
                text, meta = self._chat_once(messages, json_mode, max_tokens, temperature, stop)
                self.calls += 1
                self.total_s += time.time() - started
                self.last_meta = meta
                return text
            except LLMError as exc:
                last_err = exc
                self.errors += 1
                if attempt == 0:
                    time.sleep(1.0)
        raise last_err

    def _chat_once(self, messages, json_mode, max_tokens, temperature, stop):
        if self.backend == "ollama":
            payload = {
                "model": self.model,
                "messages": messages,
                "stream": False,
                "options": {"temperature": temperature, "num_predict": max_tokens},
            }
            if json_mode:
                payload["format"] = "json"
            data = self._request("/api/chat", payload)
            return data["message"]["content"], {"eval_count": data.get("eval_count")}

        # llamacpp + openai share the OpenAI chat-completions shape
        payload = {
            "model": self.model,
            "messages": messages,
            "temperature": temperature,
            "max_tokens": max_tokens,
        }
        if json_mode:
            payload["response_format"] = {"type": "json_object"}
        if stop:
            payload["stop"] = stop
        data = self._request("/v1/chat/completions", payload)
        try:
            msg = data["choices"][0]["message"]
        except (KeyError, IndexError):
            raise LLMError("unexpected response shape: %s" % json.dumps(data)[:400])
        text = msg.get("content") or ""
        if not text.strip():
            # thinking models (Gemma 4 and friends) put the answer in reasoning_content
            text = msg.get("reasoning_content") or msg.get("reasoning") or ""
            if text:
                import re as _re
                text = _re.sub(r"^Thinking Process:.*?(?=\{|\n\s*\n)", "", text, flags=_re.S).strip()
        usage = data.get("usage", {})
        return text, {"completion_tokens": usage.get("completion_tokens"),
                      "prompt_tokens": usage.get("prompt_tokens")}

    # ---------------------------------------------------------------- health
    def health(self):
        """Return (ok, detail) for `numuw doctor`."""
        try:
            if self.backend == "ollama":
                data = self._request("/api/tags", {}) if False else None
                url = self.base_url.rstrip("/") + "/api/tags"
                with urllib.request.urlopen(url, timeout=10) as resp:
                    data = json.loads(resp.read().decode())
                names = [m.get("name", "") for m in data.get("models", [])]
                ok = any(self.model.split(":")[0] in n for n in names)
                return ok, "ollama models: %s" % ", ".join(names[:10])
            url = self.base_url.rstrip("/") + "/v1/models"
            with urllib.request.urlopen(url, timeout=10) as resp:
                data = json.loads(resp.read().decode())
            names = [m.get("id", "") for m in data.get("data", [])]
            return True, "backend ok, models: %s" % ", ".join(names[:5])
        except Exception as exc:
            return False, "backend down: %s" % exc
