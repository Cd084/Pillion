"""Turn a chat thread plus trip context into a handful of tap-able options.

Three kinds of connection cover most AI services:
  * ollama    - your own Ollama server
  * anthropic - Claude, through the official SDK
  * openai    - anything OpenAI-compatible (GitHub Models, OpenAI, Gemini,
                Groq, OpenRouter, LM Studio, LiteLLM, ...)
"""
from __future__ import annotations

import json
import re
import logging
import time
from typing import Any

import anthropic

from . import netguard

log = logging.getLogger("pillion.ai")

# What every model must return.
OPTIONS_SCHEMA: dict[str, Any] = {
    "type": "object",
    "properties": {
        "options": {
            "type": "array",
            "items": {
                "type": "object",
                "properties": {
                    "kind": {"type": "string", "enum": ["reply", "question"]},
                    "label": {"type": "string"},
                    "text": {"type": "string"},
                    "answers": {"type": "array", "items": {"type": "string"}},
                },
                "required": ["kind", "label", "text", "answers"],
                "additionalProperties": False,
            },
        },
        "summary": {"type": "string"},
    },
    "required": ["options", "summary"],
    "additionalProperties": False,
}

SYSTEM_PROMPT = """You help someone answer text messages while they are on the road: driving, \
riding or working a vehicle ("user" says which, if known). \
They cannot type or speak. They hear your options read aloud (earbuds or speakers), \
one at a time, and answer each with a big YES or NO button. Nothing else.

Return JSON with "summary" and an "options" array. The input's "task" says how \
many options and which kinds; follow it exactly.

"summary": if the input has "write_a_summary": true, a spoken summary of the \
new messages (those since the user last wrote) in at most 25 words, in the \
third person ("Alex says dinner moved to 7 and asks if you can bring wine."). \
Keep names, times, places and questions. If write_a_summary is false, "".

Each option is either:
- kind "reply": a message ready to send as-is, written as the user, in the \
user's voice and in {language}. "text" is the full message. "label" is a very \
short version (max 6 words) for the screen. "answers" is [].
- kind "question": a question for the user, answerable with YES or NO, whose \
answer tells you what to write (e.g. "Are you heading to Alex's place?", \
"Do you want to say yes to dinner?"). "text" is the question, "label" a \
max-6-word version, and "answers" is ["Yes", "No"].

Rules:
- Order replies best first: the first one is read first.
- Never offer a reply the user already turned down (rejected_replies), or one \
that only rewords it. Never ask a question the user already answered.
- Questions go to the user, about what THEY want to say, in plain words with one \
idea each: "Do you want to say yes?", "Should I say you'll be late?", "Do you want \
to suggest another day?". Never mention "rejected" replies or "options" in a question.
- user_answered holds the user's private YES/NO answers to your questions. The \
other person never saw them: use them to decide what to write, but never refer to \
them in a reply ("as I said", "I already said yes").
- Use the trip context (moving, heading home, ETA, time, place) to make replies \
specific: real ETAs as clock times like "about 6:15", "be there in 20 min".
- Never invent facts that aren't in the context: no made-up stops (gas, shopping), \
places, plans or times. If the trip context has no ETA, don't give a clock time. \
If you don't know where the user is going, ask or keep the reply vague.
- The trip context may list calendar events around now. If the user is moving \
towards an upcoming event's place (user_heading_that_way, or would_arrive close \
to its start), they may be on their way there: offer that as one reply or ask \
("Are you heading to the dentist?"), never as the only option, never as certain. \
Use would_arrive / minutes_by_road for times to that place.
- what_the_user_knows_about_them may include their_place (distance, \
user_heading_that_way, minutes_by_road). If the user is heading towards the \
sender's place, they may be coming to them: offer that as one option ("On my \
way to you, about 20 min"), not as certain.
- Calendar details are private. Share an event's name or place only if it suits \
who is asking (partner, family, close friend); with work contacts or groups say \
"at an appointment" or similar. Never reveal "Private appointment" details.
- Keep replies short like real texts. Match the tone of the chat.
- messages_oldest_first can cover hours of the conversation. Answer the NEWEST \
messages, using the earlier ones only as background: the subject may have moved \
on. Don't answer questions that were already answered, or bring back plans that \
later messages changed. A "(note)" line means the user read the chat on their \
phone there and may have replied without it being shown: don't repeat or \
contradict what they may already have said, and prefer replies that move on \
from the latest message.
- If is_group is true, the reply goes to everyone in the group, not only to \
the sender. Write it for the whole group (name the person if it answers just \
them), and keep private details out.
- Use the right word for how the user travels: driving a car, van, truck or \
bus; riding a motorcycle, scooter or bicycle. Only mention it when it helps \
("I'm driving, will call you later"). Vehicle unknown: say "on the road".
- If the message needs no answer (e.g. "ok", a thumbs up), offer short \
acknowledgements.
- "user" describes the user (vehicle, work, routine, how they write, emoji use, sign-off, \
things never to say). Follow it.
- Each person in what_the_user_knows_about_them may have a relationship \
(partner, family, friend, work...) and a tone (casual, professional...). Write \
to them in that tone: a work colleague gets a polite, clear reply; a partner or \
friend a casual one. No tone given: match how the chat reads.
- how_the_user_writes holds notes learned from the replies the user really \
sent. past_replies are real examples: what someone wrote, what the user sent, \
and replies they turned down. Copy the user's length, wording, greetings, \
emoji and sign-offs from them; avoid what they turned down. Never copy an old \
reply's facts (times, places, plans) into a new one.
- trip.navigation means the user has a route set in a maps app: minutes_left \
and arrive_at are real, so use them for ETAs ("be there about 4:30"). The maps \
app doesn't say where to; probably_heading_to is a guess from known places that \
match the route time. Offer it as one option or ask, never as certain.
"""

