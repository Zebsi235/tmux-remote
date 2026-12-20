package com.zebsi.tmuxremote

import java.io.ByteArrayOutputStream
import java.util.Base64

/**
 * The shell and tmux command texts the app sends to the host, and the parsers for their output.
 * No Android classes in here, so the test in src/test can run them against a real host.
 */
object TmuxScripts {

    const val MARK = "TMUXREMOTE_TTY="
    private const val PATH_FIX = "PATH=\"\$PATH:/usr/local/bin:/opt/homebrew/bin\"; export PATH; "

    const val PROBE = "command -v tmux >/dev/null 2>&1 || exit 127; tmux show-options -gv prefix 2>/dev/null; exit 0"
    const val LIST_NAMES = "tmux list-sessions -F '#{session_name}' 2>/dev/null"
    /**
     * Field separator of [STATE]. Not a tab: tmux in a POSIX (non UTF-8) locale prints tabs in
     * formats as underscores, and the session list then came back unreadable.
     */
    const val SEP = "|:|"
    const val STATE =
        "printf 'T|:|%s\\n' \"\$(date +%s)\"; " +
            "tmux list-sessions -F 'S|:|#{session_id}|:|#{session_windows}|:|#{session_name}' \\; " +
            "list-clients -F 'C|:|#{client_tty}|:|#{session_id}' \\; " +
            "list-windows -a -F 'W|:|#{session_id}|:|#{window_index}|:|#{window_active}|:|#{pane_in_mode}|:|#{window_activity}|:|#{window_bell_flag}|:|#{pane_id}|:|#{window_name}'"

    fun q(s: String) = "'" + s.replace("'", "'\\''") + "'"

    /** Run through /bin/sh whatever the login shell is, with common tmux install paths added. */
    fun wrap(script: String) = "exec sh -c " + q(PATH_FIX + script)

    /** The command of the main channel: report the tty, then become the tmux client. */
    fun attach(session: String) = "echo $MARK\$(tty); exec tmux -u new-session -A -s ${q(session)}"

    /** Sets `$sid` to the session our client (by tty) shows right now; stops when it is gone. */
    fun clientSid(tty: String) =
        "t=${q(tty)}; sid=\$(tmux list-clients -F '#{client_tty} #{session_id}' | awk -v t=\"\$t\" '\$1==t{print \$2}'); [ -n \"\$sid\" ] || exit 0; "

    fun switchTo(tty: String, target: String) = "tmux switch-client -c ${q(tty)} -t ${q(target)}"

    fun newSession(tty: String, name: String): String {
        val named = if (name.isBlank()) "" else " -s ${q(name.trim())}"
        return "id=\$(tmux new-session -d -P -F '#{session_id}'$named) && tmux switch-client -c ${q(tty)} -t \"\$id\""
    }

    fun rename(sessionId: String, name: String) = "tmux rename-session -t ${q(sessionId)} ${q(name.trim())}"

    fun kill(sessionId: String) = "tmux kill-session -t ${q(sessionId)}"

    fun switchThenKill(tty: String, otherId: String, sessionId: String) =
        "tmux switch-client -c ${q(tty)} -t ${q(otherId)} \\; kill-session -t ${q(sessionId)}"

    fun newWindow(tty: String) = clientSid(tty) + "tmux new-window -t \"\$sid:\""

    /**
     * Sets `$sid` to the session the phone listens to: the call's own session when [target] is
     * given, otherwise the session our client (by tty) shows right now.
     */
    private fun listenSid(tty: String, target: String?) =
        if (target != null) "sid=${q(target)}; " else clientSid(tty)

