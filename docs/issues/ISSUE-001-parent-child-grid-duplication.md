# ISSUE-001: 同一媒体同时出现在父目录与子目录的网格中

## 状态

Open — 记录于 2026-11-15，由 ADR-007 评审过程中的争议点暴露

## 1. 现象

打开父文件夹（如 `/Comics`）时，网格里不仅出现 `/Comics` 下的直系文件，还会出现 `/Comics/Vol01` 等子目录里的文件；这些文件在子目录自己的网格里**也会再出现一次**。

结果：同一个文件在 UI 上被展示两次（父目录一次、子目录一次），且两处的排序、计数、跳转语义不同。

## 2. 代码证据

| 位置 | 事实 |
|------|------|
| `MediaRepository.kt:518-519` | Phase 1 只查 `PARENT = parentId`，即**直系子文件**；`knownFilePaths` 也只包含这些路径 |
| `MediaRepository.kt:530-539` | Phase 2 调 `findUnindexedFiles(rootPath, knownFilePaths, ...)` |
| `MediaRepository.kt:842-845` | 递归遍历（`maxDepth(4)`），唯一的跳过条件是 `absPath in knownFilePaths` |
| `MediaRepository.kt:863-878` | **所有**未命中 `knownFilePaths` 的文件都被加入结果，`uri = file://`、`parentId = 0` |

## 3. 关键矛盾

函数名 `findUnindexedFiles` 与注释「Phase 2: FileTreeWalk per folder — 补漏未被 MediaStore 索引的文件」都表示"只补未索引文件"，但实现里的跳过集合 `knownFilePaths` **只含直系子文件**，因此：

- 子目录里**已被 MediaStore 索引**的文件，同样会进入结果；
- 判断依据是"路径是否在 Phase 1 结果里"，而不是"是否已被索引"。

即：**注释与实现不一致**。

## 4. 影响

1. **重复展示**：同一张图在父目录和子目录各出现一次，用户难以判断自己点了哪个。
2. **计数不一致**：`MediaFolder.mediaCount` 只统计直系子文件 + `findUnindexedFilesLight` 的直系补漏，而网格内容含递归文件，两者对不上。
3. **排序/阅读器**：父目录网格的合并列表按 `dateModified` 重排，直系与递归条目混在一起；阅读器的 `dataSetKey` 取首项 `parentId`（直系非 0，递归为 0），语义不统一。
4. **性能**：父目录打开时会对子目录里的图片做 `decodeBounds`（有 `MediaDimensionsCache` 兜底，但首次仍是真实解码）。

## 5. 可能的修法（尚未决策）

| 方案 | 说明 | 代价 |
|------|------|------|
| A. 只补"未索引"文件 | 用 `SearchIndex`（或按完整路径集合）判断是否已索引，已索引的子目录文件不再加入 | 需要全量已知路径或索引查询；父目录网格将不再显示子目录内容 |
| B. 明确"父目录=递归浏览" | 保留现状，但把 `mediaCount`、排序、`parentId` 语义统一为递归口径 | 改动面大，影响计数与封面 |
| C. 维持现状但修注释 | 承认是"递归聚合视图"，只修文档/命名 | 零功能收益，仅消除误解 |

## 6. 与 ADR-007 的关系

ADR-007（文件夹时间索引）选择**递归口径**，正是因为网格当前会展示子目录内容。若本 issue 最终按方案 A 收敛为"直系"，ADR-007 的聚合口径需要同步切换并重算一次索引（见 ADR-007 §8.6）。

本 issue **不在** ADR-007 的实施范围内，保持独立跟踪。
