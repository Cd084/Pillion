"""Learning from what the rider actually does with the replies offered.

Each message the rider is asked about becomes a *round*: what they were sent,
every reply the AI offered, the ones they said NO to, the one they said was
close, their answers to the AI's YES/NO questions, and what they finally sent
(or that they sent nothing). The phone already reports all of this through
/api/suggest (stage, rejected, close_to, answers) and /api/sent, both keyed by
app and conversation, so no extra calls are needed.

Rounds are used three ways:
  * examples: the rider's past choices with this person (and with similar
    messages from others) go into the prompt, so replies sound like them;
  * style notes: every few sent replies, the AI writes a short description of
    how the rider writes to that person (and overall);
  * export: the same rounds as JSONL, for fine-tuning a model later
    (good replies for supervised training, chosen vs turned-down pairs for
    preference training).
"""
from __future__ import annotations

import json
import logging
import re
import sqlite3
import time

from . import config

log = logging.getLogger("pillion.learn")

OPEN_FOR_S = 2 * 3600       # a round with no reply after this counts as "no reply"
STYLE_EVERY = 5             # rewrite a person's style notes after this many new sent replies
STYLE_FIRST = 3             # ... and the first time after this many
EVERYONE = "*"              # style notes across all of the rider's chats


def _db() -> sqlite3.Connection:
    config.DATA_DIR.mkdir(parents=True, exist_ok=True)
    c = sqlite3.connect(config.DATA_DIR / "history.db")
    c.execute("""CREATE TABLE IF NOT EXISTS round (
        id INTEGER PRIMARY KEY AUTOINCREMENT, profile TEXT, thread TEXT, contact TEXT,
        started INTEGER, ended INTEGER, incoming TEXT, prompt TEXT, system TEXT,
        offered TEXT DEFAULT '[]', rejected TEXT DEFAULT '[]', close_to TEXT DEFAULT '',
        answers TEXT DEFAULT '[]', sent TEXT, sent_rank INTEGER, steps INTEGER DEFAULT 1,
        outcome TEXT DEFAULT 'open', provider TEXT)""")
    c.execute("CREATE INDEX IF NOT EXISTS round_by_thread ON round(profile, thread, started)")
    c.execute("""CREATE TABLE IF NOT EXISTS style (
        profile TEXT, contact TEXT, notes TEXT, based_on INTEGER, updated INTEGER,
        PRIMARY KEY (profile, contact))""")
    return c


def thread_of(req: dict) -> str:
    return f"{req.get('app')}|{req.get('conversation') or req.get('sender')}"


def contact_of(req: dict) -> str:
    """Who the round is with: the chat's name (a group's title, or the person)."""
    return str(req.get("conversation") or req.get("sender") or "").strip()[:80]


def norm(s) -> str:
    return re.sub(r"[^a-z0-9]+", " ", str(s or "").lower()).strip()


def _incoming(req: dict) -> str:
    """What they've sent since the rider last wrote."""
    out = []
    for m in reversed(req.get("messages", [])):
        if m.get("me") or m.get("gap"):
            break
        out.append(m.get("text") or "")
    return "\n".join(reversed(out))[:2000]


def _close_stale(c: sqlite3.Connection, profile: str, thread: str | None = None) -> None:
    cut = int(time.time()) - OPEN_FOR_S
    q = "UPDATE round SET outcome='no_reply', ended=started WHERE outcome='open' AND profile=? AND started<?"
    args: list = [profile, cut]
    c.execute(q, args)
    if thread:
        # A new message in the same chat starts a new round.
        c.execute("UPDATE round SET outcome='no_reply', ended=? WHERE outcome='open' AND profile=? AND thread=?",
                  (int(time.time()), profile, thread))


def _open(c: sqlite3.Connection, profile: str, thread: str):
    return c.execute("SELECT id, offered FROM round WHERE profile=? AND thread=? AND outcome='open' "
                     "ORDER BY started DESC LIMIT 1", (profile, thread)).fetchone()


def start_or_update(profile: str, req: dict) -> int | None:
    """Called for every /api/suggest. stage "first" opens a round (closing the
    chat's previous one); "next" updates the open one."""
    thread = thread_of(req)
    with _db() as c:
        row = _open(c, profile, thread) if req.get("stage") == "next" else None
        if row:
            c.execute("UPDATE round SET rejected=?, close_to=?, answers=?, steps=steps+1 WHERE id=?",
                      (json.dumps(req.get("rejected") or []), str(req.get("close_to") or ""),
                       json.dumps(req.get("answers") or []), row[0]))
            return row[0]
        _close_stale(c, profile, thread)
        cur = c.execute("INSERT INTO round (profile, thread, contact, started, incoming) VALUES (?,?,?,?,?)",
                        (profile, thread, contact_of(req), int(time.time()), _incoming(req)))
        return cur.lastrowid


