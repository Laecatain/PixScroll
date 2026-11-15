package com.example.reader.util

import com.example.reader.data.repository.SortMode
import com.example.reader.data.repository.SortOrder

/**
 * 排序方向的显示文案。
 *
 * 比较器对 DATE/SIZE 用「降序基准」，对 NAME 用「升序基准」；外层在 ASC 时统一反转。
 * 因此 NAME 模式下 DESC 才是 A→Z、ASC 是 Z→A（与 DATE/SIZE 的"降/升"语义相反）。
 * 这里按**实际排序结果**显示，避免菜单文案和列表顺序对不上。
 */
fun sortOrderLabel(mode: SortMode, order: SortOrder): String = when (mode) {
    SortMode.NAME -> if (order == SortOrder.ASC) "Z→A ↓" else "A→Z ↑"
    SortMode.DATE, SortMode.SIZE -> if (order == SortOrder.ASC) "升序 ↑" else "降序 ↓"
}
