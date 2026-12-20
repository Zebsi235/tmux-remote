#!/usr/bin/env python3
"""Host side of Tmux Remote's spoken replies, as two Claude Code hooks.

  tmuxremote_voice.py prompt   UserPromptSubmit: when the phone is listening to this tmux
                               session, ask Claude for a short spoken line before it starts
                               working and one at the end of its reply. It also leaves a
                               small watcher behind that passes the first line ("okay, I'll
                               look at that") on as soon as Claude has written it, so the
                               listener is not left waiting in silence while the work runs.
  tmuxremote_voice.py stop     Stop: take the closing line from the reply.
  tmuxremote_voice.py say SID TEXT
                               Append a spoken line by hand (for a session without the hooks),
                               with the same locking and rotation as the hooks.

Spoken lines are appended to ~/.cache/tmuxremote/say.log, where the app picks them up.

The phone marks a session as "listening" by writing the current time into the tmux session
option @tmuxremote_voice every few seconds. Without a fresh mark both hooks do nothing, so they
are safe to install for every session. They never fail a turn: any error ends quietly.

The wording Claude gets is in ~/.config/tmuxremote/voice_prompt.txt when that file exists.
"""
import fcntl
import json
import os
import re
import subprocess
import sys
import time

MARK = "\U0001F50A"  # the speaker sign that starts the spoken line
FRESH_SECONDS = 180
LOG = os.path.expanduser("~/.cache/tmuxremote/say.log")
PROMPT_FILE = os.path.expanduser("~/.config/tmuxremote/voice_prompt.txt")
KEEP_LINES = 200
TURN = "@tmuxremote_voice_turn"  # set while a spoken turn runs, to a value of its own per turn
SAID = "@tmuxremote_voice_said"  # the opening line already spoken in this turn
WATCH_SECONDS = 180  # how long the watcher waits for the opening line

DEFAULT_PROMPT = f"""The user is listening on their phone: only lines that start with {MARK} are read out to them, the rest stays on the screen. Their message was dictated, so expect wrong or missing words and go by the likely meaning.

If the answer needs tools or more than a moment, first write one line that starts with {MARK} before anything else: a few natural words that show you understood and what you will do now, like "Okay, I'll look at the build log." It is spoken at once, so they know you are on it. Skip it when you can answer straight away.

Do the work as usual. Then end your reply with one line that starts with {MARK} and holds what you would say out loud to a colleague sitting next to you:
- one to three short sentences in plain words, in the language they spoke
- the outcome first, then the one thing you need from them, if anything
- no code, file paths, commands, lists, tables or symbols; say numbers only when they matter
- for small talk or a quick question, the {MARK} line is simply your answer, like in a conversation
Do not explain these lines or mention that they are read out."""


def tmux(*args):
    try:
        r = subprocess.run(["tmux", *args], capture_output=True, text=True, timeout=3)
        return r.stdout.strip() if r.returncode == 0 else ""
    except Exception:
        return ""


def session_id():
    pane = os.environ.get("TMUX_PANE")
    if pane:
        return tmux("display-message", "-p", "-t", pane, "#{session_id}")
    # Not started inside tmux (a session that was moved to the background and is only shown
    # in a pane): only when exactly one session is listened to by the phone is it clear where
    # the reply belongs. With several, a guess could speak one session's reply into another's
    # call, so nothing is said.
    fresh = []
    for line in tmux("list-sessions", "-F", "#{session_id} #{@tmuxremote_voice}").splitlines():
        sid, _, stamp = line.partition(" ")
        if stamp.isdigit() and abs(time.time() - int(stamp)) < FRESH_SECONDS:
            fresh.append(sid)
    return fresh[0] if len(fresh) == 1 else ""


def listening(sid):
    stamp = tmux("show-options", "-t", sid, "-qv", "@tmuxremote_voice")
    return stamp.isdigit() and abs(time.time() - int(stamp)) < FRESH_SECONDS


def last_reply_from_transcript(path):
    """Text of the assistant's messages after the last thing the user typed."""
    texts = []
    try:
        with open(path, encoding="utf-8", errors="replace") as f:
            for line in f:
                try:
                    e = json.loads(line)
                except ValueError:
                    continue
                msg = e.get("message") or {}
                content = msg.get("content")
                if e.get("type") == "user":
                    typed = isinstance(content, str) or any(
                        isinstance(b, dict) and b.get("type") == "text" for b in (content or []))
                    if typed and not e.get("isMeta"):
                        texts = []
                elif e.get("type") == "assistant" and isinstance(content, list):
                    texts += [b.get("text", "") for b in content if isinstance(b, dict) and b.get("type") == "text"]
    except OSError:
        return ""
    return "\n".join(t for t in texts if t)


def for_the_ear(text):
    """Plain words only: no markdown signs, links or leftover symbols."""
    text = re.sub(r"`([^`]*)`", r"\1", text)
    text = re.sub(r"\[([^\]]*)\]\([^)]*\)", r"\1", text)
    text = re.sub(r"https?://\S+", "a link", text)
    text = re.sub(r"[*_#>|]+", " ", text)
    return re.sub(r"\s+", " ", text).strip()


