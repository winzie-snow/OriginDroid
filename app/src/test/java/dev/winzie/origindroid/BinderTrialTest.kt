// SPDX-License-Identifier: GPL-3.0-only
package dev.winzie.origindroid

import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BinderTrialTest {
    @get:Rule val folder = TemporaryFolder()
    private val nonce = "0123456789abcdef0123456789abcdef"
    private val pong = "OD20_PONG\nOD20_INTERFACE android.os.IServiceManager\n"
    private val context = "u:r:fixture_domain:s0:c22,c33"
    private val fallback = "Warning: failed to find generated linker configuration from \"$ART_CONFIG\""

    @Test fun exchangeNeedsTwoCleanExitsAndThisRunsReply() {
        val peer = TrialResult(0, "OD20_READY\nOD20_REPLIED\n")
        val reply = "OD20_REPLY ${nonce.reversed()}\n"
        BinderTrial.checkExchange(nonce, peer, TrialResult(0, reply))
        for (bad in listOf(TrialResult(0, "OD20_REPLY $nonce"), TrialResult(1, reply),
            TrialResult(0, "", reply), TrialResult(0, reply, fallback), TrialResult(0, reply + "extra"))) {
            assertThrows(LayoutError::class.java) { BinderTrial.checkExchange(nonce, peer, bad) }
        }
        for (bad in listOf(TrialResult(1, peer.text), TrialResult(0, "OD20_READY"))) {
            assertThrows(LayoutError::class.java) { BinderTrial.checkExchange(nonce, bad, TrialResult(0, reply)) }
        }
    }

    @Test fun inquiryNeedsLiveServicePingAndCorrectDescriptor() {
        val ok = TrialResult(0, pong)
        BinderTrial.checkManager(ok, true)
        assertThrows(LayoutError::class.java) { BinderTrial.checkManager(ok, false) }
        for (bad in listOf(TrialResult(0, ""), TrialResult(0, "OD20_PONG"),
            TrialResult(0, pong.replace("IServiceManager", "IFoo")), TrialResult(0, "", pong),
            TrialResult(30, pong), TrialResult(0, pong, fallback), TrialResult(0, pong + pong))) {
            assertThrows(LayoutError::class.java) { BinderTrial.checkManager(bad, true) }
        }
    }

    @Test fun listingRequiresBothLibrariesInExpectedGuestDirectories() {
        val libc = "libc.so => $BIONIC/libc.so (0x1)\n"
        val libbinder = "libbinder.so => /system/lib64/libbinder.so (0x2)\n"
        BinderTrial.checkListing(TrialResult(0, libc + libbinder), ManagerLinker.APEX)
        BinderTrial.checkListing(TrialResult(0, libc + libbinder), ManagerLinker.SYSTEM)
        for (text in listOf(libc, libbinder, libc + libbinder + libc,
            libc + libbinder.replace("system", "vendor"), libc.replace(BIONIC, "/lib") + libbinder)) {
            assertThrows(LayoutError::class.java) { BinderTrial.checkListing(TrialResult(0, text), ManagerLinker.APEX) }
        }
    }

    @Test fun fixedCommandsKeepTheManagerSeparateFromThePeer() {
        val work = folder.newFolder()
        val session = folder.newFolder()
        val guest = TrialRoot(folder.newFolder(), "", null)
        val lib = folder.newFolder()
        val trial = BinderTrial(guest, lib, work, mutableListOf()) {}
        for (step in BinderStep.values()) {
            if (step == BinderStep.ZYGOTE) {
                assertThrows(LayoutError::class.java) { trial.command(step, session) }
                continue // Validated commands are checked by ZygoteTrialTest.
            }
            if (step == BinderStep.FRAMEWORK) {
                assertThrows(IllegalArgumentException::class.java) { trial.command(step, session) }
                continue // Validated commands are checked by FrameworkTrialTest.
            }
            val link = if (step == BinderStep.LIST || step == BinderStep.SERVICE) ManagerLinker.APEX else null
            val builder = trial.command(step, session, if (step == BinderStep.CLIENT) nonce else "", link)
            val args = builder.command()
            assertFalse(builder.environment().keys.any { it.startsWith("LD_") })
            val modes = mapOf(BinderStep.DRIVER to "--trial-binderd",
                BinderStep.REGISTRY_DRIVER to "--trial-registry-driver", BinderStep.POLICY to "--trial-policy",
                BinderStep.LISTENER to "--trial-ready")
            if (step in modes) {
                val driver = step == BinderStep.DRIVER || step == BinderStep.REGISTRY_DRIVER
                assertEquals(if (driver) session else guest.root, builder.directory())
                assertEquals(listOf(File(lib, "liborigin_engine.so").absolutePath, modes.getValue(step)), args)
                continue
            }
            assertEquals(guest.root, builder.directory())
            assertEquals("--host-user", args[3])
            assertEquals(step == BinderStep.SERVICE, "--service-trial" in args)
            assertEquals(step == BinderStep.CLIENT, nonce in args)
            assertEquals(step != BinderStep.LIST && step != BinderStep.READ,
                File(session, "binderfs").absolutePath + ":/dev/binderfs" in args)
            assertEquals(step == BinderStep.READ || step == BinderStep.REGISTRY, "--owners" in args)
            assertFalse(args.any { it in listOf("--init", "--all-caps", "su", "/dev/binder") ||
                it.startsWith("/proc:") || it.startsWith("/sys:") })
            val cmd = args.drop(args.indexOf("--") + 1)
            when (step) {
                BinderStep.LIST -> assertEquals(listOf(LINKER, "--list", MANAGER), cmd)
                BinderStep.SERVICE -> assertEquals(listOf(MANAGER), cmd)
                BinderStep.QUERY -> assertEquals(listOf(BINDER_PROBE, "manager"), cmd)
                BinderStep.PEER -> assertEquals(listOf(BINDER_PROBE, "peer"), cmd)
                BinderStep.CLIENT -> assertEquals(listOf(BINDER_PROBE, "client", nonce), cmd)
                BinderStep.READ -> assertEquals(listOf(BINDER_PROBE, "read-ready"), cmd)
                BinderStep.REGISTRY -> assertEquals(listOf(SERVICE_TOOL, "list"), cmd)
                else -> fail()
            }
        }
        assertThrows(IllegalArgumentException::class.java) { trial.command(BinderStep.CLIENT, session, "short") }
        assertThrows(IllegalArgumentException::class.java) { trial.command(BinderStep.SERVICE, session, nonce) }
    }

    @Test fun failureMessagesDoNotExposeTheAppLabelOrTheChallenge() {
        val d = ArtDiagnostics()
        d.stderr("denied scontext=$context tcontext=u:object_r:fixture:s0\nerror: OD20_REPLY $nonce\n" +
            "error: OD23_AV 1234 DENIED\nerror: OD29_REJECT PRIVATE\n")
        val report = d.failure(false).joinToString("\n")
        assertTrue("denied" in report && "[context]" in report)
        assertFalse("fixture" in report || "c22" in report || "OD20_" in report || nonce in report)
        assertFalse("OD23_" in report || "1234" in report || "OD29_" in report || "PRIVATE" in report)
    }

    @Test fun generatedFilesystemsStageTheManagerOnlyAfterTheProbe() {
        val dir = System.getenv("ORIGIN_FS_FIXTURES")
        assumeTrue(!dir.isNullOrBlank())
        val fixtures = File(requireNotNull(dir))
        val base = folder.newFolder()
        for (format in listOf("erofs", "ext4")) {
            for (valid in listOf(true, false)) {
                Arm64Trial.inWorkspace(base) { work ->
                    File(fixtures, "modules.$format").inputStream().use { input ->
                        val tree = ImageTree.open(RawImage(input.channel, true), true)
                        val stager = TrialStager(work, mutableListOf()) {}
                        val root = stager.prepare(tree).root
                        stager.prepareArt(tree, "dex\n039\u0000".toByteArray() + ByteArray(104), true)
                        assertTrue("dir.art = /system/bin" in File(root, ART_CONFIG).readLines())
                        assertFalse("dir.art = /system/bin" in ArtTrial.linkerConfig())
                        if (valid) {
                            stager.prepareBinder(tree, File(fixtures, "probe.elf").readBytes())
                            assertEquals("binderfs/binder", Files.readSymbolicLink(File(root, "dev/binder").toPath()).toString())
                            assertFalse(File(root, MANAGER).exists())
                            assertFalse(File(root, "system/lib64/libbinder.so").exists())
                            assertEquals(ManagerLinker.SYSTEM, stager.prepareManager(tree, context.toByteArray()))
                            val area = File(root, "dev/__properties__")
                            assertFalse(area.exists())
                            val request = "OD22_LISTEN\nOD22_SET 512 servicemanager.ready=true\n"
                            stager.publishReady("OD22_MANAGER 512\n", request)
                            assertEquals(131072L, area.length())
                            assertFalse(Files.getPosixFilePermissions(area.toPath()).any { it.name.endsWith("_WRITE") })
                            assertThrows(LayoutError::class.java) { stager.publishReady("OD22_MANAGER 512\n", request) }
                            stager.prepareRegistryClient(tree)
                            assertTrue(File(root, SERVICE_TOOL).isFile)
                            assertFalse(File(root, BOOT_LINKER).exists())
                            for (file in listOf(MANAGER, BINDER_PROBE, "system/lib64/libbinder.so",
                                "system/lib64/libsmdep.so", "system/etc/selinux/plat_service_contexts")) {
                                val path = File(root, file).toPath()
                                assertTrue(file, Files.isRegularFile(path))
                                assertFalse(Files.getPosixFilePermissions(path).any { it.name.endsWith("_WRITE") })
                            }
                            assertEquals(context, File(root, "proc/thread-self/attr/current").readText())
                            assertTrue(File(root, "sys/fs/selinux").isDirectory)
                            val policy = File(root, "sys/fs/selinux")
                            assertEquals("1", File(policy, "enforce").readText())
                            assertFalse(File(policy, "access").exists())
                            assertEquals("3", File(policy, "class/service_manager/perms/list").readText())
                            for (file in policy.walkTopDown().filter { it.isFile }) {
                                assertFalse(Files.getPosixFilePermissions(file.toPath()).any { it.name.endsWith("_WRITE") })
                            }
                            assertTrue(File(root, "dev/kmsg").isFile)
                            assertFalse(File(root, "vendor").exists())
                        } else {
                            assertThrows(LayoutError::class.java) {
                                stager.prepareBinder(tree, File(fixtures, "bad-probe.elf").readBytes())
                            }
                            assertFalse(File(root, "dev/binderfs").exists())
                            assertFalse(File(root, MANAGER).exists())
                        }
                    }
                }
                assertTrue(base.listFiles()!!.isEmpty())
            }
        }
    }
}
