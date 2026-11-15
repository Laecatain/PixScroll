package com.example.reader.util

import com.example.reader.data.repository.SortMode
import com.example.reader.data.repository.SortOrder

/**
 * 排序方向的显示文案。
 *
 * 比较器的实现是「升序基准 + [SortOrder.ASC] 时整体反转」，而 NAME 的基准恰好是升序，
 * 所以 NAME 模式下 DESC = A→Z、ASC = Z→A（与 DATE/SIZE 的"降/升"语义相反）。
 * 这里按**实际排序结果**显示，避免菜单文案和列表顺序对不上。
 */
fun sortOrderLabel(mode: SortMode, order: SortOrder): String = when (mode) {
    SortMode.NAME -> if (order == SortOrder.ASC) "Z→A ↓" else "A→Z ↑"
    SortMode.DATE, SortMode.SIZE -> if (order == SortOrder.ASC) "升序 ↑" else "降序 ↓"
}