def offered(round_id: int | None, out: dict, system: str = "", prompt: str = "") -> None:
    """Note the replies the AI offered (and, the first time, the exact prompt,
    so an export trains on what the model really saw)."""
    if not round_id:
        return
    texts = [o["text"] for o in out.get("options", []) if o.get("kind") == "reply"]
    with _db() as c:
        row = c.execute("SELECT offered, prompt FROM round WHERE id=?", (round_id,)).fetchone()
        if not row:
            return
        have = json.loads(row[0] or "[]")
        have += [t for t in texts if norm(t) not in {norm(x) for x in have}]
        c.execute("UPDATE round SET offered=?, provider=COALESCE(provider, ?) WHERE id=?",
                  (json.dumps(have), out.get("provider"), round_id))
        if not row[1] and prompt:
            c.execute("UPDATE round SET prompt=?, system=? WHERE id=?", (prompt, system, round_id))


def sent(profile: str, app_name: str, conversation: str, text: str) -> str | None:
    """The rider sent a reply: close the chat's round. Returns the contact if a
    round was closed (so their style notes may be due an update)."""
    thread = f"{app_name}|{conversation}"
    with _db() as c:
        row = c.execute("SELECT id, offered, contact FROM round WHERE profile=? AND thread=? AND outcome='open' "
                        "AND started>=? ORDER BY started DESC LIMIT 1",
                        (profile, thread, int(time.time()) - OPEN_FOR_S)).fetchone()
        if not row:
            return None
        offers = [norm(t) for t in json.loads(row[1] or "[]")]
        rank = offers.index(norm(text)) + 1 if norm(text) in offers else None
        c.execute("UPDATE round SET sent=?, sent_rank=?, outcome='sent', ended=? WHERE id=?",
                  (text, rank, int(time.time()), row[0]))
        return row[2]


# ---------------------------------------------------------------- using it

def _words(s: str) -> set[str]:
    return {w for w in norm(s).split() if len(w) > 2}


def examples(profile: str, req: dict, same: int = 4, similar: int = 3) -> list[dict]:
    """Past rounds to show the AI: the latest with this chat, then the most
    alike from other chats (by shared words). Only rounds that ended in a sent
    reply, and never the round being answered now."""
    contact = contact_of(req)
    now_words = _words(_incoming(req))
    with _db() as c:
        rows = c.execute("SELECT contact, incoming, sent, rejected, close_to FROM round WHERE profile=? "
                         "AND outcome='sent' ORDER BY ended DESC, id DESC LIMIT 400", (profile,)).fetchall()
    mine = [r for r in rows if r[0] == contact][:same]
    others = []
    if now_words:
        scored = []
        for r in rows:
            if r[0] == contact:
                continue
            w = _words(r[1])
            score = len(w & now_words) / (len(w | now_words) or 1)
            if score >= 0.2:
                scored.append((score, r))
        others = [r for _, r in sorted(scored, key=lambda x: -x[0])[:similar]]

    def view(r, same_chat: bool) -> dict:
        d = {"they_wrote": r[1][:300], "rider_sent": r[2][:300]}
        rej = [t for t in json.loads(r[3] or "[]") if norm(t) != norm(r[2])][:3]
        if rej:
            d["rider_turned_down"] = rej
        if not same_chat:
            d["chat"] = r[0]
        return d
    return [view(r, True) for r in mine] + [view(r, False) for r in others]


def style_notes(profile: str, req: dict) -> dict:
    """The learned notes for this chat and for the rider overall."""
    contact = contact_of(req)
    with _db() as c:
        rows = dict(c.execute("SELECT contact, notes FROM style WHERE profile=? AND contact IN (?,?)",
                              (profile, contact, EVERYONE)).fetchall())
    out = {}
    if rows.get(contact):
        out["with_this_chat"] = rows[contact]
    if rows.get(EVERYONE):
        out["overall"] = rows[EVERYONE]
    return out


