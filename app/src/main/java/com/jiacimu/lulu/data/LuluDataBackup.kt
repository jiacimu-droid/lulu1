package com.jiacimu.lulu.data

import android.content.Context
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import java.util.zip.CRC32

/**
 * 整机数据备份：把应用私有数据目录打成一个 zip。
 *
 * 为什么是这个形态：之前教训是备份放在 app 自己肚子里（filesDir），
 * 卸载时系统会连备份一起清掉。所以这个备份不写 app 私有空间，
 * 而是由用户在系统文件选择器里挑一个位置保存（比如下载文件夹），
 * 那个文件卸了 app 也还在。恢复时先把备份读进暂存区、整包校验
 * 通过才标记“待恢复”，下次启动、在任何数据层读文件之前，
 * 再把备份解压覆盖回数据目录并重启后生效。
 *
 * 备份范围：数据目录下除缓存（cache、code_cache）和恢复暂存区
 * 之外的一切，包括设置、聊天与时间线、各角色数据、日记与词库、
 * 模型皮套。备份里含登录密钥等私密内容，设置页会提醒用户
 * 不要把备份文件发给别人。
 *
 * 纯 File 的三个核心函数（exportZip / validateZip / restoreZip）
 * 不碰任何 Android API，单元测试用临时目录就能跑，不要
 * 再把 org.json 之类带进纯单测（之前 #5903 就是这么挂的）。
 */
object LuluDataBackup {
    const val SCHEMA_VERSION = 1
    const val MANIFEST_NAME = "lulu-backup.json"
    const val STAGING_DIR_NAME = "pending_restore"
    const val STAGING_ZIP_NAME = "backup.zip"
    const val PENDING_FLAG_NAME = "pending"
    const val RESULT_FILE_NAME = "lulu_restore_result.txt"

    private const val SWAP_DIR = "sidecars-v1"
    private const val SWAP_JOURNAL = "$SWAP_DIR/installing"

    private val EXCLUDED_TOP_DIRS = setOf("cache", "code_cache")

    data class ExportResult(val fileCount: Int, val totalBytes: Long)
    data class ValidatedZip(val entryCount: Int)

    sealed interface RestoreOutcome {
        data object None : RestoreOutcome
        data class Applied(val fileCount: Int) : RestoreOutcome
        data class Failed(val reason: String) : RestoreOutcome
    }

