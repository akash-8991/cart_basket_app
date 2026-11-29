package com.smartcart.server

import com.smartcart.server.chat.allowAi
import com.smartcart.server.chat.newChat
import com.smartcart.server.chat.say
import com.smartcart.server.db.Database
import com.smartcart.server.support.MutableClock
import com.smartcart.server.support.TestDb
import com.smartcart.server.providers.admin
import com.smartcart.server.support.getAuthed
import com.smartcart.server.support.postJson
import com.smartcart.server.support.login
import com.smartcart.server.support.register
import com.smartcart.server.support.testServices
import com.smartcart.server.support.withApp
import io.ktor.client.statement.bodyAsText
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.io.File
import java.nio.file.Files
import java.sql.SQLException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Phase 5.4 (audit §19.2, P1 #4): the restore drill. A database built through the real app is backed up with
 * `tools/db-backup.sh`, restored into an empty database with `tools/db-restore.sh`, and the app is started on
 * the copy: the person can sign in and finds their data; the audit trail is still append-only. Needs PostgreSQL
 * 16+ client tools (`pg_dump`, `pg_restore`, `psql`) on the PATH or in SMARTCART_PG_BIN; skips without them.
 */
class RestoreDrillTest {
    private val root = File(System.getProperty("contractsDir")).parentFile
    private val passphrase = "drill-passphrase-" + java.util.UUID.randomUUID()

    /** Client tools of the embedded server's major version (16): a newer pg_restore can't restore into it. */
    private val pgBin: String? = run {
        val candidates = listOfNotNull(System.getenv("SMARTCART_PG_BIN")) +
            listOf("/opt/homebrew/opt/postgresql@16/bin", "/usr/lib/postgresql/16/bin", "/usr/local/opt/postgresql@16/bin") +
            System.getenv("PATH").orEmpty().split(File.pathSeparator)
        candidates.firstOrNull { dir ->
            val dump = File(dir, "pg_dump")
            dump.canExecute() && File(dir, "pg_restore").canExecute() && File(dir, "psql").canExecute() &&
                Regex("""(\d+)\.""").find(ProcessBuilder(dump.path, "--version").start().inputStream.readAllBytes().decodeToString())?.groupValues?.get(1)?.toInt() == 16
        }
    }

    /** CI sets SMARTCART_RESTORE_DRILL=required, so a runner without the tools fails instead of skipping. */
    private fun needTools() {
        if (System.getenv("SMARTCART_RESTORE_DRILL") == "required") check(pgBin != null) { "PostgreSQL 16 client tools are required for the restore drill" }
        assumeTrue(pgBin != null, "PostgreSQL 16 client tools not found; set SMARTCART_PG_BIN")
    }

    private fun script(name: String, vararg args: String, passphrase: String = this.passphrase): Pair<Int, String> {
        val p = ProcessBuilder(listOf(File(root, "tools/$name").path) + args).redirectErrorStream(true)
        p.environment().apply { put("SMARTCART_BACKUP_PASSPHRASE", passphrase); put("SMARTCART_PG_BIN", pgBin!!); remove("PGPASSWORD") }
        val proc = p.start()
        val out = proc.inputStream.readAllBytes().decodeToString()
        return proc.waitFor() to out
    }

    @Test fun aBackupRestoresIntoAWorkingCopy() {
        needTools()
        val dir = Files.createTempDirectory("drill").toFile()
        try {
            val clock = MutableClock()
            val (original, originalDs) = TestDb.empty()
            Database.migrate(originalDs)
            withApp(testServices(clock = clock, db = originalDs)) {
                val t = client.register().tokens.accessToken
                client.allowAi(t)
                client.say(t, client.newChat(t), "2 x eggs and brown bread")
            }

            val backup = File(dir, "smartcart.dump.enc")
            val (made, log) = script("db-backup.sh", TestDb.url(original), backup.path)
            assertEquals(0, made, log)
            assertTrue(backup.length() > 0 && File(dir, "smartcart.dump.enc.sha256").exists())
            assertTrue("priya" !in String(backup.readBytes(), Charsets.ISO_8859_1), "the backup is encrypted")

            val (copy, copyDs) = TestDb.empty()
            val (restored, rlog) = script("db-restore.sh", backup.path, TestDb.url(copy))
            assertEquals(0, restored, rlog)
            Database.migrate(copyDs) // the schema history came along: nothing to apply, and it validates

            withApp(testServices(clock = clock, db = copyDs)) {
                val session = client.login()
                val t = session.tokens.accessToken
                assertTrue("\"user_id\":\"priya.k\"" in client.getAuthed("/v1/me", t).bodyAsText())
                val chats = client.getAuthed("/v1/chat/sessions", t).bodyAsText()
                assertTrue("2 x eggs and brown bread" in chats, "the conversation is there: $chats")
            }
            copyDs.connection.use { c ->
                assertTrue(c.createStatement().executeQuery("select count(*) from audit_log").use { it.next(); it.getInt(1) } > 0, "the audit trail came along")
                assertFailsWith<SQLException>("and is still append-only") { c.createStatement().executeUpdate("update audit_log set action = 'x'") }
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun aRestoreNeverBringsBackSomeoneWhoDeletedTheirAccount() {
        needTools()
        val dir = Files.createTempDirectory("drill").toFile()
        try {
            val clock = MutableClock(java.time.Instant.now().minusSeconds(3600))
            val (original, originalDs) = TestDb.empty()
            Database.migrate(originalDs)
            val backup = File(dir, "b.dump.enc")
            withApp(testServices(clock = clock, db = originalDs)) { s ->
                client.register()
                client.register("ravi.s", "ravi@example.com", "dev-9")
                assertEquals(0, script("db-backup.sh", TestDb.url(original), backup.path).first)
                // After the backup, Priya deletes her account on the live database.
                val t = client.login().tokens.accessToken
                client.postJson("/v1/me/data/delete", """{"scope":"account","password":"${com.smartcart.server.support.PASSWORD}"}""", java.util.UUID.randomUUID().toString(), t)
                assertEquals(1, s.dataRequests.processPending())
            }

            // The live database is then lost to corruption; the backup is restored, and the deletions since are read
            // from the old one and replayed.
            val (copy, copyDs) = TestDb.empty()
            assertEquals(0, script("db-restore.sh", backup.path, TestDb.url(copy)).first)
            val (listed, deletions) = run {
                val p = ProcessBuilder(File(root, "tools/db-deletions-since.sh").path, TestDb.url(original), File(backup.path + ".taken-at").readText().trim())
                p.environment()["SMARTCART_PG_BIN"] = pgBin!!
                val proc = p.start()
                proc.waitFor() to proc.inputStream.readAllBytes().decodeToString()
            }
            assertEquals(0, listed, deletions)
            assertTrue("\"user_id\" : \"priya.k\"" in deletions || "\"user_id\":\"priya.k\"" in deletions, deletions)

            withApp(testServices(clock = MutableClock(java.time.Instant.now().plusSeconds(60)), db = copyDs)) {
                assertEquals(200, client.postJson("/v1/auth/login", com.smartcart.server.support.loginBody()).status.value, "the backup still has her")
                val replay = client.admin("POST", "/admin/data/replay-deletions", deletions)
                assertTrue("\"replayed\":1" in replay.bodyAsText(), replay.bodyAsText())
                assertEquals(401, client.postJson("/v1/auth/login", com.smartcart.server.support.loginBody()).status.value, "and now she's gone again")
                assertEquals(200, client.postJson("/v1/auth/login", com.smartcart.server.support.loginBody("ravi.s")).status.value, "Ravi is untouched")

                // Someone registers the free user ID; replaying the same list again leaves their new account alone.
                client.register()
                assertTrue("\"replayed\":0" in client.admin("POST", "/admin/data/replay-deletions", deletions).bodyAsText())
                assertEquals(200, client.postJson("/v1/auth/login", com.smartcart.server.support.loginBody()).status.value)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun theScriptsRefuseWhatWouldLoseOrLeakData() {
        needTools()
        val dir = Files.createTempDirectory("drill").toFile()
        try {
            val (live, liveDs) = TestDb.empty()
            Database.migrate(liveDs)
            val backup = File(dir, "b.dump.enc")
            assertEquals(0, script("db-backup.sh", TestDb.url(live), backup.path).first)

            val (code, out) = script("db-restore.sh", backup.path, TestDb.url(live))
            assertNotEquals(0, code)
            assertTrue("refusing" in out, "never over a database that has tables: $out")

            val (empty1, _) = TestDb.empty()
            assertNotEquals(0, script("db-restore.sh", backup.path, TestDb.url(empty1), passphrase = "the-wrong-passphrase-123").first, "wrong passphrase")

            backup.appendBytes(byteArrayOf(1))
            val (empty2, _) = TestDb.empty()
            val (tampered, tout) = script("db-restore.sh", backup.path, TestDb.url(empty2))
            assertNotEquals(0, tampered)
            assertTrue("checksum mismatch" in tout, tout)

            val (weak, wout) = script("db-backup.sh", TestDb.url(live), File(dir, "c.dump.enc").path, passphrase = "short")
            assertNotEquals(0, weak, wout)
            val (inUrl, uout) = script("db-backup.sh", "postgresql://postgres:secret@localhost:1/x", File(dir, "d.dump.enc").path)
            assertNotEquals(0, inUrl)
            assertTrue("PGPASSWORD" in uout, "no passwords in URLs (they'd show in the process list)")
        } finally {
            dir.deleteRecursively()
        }
    }
}