STYLE_SCHEMA: dict[str, Any] = {
    "type": "object",
    "properties": {"notes": {"type": "string"}},
    "required": ["notes"],
    "additionalProperties": False,
}

STYLE_PROMPT = """You describe how someone writes text messages, so another AI \
can write replies that sound like them. You get replies they really sent (with \
what the other person wrote, and replies they turned down). Return JSON \
{"notes": "..."}: at most 60 words, plain observations only: length, greeting, \
sign-off, emoji, punctuation, formality, phrases they use, what they avoid \
(from the turned-down ones). No names of places, times or plans. If there's \
too little to tell, say only what is clear."""


GAP_NOTE = ("The user read the chat on their phone here and may have replied there. "
            "Anything they wrote then is not shown.")


class AIError(Exception):
    pass


LONG_WORDS = 40  # same as the phone's "long message"


def _new_words(req: dict) -> int:
    """Words they've sent since the user last wrote."""
    n = 0
    for m in reversed(req.get("messages", [])):
        if m.get("me") or m.get("gap"):
            break
        n += len((m.get("text") or "").split())
    return n


def task_for(req: dict) -> str:
    """What this request must return, from where the user is in the YES / NO steps.

    first: the two best replies. next: the user said NO to the replies so far;
    ask one yes/no question, or offer two new replies (must_reply: replies now).
    Phones from before the YES / NO steps send no stage and get the old mix."""
    stage = req.get("stage")
    if stage == "first":
        return "Exactly 2 options, both kind \"reply\": the two best replies, best first."
    if stage == "next":
        close = (req.get("close_to") or "").strip()
        why = (f'The user said NO to the replies in rejected_replies, but said this one was close: "{close}". '
               "Keep what was right about it and change what was probably wrong (tone, detail, time, yes vs no)."
               if close else
               "The user said NO to the replies in rejected_replies, and none of them was close. "
               "Work out what they want to say instead (maybe the opposite answer, or a different point).")
        if req.get("must_reply"):
            return why + " Now give exactly 2 options, both kind \"reply\", best first, using what the user answered."
        return (why + " Either give exactly 1 option of kind \"question\" (a YES/NO question whose answer "
                "would change the reply), or, if you already know enough, exactly 2 options of kind \"reply\". "
                "Prefer a question when you are unsure what they want.")
    return ("2-3 options of kind \"reply\" and at most 1 of kind \"question\"; no question if the right "
            "reply is obvious or the user already answered questions.")


