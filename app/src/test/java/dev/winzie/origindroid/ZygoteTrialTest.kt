// SPDX-License-Identifier: GPL-3.0-only
package dev.winzie.origindroid

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ZygoteTrialTest {
    @get:Rule val folder = TemporaryFolder()
    private val rc = """
        service zygote /system/bin/app_process64 -Xzygote /system/bin --zygote --start-system-server --socket-name=zygote
            user root
            socket zygote stream 660 root system
            socket usap_pool_primary stream 660 root system
            onrestart restart unrelated
    """.trimIndent()
    private val markers = listOf("BOUND", "CHILD", "PRIMARY", "POOL", "STABLE", "REAPED")
        .joinToString("") { "OD31_$it\n" }

    @Test fun primaryRoleAndBothSocketsMustBelongToTheSameStanza() {
        ZygoteTrial.checkRole(rc)
        ZygoteTrial.checkRole(rc.substringBefore(" --socket-name") + "\n" + rc.substringAfter('\n'))
        for (bad in listOf(rc + "\n" + rc, rc.replace("app_process64", "app_process32"),
            rc.replace("user root", "user shell"), rc.replace("--zygote ", "--application "),
            rc.replace("--socket-name=zygote", "--socket-name=other"),
            rc.replace("socket zygote stream", "socket zygote dgram"),
            rc.replace("socket usap_pool_primary", "service other /bin/x\n    socket usap_pool_primary"),
            rc.replace("socket usap_pool_primary", "# socket usap_pool_primary"),
            rc + "\n    socket zygote stream 660 root system")) {
            assertThrows(LayoutError::class.java) { ZygoteTrial.checkRole(bad) }
        }
    }

    @Test fun virtualSessionRunsOnlyTheObserverAndUsesValidatedFrameworkPaths() {
        val root = TrialRoot(folder.newFolder(), "", null)
        val lib = folder.newFolder()
        val session = folder.newFolder()
        val trial = BinderTrial(root, lib, folder.newFolder(), mutableListOf()) {}
        val jars = ArtTrial.jars + FRAMEWORK
        val command = trial.command(BinderStep.ZYGOTE, session, jars = jars)
        val args = command.command()
        assertEquals(root.root, command.directory())
        assertEquals(listOf(File(lib, "libtawcroot.so").absolutePath, "-r", root.root.absolutePath, "--init", "--owners",
            "-b", "/dev/urandom:/dev/urandom:ro", "-b", File(root.root, APP_CONFIG).absolutePath + ":/linkerconfig:ro",
            "-b", File(session, "binderfs").absolutePath + ":/dev/binderfs",
            "-b", File(root.root, "$APP_CONFIG/cmdline").absolutePath + ":/proc/self/cmdline:ro",
            "--", "/system/bin/origin-zygote"), args)
        assertEquals(jars.joinToString(":"), command.environment()["BOOTCLASSPATH"])
        val eager = BinderTrial(root, lib, folder.newFolder(), mutableListOf(), preload = true) {}
        val run = eager.command(BinderStep.ZYGOTE, session, jars = jars)
        assertEquals(args + "--eager-preload", run.command())
        assertEquals(command.environment(), run.environment())
        assertFalse(run.command().any { "system-server" in it || "lazy" in it })
        assertThrows(LayoutError::class.java) { eager.command(BinderStep.ZYGOTE, session) }
        assertFalse(command.environment().keys.any { it.startsWith("LD_") || it.startsWith("ANDROID_SOCKET_") ||
            it == "CLASSPATH" || it == "EMULATED_STORAGE_TARGET" })
        assertThrows(LayoutError::class.java) { trial.command(BinderStep.ZYGOTE, session, jars = jars + "/host.jar") }
        assertThrows(IllegalArgumentException::class.java) { trial.command(BinderStep.ZYGOTE, session, "abc", jars = jars) }
        assertThrows(IllegalArgumentException::class.java) {
            trial.command(BinderStep.ZYGOTE, session, linker = ManagerLinker.BOOTSTRAP, jars = jars)
        }
    }

    @Test fun vivoLookupUsesOnlyTheFixedGuestProbeAndMatchesItsStagedOwner() {
        val root = folder.newFolder()
        val guest = TrialRoot(root, "", null)
        val tool = folder.newFile()
        val probe = FrameworkTrial.lookupCommand(tool, guest, GuestLookup.VIVO)
        assertEquals(FrameworkTrial.command(tool, guest).command().dropLast(3) +
            listOf(BINDER_PROBE, "check-vivo-runtime"), probe.command())
        assertFalse(probe.environment().keys.any { it.startsWith("LD_") || it == "BOOTCLASSPATH" })
        val paths = listOf(VivoRuntime.SYSTEM, VivoRuntime.EXTENSION)
        for (path in paths) {
            val other = paths.single { it != path }
            val expected = "OD34_VIVO JNI $path\n"
            val ok = TrialResult(0, expected)
            val file = File(root, path)
            file.parentFile!!.mkdirs()
            assertThrows(LayoutError::class.java) { VivoRuntime.verify(root, ok) }
            file.writeText("fixture")
            assertTrue("JNI_OnLoad confirmed" in VivoRuntime.verify(root, ok))
            assertTrue("no JNI_OnLoad" in VivoRuntime.verify(root, TrialResult(0, "OD34_VIVO OPEN $path\n")))
            assertThrows(LayoutError::class.java) { ZygoteTrial.verify(ok) }
            for (bad in listOf(TrialResult(0, "", expected), TrialResult(0, expected + expected),
                TrialResult(0, "OD34_VIVO JNI $other\n"), TrialResult(0, "OD34_VIVO JNI /data/PRIVATE/libvivo_runtime.so"),
                TrialResult(0, "OD33_STATSD\n$expected"), TrialResult(134, expected),
                TrialResult(0, expected, "using default configuration instead"))) {
                val failure = assertThrows(LayoutError::class.java) { VivoRuntime.verify(root, bad) }
                assertFalse("PRIVATE" in failure.message.orEmpty())
            }
            val extra = File(root, other)
            extra.parentFile!!.mkdirs()
            extra.writeText("decoy")
            assertThrows(LayoutError::class.java) { VivoRuntime.verify(root, ok) }
            assertTrue(file.delete())
            Files.createSymbolicLink(file.toPath(), extra.toPath())
            assertThrows(LayoutError::class.java) { VivoRuntime.verify(root, ok) }
            assertTrue(file.delete() && extra.delete())
        }
        for ((status, label) in listOf(51 to "Cannot open", 52 to "unique mapping", 53 to "JNI_OnLoad origin")) {
            val failure = assertThrows(LayoutError::class.java) {
                VivoRuntime.verify(root, TrialResult(status, "", "/data/PRIVATE/libfixture.so"))
            }
            assertTrue(label in failure.message.orEmpty())
            assertFalse("PRIVATE" in failure.message.orEmpty())
        }
    }

    @Test fun twoStableListenersOrderedCleanupAndSupervisorExitAreAllRequired() {
        ZygoteTrial.verify(TrialResult(0, markers))
        for (invalid in listOf(TrialResult(0, "", markers), TrialResult(134, markers), TrialResult(0, markers + markers),
            TrialResult(0, "OD24_ENTER\n" + markers), TrialResult(0, markers.replace("PRIMARY", "POOL")),
            TrialResult(0, markers.replace("OD31_STABLE\n", "")), TrialResult(0, markers.substringBefore("OD31_REAPED")),
            TrialResult(0, markers, "using default configuration instead"))) {
            assertThrows(LayoutError::class.java) { ZygoteTrial.verify(invalid) }
        }
        val partial = mutableListOf<String>()
        ZygoteTrial.checkpoints(markers.replace("POOL", "OTHER"), partial)
        assertEquals(3, partial.size)
        assertTrue("primary socket listening" in partial.last())
        assertFalse(partial.any { "passed" in it || "OD31_" in it })
    }

    @Test fun eagerObservationCannotReuseLazyEvidenceOrOnlyOneInput() {
        val inputs = "OD35_CLASSES\nOD35_RESOURCES\n"
        val complete = markers.replace("OD31_CHILD\n", "OD35_EAGER\nOD31_CHILD\n$inputs")
        ZygoteTrial.verify(TrialResult(0, complete), true)
        assertThrows(LayoutError::class.java) { ZygoteTrial.verify(TrialResult(0, complete)) }
        for (bad in listOf(markers, complete.replace("OD35_EAGER\n", ""), complete.replace("OD35_CLASSES\n", ""),
            complete.replace("OD35_RESOURCES\n", ""), complete.replace(inputs, inputs + inputs),
            complete.replace(inputs, "OD35_RESOURCES\nOD35_CLASSES\n"), complete.replace("OD31_REAPED\n", ""))) {
            assertThrows(LayoutError::class.java) { ZygoteTrial.verify(TrialResult(0, bad, complete), true) }
        }
        for (code in 69..71) assertThrows(LayoutError::class.java) {
            ZygoteTrial.verify(TrialResult(code, complete), true)
        }
        val partial = mutableListOf<String>()
        ZygoteTrial.checkpoints(complete.substringBefore("OD35_RESOURCES"), partial, true)
        assertEquals("Zygote · preloaded-classes read and closed", partial.last())
        assertFalse(partial.any { "listening" in it || "passed" in it || "OD35_" in it })
    }

    @Test fun reportEarlyExitOrSignalWithoutAdoptingUnverifiedOutput() {
        for ((text, reason) in listOf("OD31_SIGNAL 6" to "signal 6", "OD31_EXIT 0" to "code 0 · listener test incomplete",
            "OD31_EXIT 126" to "execution denied", "OD31_EXIT 127" to "guest exec",
            "OD31_SIGNAL /data/user/PRIVATE" to "before completion")) {
            val failure = assertThrows(LayoutError::class.java) {
                ZygoteTrial.verify(TrialResult(65, "OD31_BOUND\nOD31_CHILD\n$text\n", "/data/user/PRIVATE"))
            }
            assertTrue(reason in failure.message.orEmpty())
            assertFalse("PRIVATE" in failure.message.orEmpty())
        }
        for (status in 60..68) {
            assertThrows(LayoutError::class.java) { ZygoteTrial.verify(TrialResult(status, markers)) }
        }
    }

    @Test fun stageOnlyTheCheckedObserverAndGiveOwnerExecuteOnlyToTheVerifiedGuestProgram() {
        val fixtures = System.getenv("ORIGIN_FS_FIXTURES")
        assumeTrue(!fixtures.isNullOrBlank())
        val dir = File(requireNotNull(fixtures))
        for (image in listOf("plugin.erofs", "plugin.ext4")) {
            Arm64Trial.inWorkspace(folder.newFolder()) { tmp ->
                File(dir, image).inputStream().use { stream ->
                    val tree = ImageTree.open(RawImage(stream.channel, true), true)
                    val stager = TrialStager(tmp, mutableListOf()) {}
                    val root = stager.prepare(tree).root
                    val binary = File(dir, "probe.elf").readBytes()
                    stager.prepareArt(tree, "dex\n039\u0000".toByteArray() + ByteArray(104), true)
                    stager.prepareBinder(tree, binary)
                    stager.prepareManager(tree, "fixture".toByteArray())
                    stager.Framework(tree, null).prepare(TrialSource.AOSP)
                    val program = File(root, APP_PROCESS)
                    val prior = program.readBytes()
                    assertFalse(File(root, ZYGOTE_PROBE).exists())
                    assertFalse(Files.getPosixFilePermissions(program.toPath()).contains(PosixFilePermission.OWNER_EXECUTE))
                    stager.prepareZygote(tree, binary)
                    val modes = Files.getPosixFilePermissions(program.toPath())
                    assertTrue(PosixFilePermission.OWNER_EXECUTE in modes)
                    assertFalse(modes.any { it.name.endsWith("_WRITE") || it.name in setOf("GROUP_EXECUTE", "OTHERS_EXECUTE") })
                    assertArrayEquals(prior, program.readBytes())
                    assertArrayEquals(binary, File(root, ZYGOTE_PROBE).readBytes())
                    assertFalse(File(root, "/system/bin/init").exists() || File(root, "/dev/socket/zygote").exists())
                }
            }
        }
    }
}