def style_due(profile: str, contact: str) -> list[str]:
    """Which notes (this contact's, everyone's) have enough new sent replies to rewrite."""
    due = []
    with _db() as c:
        for who in (contact, EVERYONE):
            row = c.execute("SELECT based_on FROM style WHERE profile=? AND contact=?", (profile, who)).fetchone()
            q = "SELECT COUNT(*) FROM round WHERE profile=? AND outcome='sent'" + (" AND contact=?" if who != EVERYONE else "")
            n = c.execute(q, (profile, who) if who != EVERYONE else (profile,)).fetchone()[0]
            if (row is None and n >= STYLE_FIRST) or (row is not None and n - (row[0] or 0) >= STYLE_EVERY):
                due.append(who)
    return due


def style_material(profile: str, who: str, limit: int = 25) -> tuple[list[dict], int]:
    q = ("SELECT contact, incoming, sent, rejected FROM round WHERE profile=? AND outcome='sent'"
         + (" AND contact=?" if who != EVERYONE else "") + " ORDER BY ended DESC, id DESC")
    with _db() as c:
        rows = c.execute(q, (profile, who) if who != EVERYONE else (profile,)).fetchall()
    items = [{"chat": r[0], "they_wrote": r[1][:200], "rider_sent": r[2][:200],
              "rider_turned_down": json.loads(r[3] or "[]")[:2]} for r in rows[:limit]]
    return items, len(rows)


def save_style(profile: str, who: str, notes: str, based_on: int) -> None:
    with _db() as c:
        c.execute("INSERT OR REPLACE INTO style VALUES (?,?,?,?,?)",
                  (profile, who, notes.strip()[:600], based_on, int(time.time())))


# ---------------------------------------------------------------- the rider's page

def summary(profile: str, days: int = 30) -> dict:
    """How well the replies are landing."""
    since = int(time.time()) - days * 86400
    with _db() as c:
        _close_stale(c, profile)
        rows = c.execute("SELECT outcome, sent_rank, steps FROM round WHERE profile=? AND started>=? "
                         "AND outcome!='open'", (profile, since)).fetchall()
        styles = [{"contact": a, "notes": b, "updated": u} for a, b, u in
                  c.execute("SELECT contact, notes, updated FROM style WHERE profile=? ORDER BY contact", (profile,))]
        total = c.execute("SELECT COUNT(*) FROM round WHERE profile=? AND outcome='sent'", (profile,)).fetchone()[0]
    sent_rows = [r for r in rows if r[0] == "sent"]
    first = sum(1 for r in sent_rows if r[1] == 1)
    offered_any = sum(1 for r in sent_rows if r[1])
    return {
        "days": days, "messages": len(rows), "replied": len(sent_rows),
        "first_reply_picked": first, "an_offered_reply_picked": offered_any,
        "avg_steps": round(sum(r[2] or 1 for r in sent_rows) / len(sent_rows), 1) if sent_rows else None,
        "examples_total": total,
        "styles": styles,
    }


def forget(profile: str, contact: str | None = None) -> None:
    with _db() as c:
        if contact is None:
            c.execute("DELETE FROM round WHERE profile=?", (profile,))
            c.execute("DELETE FROM style WHERE profile=?", (profile,))
        else:
            c.execute("DELETE FROM style WHERE profile=? AND contact=?", (profile, contact))


def export(profile: str | None = None) -> list[dict]:
    """Training data, one JSON object per line:
      {"type": "sft", "messages": [system, user, assistant]}  - the prompt and the
          reply the rider sent, as the model's answer (best reply first);
      {"type": "pair", "prompt": [system, user], "chosen": ..., "rejected": ...}
          - sent vs each turned-down reply, for preference training (DPO)."""
    q = ("SELECT profile, system, prompt, sent, rejected, offered FROM round WHERE outcome='sent' "
         "AND prompt IS NOT NULL" + (" AND profile=?" if profile else "") + " ORDER BY started")
    with _db() as c:
        rows = c.execute(q, (profile,) if profile else ()).fetchall()
    out = []
    for prof, system, prompt, sent_text, rejected, offers in rows:
        answer = json.dumps({"summary": "", "options": [
            {"kind": "reply", "label": " ".join(sent_text.split()[:6]), "text": sent_text, "answers": []}]},
            ensure_ascii=False)
        msgs = [{"role": "system", "content": system or ""}, {"role": "user", "content": prompt}]
        out.append({"type": "sft", "profile": prof, "messages": msgs + [{"role": "assistant", "content": answer}]})
        for r in json.loads(rejected or "[]"):
            if norm(r) != norm(sent_text):
                out.append({"type": "pair", "profile": prof, "prompt": msgs, "chosen": sent_text, "rejected": r})
    return out