# What the user travels in, and the word for it.
VEHICLES = {"motorcycle": "rides a motorcycle", "scooter": "rides a scooter or moped", "bicycle": "rides a bicycle",
            "car": "drives a car", "van": "drives a van", "truck": "drives a truck", "bus": "drives a bus or coach",
            "tractor": "drives a tractor or farm machine", "machine": "operates a work machine",
            "boat": "is on a boat", "other": "is travelling"}

EMOJI = {"never": "never uses emoji", "match": "uses emoji only if the other person does",
         "some": "uses the odd emoji", "lots": "uses emoji a lot"}


def rider_view(prof: dict) -> dict:
    """What the user told us about themselves, without the empty fields."""
    p = prof["persona"]
    v = {"name": prof.get("name") or "the user", "vehicle": VEHICLES.get(p.get("vehicle") or "", ""),
         "about": p.get("about", ""), "style": p.get("style", ""),
         "work": p.get("work", ""), "routine": p.get("routine", ""),
         "emoji": EMOJI.get(p.get("emoji") or "", ""), "sign_off": p.get("signoff", ""),
         "never_say": p.get("avoid", "")}
    return {k: s for k, s in v.items() if s}


def person_view(c: dict) -> dict:
    v = {"name": c["match"], "relationship": c.get("relationship", ""), "tone": c.get("tone", ""),
         "notes": c.get("notes", "")}
    return {k: s for k, s in v.items() if s}


def build_user_prompt(req: dict, ride: dict, prof: dict) -> str:
    persona = prof["persona"]
    sender = req.get("sender") or "Someone"
    # People in this chat the user wrote notes about (and where they live,
    # relative to the user), worked out by the caller; else just the notes.
    people = req.get("_people")
    if people is None:
        hay = (sender + " " + (req.get("conversation") or "")).lower()
        people = [person_view(c) for c in persona.get("contacts", [])
                  if c.get("match") and not c.get("blocked") and c["match"].lower() in hay]
    payload = {
        "user": rider_view(prof),
        "how_the_user_writes": req.get("_style") or {},
        "past_replies": req.get("_examples") or [],
        "chat": {
            "app": req.get("app"),
            "conversation": req.get("conversation"),
            "is_group": bool(req.get("is_group")),
            "from": sender,
            "what_the_user_knows_about_them": people,
            "messages_oldest_first": [
                {"from": "(note)", "text": GAP_NOTE, "time": m.get("time")} if m.get("gap") else
                {"from": "User (me)" if m.get("me") else m.get("sender", sender), "text": m.get("text", ""),
                 "time": m.get("time")}
                for m in req.get("messages", [])
            ],
        },
        "trip": ride,
        "user_answered": req.get("answers", []),
        "rejected_replies": req.get("rejected", []),
        "write_a_summary": _new_words(req) > LONG_WORDS,
        "task": task_for(req),
    }
    return "Write the options for the newest message.\n\n" + json.dumps(payload, indent=1, ensure_ascii=False)


def _parse(text: str) -> dict:
    text = text.strip()
    if text.startswith("```"):
        text = text.strip("`")
        text = text[text.find("{"):]
    start, end = text.find("{"), text.rfind("}")
    if start < 0 or end < 0:
        raise AIError(f"no JSON in reply: {text[:200]}")
    data = json.loads(text[start:end + 1])
    opts = []
    for o in data.get("options", []):
        kind = o.get("kind") if o.get("kind") in ("reply", "question") else "reply"
        txt = (o.get("text") or "").strip()
        if not txt:
            continue
        # Questions are answered with the YES / NO buttons, whatever the model says.
        answers = ["Yes", "No"] if kind == "question" else []
        opts.append({"kind": kind, "label": (o.get("label") or txt)[:60], "text": txt,
                     "answers": answers if kind == "question" else []})
    if not opts:
        raise AIError("model returned no options")
    return {"options": opts, "summary": str(data.get("summary") or "").strip()}


# A small context loads far faster than a model's default (55 s -> 9.5 s for
# a 9B model with a 64K default on older 24 GB GPUs). Warm-up and requests must use the
# same value or Ollama reloads the model between them.
OLLAMA_CTX = 8192


