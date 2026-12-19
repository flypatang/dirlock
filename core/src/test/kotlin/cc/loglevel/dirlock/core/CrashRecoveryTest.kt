package cc.loglevel.dirlock.core

import java.io.File
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.junit.Rule
import org.junit.rules.TemporaryFolder

class CrashRecoveryTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val originals: Map<String, ByteArray> = linkedMapOf(
        "a.txt" to "alpha".toByteArray(),
        "empty.bin" to ByteArray(0),
        "one.bin" to byteArrayOf(7),
        "sub/ünï 名.txt" to randomBytes(70_000, 1),
        "sub/deep/huge.bin" to randomBytes(200_000, 2),
        "sub/deep/x.bin" to randomBytes(5, 3),
        "download.mp4.part" to randomBytes(100, 4),
        "backup.dlk" to randomBytes(90, 5),
    )

    private val sweepIterations = 10

    private fun rootWith(files: Map<String, ByteArray>): File = tmp.newFolder().also { writeTree(it, files) }

    private fun lockedSnapshot(): Map<String, ByteArray> {
        val root = rootWith(originals)
        DirLocker(LocalFileTree(root)).lock(PASSWORD, TEST_ITERATIONS)
        return snapshot(root)
    }

    /** Returns false when the run died with [ProcessDeath]. Any other exception is a bug and propagates. */
    private fun survives(block: () -> Unit): Boolean = try {
        block()
        true
    } catch (e: ProcessDeath) {
        false
    }

    /** While the key exists any mix of plain and encrypted files is recoverable. Without it, every original must be plain. */
    private fun assertNoContentLostWithoutKey(root: File, label: String) {
        if (File(root, Format.KEY_FILE_NAME).exists()) return
        for ((path, bytes) in originals) {
            val f = File(root, path)
            assertTrue(f.isFile && f.readBytes().contentEquals(bytes), "$label: content gone and key gone: $path")
        }
    }

    @Test
    fun crashAtEveryCallDuringFirstLockThenLockAgainAndUnlockRestores() {
        for (fault in listOf(Fault.CRASH_BEFORE, Fault.CRASH_AFTER)) {
            var at = 0
            while (true) {
                val root = rootWith(originals)
                val label = "$fault at call $at"
                val died = !survives {
                    DirLocker(InjectingFileTree(LocalFileTree(root), FaultInjector(at, fault))).lock(PASSWORD, sweepIterations)
                }
                assertNoContentLostWithoutKey(root, label)
                val relock = DirLocker(LocalFileTree(root)).lock(PASSWORD, sweepIterations)
                assertTrue(relock.failures.isEmpty(), "$label: relock failures ${relock.failures}")
                val unlock = DirLocker(LocalFileTree(root)).unlock(PASSWORD)
                assertTrue(unlock.failures.isEmpty(), "$label: unlock failures ${unlock.failures}")
                assertStrictlyRestored(originals, root)
                if (!died) break
                at++
            }
            assertTrue(at > 20, "$fault: sweep too short ($at calls)")
        }
    }

    @Test
    fun crashAtEveryCallDuringUnlockThenUnlockAgainRestores() {
        val locked = lockedSnapshot()
        for (fault in listOf(Fault.CRASH_BEFORE, Fault.CRASH_AFTER)) {
            var at = 0
            while (true) {
                val root = rootWith(locked)
                val label = "$fault at call $at"
                val died = !survives {
                    DirLocker(InjectingFileTree(LocalFileTree(root), FaultInjector(at, fault))).unlock(PASSWORD)
                }
                assertNoContentLostWithoutKey(root, label)
                if (File(root, Format.KEY_FILE_NAME).exists()) {
                    val resumed = DirLocker(LocalFileTree(root)).unlock(PASSWORD)
                    assertTrue(resumed.failures.isEmpty(), "$label: resumed failures ${resumed.failures}")
                }
                assertStrictlyRestored(originals, root)
                if (!died) break
                at++
            }
            assertTrue(at > 20, "$fault: sweep too short ($at calls)")
        }
    }

    @Test
    fun crashAtEveryCallDuringLockThenUnlockWithoutRelockRestores() {
        for (fault in listOf(Fault.CRASH_BEFORE, Fault.CRASH_AFTER)) {
            var at = 0
            while (true) {
                val root = rootWith(originals)
                val label = "$fault at call $at"
                val died = !survives {
                    DirLocker(InjectingFileTree(LocalFileTree(root), FaultInjector(at, fault))).lock(PASSWORD, sweepIterations)
                }
                assertNoContentLostWithoutKey(root, label)
                if (File(root, Format.KEY_FILE_NAME).exists()) {
                    val resumed = DirLocker(LocalFileTree(root)).unlock(PASSWORD)
                    assertTrue(resumed.failures.isEmpty(), "$label: unlock failures ${resumed.failures}")
                } else {
                    assertFailsWith<NotLockedException>("$label: no key, so nothing was encrypted") {
                        DirLocker(LocalFileTree(root)).unlock(PASSWORD)
                    }
                    // The unlock did not complete, so a crashed probe file may remain. Originals must be intact.
                    assertOriginalsIntact(originals, root)
                }
                if (File(root, Format.KEY_FILE_NAME).exists()) assertStrictlyRestored(originals, root)
                if (!died) break
                at++
            }
            assertTrue(at > 20, "$fault: sweep too short ($at calls)")
        }
    }

    /** Runs a step that may hit the injected fault. The fault is one-shot, so the tree keeps working after it. */
    private fun tolerant(step: () -> Unit) {
        try {
            step()
        } catch (e: IOException) {
            // Injected error: either an exception or a per-file failure, depending on where it lands.
        }
    }

    @Test
    fun transientIoErrorAtEveryCallDuringLockIsRecovered() {
        for (fault in listOf(Fault.IO_BEFORE, Fault.IO_AFTER)) {
            var at = 0
            while (true) {
                val root = rootWith(originals)
                val label = "$fault at call $at"
                val injector = FaultInjector(at, fault)
                val tree = InjectingFileTree(LocalFileTree(root), injector)
                tolerant { DirLocker(tree).lock(PASSWORD, sweepIterations) }
                assertNoContentLostWithoutKey(root, label)
                tolerant { DirLocker(tree).lock(PASSWORD, sweepIterations) }
                tolerant { DirLocker(tree).unlock(PASSWORD) }
                assertNoContentLostWithoutKey(root, label)
                // Re-run on a healthy tree: lock then unlock must restore everything.
                val relock = DirLocker(LocalFileTree(root)).lock(PASSWORD, sweepIterations)
                assertTrue(relock.failures.isEmpty(), "$label: relock failures ${relock.failures}")
                val unlock = DirLocker(LocalFileTree(root)).unlock(PASSWORD)
                assertTrue(unlock.failures.isEmpty(), "$label: unlock failures ${unlock.failures}")
                assertStrictlyRestored(originals, root)
                if (!injector.fired) break
                at++
            }
            assertTrue(at > 20, "$fault: sweep too short ($at calls)")
        }
    }

    @Test
    fun transientIoErrorAtEveryCallDuringUnlockIsRecovered() {
        val locked = lockedSnapshot()
        for (fault in listOf(Fault.IO_BEFORE, Fault.IO_AFTER)) {
            var at = 0
            while (true) {
                val root = rootWith(locked)
                val label = "$fault at call $at"
                val injector = FaultInjector(at, fault)
                val tree = InjectingFileTree(LocalFileTree(root), injector)
                tolerant { DirLocker(tree).unlock(PASSWORD) }
                assertNoContentLostWithoutKey(root, label)
                tolerant { DirLocker(tree).unlock(PASSWORD) }
                assertNoContentLostWithoutKey(root, label)
                if (File(root, Format.KEY_FILE_NAME).exists()) {
                    val resumed = DirLocker(LocalFileTree(root)).unlock(PASSWORD)
                    assertTrue(resumed.failures.isEmpty(), "$label: resumed failures ${resumed.failures}")
                }
                assertStrictlyRestored(originals, root)
                if (!injector.fired) break
                at++
            }
            assertTrue(at > 20, "$fault: sweep too short ($at calls)")
        }
    }
}