    /** 把 [dataDir] 打包写进 [out]，返回文件数与总字节数。 */
    fun exportZip(dataDir: File, out: OutputStream): ExportResult {
        var files = 0
        var bytes = 0L
        ZipOutputStream(BufferedOutputStream(out)).use { zip ->
            zip.putNextEntry(ZipEntry(MANIFEST_NAME))
            zip.write(manifestJson().toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            fun walk(dir: File, rel: String, photos: QqPhotoPublication.Backup) {
                val children = dir.listFiles()?.sortedBy { it.name } ?: return
                for (child in children) {
                    val childRel = if (rel.isEmpty()) child.name else "$rel/${child.name}"
                    if (rel.isEmpty() && child.isDirectory && child.name in EXCLUDED_TOP_DIRS) continue
                    if (rel == "files/qq-user-photos" && photos.excluded(child)) continue
                    if (childRel == "files/$STAGING_DIR_NAME" ||
                        childRel.startsWith("files/$STAGING_DIR_NAME/")
                    ) continue
                    if (childRel in setOf("databases/${ChatRowStorage.FILE_NAME}-journal",
                            "databases/${ChatRowStorage.FILE_NAME}-wal", "databases/${ChatRowStorage.FILE_NAME}-shm")) continue
                    if (child.isDirectory) {
                        zip.putNextEntry(ZipEntry("$childRel/"))
                        zip.closeEntry()
                        walk(child, childRel, photos)
                    } else if (child.isFile) {
                        zip.putNextEntry(ZipEntry(childRel))
                        if (childRel == "databases/${ChatRowStorage.FILE_NAME}") {
                            ChatRowStorage.copyForBackup {
                                FileInputStream(child).use { input -> input.copyTo(zip) }
                                photos.databaseCopied()
                            }
                        } else FileInputStream(child).use { input -> input.copyTo(zip) }
                        zip.closeEntry()
                        files += 1
                        bytes += child.length()
                    }
                }
            }
            QqPhotoPublication.Backup().use { walk(dataDir, "", it) }
        }
        return ExportResult(files, bytes)
    }

    /** 整包读一遍校验（CRC 不对或截断都会抛），返回条目数。 */
    fun validateZip(input: InputStream): ValidatedZip {
        // 先落到临时文件再用 ZipFile 校验：流式 ZipInputStream 读到
        // 截断处只会返回 null（当作“读完了”），截断的包也能蒙混过关，
        // 而 ZipFile 必须解析中央目录，缺尾巴会直接抛 ZipException。
        // 这是 #5905 的教训：损坏的备份绝不能被当成好的放行。
        val temp = File.createTempFile("lulu-validate-", ".zip")
        try {
            input.use { source -> FileOutputStream(temp).use { dest -> source.copyTo(dest) } }
            return validateZipFile(temp)
        } finally {
            temp.delete()
        }
    }

    fun validateZipFile(file: File): ValidatedZip = validateZipFile(file, hashSetOf())

    private fun validateZipFile(file: File, seenPaths: MutableSet<String>): ValidatedZip {
        var entries = 0
        var schema: Int? = null
        ZipFile(file).use { zip ->
            for (entry in zip.entries().toList()) {
                validateEntryPath(entry.name)
                require(seenPaths.add(entry.name)) { "备份含重复路径：${entry.name}" }
                entries += 1
                zip.getInputStream(entry).use { stream ->
                    val checksum = CRC32()
                    if (entry.name == MANIFEST_NAME) {
                        if (entry.size > 16_384L) throw IOException("备份清单异常过大")
                        val bytes = stream.readBytes()
                        checksum.update(bytes)
                        val text = bytes.toString(Charsets.UTF_8)
                        schema = Regex("\"schemaVersion\"\\s*:\\s*(\\d+)")
                            .find(text)?.groupValues?.get(1)?.toIntOrNull()
                    } else {
                        val buffer = ByteArray(8192)
                        while (true) {
                            val n = stream.read(buffer)
                            if (n < 0) break
                            if (n > 0) checksum.update(buffer, 0, n)
                        }
                    }
                    // ZipFile verifies the central directory but does not
                    // guarantee CRC validation of every getInputStream payload.
                    if (entry.crc >= 0 && checksum.value != entry.crc)
                        throw IOException("备份数据校验失败：${entry.name}")
                }
            }
        }
        // 备份必须带清单且版本一致：没有清单的 zip（哪怕条目都完好）
        // 也不是露露备份，不能放行。
        if (schema != SCHEMA_VERSION) {
            throw IOException("不是有效的露露备份：缺少清单或版本不对（schema=$schema）")
        }
        return ValidatedZip(entries)
    }

    /** A damaged archive must never start writing data before full CRC and
     * central-directory validation. The staged app import uses the file form
     * below to avoid copying an already-staged archive twice.
     */
    fun restoreZip(dataDir: File, input: InputStream): Int {
        val candidate = File.createTempFile("lulu-restore-checked-", ".zip")
        try {
            input.use { source ->
                FileOutputStream(candidate).use { dest -> source.copyTo(dest) }
            }
            return restoreVerifiedZip(dataDir, candidate)
        } finally {
            candidate.delete()
        }
    }

    @Synchronized
    private fun restoreVerifiedZip(dataDir: File, archive: File): Int {
        val overlay = SidecarOverlay(dataDir.canonicalFile)
        // A killed process leaves the verified ZIP and pending flag for another cold start.
        // Undo an unfinished swap before choosing the affected paths for that attempt.
        if (overlay.interrupted) ChatRowStorage.copyForBackup { overlay.rollback() }
        if (!archive.isFile) throw IOException("备份文件不见了")
        val entries = linkedSetOf<String>()
        validateZipFile(archive, entries)
        overlay.prepare(entries)
        try {
            val count = FileInputStream(archive).use { extractValidatedZip(dataDir, it, overlay) }
            if (overlay.affected.isNotEmpty()) ChatRowStorage.copyForBackup { overlay.install(entries) }
            return count
        } finally {
            if (overlay.affected.isNotEmpty()) overlay.discardFinished()
        }
    }

    /**
     * Only replace a colliding Android generation, not all data in a directory.
     * SharedPreferences prefers .xml.bak on first read. A chat DB is exported
     * closed, without its hot journal/WAL. Neither may inherit a *local* sidecar.
     * An archive which supplies its own backup keeps Android's original semantics.
     */
    private class SidecarOverlay(private val root: File) {
        private val scratch = File(root, "files/$STAGING_DIR_NAME/$SWAP_DIR")
        private val journal = File(root, "files/$STAGING_DIR_NAME/$SWAP_JOURNAL")
        val interrupted get() = journal.isFile
        private val chat = "shared_prefs/lulu_chat_store.xml"
        private val db = "databases/${ChatRowStorage.FILE_NAME}"
        private val logs = listOf("$db-journal", "$db-wal", "$db-shm")
        private val pref = Regex("""shared_prefs/[^/]+\.xml""")
        val affected = linkedSetOf<String>()

        fun prepare(entries: Set<String>) {
            for (name in entries) {
                if (pref.matches(name) && "$name.bak" !in entries && File(root, "$name.bak").exists()) {
                    affected += name
                    affected += "$name.bak"
                }
            }
            if (db in entries && (chat in affected || logs.any { File(root, it).exists() })) {
                affected += db
                affected += logs
                if (chat in entries) affected += chat
                if ("$chat.bak" in entries) affected += "$chat.bak"
            }
            if (affected.isEmpty()) return
            check(scratch.canonicalFile == scratch)
            discardFinished()
            for (name in affected) {
                val file = destination(name)
                check(!file.exists() || file.isFile) { "恢复目标不是普通文件" }
            }
        }

        private fun destination(name: String): File {
            validateEntryPath(name)
            require(pref.matches(name.removeSuffix(".bak")) || name == db || name in logs)
            val file = File(root, name)
            require(file.canonicalFile == file && !Files.isSymbolicLink(file.toPath()))
            return file
        }

        fun incoming(name: String) = File(scratch, "new/$name")
        private fun previous(name: String) = File(scratch, "old/$name")

        private fun move(source: File, target: File) {
            require(source.canonicalFile == source && source.isFile && target.canonicalFile == target)
            target.parentFile!!.mkdirs()
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        }

        fun install(entries: Set<String>) {
            check(affected.all { (it in entries) == incoming(it).isFile }) { "恢复文件与清单不符" }
            // No live files have moved yet. Missing targets must become absent again
            // if activation stops after installing a new file.
            val intent = File(scratch, "prepared")
            FileOutputStream(intent).use { out ->
                val data = DataOutputStream(out)
                data.writeInt(affected.size)
                for (name in affected) {
                    val file = destination(name)
                    check(!file.exists() || file.isFile) { "恢复目标发生变化" }
                    data.writeUTF(name)
                    data.writeBoolean(file.exists())
                }
                out.fd.sync()
            }
            move(intent, journal)
            try {
                for (name in affected) {
                    val target = destination(name)
                    if (target.exists()) move(target, previous(name))
                }
                for (name in affected) {
                    val staged = incoming(name)
                    if (staged.isFile) move(staged, destination(name))
                }
                check(journal.delete()) { "恢复提交失败" }
            } catch (failure: Exception) {
                rollback()
                throw failure
            }
        }

        fun rollback() {
            check(scratch.canonicalFile == scratch && journal.canonicalFile == journal)
            val originals = DataInputStream(journal.inputStream()).use { data ->
                buildList {
                    repeat(data.readInt()) { add(data.readUTF() to data.readBoolean()) }
                    check(isNotEmpty() && data.read() == -1) { "恢复记录不完整" }
                }
            }
            // Leave the journal and any obstructed originals in place, but an
            // unrelated obstruction must not stop us restoring the other pairs.
            var blocked: Exception? = null
            for ((name, wasPresent) in originals) {
                try {
                    val target = destination(name)
                    check(!target.exists() || target.isFile) { "恢复目标不是普通文件" }
                    val saved = previous(name)
                    if (saved.isFile) move(saved, target)
                    else if (!wasPresent && target.isFile && !incoming(name).exists()) move(target, incoming(name))
                    check(target.isFile == wasPresent) { "原文件尚未复原" }
                } catch (error: Exception) {
                    if (blocked == null) blocked = error
                }
            }
            blocked?.let { throw it }
            check(journal.delete()) { "旧数据回滚未确认" }
        }

        fun discardFinished() {
            if (!interrupted && scratch.exists()) {
                check(scratch.canonicalFile == scratch && scratch.deleteRecursively()) { "无法清理恢复暂存" }
            }
        }
    }

    private fun validateEntryPath(name: String) {
        // Reject traversal and Windows separators before extracting any file,
        // not just when the corrupt ZIP reaches that entry.
        require(name.isNotBlank() && !name.startsWith("/") && !name.startsWith("./") &&
            !name.contains("..") && name.removeSuffix("/").split('/').none { it == "." || it.isEmpty() } &&
            !name.contains('\\')) {
            "备份里有非法路径：$name"
        }
    }

    /**
     * Already-validated ZIP: overlay files. Existing unmentioned files are
     * intentionally left in place, so in-place restore is NOT an exact clone.
     */
    private fun extractValidatedZip(dataDir: File, input: InputStream, overlay: SidecarOverlay): Int {
        var files = 0
        val base = dataDir.canonicalPath + File.separator
        ZipInputStream(BufferedInputStream(input)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val name = entry.name
                if (name == MANIFEST_NAME) {
                    zip.closeEntry()
                    continue
                }
                validateEntryPath(name)
                if (name == "files/$STAGING_DIR_NAME" ||
                    name.startsWith("files/$STAGING_DIR_NAME/")
                ) {
                    zip.closeEntry()
                    continue
                }
                val guarded = name in overlay.affected
                val target = if (guarded) overlay.incoming(name) else File(dataDir, name)
                require(target.canonicalPath.startsWith(base)) {
                    "备份路径超出数据目录：$name"
                }
                if (entry.isDirectory) {
                    target.mkdirs()
                } else {
                    target.parentFile?.mkdirs()
                    FileOutputStream(target).use { out ->
                        zip.copyTo(out)
                        if (guarded) out.fd.sync()
                    }
                    files += 1
                }
                zip.closeEntry()
            }
        }
        return files
    }