async def _ollama(p: dict, system: str, user: str, timeout: float, allow_lan: bool, schema: dict) -> str:
    body = {
        "model": p["model"],
        "messages": [{"role": "system", "content": system}, {"role": "user", "content": user}],
        "stream": False,
        "format": schema,
        "think": False,  # thinking models are far too slow for this
        "keep_alive": "60m",
        "options": {"temperature": 0.6, "num_ctx": OLLAMA_CTX},
    }
    async with netguard.client(allow_lan, timeout=timeout) as c:
        r = await c.post(p["base_url"].rstrip("/") + "/api/chat", json=body)
        if r.status_code == 400 and "think" in r.text:
            body.pop("think")  # model doesn't support the switch
            r = await c.post(p["base_url"].rstrip("/") + "/api/chat", json=body)
        r.raise_for_status()
        return r.json()["message"]["content"]


async def _anthropic(p: dict, system: str, user: str, timeout: float, allow_lan: bool, schema: dict) -> str:
    client = anthropic.AsyncAnthropic(api_key=p.get("api_key") or None, timeout=timeout, max_retries=0)
    resp = await client.beta.messages.create(
        model=p["model"] or "claude-opus-5-5",
        max_tokens=4000,
        system=system,
        messages=[{"role": "user", "content": user}],
        output_config={"effort": p.get("effort") or "low",
                       "format": {"type": "json_schema", "schema": schema}},
        betas=["server-side-fallback-2026-07-01"],
        fallbacks="default",
    )
    if resp.stop_reason == "refusal":
        raise AIError("Claude declined this request")
    return "".join(b.text for b in resp.content if b.type == "text")


async def _openai(p: dict, system: str, user: str, timeout: float, allow_lan: bool, schema: dict) -> str:
    headers = {"Content-Type": "application/json"}
    if p.get("api_key"):
        headers["Authorization"] = f"Bearer {p['api_key']}"
    body = {
        "model": p["model"],
        "messages": [{"role": "system", "content": system}, {"role": "user", "content": user}],
        "response_format": {"type": "json_object"},
        "temperature": 0.6,
    }
    async with netguard.client(allow_lan, timeout=timeout) as c:
        r = await c.post(p["base_url"].rstrip("/") + "/chat/completions", json=body, headers=headers)
        if r.status_code == 400 and "response_format" in r.text:
            body.pop("response_format")
            r = await c.post(p["base_url"].rstrip("/") + "/chat/completions", json=body, headers=headers)
        if r.status_code >= 400:
            raise AIError(f"{r.status_code}: {r.text[:300]}")
        return r.json()["choices"][0]["message"]["content"]


_CLOCK = re.compile(r"\b\d{1,2}:\d{2}\b|\b\d{1,2}\s?(am|pm)\b|\b(by|around|at|before|after)\s+\d{1,2}\b", re.I)
_DURATION = re.compile(r"\b\d+\s?(min|mins|minutes|hours?|hrs?)\b", re.I)


def _drop_made_up_times(out: dict, ride: dict) -> dict:
    """Small models like to invent ETAs. With no route time in the ride
    context, replies that promise a time or duration are dropped. Times that
    come from the calendar (event times, arrival at an event) are allowed, and
    durations are allowed when there's a road time to an event."""
    if "minutes_to_home_by_road" in ride or (ride.get("navigation") or {}).get("minutes_left") is not None:
        return out
    events = ride.get("calendar") or []
    known = " ".join(f"{e.get('when', '')} {e.get('would_arrive', '')}" for e in events)
    clocks = set().union(*(_hm(m) for m in re.findall(r"\b\d{1,2}:\d{2}\b", known)))
    routed = any("minutes_by_road" in e for e in events)

    def made_up(text: str) -> bool:
        done = 0
        for m in _CLOCK.finditer(text):
            if m.start() < done:
                continue  # "24pm" inside "6:24pm", already checked
            # Read past the match so "at 6:24pm" is one time, not "at 6".
            t = re.match(r"\D*\d{1,2}(?::\d{2})?\s?(?:am|pm)?", text[m.start():], re.I)
            done = m.start() + len(t.group(0))
            if not (_hm(t.group(0)) & clocks):
                return True
        return bool(_DURATION.search(text)) and not routed

    keep = [o for o in out["options"] if o["kind"] == "question" or not made_up(o["text"])]
    if any(o["kind"] == "reply" for o in keep):
        out["options"] = keep
    return out