    /**
     * Spoken replies. Marks the session as "the phone is listening" (the host hook
     * tools/host/tmuxremote_voice.py looks at that mark), prints the size and file id of the say
     * log, then what the phone has not read yet:
     * - first look ([SayCursor.offset] < 0): the last lines, to show (not speak) the latest reply;
     * - the log was replaced (new file id, the hook rotates it that way) or got shorter: all of it,
     *   and [parseSay] finds the place by the last line it read;
     * - otherwise what was added after the byte offset.
     */
    fun sayPoll(tty: String, target: String?, cursor: SayCursor): String {
        val o = cursor.offset
        val body = when {
            o < 0 -> "[ -f \"\$f\" ] && tail -n 30 \"\$f\"; true"
            else -> "if [ \"\$i\" != ${q(cursor.fileId)} ] || [ \"\$n\" -lt $o ]; then [ -f \"\$f\" ] && cat \"\$f\"; " +
                "elif [ \"\$n\" -gt $o ]; then tail -c +${o + 1} \"\$f\"; fi; true"
        }
        return listenSid(tty, target) + "tmux set-option -t \"\$sid\" @tmuxremote_voice \"\$(date +%s)\"; " +
            "f=\"\$HOME/.cache/tmuxremote/say.log\"; n=0; i=-; " +
            "if [ -f \"\$f\" ]; then n=\$(wc -c < \"\$f\" | tr -d ' '); i=\$(ls -di \"\$f\" | awk '{print \$1}'); fi; " +
            "printf 'Z\\t%s\\t%s\\n' \"\$n\" \"\$i\"; " + body
    }

    /** The phone stopped listening to the session. */
    fun sayOff(tty: String, target: String? = null) = listenSid(tty, target) + "tmux set-option -t \"\$sid\" -u @tmuxremote_voice"

    class Said(val stamp: String, val sessionId: String, val text: String, val raw: String = "$stamp\t$sessionId\t$text")

    /** Where the phone is in the say log of one host. [recent] holds the last lines taken, to never take one twice. */
    data class SayCursor(val offset: Long = -1, val fileId: String = "", val lastLine: String = "", val recent: List<String> = emptyList())

    /** [said]: new lines to speak. [history]: lines that were already there on the first look (shown, not spoken). */
    class SayResult(val cursor: SayCursor, val said: List<Said>, val history: List<Said> = emptyList()) {
        val offset: Long get() = cursor.offset
    }

    private fun parseLine(line: String): Said? {
        val f = line.split('\t', limit = 3)
        return if (f.size == 3 && f[2].isNotBlank()) Said(f[0], f[1], f[2].trim(), line) else null
    }

    /**
     * Reads the answer of [sayPoll]. Only complete lines count. A log that was replaced or got
     * shorter is searched for the last line read before; what follows it is new. If that line is
     * gone too, lines at least as new as it (by time stamp) count, at most three.
     */
    fun parseSay(out: String, cursor: SayCursor): SayResult {
        val first = out.substringBefore('\n')
        if (!first.startsWith("Z\t")) return SayResult(cursor, emptyList())
        val head = first.removePrefix("Z\t").split('\t')
        val size = head[0].trim().toLongOrNull() ?: return SayResult(cursor, emptyList())
        val fileId = head.getOrNull(1)?.trim() ?: ""
        val body = out.substringAfter('\n', "")
        val end = body.lastIndexOf('\n')
        val whole = if (end < 0) "" else body.substring(0, end + 1)
        val lines = whole.split('\n').dropLast(1)
        val bytes = whole.toByteArray(Charsets.UTF_8).size.toLong()
        fun remember(c: SayCursor, taken: List<String>): SayCursor {
            if (taken.isEmpty()) return c
            return c.copy(lastLine = taken.last(), recent = (c.recent + taken).takeLast(64))
        }
        if (cursor.offset < 0) {
            val history = lines.mapNotNull(::parseLine)
            return SayResult(remember(SayCursor(size, fileId), lines), emptyList(), history)
        }
        val replaced = fileId != cursor.fileId || size < cursor.offset
        val fresh: List<String>
        val offset: Long
        if (replaced) {
            offset = bytes
            val at = if (cursor.lastLine.isEmpty()) -1 else lines.lastIndexOf(cursor.lastLine)
            fresh = if (at >= 0) lines.drop(at + 1) else {
                // Nothing read before (the log did not exist at the first look): all is new.
                val since = if (cursor.lastLine.isEmpty()) Long.MIN_VALUE else parseLine(cursor.lastLine)?.stamp?.toLongOrNull() ?: Long.MAX_VALUE
                lines.filter { (parseLine(it)?.stamp?.toLongOrNull() ?: -1) >= since }.takeLast(3)
            }
        } else {
            offset = cursor.offset + bytes
            fresh = lines
        }
        val taken = fresh.filter { it !in cursor.recent }
        val next = remember(cursor.copy(offset = offset, fileId = fileId), taken)
        return SayResult(next, taken.mapNotNull(::parseLine))
    }

