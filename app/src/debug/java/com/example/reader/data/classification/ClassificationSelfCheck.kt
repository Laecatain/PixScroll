package com.example.reader.data.classification

import android.content.Context
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException

/** One invocation on an IO worker. No caller-supplied paths, inputs or result details. */
internal class ClassificationSelfCheck(private val stop: AtomicBoolean) {
    private val results = mutableListOf<String>()
    private class Stopped : Exception()

    private fun <T> step(name: String, block: () -> T): T {
        if (stop.get()) throw Stopped()
        val value = try {
            block()
        } catch (failure: Exception) {
            results += "失败：$name"
            throw failure
        }
        results += "通过：$name"
        return value
    }

    fun run(context: Context): String {
        var owned: Path? = null
        try {
            val directory = step("独占临时目录") {
                val parent = checkNotNull(context.noBackupFilesDir).canonicalFile.toPath()
                Files.createTempDirectory(parent, "classification-check-").also { owned = it }.toFile()
            }
            exercise(directory)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Stopped) {
            results += "已取消"
        } catch (_: Exception) {
            // Also account for failures outside a step (e.g. closing a handle).
            if (results.lastOrNull()?.startsWith("失败：") != true) results += "失败：自检执行"
        } finally {
            owned?.let { path ->
                results += try {
                    removeTree(path)
                    "通过：清理"
                } catch (_: Exception) {
                    "失败：清理"
                }
            }
        }
        return results.joinToString("\n")
    }

    private fun removeTree(path: Path) {
        if (Files.isDirectory(path, NOFOLLOW_LINKS)) {
            Files.newDirectoryStream(path).use { children -> children.forEach { removeTree(it) } }
        }
        Files.delete(path)
    }

    private fun exercise(directory: File) {
        val source = File(directory, "synthetic.json")
        val candidate = File(directory, "synthetic.candidate.db")
        val travel = setOf(ClassificationLabel.TRAVEL)
        val exclusion = FixedLabelCorrection(travel)
        val ids = (1..2).map { n ->
            VideoIdentity("test:$n", VideoStamp("$n.mp4", "/synthetic/$n.mp4", 5000000000L, n.toLong()))
        }
        val first = ids.first()
        val second = ids.last()
        val group = PersonGroup(UUID(1, 2), "face-group-0001")
        val before = ClassificationState(
            classifications = ids.associate { id ->
                id.mediaKey to VideoClassification(id, travel, setOf(group), setOf(OpenTag("山", 2)))
            },
            corrections = mapOf(second.copy(stamp = second.stamp.copy(dateModified = 3)) to exclusion),
            personCorrections = mapOf(first to emptySet()),
            openLabelDecisions = mapOf(first to setOf(OpenLabelDecision("山", "峰"))),
        )
        val after = before.updated(corrections = before.corrections + (first to exclusion))
        val bytes = step("合成 v1") {
            ClassificationStorage(source).save(before)
            source.readBytes()
        }
        step("迁移、初始化与发布候选") {
            PrototypeMigration().migrate(source, candidate)
            check(bytes.contentEquals(source.readBytes()))
        }
        val visible = PrototypeVisibility(sequenceOf(ids))
        val token = step("打开候选") { PrototypeStore.open(candidate) }.use { store ->
            step("校验与读取") {
                store.verifyState(before)
                checkNotNull(store.sourceDigest())
            }
            val old = step("分页与续读") { store.checkPages(visible, ids) }
            step("提交 patch") {
                store.patch(corrections = mapOf(first to exclusion))
                store.verifyState(after)
                check(store.page(visible, PrototypeFilter(labels = travel)).items == listOf(second))
            }
            val current = step("提交后旧页失效") {
                store.reject(visible, old)
                store.checkPages(visible, ids)
            }
            step("失败 patch 回滚与续页保留") {
                // Delete an imported row and its children before excluded() rejects the correction.
                val invalidRows = listOf(
                    FixedLabelCorrection(emptySet()),
                    FixedLabelCorrection(travel, setOf(ClassificationLabel.GAMEPLAY)),
                )
                for (invalid in invalidRows) {
                    expectInvalid {
                        store.patch(classifications = mapOf(second.mediaKey to null), corrections = mapOf(first to invalid))
                    }
                    store.verifyState(after)
                    check(store.page(visible, after = current, size = 1).items == listOf(second))
                }
            }
            current
        }
        step("重开与跨实例旧页失效") {
            PrototypeStore.open(candidate).use {
                it.verifyState(after)
                it.reject(visible, token)
                it.checkPages(visible, ids)
            }
        }
        step("生成并核对 v1 回滚副本") {
            val original = candidate.readBytes()
            val rollback = File(directory, "synthetic.rollback.json")
            exportPrototypeRollback(candidate, rollback)
            check(after.matches(ClassificationStorage(rollback).load()))
            val rebuilt = File(directory, "rebuilt.candidate.db")
            PrototypeMigration().migrate(rollback, rebuilt)
            PrototypeStore.open(rebuilt).use { it.verifyState(after) }
            check(bytes.contentEquals(source.readBytes()))
            check(original.contentEquals(candidate.readBytes()))
        }
        backup(directory, candidate, after)
    }

    private fun PrototypeStore.verifyState(expected: ClassificationState) {
        verify()
        check(expected.matches(load()))
    }

    private fun PrototypeStore.checkPages(visible: PrototypeVisibility, ids: List<VideoIdentity>): PrototypeContinuation {
        val firstPage = page(visible, size = 1)
        check(firstPage.items == ids.take(1))
        val token = checkNotNull(firstPage.next)
        val last = page(visible, after = token, size = 1)
        check(last.items == ids.drop(1) && last.next == null)
        return token
    }

    private fun PrototypeStore.reject(visible: PrototypeVisibility, token: PrototypeContinuation) {
        expectInvalid { page(visible, after = token, size = 1) }
    }

    private fun expectInvalid(block: () -> Unit) {
        try {
            block()
            error("Expected rejection")
        } catch (_: IllegalArgumentException) {
            // Expected for a stale continuation or invalid correction.
        }
    }

    private fun backup(directory: File, candidate: File, expected: ClassificationState) {
        val archive = File(directory, "synthetic.pxbackup")
        val restored = File(directory, "restored.candidate.db")
        val password = CharArray(32)
        try {
            val original = step("备份准备") {
                val random = SecureRandom()
                for (index in password.indices) password[index] = '!' + random.nextInt(94)
                candidate.readBytes()
            }
            step("加密导出") { PrototypeBackup().export(candidate, archive, password.copyOf()) }
            step("还原至新候选") { PrototypeBackup().restore(archive, restored, password.copyOf()) }
            step("备份往返与源库复核") {
                check(original.contentEquals(candidate.readBytes()))
                PrototypeStore.open(restored).use { it.verifyState(expected) }
                PrototypeStore.open(candidate).use { it.verifyState(expected) }
            }
        } finally {
            password.fill('\u0000')
        }
    }
}