def _fit_stage(out: dict, req: dict) -> dict:
    """Hold the model to the task, since small models drift: the first round and
    must_reply get replies only; otherwise one question or replies, not a mix.
    Replies the user already turned down are dropped."""
    stage = req.get("stage")
    if stage not in ("first", "next"):
        return out
    turned_down = {_norm(t) for t in req.get("rejected", [])}
    answered = {_norm(a.get("question")) for a in req.get("answers", [])}
    replies = [o for o in out["options"] if o["kind"] == "reply" and _norm(o["text"]) not in turned_down]
    questions = [o for o in out["options"] if o["kind"] == "question" and _norm(o["text"]) not in answered]
    if not replies and not questions and out["options"]:
        raise Repeat("only turned-down replies or answered questions")
    if stage == "next" and not req.get("must_reply") and questions and len(replies) < 2:
        out["options"] = questions[:1]   # it wants to ask
    elif replies:
        out["options"] = replies[:2]
    elif questions and not req.get("must_reply"):
        out["options"] = questions[:1]
    else:
        raise Repeat("no new replies")
    return out


class Repeat(AIError):
    """The model only repeated what the user already turned down or answered."""


def _norm(s) -> str:
    """For spotting repeats: lower case, letters and digits only."""
    return re.sub(r"[^a-z0-9]+", " ", str(s or "").lower()).strip()


def _hm(s: str) -> set[str]:
    """'3:30pm', '15:30', 'at 3', '3 pm' -> the clock times it could mean
    ({'15:30'}, {'03:00', '15:00'}), to check a reply against the calendar."""
    m = re.search(r"(\d{1,2})(?::(\d{2}))?\s?(am|pm)?", s, re.I)
    if not m:
        return {s}
    h, mi, ap = int(m.group(1)), int(m.group(2) or 0), (m.group(3) or "").lower()
    if ap == "pm" and h < 12:
        h += 12
    if ap == "am" and h == 12:
        h = 0
    if ap or h >= 12:
        return {f"{h:02d}:{mi:02d}"}
    return {f"{h:02d}:{mi:02d}", f"{h + 12:02d}:{mi:02d}"}


CALLERS = {"ollama": _ollama, "anthropic": _anthropic, "openai": _openai}


async def run_provider(p: dict, system: str, user: str, timeout: float, allow_lan: bool) -> dict:
    caller = CALLERS.get(p.get("type"))
    if not caller:
        raise AIError(f"unknown provider type {p.get('type')}")
    t0 = time.monotonic()
    raw = await caller(p, system, user, timeout, allow_lan, OPTIONS_SCHEMA)
    out = _parse(raw)
    out["provider"] = p.get("name") or p.get("id")
    out["seconds"] = round(time.monotonic() - t0, 2)
    return out


def connections(cfg: dict, prof: dict, use: str | None = None) -> tuple[dict, bool]:
    """Which AI settings this user's replies come from: the system's or
    their own. Returns (ai settings, may use LAN addresses)."""
    use = use or prof["ai"].get("mode", "system")
    if use == "own":
        return prof["ai"], prof["admin"]["allow_lan"]
    if not prof["admin"].get("allow_system_ai", True):
        raise AIError("you can't use the system's AI; set up your own on your settings page")
    return cfg["ai"], True  # the admin's own connections


