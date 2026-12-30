"""Growing memory for numuw.

A SQLite file the agent reads before it acts and writes after it reflects.
Four kinds of records:

  episodes  what happened: goal, plan, tool trace, outcome, error
  lessons   rules distilled from failures/successes, retrieved by task text
  facts     durable world knowledge the agent looked up or was told
  tools     tools the agent made for itself, plus how often they worked

Retrieval is FTS5 (falls back to LIKE) plus a recency/usage boost, so the
context for cycle N+1 contains what cycle N learned.
"""

import json
import os
import re
import sqlite3
import time

SCHEMA = """
CREATE TABLE IF NOT EXISTS episodes (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    ts REAL, cycle INTEGER, goal TEXT, kind TEXT,
    plan TEXT, steps TEXT, answer TEXT,
    success INTEGER, error TEXT, seconds REAL
);
CREATE TABLE IF NOT EXISTS lessons (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    ts REAL, cycle INTEGER, kind TEXT, text TEXT, evidence TEXT,
    uses INTEGER DEFAULT 0, hits INTEGER DEFAULT 0, source TEXT
);
CREATE TABLE IF NOT EXISTS facts (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    ts REAL, cycle INTEGER, subject TEXT, text TEXT, source TEXT, confidence REAL DEFAULT 0.6,
    hits INTEGER DEFAULT 0,
    status TEXT DEFAULT 'confirmed',      -- confirmed | unconfirmed | disputed | deleted
    sources TEXT DEFAULT '[]',            -- json list of {source, kind, ts, note}
    updated_ts REAL, deleted_reason TEXT, checks INTEGER DEFAULT 0
);
CREATE TABLE IF NOT EXISTS tools (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    ts REAL, cycle INTEGER, name TEXT UNIQUE, purpose TEXT, path TEXT,
    status TEXT, attempts INTEGER, error TEXT, uses INTEGER DEFAULT 0, ok_uses INTEGER DEFAULT 0
);
CREATE TABLE IF NOT EXISTS tasks (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    ts REAL, cycle INTEGER, title TEXT, origin TEXT, status TEXT DEFAULT 'open', note TEXT
);
"""


def _norm(text):
    return re.sub(r"\s+", " ", (text or "").lower()).strip()


