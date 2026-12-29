// SPDX-License-Identifier: GPL-3.0-only
package dev.winzie.origindroid

import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.zip.ZipFile

/** Keep partial imports out of the runnable directory. The source document is never modified. */
class Vrom(private val base: File) {
    val guest = File(base, "guest13")
    private val staging = File(base, "importing")
    private val names = listOf("system.img", "vendor.img")
    private val limit = 8L shl 30
    private val manifestLimit = 64 * 1024L

    fun ready(): Boolean = guest.isDirectory && File(guest, "manifest.json").isFile &&
        names.all { File(guest, it).length() >= 1082 } && !File(guest, "ramdisk.img").exists()

    private fun checkManifest(json: JSONObject) {
        require(json.optString("kind") == "waydroid" && json.optInt("apiLevel") == 33 &&
            json.optString("androidVersion") == "13") { "Choose the Waydroid Android 13 .vrom." }
        val abis = json.getJSONArray("supportedAbis")
        require(abis.length() == 1 && abis.getString(0) == "arm64-v8a" &&
            !json.optBoolean("has32BitSupport", false)) { "An ARM64-only guest is required." }
        val hashes = json.getJSONObject("sha256")
        require(hashes.length() == 2 && names.all { hashes.optString(it).matches(Regex("[0-9a-fA-F]{64}")) }) {
            "The manifest must include both image checksums."
        }
    }

    private fun copy(input: InputStream, out: OutputStream, max: Long, stage: String,
                     progress: (String) -> Unit, digest: MessageDigest? = null): Long {
        val buf = ByteArray(512 * 1024)
        var count = 0L
        var next = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            count += n
            require(count <= max) { "Package size exceeds the permitted limit." }
            if (count >= next) {
                require(base.usableSpace > 32L.shl(20)) { "Free more storage before importing." }
                progress("$stage · ${count shr 20} MiB")
                next = count + (16L shl 20)
            }
            digest?.update(buf, 0, n)
            out.write(buf, 0, n)
        }
        return count
    }

    fun install(source: InputStream, progress: (String) -> Unit) {
        require(!guest.exists()) { "A guest is already installed." }
        if (staging.exists()) check(staging.deleteRecursively())
        check(staging.mkdirs())
        try {
            val archive = File(staging, "input.zip")
            archive.outputStream().use { copy(source, it, limit, "Copying package", progress) }
            ZipFile(archive).use { zip ->
                require(zip.size() == 3 && zip.entries().asSequence().map { it.name }.toSet() ==
                    (names + "manifest.json").toSet()) {
                    "Use a .vrom with only manifest.json, system.img and vendor.img. No ramdisk or OTA."
                }
                val meta = zip.getEntry("manifest.json")
                require(meta.size in 1..manifestLimit) { "Invalid manifest size." }
                val manifest = File(staging, "manifest.json")
                zip.getInputStream(meta).use { input ->
                    manifest.outputStream().use { copy(input, it, meta.size, "Reading manifest", progress) }
                }
                val json = JSONObject(manifest.readText())
                checkManifest(json)
                val total = names.sumOf { name ->
                    zip.getEntry(name).size.also { require(it in 1082..limit) { "Invalid image size." } }
                }
                require(total <= limit && base.usableSpace > total + (32L shl 20)) {
                    "Insufficient storage or package too large."
                }
                for (name in names) {
                    val entry = zip.getEntry(name)
                    val image = File(staging, name)
                    val digest = MessageDigest.getInstance("SHA-256")
                    val written = zip.getInputStream(entry).use { input ->
                        image.outputStream().use { output ->
                            copy(input, output, entry.size, "Verifying $name", progress, digest)
                        }
                    }
                    require(written == entry.size) { "Incomplete $name." }
                    val hash = digest.digest().joinToString("") { "%02x".format(it) }
                    require(hash.equals(json.getJSONObject("sha256").getString(name), ignoreCase = true)) {
                        "Checksum mismatch for $name. The original file has been kept."
                    }
                    RandomAccessFile(image, "r").use {
                        it.seek(1080)
                        require(it.readUnsignedShort() == 0x53ef) { "Expected a raw ext filesystem in $name." }
                    }
                }
            }
            check(archive.delete() && staging.renameTo(guest)) { "Could not finish importing the guest." }
        } finally {
            if (staging.exists()) staging.deleteRecursively()
        }
    }
}
