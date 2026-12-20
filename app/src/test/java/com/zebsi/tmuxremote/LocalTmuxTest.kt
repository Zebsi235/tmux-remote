package com.zebsi.tmuxremote

import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Before
import org.junit.Test

/**
 * The app's command texts against a private tmux server on the build machine (skipped without
 * tmux). Its socket lives in a temporary folder, so no real session is touched.
 */
class LocalTmuxTest {
    private lateinit var dir: File

    private fun sh(script: String, locale: String = "C.UTF-8"): Pair<String, Int> {
        val pb = ProcessBuilder("sh", "-c", script).redirectErrorStream(false)
        pb.environment().apply {
            put("TMUX_TMPDIR", dir.absolutePath)
            put("HOME", dir.absolutePath)
            put("LC_ALL", locale)
            put("LANG", locale)
            remove("TMUX")
        }
        val p = pb.start()
        val out = String(p.inputStream.readBytes())
        p.errorStream.readBytes()
        assertTrue(p.waitFor(20, TimeUnit.SECONDS))
        return out to p.exitValue()
    }

    @Before
    fun setUp() {
        Assume.assumeTrue(File("/usr/bin/tmux").exists() || File("/usr/local/bin/tmux").exists())
        dir = Files.createTempDirectory("tmuxremote-test").toFile()
        sh("tmux new-session -d -s 'call here' -x 80 -y 20 sh && tmux new-session -d -s other -x 80 -y 20 sh")
    }

    @After
    fun tearDown() {
        if (::dir.isInitialized) {
            sh("tmux kill-server")
            dir.deleteRecursively()
        }
    }

    @Test
    fun stateIsReadableInAPosixLocale() {
        // Review finding 16: with tab separators this came back as underscores and no sessions.
        for (locale in listOf("C", "C.UTF-8")) {
            val st = TmuxScripts.parseState(sh(TmuxScripts.STATE, locale).first, "")
            assertFalse(locale, st.malformed)
            assertEquals(locale, listOf("call here", "other"), st.sessions.map { it.name })
            assertTrue(locale, st.sessions.all { st.activePane(it.id)?.startsWith("%") == true })
        }
    }

    @Test
    fun aCallSubmitsToItsOwnPaneOnly() {
        // Review finding 1: the words and Enter of a call must land in the pane it was started with.
        val st = TmuxScripts.parseState(sh(TmuxScripts.STATE).first, "")
        val call = st.sessions.first { it.name == "call here" }
        val other = st.sessions.first { it.name == "other" }
        val (sid, created, pane) = TmuxScripts.parseCallTarget(sh(TmuxScripts.callTarget(call.id)).first)!!
        assertEquals(call.id, sid)
        assertEquals(st.activePane(call.id), pane)
        assertEquals(0, sh(TmuxScripts.submit(sid, created, pane, "echo \"it's\" from-the-call")).second)
        Thread.sleep(500)
        val mine = sh("tmux capture-pane -p -t '$pane'").first
        val theirs = sh("tmux capture-pane -p -t '${st.activePane(other.id)}'").first
        assertTrue(mine, mine.contains("\nit's from-the-call"))
        assertFalse(theirs, theirs.contains("from-the-call"))
        // A pane that is not in the call's session, or is gone, gets nothing.
        assertEquals(3, sh(TmuxScripts.submit(other.id, created, pane, "echo wrong")).second)
        // Same ids after a tmux server restart, but another session: nothing either.
        assertEquals(3, sh(TmuxScripts.submit(sid, "1", pane, "echo restarted")).second)
        sh("tmux kill-session -t '${call.id}'")
        assertNull(TmuxScripts.parseCallTarget(sh(TmuxScripts.callTarget(call.id)).first))
        assertEquals(3, sh(TmuxScripts.submit(sid, created, pane, "echo late")).second)
    }

    @Test
    fun repliesSurviveTheLogBeingReplaced() {
        val log = File(dir, ".cache/tmuxremote/say.log").apply { parentFile.mkdirs() }
        log.writeText((1..401).joinToString("") { "$it\t\$9\tline $it\n" })
        var cursor = TmuxScripts.SayCursor()
        fun poll(): TmuxScripts.SayResult {
            val r = TmuxScripts.parseSay(sh(TmuxScripts.sayPoll("", "\$9", cursor)).first, cursor)
            cursor = r.cursor
            return r
        }
        log.delete()
        assertTrue(poll().history.isEmpty()) // no log yet on this host
        log.writeText((1..401).joinToString("") { "$it\t\$9\tline $it\n" })
        // The first lines of a log that appeared after the first look are new (at most three).
        assertEquals(listOf("line 399", "line 400", "line 401"), poll().said.map { it.text })
        log.appendText("402\t\$9\tappended\n")
        assertEquals(listOf("appended"), poll().said.map { it.text })
        // The hook's rotation: a shorter copy with the new reply, under a new file id.
        val copy = File(dir, "copy")
        copy.writeText(log.readLines().takeLast(200).joinToString("") { "$it\n" } + "403\t\$9\tafter rotation\n")
        assertTrue(copy.renameTo(log))
        assertEquals(listOf("after rotation"), poll().said.map { it.text })
        assertTrue(poll().said.isEmpty())
    }
}
