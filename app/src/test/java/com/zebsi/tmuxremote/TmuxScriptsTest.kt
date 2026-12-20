package com.zebsi.tmuxremote

import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The command texts sent to the host and the parsers for their output. */
class TmuxScriptsTest {

    @Test
    fun pureHelpers() {
        assertEquals(2, TmuxScripts.parsePrefix("C-b"))
        assertEquals(1, TmuxScripts.parsePrefix("C-a"))
        assertEquals(0, TmuxScripts.parsePrefix("C-Space".replace("Space", " ")))
        assertEquals(2, TmuxScripts.parsePrefix("M-x"))
        assertEquals("'it'\\''s'", TmuxScripts.q("it's"))
        assertEquals(listOf("0-overview", "1-fw", "2-hw", "10-x", "13", "zeta"),
            listOf("zeta", "10-x", "13", "2-hw", "0-overview", "1-fw").sortedWith(TmuxScripts.NATURAL))
        val st = TmuxScripts.parseState(t("S\t\$1\t2\tb\nS\t\$0\t1\ta\nC\t/dev/pts/3\t\$1\nC\t/dev/pts/9\t\$0\nW\t\$1\t0\t1\t1\t0\t0\t%4\tzsh\nW\t\$1\t1\t0\t0\t0\t0\t%5\tvim\n"), "/dev/pts/3")
        assertEquals(listOf("a", "b"), st.sessions.map { it.name })
        assertEquals("b", st.current?.name)
        assertTrue(st.scrolledBack)
        assertEquals("%4", st.activePane("\$1"))
    }

    /** Test input in the state format, written with tabs for readability. */
    private fun t(s: String) = s.replace("\t", TmuxScripts.SEP)

    @Test
    fun stateWithTimeActivityAndBell() {
        // Host time and the new fields parse.
        val p = TmuxScripts.parseState(t("T\t500\nS\t\$1\t1\tb\nW\t\$1\t0\t1\t0\t490\t1\t%0\tzsh\n"), "")
        assertEquals(500L, p.hostTime)
        assertEquals(490L, p.windows[0].activity)
        assertTrue(p.windows[0].bell)
        assertFalse(p.scrolledBack)
    }

    @Test
    fun stateIgnoresBrokenLines() {
        val p = TmuxScripts.parseState(t("garbage\nS\tonly-two\nW\t\$1\n\nC\t/dev/pts/1\n"), "/dev/pts/1")
        assertTrue(p.sessions.isEmpty())
        assertTrue(p.malformed)
        // What tmux printed in a POSIX locale with tab separators: seen as unreadable, not as "no sessions".
        assertTrue(TmuxScripts.parseState("S_\$0_main_1\n", "").malformed)
        // Names may hold the separator and spaces; they are the last field.
        val odd = TmuxScripts.parseState(t("S\t\$2\t1\tmy |:| odd name\n"), "")
        assertEquals("my |:| odd name", odd.sessions[0].name)
        assertTrue(p.windows.isEmpty())
        assertEquals(null, p.currentId)
    }

    @Test
    fun publicKeyLine() {
        // 32 zero bytes: the blob is "ssh-ed25519" and the key, each with a 4-byte length.
        val line = TmuxScripts.ed25519PublicKeyLine(ByteArray(32), "me@phone")
        assertEquals("ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA me@phone", line)
    }

    @Test
    fun namesWithQuotesAndSpacesStayOneArgument() {
        assertTrue(TmuxScripts.attach("it's mine").endsWith("-s 'it'\\''s mine'"))
        assertTrue(TmuxScripts.rename("\$3", " new name ").endsWith("'new name'"))
        assertTrue(TmuxScripts.wrap("echo 'x'").startsWith("exec sh -c '"))
    }

    @Test
    fun scrollIsCappedAndKnowsItsDirection() {
        assertTrue(TmuxScripts.scroll("/dev/pts/1", -5).contains("n=5; d=up;"))
        assertTrue(TmuxScripts.scroll("/dev/pts/1", 100000).contains("n=300; d=down;"))
    }

    @Test
    fun codexIsScrolledWithPageKeys() {
        val script = TmuxScripts.scroll("/dev/pts/1", -5)
        assertTrue(script.contains("case \"\$6\" in codex*)"))
        assertTrue(script.contains("PageUp") && script.contains("PageDown"))
    }

    /** Every script must at least be valid shell (sh -n parses without running). */
    private fun said(vararg l: String) = l.joinToString("") { "$it\n" }