    // ---- Context 薄壳：只负责取目录与暂存标记 ----

    fun dataDir(context: Context): File = File(context.applicationInfo.dataDir)

    fun stagingDir(context: Context): File = File(context.filesDir, STAGING_DIR_NAME)

    // A pending ZIP alone is not a barrier: Settings stages the next cold
    // start while the current generation is still usable. Only an unfinished
    // switch may have left a mixture of generations at the live paths.
    internal fun switchUnresolved(context: Context): Boolean =
        File(stagingDir(context), SWAP_JOURNAL).isFile

    internal class SwitchPending : IOException("备份数据尚未复原，请保留原 ZIP 并重试。")

    internal fun requireStableGeneration(context: Context) {
        if (switchUnresolved(context)) throw SwitchPending()
    }

    fun hasPendingRestore(context: Context): Boolean =
        File(stagingDir(context), PENDING_FLAG_NAME).exists()

    fun readRestoreResult(context: Context): String? =
        File(context.filesDir, RESULT_FILE_NAME).takeIf { it.isFile }
            ?.readText().orEmpty().ifBlank { null }

    fun clearRestoreResult(context: Context) {
        File(context.filesDir, RESULT_FILE_NAME).delete()
    }

    /** Stage the next candidate atomically. A broken second import must not
     * overwrite an earlier valid ZIP already marked for restoration.
     */
    @Synchronized
    internal fun stageZip(staging: File, input: InputStream): ValidatedZip {
        if (File(staging, SWAP_JOURNAL).isFile) input.use { throw SwitchPending() }
        if (!staging.isDirectory && !staging.mkdirs())
            throw IOException("无法创建恢复暂存目录")
        val candidate = File.createTempFile("candidate-", ".zip", staging)
        try {
            input.use { source ->
                FileOutputStream(candidate).use { dest -> source.copyTo(dest) }
            }
            val validated = validateZipFile(candidate)
            val ready = File(staging, STAGING_ZIP_NAME)
            if (!candidate.renameTo(ready)) throw IOException("无法保存已校验的恢复包")
            val flag = File(staging, PENDING_FLAG_NAME)
            if (!flag.isFile && !flag.createNewFile()) throw IOException("无法登记待恢复状态")
            return validated
        } finally {
            candidate.delete()
        }
    }

