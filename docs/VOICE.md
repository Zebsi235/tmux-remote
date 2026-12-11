# Spoken replies

With "Speak replies" on (⋮ menu), the app reads out one short line per reply of the session on
screen, using the phone's own text-to-speech engine. The long reply stays on the screen.

How it fits together:

1. While the switch is on, the app writes the time into the tmux session option
   `@tmuxremote_voice` of the session on screen every few seconds ("the phone is listening").
2. On the host, a Claude Code `UserPromptSubmit` hook sees that mark and asks Claude for
   lines that start with 🔊 and are written for the ear: a short one before it starts working
   ("Okay, I'll look at the build log") and one at the end of its reply.
3. The same hook leaves a small watcher behind that passes the first line on as soon as
   Claude has written it, so you are not left waiting in silence. A `Stop` hook takes the
   closing line from the finished reply. Both append to `~/.cache/tmuxremote/say.log` (time,
   tmux session id, text).
4. The app reads new lines of that file over its control channel and speaks those of the
   session on screen.

Without a fresh mark both hooks do nothing, so they can be installed for every session.

## Host setup

Copy `tools/host/tmuxremote_voice.py` to the host (needs `python3` and `tmux`) and add to
`~/.claude/settings.json`:

    "hooks": {
      "UserPromptSubmit": [{"hooks": [{"type": "command", "command": "python3 ~/.local/bin/tmuxremote_voice.py prompt"}]}],
      "Stop":             [{"hooks": [{"type": "command", "command": "python3 ~/.local/bin/tmuxremote_voice.py stop"}]}]
    }

Sessions pick the hooks up when they start.

## How Claude talks

The wording Claude gets is the `DEFAULT_PROMPT` in the script. Put your own text into
`~/.config/tmuxremote/voice_prompt.txt` to change it; it is read on every message.

## Answering by voice

With the microphone key on, say your text, pause for a moment and say "send" (or "enter",
"senden", "abschicken") on its own: the app presses Enter and plays a short tone. In the message box the same word
sends the message. The word only counts when it is the whole sentence; inside a sentence it is
typed like any other word. While the phone reads a reply out, dictation ignores what it hears,
so the microphone can stay on for a whole conversation.

## A call with a session

Menu, "Start a call". The microphone keeps listening and replies keep being
spoken while the screen is off and the phone is in a pocket, like a phone call. Speak; after three
seconds of silence what you said is sent by itself (or say "send" to send at once), and the reply is read out. You can talk while a reply is
being read out: the reading stops and you are heard (most reliable with a headset). Say "scratch
that" ("abbrechen") to throw away what you said before it is sent. Say "hang up" ("auflegen") on its own, tap "Hang up" in the
notification, or tap the microphone key to end it. A notification is shown for as long as the
call runs, and the call ends by itself when the terminal screen is closed.

## Limits

- The language follows the dictation language (hold the microphone key). German, and any
  build without a packed voice, is spoken by the phone's own engine (Settings,
  Text-to-speech), which sounds like a machine.
- English can be spoken by a voice packed into the app (a Piper voice, run on the phone by
  sherpa-onnx): build with `TMUXREMOTE_VOICE=en_US-ryan-medium tools/fetch_speech_models.sh`
  first. It makes the APK about 80 MB bigger. The published builds carry no voice, because the
  good Piper voices are trained on data that is not free for every use (ryan: CC BY-NC-SA 4.0).
- It keeps speaking after you leave the app: while "Speak replies" is on the app stays connected in the background (a notification with "Disconnect" shows it). With the screen off it stays awake for half an hour after you left, then only speaks when the phone wakes; for longer, use a call.
- Replies are played like a navigation app's directions: on a phone they go where music goes (car Bluetooth too) and play over it; Android Auto or a car's own system gives them a volume of their own. Menu "Voice volume" (25-300%) sets how loud they are against the music; above 100% the peaks are rounded off instead of clipped. "Music down while speaking" (off by default) turns music down during a reply.
- Echo: menu "Don't listen while speaking" (on by default) makes a call half-duplex: nothing heard while a reply plays counts; when it is over the recogniser starts a fresh sentence and a soft tick says it listens again (menu "Tick when listening again", on by default). Off: talking over a reply stops it (any word with a wired headset, words the reply does not hold otherwise). A sentence heard while a reply plays, or up to 0.5 s after it was heard (0.9 s over Bluetooth; the end is taken from the AudioTrack timestamp), is dropped; so is one within 8 s whose words are mostly the reply's own, and in a call one the recogniser is unsure of (mean word confidence under 0.55: music, road noise). Nothing is sent while a reply still sounds. Each drop is noted in the diary (events.txt).
- If a reply has no 🔊 line, its first two sentences are spoken.
