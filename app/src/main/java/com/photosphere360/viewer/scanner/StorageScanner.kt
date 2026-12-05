package com.photosphere360.viewer.scanner

import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import com.photosphere360.viewer.model.PhotosphereItem
import com.photosphere360.viewer.model.SortField
import com.photosphere360.viewer.model.SortOrder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import kotlin.coroutines.coroutineContext

object StorageScanner {

    private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp")

    suspend fun scanAllPhotospheres(
        context: Context,
        onProgress: (scannedCount: Int, foundCount: Int) -> Unit
    ): List<PhotosphereItem> = withContext(Dispatchers.IO) {
        val roots = getStorageRoots(context)
        val visitedDirs = HashSet<String>(1024)
        val results = ArrayList<PhotosphereItem>(128)
        var scannedCount = 0

        val stack = ArrayDeque<File>()
        roots.forEach { stack.addLast(it) }

        while (stack.isNotEmpty()) {
            coroutineContext.ensureActive()
            val dir = stack.removeLast()

            val canonical = try {
                dir.canonicalPath
            } catch (_: Throwable) {
                continue
            }
            if (!visitedDirs.add(canonical)) continue

            if (isRestrictedAndroidSubdir(canonical)) continue

            val children = dir.listFiles() ?: continue
            for (child in children) {
                coroutineContext.ensureActive()
                if (child.isDirectory) {
                    // Explicitly traverses hidden .folders as well
                    stack.addLast(child)
                } else if (child.isFile) {
                    val ext = child.extension.lowercase()
                    if (ext in IMAGE_EXTENSIONS) {
                        scannedCount++
                        val detection = PhotosphereDetector.inspect(child)
                        if (detection.isPhotosphere) {
                            results.add(
                                PhotosphereItem(
                                    file = child,
                                    path = child.absolutePath,
                                    name = child.name,
                                    dateMillis = resolveTimestampMillis(child),
                                    sizeBytes = child.length(),
                                    width = detection.width,
                                    height = detection.height,
                                    cameraTag = detection.cameraTag
                                )
                            )
                        }
                        if (scannedCount % 40 == 0) {
                            onProgress(scannedCount, results.size)
                        }
                    }
                }
            }
        }

        onProgress(scannedCount, results.size)
        results
    }

    fun sortItems(
        items: List<PhotosphereItem>,
        field: SortField,
        order: SortOrder
    ): List<PhotosphereItem> {
        val comparator = when (field) {
            SortField.DATE -> Comparator<PhotosphereItem> { a, b ->
                val cmp = a.dateMillis.compareTo(b.dateMillis)
                if (cmp != 0) cmp else naturalCompare(a.name, b.name)
            }
            SortField.NAME -> Comparator<PhotosphereItem> { a, b ->
                val cmp = naturalCompare(a.name, b.name)
                if (cmp != 0) cmp else a.dateMillis.compareTo(b.dateMillis)
            }
        }
        return when (order) {
            SortOrder.ASC -> items.sortedWith(comparator)
            SortOrder.DESC -> items.sortedWith(comparator.reversed())
        }
    }

    private fun getStorageRoots(context: Context): List<File> {
        val roots = LinkedHashMap<String, File>()
        fun addIfValid(file: File?) {
            if (file != null && file.exists() && file.isDirectory && file.canRead()) {
                val key = runCatching { file.canonicalPath }.getOrElse { file.absolutePath }
                roots.putIfAbsent(key, file)
            }
        }

        @Suppress("DEPRECATION")
        addIfValid(Environment.getExternalStorageDirectory())

        val sm = context.getSystemService(Context.STORAGE_SERVICE) as? StorageManager
        if (sm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            sm.storageVolumes.forEach { volume ->
                addIfValid(volume.directory)
            }
        }

        context.getExternalFilesDirs(null).forEach { appDir ->
            if (appDir != null) {
                var current: File? = appDir
                while (current != null) {
                    if (current.name == "Android") {
                        addIfValid(current.parentFile)
                        break
                    }
                    current = current.parentFile
                }
            }
        }

        return roots.values.toList()
    }

    private fun isRestrictedAndroidSubdir(canonicalPath: String): Boolean {
        return canonicalPath.endsWith("/Android/data") ||
            canonicalPath.endsWith("/Android/obb") ||
            canonicalPath.contains("/Android/data/") ||
            canonicalPath.contains("/Android/obb/")
    }

    private fun resolveTimestampMillis(file: File): Long {
        val lastMod = file.lastModified()
        return try {
            val attrs = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
            val created = attrs.creationTime().toMillis()
            val modified = attrs.lastModifiedTime().toMillis()
            maxOf(lastMod, modified, created)
        } catch (_: Throwable) {
            lastMod
        }
    }

    private fun naturalCompare(a: String, b: String): Int {
        var i = 0
        var j = 0
        val lenA = a.length
        val lenB = b.length

        while (i < lenA && j < lenB) {
            val ca = a[i]
            val cb = b[j]

            if (ca.isDigit() && cb.isDigit()) {
                var endA = i
                while (endA < lenA && a[endA].isDigit()) endA++
                var endB = j
                while (endB < lenB && b[endB].isDigit()) endB++

                val numA = a.substring(i, endA).trimStart('0')
                val numB = b.substring(j, endB).trimStart('0')

                if (numA.length != numB.length) {
                    return numA.length.compareTo(numB.length)
                }
                val numCmp = numA.compareTo(numB)
                if (numCmp != 0) return numCmp

                val rawLenCmp = (endA - i).compareTo(endB - j)
                if (rawLenCmp != 0) return rawLenCmp

                i = endA
                j = endB
            } else {
                val lowerA = ca.lowercaseChar()
                val lowerB = cb.lowercaseChar()
                if (lowerA != lowerB) return lowerA.compareTo(lowerB)
                i++
                j++
            }
        }
        return (lenA - i).compareTo(lenB - j)
    }
}