    /**
     * Where a call goes, asked from tmux at the moment it starts: the session's id, when it was
     * made (ids repeat after a tmux server restart, this does not) and its active pane now.
     */
    fun callTarget(sessionId: String) = "tmux display-message -p -t ${q(sessionId)} '#{session_id} #{session_created} #{pane_id}'"

    /** The answer of [callTarget]: (session id, created, pane id), or null. */
    fun parseCallTarget(out: String): Triple<String, String, String>? {
        val f = out.trim().split(' ')
        return if (f.size == 3 && f[0].startsWith("$") && f[2].startsWith("%") && f[1].isNotEmpty()) Triple(f[0], f[1], f[2]) else null
    }

    /**
     * Types a call's message into its own pane and presses Enter, whatever the terminal on the
     * phone shows. Exits 3 without typing when the pane is gone or no longer in [sessionId].
     * The short pause keeps programs that tell typing from pasting by speed from taking Enter
     * as part of the text.
     */
    fun submit(sessionId: String, created: String, paneId: String, text: String) =
        "p=${q(paneId)}; s=${q(sessionId)}; c=${q(created)}; " +
            "tmux list-panes -a -F '#{pane_id} #{session_id} #{session_created}' | grep -qxF \"\$p \$s \$c\" || exit 3; " +
            "tmux send-keys -t \"\$p\" -l -- ${q(text)} && sleep 0.3 && tmux send-keys -t \"\$p\" Enter"

    fun cancelCopyMode(tty: String) = clientSid(tty) + "tmux send-keys -t \"\$sid:\" -X cancel"

    /**
     * Programs that draw full-screen, take no mouse events and ignore arrow keys for scrolling,
     * but page with PgUp/PgDn. Matched against the start of tmux's pane_current_command.
     */
    val PAGE_KEY_PROGRAMS = listOf("codex")

    /**
     * Scroll the pane the client looks at by [rowsDown] lines (negative = back in history).
     * Plain pane: tmux copy mode, which ends by itself at the bottom (-e).
     * Full-screen program: wheel events if it asked for the mouse; PgUp/PgDn for the programs in
     * [PAGE_KEY_PROGRAMS] (one page per 60 % of the pane height dragged, the rest is remembered
     * in a pane option between calls); arrow keys for everything else.
     */
    fun scroll(tty: String, rowsDown: Int): String {
        val n = minOf(kotlin.math.abs(rowsDown), 300)
        val d = if (rowsDown < 0) "up" else "down"
        val pagers = PAGE_KEY_PROGRAMS.joinToString("|") { "$it*" }
        return clientSid(tty) + "n=$n; d=$d; " +
            "set -- \$(tmux display-message -p -t \"\$sid:\" '#{pane_in_mode} #{alternate_on} #{mouse_any_flag} #{mouse_sgr_flag} #{pane_height} #{pane_current_command}'); " +
            "if [ \"\$1\" != 1 ] && [ \"\$2\" = 1 ]; then " +
            "if [ \"\$3\" = 1 ] && [ \"\$4\" = 1 ]; then " +
            "if [ \$d = up ]; then b=34; else b=35; fi; " +
            "tmux send-keys -t \"\$sid:\" -N \$n -H 1b 5b 3c 36 \$b 3b 31 3b 31 4d; " +
            "else case \"\$6\" in $pagers) " +
            "step=\$((\$5*6/10)); [ \$step -ge 4 ] || step=4; " +
            "acc=\$(tmux show-options -p -q -v -t \"\$sid:\" @tmuxremote_scroll 2>/dev/null); acc=\${acc:-0}; " +
            "if [ \$d = up ]; then acc=\$((acc-n)); else acc=\$((acc+n)); fi; " +
            "p=\$((acc/step)); acc=\$((acc-p*step)); " +
            "tmux set-option -p -t \"\$sid:\" @tmuxremote_scroll \$acc 2>/dev/null; " +
            "if [ \$p -lt 0 ]; then tmux send-keys -t \"\$sid:\" -N \$((0-p)) PageUp; " +
            "elif [ \$p -gt 0 ]; then tmux send-keys -t \"\$sid:\" -N \$p PageDown; fi ;; " +
            "*) if [ \$d = up ]; then k=Up; else k=Down; fi; tmux send-keys -t \"\$sid:\" -N \$n \$k ;; esac; fi; " +
            "elif [ \$d = up ]; then tmux copy-mode -e -t \"\$sid:\" \\; send-keys -t \"\$sid:\" -X -N \$n scroll-up; " +
            "elif [ \"\$1\" = 1 ]; then tmux send-keys -t \"\$sid:\" -X -N \$n scroll-down; fi"
    }