    @Test
    fun sayLogIsReadFromWhereItStopped() {
        // First look: the newest lines are history (shown, not spoken).
        val start = TmuxScripts.parseSay("Z\t40\t77\n" + said("1\t\$3\told one"), TmuxScripts.SayCursor())
        assertEquals(40L, start.offset)
        assertTrue(start.said.isEmpty())
        assertEquals("old one", start.history.single().text)
        // New complete lines are taken, a half-written one waits for the next look.
        val two = said("2\t\$3\tTests pass. Shall I push?", "3\t\$4\tGrüße")
        val r = TmuxScripts.parseSay("Z\t999\t77\n" + two + "4\t\$3\thalf", start.cursor)
        assertEquals(listOf("\$3", "\$4"), r.said.map { it.sessionId })
        assertEquals("Tests pass. Shall I push?", r.said[0].text)
        assertEquals(40L + two.toByteArray().size, r.offset)
        // Nothing new.
        assertEquals(r.offset, TmuxScripts.parseSay("Z\t${r.offset}\t77\n", r.cursor).offset)
        // No answer at all leaves everything alone.
        assertEquals(r.cursor, TmuxScripts.parseSay("", r.cursor).cursor)
    }

    @Test
    fun aReplyWrittenWhileTheLogRotatesIsSpoken() {
        // Review finding 5: the host replaced the long log by a shorter copy with the new reply in it.
        val old = (1..401).map { "$it\t\$2\tline $it" }
        val c0 = TmuxScripts.parseSay("Z\t100\t5\n" + said(*old.takeLast(30).toTypedArray()), TmuxScripts.SayCursor()).cursor
        val copy = old.takeLast(200) + "402\t\$2\tthe new reply"
        val r = TmuxScripts.parseSay("Z\t50\t6\n" + said(*copy.toTypedArray()), c0)
        assertEquals(listOf("the new reply"), r.said.map { it.text })
        // Seen again (same copy): nothing twice.
        val again = TmuxScripts.parseSay("Z\t50\t7\n" + said(*copy.toTypedArray()), r.cursor)
        assertTrue(again.said.isEmpty())
        // The last line read is gone too: lines at least as new as it count, at most three.
        val lost = TmuxScripts.parseSay("Z\t10\t8\n" + said("1\t\$2\told", "403\t\$2\ta", "404\t\$2\tb"), r.cursor)
        assertEquals(listOf("a", "b"), lost.said.map { it.text })
    }

    @Test
    fun pollAndSubmitScripts() {
        val c = TmuxScripts.SayCursor(40, "77")
        assertTrue(TmuxScripts.sayPoll("/dev/pts/1", null, c).contains("tail -c +41 "))
        assertTrue(TmuxScripts.sayPoll("/dev/pts/1", "\$5", c).startsWith("sid='\$5'; "))
        assertTrue(TmuxScripts.sayPoll("/dev/pts/1", null, TmuxScripts.SayCursor()).contains("tail -n 30"))
        val s = TmuxScripts.submit("\$1", "1766", "%3", "it's -n \$HOME")
        assertTrue(s.contains("send-keys -t \"\$p\" -l -- 'it'\\''s -n \$HOME'"))
    }

    @Test
    fun scriptsAreValidShell() {
        val tty = "/dev/pts/1"
        val scripts = listOf(
            TmuxScripts.PROBE, TmuxScripts.LIST_NAMES, TmuxScripts.STATE, TmuxScripts.attach("a b"),
            TmuxScripts.switchTo(tty, "\$1"), TmuxScripts.newSession(tty, ""), TmuxScripts.newSession(tty, "x y"),
            TmuxScripts.rename("\$1", "n"), TmuxScripts.kill("\$1"), TmuxScripts.switchThenKill(tty, "\$1", "\$2"),
            TmuxScripts.newWindow(tty), TmuxScripts.cancelCopyMode(tty), TmuxScripts.sayPoll(tty, null, TmuxScripts.SayCursor()), TmuxScripts.sayPoll(tty, "\$2", TmuxScripts.SayCursor(120, "9")), TmuxScripts.sayOff(tty), TmuxScripts.sayOff(tty, "\$2"), TmuxScripts.submit("\$1", "1766", "%2", "x'y"), TmuxScripts.callTarget("\$1"), TmuxScripts.scroll(tty, -3), TmuxScripts.scroll(tty, 3),
        )
        for (s in scripts) {
            val p = ProcessBuilder("sh", "-n", "-c", s).redirectErrorStream(true).start()
            val out = String(p.inputStream.readBytes())
            assertTrue("sh did not finish", p.waitFor(5, TimeUnit.SECONDS))
            assertEquals("not valid shell: $s\n$out", 0, p.exitValue())
        }
    }
}
