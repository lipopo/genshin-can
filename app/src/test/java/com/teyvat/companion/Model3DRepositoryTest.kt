package com.teyvat.companion

import com.teyvat.companion.data.repository.Model3DRepository
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class Model3DRepositoryTest {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val http = OkHttpClient()

    private fun createTempRepo(): Pair<File, Model3DRepository> {
        val root = Files.createTempDirectory("teyvat_3d_test").toFile()
        val modelsDir = File(root, "models3d")
        val dropDir = File(root, "drop")
        return root to Model3DRepository(modelsDir, dropDir, http, json)
    }

    @Test
    fun `imports glb file and persists across repository reloads`() {
        val (root, repo) = createTempRepo()
        try {
            val fakeGlb = byteArrayOf('g'.code.toByte(), 'l'.code.toByte(), 'T'.code.toByte(), 'F'.code.toByte(), 2, 0, 0, 0)
            val bound = repo.importFromStream(
                avatarId = 10000089,
                avatarName = "芙宁娜",
                fileName = "furina.glb",
                inputStream = ByteArrayInputStream(fakeGlb),
                sourceLabel = "本地文件"
            )
            assertEquals("glb", bound.format)
            assertEquals("10000089/furina.glb", bound.entryRelPath)
            assertNotNull(repo.resolveModelFile(bound.entryRelPath))

            // Reload fresh repository instance to verify registry persistence
            val reloaded = Model3DRepository(File(root, "models3d"), File(root, "drop"), http, json)
            assertEquals("furina.glb", reloaded.getBoundModel(10000089)?.displayFileName)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `imports aplaybox mmd zip and selects primary pmx over lite variant`() {
        val (root, repo) = createTempRepo()
        try {
            val zipBytes = buildZip(
                "芙宁娜/tex/hair.png" to ByteArray(64) { 1 },
                "芙宁娜/furina_lite.pmx" to ByteArray(500) { 2 },
                "芙宁娜/芙宁娜.pmx" to ByteArray(4096) { 3 }
            )
            val bound = repo.importFromStream(
                avatarId = 10000089,
                avatarName = "芙宁娜",
                fileName = "芙宁娜官方模型.zip",
                inputStream = ByteArrayInputStream(zipBytes),
                sourceLabel = "ZIP 模型包"
            )
            assertEquals("pmx", bound.format)
            assertEquals("芙宁娜.pmx", bound.displayFileName)
            assertTrue(bound.entryRelPath.endsWith("芙宁娜/芙宁娜.pmx"))
            assertTrue(repo.resolveModelFile("10000089/芙宁娜/tex/hair.png")?.exists() == true)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test(expected = SecurityException::class)
    fun `rejects zip slip traversal attack`() {
        val (root, repo) = createTempRepo()
        try {
            val evilZip = buildZip("../../evil.glb" to byteArrayOf(1, 2, 3))
            repo.importFromStream(
                avatarId = 10000002,
                avatarName = "神里绫华",
                fileName = "evil.zip",
                inputStream = ByteArrayInputStream(evilZip),
                sourceLabel = "ZIP 模型包"
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `blocks path traversal in resolveModelFile`() {
        val (root, repo) = createTempRepo()
        try {
            assertNull(repo.resolveModelFile("../outside.txt"))
            assertNull(repo.resolveModelFile("10000089/../../secret.txt"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `scans drop folder by avatarId and avatarName`() = runTest {
        val (root, repo) = createTempRepo()
        try {
            val dropDir = repo.dropImportDir!!
            File(dropDir, "10000089.glb").writeBytes(ByteArray(32) { 7 })
            File(dropDir, "雷电将军.zip").writeBytes(buildZip("raiden.pmx" to ByteArray(128) { 9 }))

            val count = repo.scanDropFolder(
                mapOf(10000089 to "芙宁娜", 10000052 to "雷电将军")
            ).getOrThrow()

            assertEquals(2, count)
            assertEquals("glb", repo.getBoundModel(10000089)?.format)
            assertEquals("pmx", repo.getBoundModel(10000052)?.format)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `built in demo glb asset has valid glTF 2 binary header`() {
        val assetFile = File("src/main/assets/viewer3d/demo_vision_crystal.glb")
        assertTrue("demo_vision_crystal.glb should exist at ${assetFile.absolutePath}", assetFile.exists())
        val header = assetFile.readBytes().copyOfRange(0, 12)
        val magic = String(header, 0, 4, Charsets.US_ASCII)
        val version = ByteBuffer.wrap(header, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
        assertEquals("glTF", magic)
        assertEquals(2, version)
    }

    private fun buildZip(vararg entries: Pair<String, ByteArray>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            for ((name, bytes) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }
}