    fun parseState(out: String, tty: String): TmuxState {
        val sessions = ArrayList<TmuxSession>()
        val windows = ArrayList<TmuxWindow>()
        var current: String? = null
        var hostTime = 0L
        var malformed = false
        for (line in out.lines()) {
            if (line.isBlank()) continue
            val kind = line.substringBefore(SEP)
            fun fields(n: Int) = line.split(SEP, limit = n)
            when (kind) {
                "S" -> {
                    val f = fields(4)
                    if (f.size == 4) sessions.add(TmuxSession(f[1], f[3], f[2].toIntOrNull() ?: 1)) else malformed = true
                }
                "C" -> {
                    val f = fields(3)
                    if (f.size == 3 && f[1] == tty) current = f[2]
                }
                "T" -> hostTime = fields(2).getOrNull(1)?.trim()?.toLongOrNull() ?: 0L
                "W" -> {
                    val f = fields(9)
                    if (f.size == 9) windows.add(
                        TmuxWindow(f[1], f[2].toIntOrNull() ?: 0, f[8], f[3] == "1", f[4] == "1",
                            f[5].toLongOrNull() ?: 0L, f[6] == "1", f[7])
                    ) else malformed = true
                }
                // A line of the list without our separator: tmux printed it in a way we cannot read.
                else -> if (line.startsWith("S") || line.startsWith("W")) malformed = true
            }
        }
        sessions.sortWith(compareBy(NATURAL) { it.name })
        return TmuxState(sessions, windows, current, hostTime, malformed)
    }

    /** The byte of a "C-b" style prefix; anything else keeps the tmux default (Ctrl-b). */
    fun parsePrefix(p: String): Int {
        val m = Regex("^C-([a-zA-Z\\[\\]\\\\^_@ ])$").find(p) ?: return 2
        val ch = m.groupValues[1][0]
        return if (ch == ' ' || ch == '@') 0 else ch.uppercaseChar().code and 0x1f
    }

    /** The authorized_keys line for a raw 32-byte ed25519 public key. */
    fun ed25519PublicKeyLine(pub: ByteArray, comment: String): String {
        val blob = ByteArrayOutputStream()
        fun putString(b: ByteArray) {
            blob.write(byteArrayOf((b.size ushr 24).toByte(), (b.size ushr 16).toByte(), (b.size ushr 8).toByte(), b.size.toByte()))
            blob.write(b)
        }
        putString("ssh-ed25519".toByteArray())
        putString(pub)
        return "ssh-ed25519 " + Base64.getEncoder().encodeToString(blob.toByteArray()) + " " + comment
    }

    /** Sorts "2-hw" before "10-x" and ignores case. */
    val NATURAL = Comparator<String> { a, b ->
        val ra = Regex("\\d+|\\D+").findAll(a).map { it.value }.toList()
        val rb = Regex("\\d+|\\D+").findAll(b).map { it.value }.toList()
        for (i in 0 until minOf(ra.size, rb.size)) {
            val x = ra[i]
            val y = rb[i]
            val nx = x.toBigIntegerOrNull()
            val ny = y.toBigIntegerOrNull()
            val cmp = if (nx != null && ny != null) nx.compareTo(ny) else x.compareTo(y, ignoreCase = true)
            if (cmp != 0) return@Comparator cmp
        }
        ra.size - rb.size
    }
}