def spoken_part(reply):
    """What follows the last speaker sign; without one, the first two sentences."""
    i = reply.rfind(MARK)
    if i >= 0:
        return for_the_ear(reply[i + len(MARK):])[:600], True
    plain = for_the_ear(re.sub(r"```.*?```", " ", reply, flags=re.S))
    parts = re.split(r"(?<=[.!?])\s+", plain)
    return " ".join(parts[:2])[:240], False


def opening_line(reply):
    """The spoken line a reply starts with, said before the work begins."""
    for line in reply.splitlines():
        line = line.strip()
        if line.startswith(MARK):
            return for_the_ear(line[len(MARK):])[:240]
        if line:
            return ""
    return ""


def first_text_since(path, offset):
    """The first text Claude wrote into the transcript after byte offset, or None while there is none."""
    try:
        with open(path, "rb") as f:
            f.seek(offset)
            new = f.read()
    except OSError:
        return None
    for raw in new.split(b"\n")[:-1]:  # the last piece may be a line still being written
        try:
            e = json.loads(raw)
        except ValueError:
            continue
        content = (e.get("message") or {}).get("content")
        if e.get("type") == "assistant" and isinstance(content, list):
            for b in content:
                if isinstance(b, dict) and b.get("type") == "text" and b.get("text", "").strip():
                    return b["text"]
    return None


def watch(path, sid, turn, offset):
    """Runs beside the turn: speak the reply's opening line as soon as it is in the transcript."""
    end = time.time() + WATCH_SECONDS
    while time.time() < end:
        time.sleep(0.3)
        if tmux("show-options", "-t", sid, "-qv", TURN) != turn:
            return  # the turn is over, or a new one began
        text = first_text_since(path, offset)
        if text is None:
            continue
        line = opening_line(text)
        if line:
            tmux("set-option", "-t", sid, SAID, line)
            append(sid, line)
        return


def append(sid, text):
    """Add one line. Writers take a lock, so two hooks never interleave or lose a line. When the
    log is long it is replaced by a shorter copy under a new file id: the app sees the new id,
    reads the copy and goes on after the last line it had read, so the newest reply is kept."""
    os.makedirs(os.path.dirname(LOG), exist_ok=True)
    text = " ".join(text.split())  # one line: a tab or newline would break the log's format
    line = f"{int(time.time())}\t{sid}\t{text}\n"
    with open(LOG + ".lock", "a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        try:
            with open(LOG, encoding="utf-8") as f:
                old = f.readlines()
        except OSError:
            old = []
        if len(old) > KEEP_LINES * 2:
            tmp = f"{LOG}.{os.getpid()}.tmp"
            with open(tmp, "w", encoding="utf-8") as f:
                f.writelines(old[-KEEP_LINES:] + [line])
            os.replace(tmp, LOG)
        else:
            with open(LOG, "a", encoding="utf-8") as f:
                f.write(line)


def main():
    mode = sys.argv[1] if len(sys.argv) > 1 else ""
    if mode == "watch":
        watch(sys.argv[2], sys.argv[3], sys.argv[4], int(sys.argv[5]))
        return
    if mode == "say":
        if len(sys.argv) >= 4 and sys.argv[3].strip():
            append(sys.argv[2], for_the_ear(" ".join(sys.argv[3:])))
        return
    try:
        data = json.load(sys.stdin)
    except ValueError:
        data = {}
    sid = session_id()
    if not sid:
        return

    if mode == "prompt":
        tmux("set-option", "-t", sid, "-u", SAID)
        if not listening(sid):
            tmux("set-option", "-t", sid, "-u", TURN)
            return
        turn = str(time.time_ns())
        tmux("set-option", "-t", sid, TURN, turn)
        path = data.get("transcript_path") or ""
        if path:
            try:
                offset = os.path.getsize(path)
            except OSError:
                offset = 0
            subprocess.Popen([sys.executable, os.path.abspath(__file__), "watch", path, sid, turn, str(offset)],
                             stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                             start_new_session=True)
        try:
            with open(PROMPT_FILE, encoding="utf-8") as f:
                prompt = f.read().strip() or DEFAULT_PROMPT
        except OSError:
            prompt = DEFAULT_PROMPT
        print(json.dumps({"hookSpecificOutput": {"hookEventName": "UserPromptSubmit", "additionalContext": prompt}}))

    elif mode == "stop":
        if not tmux("show-options", "-t", sid, "-qv", TURN):
            return
        said = tmux("show-options", "-t", sid, "-qv", SAID)
        tmux("set-option", "-t", sid, "-u", TURN)
        tmux("set-option", "-t", sid, "-u", SAID)
        reply = data.get("last_assistant_message") or ""
        if not isinstance(reply, str) or not reply:
            reply = last_reply_from_transcript(data.get("transcript_path") or "")
        text, _ = spoken_part(reply)
        if text and text != said:
            append(sid, text)


if __name__ == "__main__":
    try:
        main()
    except Exception:
        pass
    sys.exit(0)
