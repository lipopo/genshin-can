package com.teyvat.companion.data.repository

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.charset.Charset
import java.util.zip.ZipInputStream

@Serializable
data class BoundModel3D(
    val avatarId: Int,
    val avatarName: String = "",
    val format: String, // "glb", "gltf", "vrm", "pmx", "builtin_demo"
    val entryRelPath: String, // relative to modelsRootDir, or asset path when builtin_demo
    val displayFileName: String,
    val sourceLabel: String, // "本地文件" / "ZIP模型包" / "URL下载" / "ADB目录" / "内置示例GLB"
    val totalBytes: Long = 0L,
    val updatedAtMs: Long = System.currentTimeMillis()
)

@Serializable
private data class Model3DRegistry(
    val models: Map<Int, BoundModel3D> = emptyMap()
)

class Model3DRepository(
    val modelsRootDir: File,
    val dropImportDir: File?,
    private val httpClient: OkHttpClient,
    private val json: Json
) {
    constructor(context: Context, httpClient: OkHttpClient, json: Json) : this(
        modelsRootDir = File(context.filesDir, "models3d"),
        dropImportDir = context.getExternalFilesDir("models3d_drop"),
        httpClient = httpClient,
        json = json
    )

    private val registryFile: File get() = File(modelsRootDir, "registry.json")

    private val _boundModels = MutableStateFlow<Map<Int, BoundModel3D>>(emptyMap())
    val boundModels: StateFlow<Map<Int, BoundModel3D>> = _boundModels.asStateFlow()

    init {
        modelsRootDir.mkdirs()
        dropImportDir?.mkdirs()
        reloadRegistry()
    }

    fun reloadRegistry() {
        val loaded = runCatching {
            if (!registryFile.exists()) return@runCatching emptyMap()
            val parsed = json.decodeFromString<Model3DRegistry>(registryFile.readText())
            parsed.models.filterValues { entry ->
                entry.format == "builtin_demo" || resolveModelFile(entry.entryRelPath)?.exists() == true
            }
        }.getOrDefault(emptyMap())
        _boundModels.value = loaded
    }

    private fun persistRegistry(map: Map<Int, BoundModel3D>) {
        modelsRootDir.mkdirs()
        registryFile.writeText(json.encodeToString(Model3DRegistry(map)))
        _boundModels.value = map
    }

    fun getBoundModel(avatarId: Int): BoundModel3D? = _boundModels.value[avatarId]

    fun totalStorageBytes(): Long = _boundModels.value.values.sumOf { it.totalBytes }

    fun resolveModelFile(relativePath: String): File? {
        val clean = relativePath.trimStart('/')
        if (clean.isEmpty()) return null
        val target = File(modelsRootDir, clean)
        val rootCanonical = runCatching { modelsRootDir.canonicalPath }.getOrNull() ?: return null
        val targetCanonical = runCatching { target.canonicalPath }.getOrNull() ?: return null
        if (targetCanonical != rootCanonical && !targetCanonical.startsWith(rootCanonical + File.separator)) {
            return null
        }
        return target
    }

    suspend fun bindBuiltInDemo(avatarId: Int, avatarName: String): BoundModel3D = withContext(Dispatchers.IO) {
        val bound = BoundModel3D(
            avatarId = avatarId,
            avatarName = avatarName,
            format = "builtin_demo",
            entryRelPath = "viewer3d/demo_vision_crystal.glb",
            displayFileName = "demo_vision_crystal.glb",
            sourceLabel = "内置示例 GLB",
            totalBytes = 0L,
            updatedAtMs = System.currentTimeMillis()
        )
        persistRegistry(_boundModels.value + (avatarId to bound))
        bound
    }

    suspend fun unbindModel(avatarId: Int) = withContext(Dispatchers.IO) {
        val dir = File(modelsRootDir, avatarId.toString())
        if (dir.exists()) {
            dir.deleteRecursively()
        }
        persistRegistry(_boundModels.value - avatarId)
    }

    suspend fun importFromUri(
        avatarId: Int,
        avatarName: String,
        contentResolver: ContentResolver,
        uri: Uri
    ): Result<BoundModel3D> = withContext(Dispatchers.IO) {
        runCatching {
            val fileName = queryDisplayName(contentResolver, uri) ?: "model.glb"
            contentResolver.openInputStream(uri)?.use { stream ->
                importFromStream(
                    avatarId = avatarId,
                    avatarName = avatarName,
                    fileName = fileName,
                    inputStream = stream,
                    sourceLabel = if (fileName.endsWith(".zip", ignoreCase = true)) "ZIP 模型包" else "本地文件"
                )
            } ?: error("无法打开所选文件流")
        }
    }

    suspend fun importFromUrl(
        avatarId: Int,
        avatarName: String,
        rawUrl: String
    ): Result<BoundModel3D> = withContext(Dispatchers.IO) {
        runCatching {
            val url = rawUrl.trim()
            require(url.startsWith("https://") || url.startsWith("http://")) {
                "请输入以 http:// 或 https:// 开头的模型直链"
            }
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", "TeyvatCompanion/1.0")
                .build()
            httpClient.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) error("下载失败 HTTP ${resp.code}")
                val body = resp.body ?: error("响应体为空")
                val pathPart = url.substringBefore('?').substringAfterLast('/').ifBlank { "remote_model.glb" }
                val safeName = if (hasSupportedExtension(pathPart)) pathPart else "$pathPart.glb"
                body.byteStream().use { stream ->
                    importFromStream(
                        avatarId = avatarId,
                        avatarName = avatarName,
                        fileName = safeName,
                        inputStream = stream,
                        sourceLabel = "URL 直链下载"
                    )
                }
            }
        }
    }

    /**
     * Scans `Android/data/com.teyvat.companion/files/models3d_drop/` for files named
     * `<avatarId>.glb`, `<avatarId>.zip`, `<avatarName>.glb`, or `<avatarName>.zip`.
     */
    suspend fun scanDropFolder(
        avatarLookup: Map<Int, String>
    ): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            val dir = dropImportDir ?: error("外部导入目录不可用")
            dir.mkdirs()
            val files = dir.listFiles()?.filter { it.isFile && hasSupportedExtension(it.name) }.orEmpty()
            if (files.isEmpty()) return@runCatching 0

            val nameToId = avatarLookup.entries.associate { (id, name) -> name.trim() to id }
            var importedCount = 0
            for (file in files) {
                val stem = file.nameWithoutExtension.trim()
                val avatarId = stem.toIntOrNull()
                    ?: stem.substringBefore('_').toIntOrNull()
                    ?: nameToId[stem]
                    ?: avatarLookup.entries.firstOrNull { stem.contains(it.value) && it.value.length >= 2 }?.key
                    ?: continue
                val avatarName = avatarLookup[avatarId] ?: stem
                FileInputStream(file).use { fis ->
                    importFromStream(
                        avatarId = avatarId,
                        avatarName = avatarName,
                        fileName = file.name,
                        inputStream = fis,
                        sourceLabel = "ADB 批量目录"
                    )
                }
                importedCount++
            }
            importedCount
        }
    }

    internal fun importFromStream(
        avatarId: Int,
        avatarName: String,
        fileName: String,
        inputStream: InputStream,
        sourceLabel: String
    ): BoundModel3D {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        val targetDir = File(modelsRootDir, avatarId.toString())
        if (targetDir.exists()) targetDir.deleteRecursively()
        targetDir.mkdirs()

        val entryFile: File
        val format: String

        if (ext == "zip") {
            extractZipSafely(inputStream, targetDir)
            val discovered = findBestModelEntry(targetDir)
                ?: run {
                    targetDir.deleteRecursively()
                    error("压缩包中未找到支持的 3D 模型文件（.glb / .gltf / .vrm / .pmx / .pmd）")
                }
            entryFile = discovered.first
            format = discovered.second
        } else if (ext in setOf("glb", "gltf", "vrm", "pmx", "pmd")) {
            val cleanName = sanitizeFileName(fileName)
            entryFile = File(targetDir, cleanName)
            FileOutputStream(entryFile).use { out -> inputStream.copyTo(out) }
            format = if (ext == "pmd") "pmx" else ext
        } else {
            targetDir.deleteRecursively()
            error("不支持的文件格式 .$ext，请导入 .glb / .gltf / .vrm / .pmx 或含模型与贴图的 .zip 压缩包")
        }

        val relPath = entryFile.relativeTo(modelsRootDir).invariantSeparatorsPath
        val totalBytes = calculateDirSize(targetDir)
        val bound = BoundModel3D(
            avatarId = avatarId,
            avatarName = avatarName,
            format = format,
            entryRelPath = relPath,
            displayFileName = entryFile.name,
            sourceLabel = sourceLabel,
            totalBytes = totalBytes,
            updatedAtMs = System.currentTimeMillis()
        )
        persistRegistry(_boundModels.value + (avatarId to bound))
        return bound
    }

    private fun extractZipSafely(inputStream: InputStream, destDir: File) {
        val destCanonical = destDir.canonicalPath
        val buffered = BufferedInputStream(inputStream)
        buffered.mark(64 * 1024 * 1024)
        // Try UTF-8 first; if malformed (common for Windows Chinese/Japanese MMD zips), fallback to GBK
        try {
            unzipWithCharset(buffered, destDir, destCanonical, Charsets.UTF_8)
        } catch (e: IllegalArgumentException) {
            destDir.deleteRecursively()
            destDir.mkdirs()
            buffered.reset()
            val gbk = runCatching { Charset.forName("GBK") }.getOrDefault(Charsets.ISO_8859_1)
            unzipWithCharset(buffered, destDir, destCanonical, gbk)
        }
    }

    private fun unzipWithCharset(
        inputStream: InputStream,
        destDir: File,
        destCanonical: String,
        charset: Charset
    ) {
        val zis = ZipInputStream(inputStream, charset)
        var entry = zis.nextEntry
        while (entry != null) {
            val rawName = entry.name.replace('\\', '/')
            if (rawName.isNotBlank() && !rawName.startsWith("__MACOSX/")) {
                val outFile = File(destDir, rawName)
                val outCanonical = outFile.canonicalPath
                if (outCanonical != destCanonical && !outCanonical.startsWith(destCanonical + File.separator)) {
                    throw SecurityException("检测到非法压缩包路径: $rawName")
                }
                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    FileOutputStream(outFile).use { fos -> zis.copyTo(fos) }
                }
            }
            zis.closeEntry()
            entry = zis.nextEntry
        }
    }

    private fun findBestModelEntry(root: File): Pair<File, String>? {
        val allFiles = root.walkTopDown().filter { it.isFile }.toList()
        val priority = listOf("glb", "vrm", "gltf", "pmx", "pmd")
        for (ext in priority) {
            val matches = allFiles.filter { it.extension.equals(ext, ignoreCase = true) }
            if (matches.isNotEmpty()) {
                // Prefer the largest non-lite mesh file when multiple variants exist in an MMD pack
                val best = matches.sortedWith(
                    compareBy<File> {
                        val lower = it.name.lowercase()
                        lower.contains("lite") || lower.contains("low") || lower.contains("简")
                    }.thenByDescending { it.length() }
                ).first()
                val normalizedFormat = if (ext == "pmd") "pmx" else ext
                return best to normalizedFormat
            }
        }
        return null
    }

    private fun calculateDirSize(dir: File): Long =
        dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    private fun sanitizeFileName(name: String): String =
        name.substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("[^A-Za-z0-9._\\-\\u4E00-\\u9FA5]"), "_")
            .ifBlank { "model.glb" }

    private fun hasSupportedExtension(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase()
        return ext in setOf("glb", "gltf", "vrm", "pmx", "pmd", "zip")
    }

    private fun queryDisplayName(resolver: ContentResolver, uri: Uri): String? {
        return runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/')
    }

    companion object {
        fun mimeTypeFor(path: String): String = when (path.substringAfterLast('.', "").lowercase()) {
            "html" -> "text/html"
            "js" -> "application/javascript"
            "css" -> "text/css"
            "json" -> "application/json"
            "glb", "vrm" -> "model/gltf-binary"
            "gltf" -> "model/gltf+json"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "webp" -> "image/webp"
            "bmp" -> "image/bmp"
            "tga" -> "image/x-tga"
            else -> "application/octet-stream"
        }
    }
}