class Memory:
    def __init__(self, path, readonly=False):
        self.path = path
        self.readonly = readonly
        os.makedirs(os.path.dirname(os.path.abspath(path)) or ".", exist_ok=True)
        self.db = sqlite3.connect(path)
        self.db.row_factory = sqlite3.Row
        self.db.executescript(SCHEMA)
        self._migrate()
        self.has_fts = self._init_fts()
        self.db.commit()

    def _migrate(self):
        cols = [r[1] for r in self.db.execute("PRAGMA table_info(facts)").fetchall()]
        for name, ddl in (("status", "TEXT DEFAULT 'confirmed'"), ("sources", "TEXT DEFAULT '[]'"),
                          ("updated_ts", "REAL"), ("deleted_reason", "TEXT"), ("checks", "INTEGER DEFAULT 0")):
            if name not in cols:
                self.db.execute("ALTER TABLE facts ADD COLUMN %s %s" % (name, ddl))
        self.db.commit()

    # ------------------------------------------------------------------ fts
    def _init_fts(self):
        try:
            self.db.execute(
                "CREATE VIRTUAL TABLE IF NOT EXISTS mem_fts USING fts5(body, kind UNINDEXED, ref UNINDEXED, tokenize='porter')"
            )
            self.db.execute("SELECT count(*) FROM mem_fts")
            return True
        except sqlite3.OperationalError:
            return False

    def _index(self, kind, ref, body):
        if self.has_fts:
            self.db.execute("INSERT INTO mem_fts(body, kind, ref) VALUES (?,?,?)", (_norm(body), kind, str(ref)))

    # ------------------------------------------------------------------ writes
    def add_episode(self, cycle, goal, kind, plan, steps, answer, success, error, seconds):
        cur = self.db.execute(
            "INSERT INTO episodes(ts,cycle,goal,kind,plan,steps,answer,success,error,seconds) VALUES (?,?,?,?,?,?,?,?,?,?)",
            (time.time(), cycle, goal, kind, json.dumps(plan, ensure_ascii=False),
             json.dumps(steps, ensure_ascii=False), answer, 1 if success else 0, error, seconds))
        self._index("episode", cur.lastrowid, "%s %s %s" % (goal, answer or "", error or ""))
        self.db.commit()
        return cur.lastrowid

    def add_lesson(self, cycle, kind, text, evidence="", source="reflection"):
        text = (text or "").strip()
        if len(text) < 8:
            return None
        cur = self.db.execute(
            "INSERT INTO lessons(ts,cycle,kind,text,evidence,source) VALUES (?,?,?,?,?,?)",
            (time.time(), cycle, kind, text, evidence, source))
        self._index("lesson", cur.lastrowid, "%s %s" % (kind, text))
        self.db.commit()
        return cur.lastrowid

    def add_fact(self, cycle, subject, text, source="", confidence=0.6, kind="unknown"):
        """Store a fact with its provenance. No source means it is unconfirmed."""
        text = (text or "").strip()
        if len(text) < 5:
            return None
        source = (source or "").strip()
        status = "confirmed" if source else "unconfirmed"
        sources = json.dumps([{"source": source, "kind": kind, "ts": time.time()}] if source else [])
        cur = self.db.execute(
            "INSERT INTO facts(ts,cycle,subject,text,source,confidence,status,sources,updated_ts) "
            "VALUES (?,?,?,?,?,?,?,?,?)",
            (time.time(), cycle, subject, text, source, confidence, status, sources, time.time()))
        self._index("fact", cur.lastrowid, "%s %s" % (subject, text))
        self.db.commit()
        return cur.lastrowid

    # ------------------------------------------------------------------ fact health
    def add_source(self, fact_id, source, kind="tool", note=""):
        row = self.db.execute("SELECT sources, status FROM facts WHERE id=?", (fact_id,)).fetchone()
        if not row:
            return
        try:
            items = json.loads(row["sources"] or "[]")
        except Exception:
            items = []
        items.append({"source": source, "kind": kind, "ts": time.time(), "note": note})
        self.db.execute("UPDATE facts SET sources=?, source=?, updated_ts=?, checks=checks+1 WHERE id=?",
                        (json.dumps(items), source, time.time(), fact_id))
        self.db.commit()

    def set_status(self, fact_id, status, reason=""):
        self.db.execute("UPDATE facts SET status=?, deleted_reason=?, updated_ts=?, checks=checks+1 "
                        "WHERE id=?", (status, reason, time.time(), fact_id))
        self.db.commit()

    def pending_facts(self, limit=5):
        return [dict(r) for r in self.db.execute(
            "SELECT * FROM facts WHERE status IN ('unconfirmed','disputed') ORDER BY id LIMIT ?",
            (limit,)).fetchall()]

    def facts_by_status(self, status):
        return [dict(r) for r in self.db.execute(
            "SELECT * FROM facts WHERE status=? ORDER BY id", (status,)).fetchall()]

    def add_tool(self, cycle, name, purpose, path, status, attempts, error=""):
        self.db.execute(
            "INSERT OR REPLACE INTO tools(ts,cycle,name,purpose,path,status,attempts,error) VALUES (?,?,?,?,?,?,?,?)",
            (time.time(), cycle, name, purpose, path, status, attempts, error))
        self._index("tool", name, "%s %s" % (name, purpose))
        self.db.commit()

    def record_tool_use(self, name, ok):
        self.db.execute("UPDATE tools SET uses=uses+1, ok_uses=ok_uses+? WHERE name=?", (1 if ok else 0, name))
        self.db.commit()

    def add_task(self, cycle, title, origin, status="open", note=""):
        cur = self.db.execute(
            "INSERT INTO tasks(ts,cycle,title,origin,status,note) VALUES (?,?,?,?,?,?)",
            (time.time(), cycle, title, origin, status, note))
        self.db.commit()
        return cur.lastrowid

    def close_task(self, task_id, status="done", note=""):
        self.db.execute("UPDATE tasks SET status=?, note=? WHERE id=?", (status, note, task_id))
        self.db.commit()

    # ------------------------------------------------------------------ reads
    def _match_ids(self, query, kind, k):
        if self.has_fts:
            q = " OR ".join([w for w in re.findall(r"[a-zA-Z0-9_\u0600-\u06FF]{3,}", query.lower())][:8])
            if not q:
                return []
            try:
                rows = self.db.execute(
                    "SELECT ref, bm25(mem_fts) AS score FROM mem_fts WHERE mem_fts MATCH ? AND kind=? "
                    "ORDER BY score LIMIT ?", (q, kind, k)).fetchall()
                return [(int(r["ref"]), -float(r["score"])) for r in rows]
            except sqlite3.OperationalError:
                return []
        rows = self.db.execute("SELECT id FROM %s WHERE lower(%s) LIKE ? LIMIT ?" %
                               (kind + "s", "text" if kind in ("lesson", "fact") else "goal"),
                               ("%" + query.lower()[:40] + "%", k)).fetchall()
        return [(int(r["id"]), 1.0) for r in rows]

    def recall(self, query, k=5, kinds=("lesson", "fact", "episode", "tool")):
        """Return a context block for the prompt: the most relevant memory rows."""
        out = {"lessons": [], "facts": [], "episodes": [], "tools": []}
        for kind in kinds:
            hits = self._match_ids(query, kind, k)
            if not hits:
                continue
            for ref, score in hits:
                if kind == "lesson":
                    row = self.db.execute("SELECT * FROM lessons WHERE id=?", (ref,)).fetchone()
                    if row:
                        out["lessons"].append(dict(row))
                        self.db.execute("UPDATE lessons SET hits=hits+1 WHERE id=?", (ref,))
                elif kind == "fact":
                    row = self.db.execute("SELECT * FROM facts WHERE id=? AND status!='deleted'",
                                          (ref,)).fetchone()
                    if row:
                        out["facts"].append(dict(row))
                        self.db.execute("UPDATE facts SET hits=hits+1 WHERE id=?", (ref,))
                elif kind == "episode":
                    row = self.db.execute("SELECT * FROM episodes WHERE id=?", (ref,)).fetchone()
                    if row:
                        out["episodes"].append(dict(row))
                elif kind == "tool":
                    row = self.db.execute("SELECT * FROM tools WHERE id=?", (ref,)).fetchone()
                    if row:
                        out["tools"].append(dict(row))
        self.db.commit()
        return out

    def recent_lessons(self, limit=8):
        return [dict(r) for r in self.db.execute(
            "SELECT * FROM lessons ORDER BY id DESC LIMIT ?", (limit,)).fetchall()]

    def recent_episodes(self, limit=5):
        return [dict(r) for r in self.db.execute(
            "SELECT * FROM episodes ORDER BY id DESC LIMIT ?", (limit,)).fetchall()]

    def working_tools(self):
        return [dict(r) for r in self.db.execute(
            "SELECT * FROM tools WHERE status='ok' ORDER BY ok_uses DESC, id DESC").fetchall()]

    def stats(self):
        def one(sql, *a):
            return self.db.execute(sql, a).fetchone()[0]
        return {
            "episodes": one("SELECT count(*) FROM episodes"),
            "successes": one("SELECT count(*) FROM episodes WHERE success=1"),
            "lessons": one("SELECT count(*) FROM lessons"),
            "facts": one("SELECT count(*) FROM facts WHERE status!='deleted'"),
            "facts_confirmed": one("SELECT count(*) FROM facts WHERE status='confirmed'"),
            "facts_unconfirmed": one("SELECT count(*) FROM facts WHERE status='unconfirmed'"),
            "facts_disputed": one("SELECT count(*) FROM facts WHERE status='disputed'"),
            "facts_deleted": one("SELECT count(*) FROM facts WHERE status='deleted'"),
            "tools_ok": one("SELECT count(*) FROM tools WHERE status='ok'"),
            "tools_failed": one("SELECT count(*) FROM tools WHERE status!='ok'"),
            "tool_uses": one("SELECT coalesce(sum(uses),0) FROM tools"),
            "tool_ok_uses": one("SELECT coalesce(sum(ok_uses),0) FROM tools"),
            "tasks": one("SELECT count(*) FROM tasks"),
        }

    def dump_markdown(self):
        s = self.stats()
        lines = ["# Memory dump", "", "```", json.dumps(s, indent=2), "```", ""]
        lines.append("## Lessons")
        for r in self.db.execute("SELECT * FROM lessons ORDER BY id").fetchall():
            lines.append("- (c%s) %s" % (r["cycle"], r["text"]))
        lines.append("")
        lines.append("## Facts")
        for r in self.db.execute(
                "SELECT * FROM facts ORDER BY CASE status WHEN 'confirmed' THEN 0 WHEN 'unconfirmed' THEN 1 "
                "WHEN 'disputed' THEN 2 ELSE 3 END, id").fetchall():
            src = r["source"] or "(no source)"
            extra = ("  [deleted: %s]" % r["deleted_reason"]) if r["status"] == "deleted" else ""
            lines.append("- (c%s) [%s] **%s**: %s  <- %s%s" %
                         (r["cycle"], r["status"], r["subject"], r["text"], src, extra))
        lines.append("")
        lines.append("## Tools the agent made")
        for r in self.db.execute("SELECT * FROM tools ORDER BY id").fetchall():
            lines.append("- `%s` [%s] attempts=%s uses=%s/%s — %s" %
                         (r["name"], r["status"], r["attempts"], r["ok_uses"], r["uses"], r["purpose"]))
        lines.append("")
        lines.append("## Episodes")
        for r in self.db.execute("SELECT * FROM episodes ORDER BY id").fetchall():
            lines.append("- (c%s) %s -> %s%s" % (r["cycle"], r["goal"][:90],
                                                 "OK" if r["success"] else "FAIL",
                                                 "" if r["success"] else " (%s)" % (r["error"] or "")[:90]))
        return "\n".join(lines) + "\n"