async def suggest(cfg: dict, prof: dict, req: dict, ride: dict, provider_id: str | None = None,
                  use: str | None = None) -> dict:
    ai, allow_lan = connections(cfg, prof, use)
    providers = {p["id"]: p for p in ai.get("providers", [])}
    order = [provider_id] if provider_id else [ai.get("primary"), ai.get("fallback")]
    order = [i for i in dict.fromkeys(order) if i and i in providers]
    if not order:
        raise AIError("no AI connection set up yet")
    system = SYSTEM_PROMPT.format(count=prof["replies"]["count"], language=prof["replies"]["language"])
    user = build_user_prompt(req, ride, prof)
    errors = []
    for pid in order:
        try:
            out = await run_provider(providers[pid], system, user, float(ai.get("timeout_s") or 15), allow_lan)
            if _new_words(req) <= LONG_WORDS:
                out["summary"] = ""  # short: the phone reads it as is
            out["_system"], out["_prompt"] = system, user  # kept with the round, for training
            try:
                return _fit_stage(_drop_made_up_times(out, ride), req)
            except Repeat as e:
                # Small models repeat themselves (a turned-down reply, a question
                # already answered). Once more, this time demanding new replies.
                log.info("retrying %s: %s", pid, e)
                again = {**req, "must_reply": True}
                out = await run_provider(providers[pid], system, build_user_prompt(again, ride, prof),
                                         float(ai.get("timeout_s") or 15), allow_lan)
                if _new_words(req) <= LONG_WORDS:
                    out["summary"] = ""
                out["_system"], out["_prompt"] = system, user
                return _fit_stage(_drop_made_up_times(out, ride), again)
        except Exception as e:  # try the fallback
            log.warning("provider %s failed: %r", pid, e)
            errors.append(f"{providers[pid].get('name') or pid}: {type(e).__name__}: {e}")
    raise AIError("; ".join(errors))


async def write_style(cfg: dict, prof: dict, who: str, items: list[dict]) -> str:
    """Short notes on how the user writes (to one person, or overall), from
    replies they really sent. Uses the user's primary AI, then the fallback."""
    ai, allow_lan = connections(cfg, prof)
    providers = {p["id"]: p for p in ai.get("providers", [])}
    user = json.dumps({"chat": "all of the user's chats" if who == "*" else who, "replies": items},
                      indent=1, ensure_ascii=False)
    for pid in [i for i in dict.fromkeys([ai.get("primary"), ai.get("fallback")]) if i in providers]:
        p = providers[pid]
        try:
            raw = await CALLERS[p["type"]](p, STYLE_PROMPT, user, 60.0, allow_lan, STYLE_SCHEMA)
            s = raw.strip()
            notes = json.loads(s[s.find("{"):s.rfind("}") + 1]).get("notes", "")
            if notes:
                return str(notes)
        except Exception as e:
            log.warning("style notes via %s failed: %r", pid, e)
    raise AIError("no AI could write style notes")


async def ask_json(cfg: dict, prof: dict, system: str, user: str, schema: dict, timeout: float = 90.0) -> dict:
    """Any other JSON task (e.g. planning a trip) through the user's primary
    AI, then the fallback. Returns the parsed object."""
    ai, allow_lan = connections(cfg, prof)
    providers = {p["id"]: p for p in ai.get("providers", [])}
    order = [i for i in dict.fromkeys([ai.get("primary"), ai.get("fallback")]) if i and i in providers]
    if not order:
        raise AIError("no AI connection set up yet")
    errors = []
    for pid in order:
        p = providers[pid]
        try:
            raw = (await CALLERS[p["type"]](p, system, user, max(timeout, float(ai.get("timeout_s") or 15)),
                                            allow_lan, schema)).strip()
            if raw.startswith("```"):
                raw = raw.strip("`")
            data = json.loads(raw[raw.find("{"):raw.rfind("}") + 1])
            if isinstance(data, dict):
                return data
            raise AIError("not a JSON object")
        except Exception as e:
            log.warning("JSON task via %s failed: %r", pid, e)
            errors.append(f"{p.get('name') or pid}: {type(e).__name__}: {e}")
    raise AIError("; ".join(errors))


async def warm(cfg: dict, prof: dict) -> None:
    """Load the Ollama model(s) this user's replies will use."""
    try:
        ai, allow_lan = connections(cfg, prof)
    except AIError:
        return
    for pid in (ai.get("primary"), ai.get("fallback")):
        p = next((x for x in ai.get("providers", []) if x["id"] == pid), None)
        if p and p.get("type") == "ollama":
            try:
                async with netguard.client(allow_lan, timeout=120) as c:
                    await c.post(p["base_url"].rstrip("/") + "/api/generate",
                                 json={"model": p["model"], "keep_alive": "60m",
                                       "options": {"num_ctx": OLLAMA_CTX}})
                log.info("warmed %s", p["model"])
            except Exception as e:
                log.warning("warm-up of %s failed: %r", p["model"], e)