    fun stageForRestore(context: Context, input: InputStream): ValidatedZip =
        stageZip(stagingDir(context), input)

    /**
     * 启动时、在任何数据层读文件之前调用一次。
     * 无待恢复标记时直接返回 None，不碰数据。
     */
    @Synchronized
    fun applyPendingRestoreIfNeeded(context: Context): RestoreOutcome {
        val staging = stagingDir(context)
        val flag = File(staging, PENDING_FLAG_NAME)
        val zipFile = File(staging, STAGING_ZIP_NAME)
        val requested = flag.exists()
        if (!requested && !switchUnresolved(context)) return RestoreOutcome.None
        return try {
            if (!requested) {
                // Restore parked originals even if the pending flag was lost;
                // never start a new import from an unmarked ZIP.
                ChatRowStorage.copyForBackup { SidecarOverlay(dataDir(context).canonicalFile).rollback() }
                throw IOException("恢复标记丢失，已还原暂存的原文件")
            }
            val count = restoreVerifiedZip(dataDir(context), zipFile)
            staging.deleteRecursively()
            writeResult(context, "成功：已恢复 $count 个文件（${Instant.now()}）。")
            RestoreOutcome.Applied(count)
        } catch (error: Exception) {
            // A failed rollback still owns the saved generation. Keep the archive
            // and pending marker for the next startup instead of deleting its undo log.
            if (requested && !switchUnresolved(context)) runCatching { staging.deleteRecursively() }
            // A ZIP can be valid but the filesystem may fail mid-apply (e.g.
            // disk full). Do not claim the original data is untouched.
            writeResult(context, "失败：${error.message.orEmpty()}。若恢复已开始，部分文件可能被覆盖；请保留原 ZIP 并重试，勿依赖未完整恢复的数据。")
            RestoreOutcome.Failed(error.message.orEmpty())
        }
    }

    private fun writeResult(context: Context, text: String) {
        runCatching {
            File(context.filesDir, RESULT_FILE_NAME).writeText(text)
        }
    }

    private fun manifestJson(): String =
        "{\"schemaVersion\":$SCHEMA_VERSION,\"exportedAt\":\"${Instant.now()}\"}"
}
