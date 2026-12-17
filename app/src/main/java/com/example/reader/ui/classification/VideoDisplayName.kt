package com.example.reader.ui.classification

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/** Display only. Keep the original absolute paths as keys and never use a hint for matching. */
internal fun disambiguatedVideoNames(paths: List<String>): Map<String, String> {
    val first = hashMapOf<String, String>()
    val repeated = hashSetOf<String>()
    for (path in paths) {
        if (!path.startsWith('/') || path.endsWith('/')) continue
        val name = path.substringAfterLast('/')
        val other = first.putIfAbsent(name, path) ?: continue
        if (other != path) {
            repeated += other
            repeated += path
        }
    }
    if (repeated.isEmpty()) return emptyMap()

    // In reverse character order the longest shared suffix is always with a neighbour.
    // Compare in place so a large group needs no copies of the full reversed paths.
    val ordered = repeated.sortedWith { a, b ->
        val n = sharedSuffix(a, b)
        if (n == minOf(a.length, b.length)) a.length.compareTo(b.length)
        else a[a.lastIndex - n].compareTo(b[b.lastIndex - n])
    }
    val hints = hashMapOf<String, String>()
    var previous = 0
    for ((index, path) in ordered.withIndex()) {
        val next = if (index == ordered.lastIndex) 0 else sharedSuffix(path, ordered[index + 1])
        val difference = path.lastIndex - maxOf(previous, next)
        val start = path.lastIndexOf('/', difference) + 1
        val parent = path.substring(start, path.lastIndexOf('/'))
        hints[path] = safeVideoName(parent.ifEmpty { "/" })
        previous = next
    }
    return hints
}

private fun sharedSuffix(a: String, b: String): Int {
    val limit = minOf(a.length, b.length)
    var n = 0
    while (n < limit && a[a.lastIndex - n] == b[b.lastIndex - n]) n++
    return n
}

/** Keep a literal escape distinguishable from a control character in a file or directory name. */
internal fun safeVideoName(value: String): String = buildString {
    for ((i, c) in value.withIndex()) {
        val edgeSpace = c.isWhitespace() && (i == 0 || i == value.lastIndex || value[i - 1] == '/' || value[i + 1] == '/')
        when {
            c == '\\' -> append("\\\\")
            edgeSpace || c.isISOControl() || Character.getType(c) == Character.FORMAT.toInt() ||
                c == '\u2028' || c == '\u2029' -> append("\\u").append(c.code.toString(16).padStart(4, '0'))
            else -> append(c)
        }
    }
}

@Composable
internal fun VideoReviewHeading(name: String, directoryHint: String?) {
    Text(safeVideoName(name), modifier = Modifier.horizontalScroll(rememberScrollState()),
        style = MaterialTheme.typography.titleSmall)
    if (directoryHint != null) {
        Text("目录 $directoryHint", modifier = Modifier.horizontalScroll(rememberScrollState()),
            style = MaterialTheme.typography.bodySmall)
    }
}
