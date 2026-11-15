# ADR-007: 文件夹时间索引与首页排序

## 状态

Accepted (2026-11-15, v7) — 已实现；§4–§19 为演进历史，最终方案见下方「现行实现」

## 0. 现行实现（v7，最终）

一句话：**排序逻辑保持旧版不变，只让媒体库更快拿到被改过的文件时间。**

1. 文件夹排序键与改造前完全一致：`max(拍摄时间, 媒体库 DATE_MODIFIED)`，`effectiveSortTime()` 直接返回 `sortTimeSec`。
2. **打开文件夹时**：遍历本来就要做，顺手比较「文件 mtime」与「媒体库 DATE_MODIFIED」（`isFileTimeStale`，容差 2 秒），
   只把不一致的文件交给 `MediaScannerConnection.scanFile` 重扫；媒体库更新后由现有 ContentObserver 触发重排。
3. **顶栏刷新**：`MediaRepository.rescanStaleFileTimes` 全机比对 + 补扫（唯一 O(N) 入口，手动触发）；完成后 1.5 秒兜底重载一次列表。
4. **重扫安全阀**：`RescanDeduper` 对同一路径 5 分钟内只提交一次（防观察者回环），单次提交带上限（打开 500 / 刷新 2000），并按 200 分片，避免 Binder 事务过大。
5. **遍历**：`MediaTreeScanner` 用单次 `Os.stat`，与旧 `walkTopDown` 的结果集合由 `MediaTreeScannerEquivalenceTest` 逐字节校验。
6. 早期的 `FolderTimeIndex` / `FolderTimeRebuilder`（"绕过媒体库自建索引"）已删除，不再参与运行时。
7. **已知未解决**：§1 问题 #3「`folders_cache.json` 头部缺排序键」**未修**——冷启动仍按缓存里的旧顺序显示，直到一次完整扫描完成。`sortTimeSec` 已落盘但目前不参与冷启动重排（仅作为 `getAllFolders` 内部的排序载体）。

## 1. 概述 (Summary)

首页"按日期"排序时，排序键是**文件夹内媒体的最大时间**。当前这个键完全来自 MediaStore：`DATE_TAKEN` 优先，缺失才用 `DATE_MODIFIED`。这带来三个叠加问题：

1. 用户修改文件 mtime 后，媒体库不会重扫，键**不变**；
2. 该键只活在内存的临时聚合器里，**不落盘**，每次全量扫描重算；
3. 冷启动先渲染 `folders_cache.json` 里**已排好序的旧列表**，顺序错误会持续到一次完整扫描结束。

本 ADR 引入**按文件夹聚合的轻量时间索引**（Folder Time Index）：

- 数据源改为**文件系统 mtime**（用户能直接控制的事实）；
- 持久化到 `cacheDir/folder_time_index.json`，每个文件夹一条；
- 只在**完整遍历成功**时写入；
- 首页排序通过"索引优先、DB 回退"接入，索引缺失时行为与今天完全一致。

## 2. 背景 (Context)

### 2.1 现状（代码事实）

| 位置 | 事实 |
|------|------|
| `MediaRepository.kt:264-266` | `effectiveDate = DATE_TAKEN > 0 ? DATE_TAKEN : DATE_MODIFIED` |
| `MediaRepository.kt:497` | 文件夹按 `folderMap[id].maxDate` 降序/升序排列 |
| `MediaRepository.kt:356-420` | `getAllFolders` 的补漏**不更新 `maxDate`**，未索引文件不参与文件夹排序 |
| `MediaFolder.kt:7-22` | **没有文件夹级时间字段**；只有封面级的 `coverDateModified`（L17），因此 `maxDate` 不落盘 |
| `FolderCache.kt:20` | 缓存头只编码封面策略（`folderCoverStrategy` + `videoCoverStrategy`），**不编码排序键** |
| `MediaRepository.kt:780-793` | `walkMediaFiles`：**递归**、`maxDepth(4)`、跳过隐藏目录与 `.nomedia`、`EXCLUDED_DIRS`。仅被 `getMediaByFolder` 的 Phase 2（`findUnindexedFiles`）使用 |
| `MediaRepository.kt:801-828` | `findUnindexedFilesLight`：`root.listFiles()`，**非递归、直系**。仅被 `getAllFolders` 的补漏使用 |

> 注意：代码里两处注释都叫 "Phase 2"，但范围完全不同（一处递归、一处直系），下文统一按函数名区分。

### 2.2 三个叠加原因

- **数据源错位**：有 EXIF 的照片，`DATE_TAKEN` 与 mtime 无关，改 mtime 永远无效；无 EXIF 的下载/漫画图，走媒体库的 `DATE_MODIFIED`，改 mtime 也要等系统重扫。
- **不落盘**：即便某次扫描算对了，进程重启后该键消失，缓存里只剩"当时排好的顺序"。
- **缓存头缺排序键**：用户切换"文件夹排序方式"后，冷启动仍会先显示旧顺序。

### 2.3 规模约束

真实使用场景：单个文件夹可达数千张图片，全机媒体数量很大。

- 每次媒体库变化都会触发一次全库扫描（`getAllFolders`）；
- 全库 `stat` 不能放进任何**热路径**（每次刷新都做 = 拖垮体验）；
- 冷启动必须**零 IO 等待**出首页。

## 3. 决策驱动 (Decision Drivers)

- **即时性**：改完文件时间后，**打开一次该文件夹**（或点一次重建）即可让首页顺序正确——含"改新""改旧""删除"三种情形。
- **规模安全**：日常开销必须是 O(1) 文件夹级，不得把 O(全机文件) 放进刷新热路径。
- **冷启动正确**：首帧顺序来自 `folders_cache.json` 的已排序快照，而该快照的顺序由本索引在保存时决定。
- **绝对可回退**：索引缺失、损坏、版本不符时，行为与今天逐字节一致。
- **单一事实源**：文件时间以文件系统为准，媒体库只作为回退。

## 4. 决策 (Decision)

### 4.1 D1 — 新增持久化索引 `folder_time_index.json`

- 位置：`cacheDir/folder_time_index.json`（与 `folders_cache.json`、`search_index.json` 同级）。
- **键 = 绝对路径**（规范化：去尾斜杠、保持原大小写），**不是** `MediaFolder.id`。
- 值 = `{ max, min, count, id, ts }`（秒级 epoch；`id` 仅用于诊断 `PARENT` 漂移，不参与排序；`ts` 为该条计算时间）。
- 理由：`PARENT`（`MediaFolder.id`）是 MediaStore 自增主键，清"媒体存储"数据、MediaProvider 升级重建、换卷后都可能重排或错位。若以 id 为键，会出现"排序看着正常、数据悄悄错位且永远无法发现"。路径是用户可感知、可校验的稳定键。

### 4.2 D2 — 聚合口径：递归，与网格内容一致

先澄清网格里到底有什么（这一点容易判断错）：

| 来源 | 范围 |
|------|------|
| Phase 1 `queryMediaStoreItems` | `PARENT = 当前目录`，即**直系子文件**（content URI） |
| Phase 2 `findUnindexedFiles` | `walkMediaFiles` **递归** `maxDepth(4)`；跳过集合 `knownFilePaths` **只包含 Phase 1 的直系子文件路径**（`MediaRepository.kt:519`） |

关键后果：`knownFilePaths` 只含直系子文件，因此**子目录里的文件——无论是否已被 MediaStore 索引——都会以 `file://` 条目进入当前文件夹的网格**（同时它们也会出现在各自子文件夹的网格里）。也就是说，网格本身是"直系 + 递归"的混合集合，"递归口径"与"网格里能看到的内容"一致。

- 索引值的口径 = 该目录下（含子目录，`maxDepth(4)`）所有媒体文件的 max / min / count。
- 规则完全复用 `walkMediaFiles`：跳过隐藏目录、`.nomedia`、`EXCLUDED_DIRS`，只统计 `ALL_MEDIA_EXTENSIONS`。
- 聚合在 `mediaType` 过滤**之前**完成，因此不受"只看图片/只看视频"影响。
- **明确不在本 ADR 范围**：`MediaFolder.mediaCount` 仍是"直系子文件 + `findUnindexedFilesLight` 轻量补漏"的现有口径。它本来就和网格内容不一致（直系 vs 递归），本 ADR 的 `count` 跟随**网格**、不跟随 `mediaCount`；两者继续不一致，属既有分歧，单独处理。

### 4.3 D3 — 写入契约：完整才写，整体覆盖

| 写入来源 | 触发条件 | 写入语义 |
|----------|----------|----------|
| 打开文件夹（Phase 2 遍历） | 遍历**完整结束**（无 `SecurityException`、未被取消） | **覆盖**该路径条目（可升可降） |
| 手动/后台全量重建 | 整个重建**完整结束** | **覆盖** |
| 任一来源 | 被取消（`stopAllWork()`、返回、协程取消）或异常中断 | **不写** |

- 覆盖语义安全的原因：两条路径使用**完全相同的遍历规则**（`walkMediaFiles`，同一 `maxDepth`、同一排除集），覆盖范围一致，所以"完整遍历"就是该范围内的权威值。
- 被取消时一律不写：部分遍历算出的 max 偏小、min 偏大，写进去就是永久错误。
- 由此，"改旧时间"和"删除最新文件"在**打开该文件夹后**也会立即生效，不必等全量重建。
- 边界：深度 > 4 或含 `.nomedia` 的部分不可见，覆盖写入会把这部分裁掉——与网格口径一致，可接受；写入时记录日志便于排查。

### 4.4 D4 — 三个触发时机

1. **打开文件夹自动更新**（默认开启）：Phase 2 的 `walkMediaFiles` 本来就要遍历并逐个判定类型，聚合值是其副产品。**前提是 D6 已落地**；D6 之前，已索引文件只被 `isDirectory`/`isFile` 各 `stat` 一次、并不读 mtime，需要额外一次 `lastModified()`（详见 4.6）。
2. **手动「重建文件夹时间索引」**：设置页入口，带进度与取消；这是"批量改了几十个文件夹时间"的**主路径**，不是兜底。
3. **TTL 后台重建**（默认关闭，可作为选项）：满足"距上次完整重建 > 24h"且在**后台**才启动，`limitedParallelism(2)`。

> 明确不做：冷启动自动全量重建；每次媒体库变更触发全量重建。

### 4.5 D5 — 排序接入：索引优先、DB 回退

新增持久化偏好 `FolderDateSource`：

| 值 | 排序键 | 说明 |
|----|--------|------|
| `TAKEN_OR_MODIFIED`（默认） | 现有 `acc.maxDate` | 行为与今天完全一致 |
| `FILE_MTIME` | `index[acc.folderPath]?.max ?: acc.maxDate` | 索引缺失/路径为空/值 ≤ 0 时回退 |

- 排序在 `getAllFolders` 内部完成（`acc.folderPath` 已存在，无需改 `MediaFolder` 模型）。
- 比较器加二级键 `folderName`，避免同值时顺序抖动：`compareByDescending { sortTime }.thenBy { it.folderName }`。
- `max` 与 `min` 同时落盘，未来加"按最早一张排序"无需重新全盘扫描。

### 4.6 D6 — 遍历层复用单次 `Os.stat`

现有遍历对每个文件付多次 `stat`：`walkTopDown` 内部 `isDirectory` + 过滤 `isFile` + `length()` + `lastModified()`（已索引文件只付前两次）。本 ADR 要求索引计算复用改造后的单遍扫描：

```kotlin
val st = StructStat()
Os.stat(path, st)          // 一次 syscall：类型 + size + mtime
```

- 净效果：每个文件 `stat` 从 3–4 次降为 1 次；对**已索引**文件也能顺带拿到 mtime。
- 因此"索引零额外成本"**依赖 D6**：D6 未合入时，该收益不成立（需为已索引文件补一次 `lastModified()`）。
- D6 已实现为 [MediaTreeScanner](../../app/src/main/java/com/example/reader/util/MediaTreeScanner.kt)：单次 `Os.stat`（`OsFileStat`），`MediaTreeScannerTest` 覆盖过滤语义与「每条目一次 stat」；`MediaRepository` 的 `findUnindexedFiles` / `findUnindexedFilesLight` 已切换到该扫描器。
- 原 `walkMediaFiles`（`walkTopDown` + 多次 stat）已删除。

### 4.7 D7 — 缓存头补排序键

`folders_cache.json` 头部扩展为：

```
ver|sortMode|sortOrder|dateSource|folderCoverStrategy|videoCoverStrategy
```

- 任一字段不匹配 → 视为缓存失效（返回空列表并重扫）。
- 兼容旧格式：旧头部只有 2 段，解析失败按"失效"处理，一次重建即可。
- **调用点同步修改**：`FolderCache.saveFolders(...)` 需新增 `sortMode`/`sortOrder`/`dateSource` 参数；`MediaRepository.kt:502` 与 `FolderListViewModel.kt:316` 两处调用传参。
- 副作用：**切换排序方式后首次冷启动会闪一次 Loading**。建议同时改为"有旧列表时不清空，只显示轻量进度"，作为独立小改动。

### 4.8 D8 — 单位、容差与路径规范化

- 时间统一为**秒级 epoch**（`st_mtim.tv_sec`），与 MediaStore `DATE_MODIFIED` 同单位。
- 路径规范化：`File(path).absolutePath` 去尾斜杠；不做大小写折叠（Android 区分大小写）。
- 写入与查询两侧的键都必须归一（`/sdcard/...` 与 `/storage/emulated/0/...` 不能混用）；本项目中两侧都源于 MediaStore `DATA`，通常天然一致，但必须在诊断日志里记录未命中的键，避免"看似生效实则没生效"。
- `stat` 失败（权限、竞态删除）→ `SecurityException`/`ErrnoException` → 该条目跳过，不写入；`mtime == 0` 只可能来自真实 epoch-0 文件或异常文件系统，同样跳过。
- 索引值 `<= 0` 视为缺失，走回退。

### 4.9 D9 — 原子写与内存优先

- 内存中维护单个 `Map<String, FolderTimeEntry>`（单例，与 `MediaDimensionsCache` 同类）。
- 写盘：写临时文件后 `Files.move(tmp, target, ATOMIC_MOVE, REPLACE_EXISTING)`。`File.renameTo` 不保证跨卷/覆盖目标时成功且返回布尔值，必须处理失败回退（`SearchIndex.saveToDisk` 目前也有同样隐患，可一并硬化）。
- **节流**（最后一次变更后 2 s，或 `ON_STOP` 时刷）；禁止"每次打开文件夹都全量重写整个 JSON"。

## 5. 数据结构与文件格式

紧凑数组格式（与 `search_index.json` 一致，避免 `JSONObject` 开销）：

```
ver|rebuiltAt
[[path,max,min,count,id,ts],[path,max,min,count,id,ts],...]
```

示例：

```
1|1785600000
[["/storage/emulated/0/Comics/Vol01",1785500000,1780000000,3120,12345,1785600000]]
```

容量估算：约 80–100 字节/文件夹；5 000 个文件夹 ≈ 400–500 KB，解析在毫秒级。

代码形态（建议）：

```kotlin
data class FolderTimeEntry(
    val path: String,
    val maxSec: Long,
    val minSec: Long,
    val count: Int,        // 高水位（覆盖写入时为真实值），仅诊断用，不得用于 UI 展示
    val folderId: Long,    // 仅诊断 PARENT 漂移，不参与排序，允许为 0
    val computedAtSec: Long
)

object FolderTimeIndex {
    fun load(cacheDir: File): MutableMap<String, FolderTimeEntry>
    fun peek(path: String): FolderTimeEntry?                                  // 内存
    fun replace(path: String, maxSec: Long, minSec: Long, count: Int, id: Long) // 覆盖写入（完整遍历专用）
    fun flush(cacheDir: File)                                                 // 节流写盘
}
```

## 6. 复杂度

| 场景 | `stat` 次数 | 量级（估算，需真机校准） |
|------|--------------|--------------------------|
| 冷启动出首页 | 0 | 读 ~500 KB JSON，毫秒级 |
| 打开一个文件夹（3 000 图，全已索引） | 改造前 6 000 次（`isDirectory`+`isFile`）→ D6 后 3 000 次 | 不劣于今天 |
| 手动全量重建（10 万文件） | 100 000 | 5–30 s（FUSE），可取消、带进度 |
| 每次媒体库变化的刷新 | 0（新增） | 与今天一致 |

> 早期口头估算的"2–10 s"偏乐观；FUSE 上单次 `stat` 在负载下可达 100 µs 量级，验收以真机实测为准。

## 7. 边界处理

- **取消/异常**：`SecurityException`、遍历中断、`stat` 失败、`mtime == 0`、无权限目录 → 该目录不写，或仅保留旧值。
- **id 漂移**：读取时若 `entry.folderId != 当前 MediaFolder.id`（且路径一致），以路径为准覆盖 `id`，不丢时间；仅用于诊断。
- **目录改名/移动**：旧路径条目自然失配，交给全量重建清理；不在增量路径上做迁移（避免复杂状态）。
- **并发写**：所有写入走单例 + `synchronized`；落盘节流，避免与 `getAllFolders` 并发写坏文件。
- **文件损坏/版本不符**：整份丢弃 → 视为无索引 → 全部回退 DB（行为等于今天）。
- **空 `folderPath`**：直接跳过索引查询。
- **路径归一**：见 4.8；未命中的键要能从日志看出来。
- **软链接/挂载差异**：索引键与查询键同源时无需额外解析；若未来引入非 MediaStore 路径，需先 `canonicalPath` 归一。
- **多卷存储**：路径含卷前缀，天然区分；不做跨卷合并。

## 8. 备选方案 (Alternatives Considered)

### 8.1 每次刷新都对全库 `stat`

优点：绝对实时，无持久化。

缺点：把 O(全机文件) 塞进热路径，每次媒体库变化都多几秒；与 2.3 冲突。

结论：不采用。

### 8.2 只信任 MediaStore（现状），加"手动重扫媒体库"按钮

优点：零改动成本。

缺点：改 mtime 不触发媒体库重扫；重扫媒体库本身解码元数据，代价比 `stat` 高一个数量级；且 `DATE_TAKEN` 仍会让照片完全忽略 mtime。

结论：不采用。

### 8.3 用目录自身 mtime

优点：一次 `stat` 一个文件夹，成本最低。

缺点：目录 mtime 只在增删改名时变化，**原地修改子文件 mtime 不改变它**——恰好不覆盖目标场景。

结论：不采用。

### 8.4 把时间塞进现有 `folders_cache.json`

优点：少一个文件。

缺点：该缓存会因封面策略/排序键变化被整体判废，索引随之丢失；两种生命周期耦合。

结论：不采用，独立文件。

### 8.5 索引键用 `MediaFolder.id`

优点：与现有聚合结构一致，查询直接。

缺点：见 4.1，id 可能被重排，错误无法自愈。

结论：不采用。

### 8.6 非递归（直系）口径

优点：与 `mediaCount` 完全一致，scope 更小。

缺点：与网格内容不一致——网格会递归展示子目录文件（见 4.2）。取直系会出现"文件夹里明明有更新的一张图，首页时间却不更新"。

结论：不采用；若未来网格改为只显示直系，可同步切换口径（索引重算一次即可）。

## 9. 影响 (Consequences)

### 9.1 正向

- 改完文件时间（变新或变旧）→ 打开该文件夹或点一次重建 → 首页顺序立刻正确。
- 冷启动首帧顺序来自已排序快照，不再"等一次全量扫描"。
- 修复"切换排序方式后冷启动顺序错"（缓存头缺排序键）。
- 顺带把每文件 `stat` 次数从 3–4 降到 1。

### 9.2 负向 / 成本

- 多一个缓存文件，需要处理版本、损坏、迁移。
- 全量重建是重 IO 操作，必须可取消、有进度，且不能放前台阻塞。
- 若用户批量改时间后**不**点重建、也**不**逐个打开文件夹，顺序仍会过期——这是设计取舍（用"可预期的过期"换"不卡顿"），需要 UI 提示。
- `mediaCount`（直系）与索引 `count`（递归）继续不一致（见 4.2 范围声明）。

## 10. 测试要求

### 10.1 JVM 单测（`testDebugUnitTest`）

| 用例 | 断言 |
|------|------|
| `FolderTimeIndexTest` 往返 | encode → decode 后字段完全一致 |
| 损坏文件 | 截断/乱码 JSON → 返回空表，不抛异常 |
| 版本不符 | 头部 ver 不同 → 返回空表 |
| `replace()` 语义 | 完整遍历传入更小 max → 生效（覆盖，含删除场景） |
| 未完成遍历 | `completed = false` 时不产生任何写入 |
| `FolderTimeAggregatorTest` | 空目录 → null；单文件 → max=min；`mtime=0` 被跳过 |
| 排序回退 | `FILE_MTIME` 且索引缺失 / 路径为空 / 值 ≤ 0 → 用 `maxDate` |
| 缓存头 | 任一字段不匹配 → `loadFolders` 返回空列表 |
| 既有用例 | `FolderCacheTest`、`FolderListViewModelTest` 全绿 |

### 10.2 真机验证

| 项目 | 记录 |
|------|------|
| 设备型号 / Android API |  |
| 全机媒体数量 / 文件夹数量 |  |
| 全量重建耗时（10 万文件场景） |  |
| 打开 3 000 图文件夹的额外耗时（改造前后） |  |
| 改 mtime（变新/变旧/删除）后首页顺序是否即时 |  |
| 取消重建后索引是否保持一致 |  |

### 10.3 回归

- 默认 `TAKEN_OR_MODIFIED` 下，首页顺序与改造前一致。
- 删除最新文件后仅"打开文件夹"即可让该文件夹不再置顶。
- 清空 `cacheDir` 后冷启动不崩溃、顺序回退到 DB。
- 排序方式切换、封面策略切换后缓存正确失效。

## 11. 回滚策略

1. `FolderDateSource` 默认值保持 `TAKEN_OR_MODIFIED`，用户不切换即等于今天的全部行为。
2. 删除 `folder_time_index.json` 后 App 自动回退，无残留状态。
3. 若重建性能不达标：先关闭 TTL 后台重建，只保留手动入口。
4. 若 `Os.stat` 遍历在某类设备异常：退回 `java.io.File` 遍历（功能不变，仅性能回退）。

## 12. 待确认问题

| # | 问题 | 当前默认 |
|---|------|----------|
| Q1 | 聚合口径确认为"递归（含子目录，`maxDepth(4)`）" | 是，与网格内容一致 |
| Q2 | 是否提供"按最早一张排序" | 索引已存 `min`，UI 暂不提供 |
| Q3 | TTL 后台重建是否默认开启 | 默认关闭，手动入口为主 |
| Q4 | 切换排序方式时是否允许一次 Loading 闪烁 | 先允许，后续单独优化 |
| Q5 | 打开父目录时是否顺带更新其子目录条目（同一次遍历的副产品） | 先不做，避免深度 > 4 时子目录值被裁小 |

## 13. 相关文档

- `docs/issues/ISSUE-001-parent-child-grid-duplication.md`（网格递归口径的来源，与 4.2/8.6 相关）
- `docs/plan-space-for-time-optimization.md`
- `docs/adr/ADR-005-video-thumbnail-warmup-and-folder-cover.md`
- `CLAUDE.md`（Key Layers / Storage）

## 14. 评审记录（v1 → v2）

| 评审意见 | 结论 | 处理 |
|----------|------|------|
| 递归口径 ≠ 网格内容，建议改直系 | **不成立** | 网格的 `knownFilePaths` 只含直系子文件（`MediaRepository.kt:519`），子目录文件（含已索引）会以 `file://` 进入当前网格。已在 4.2 补表格说明，并新增 8.6 记录被否方案 |
| "零额外 IO"依赖 ADR-008，且当前不对已索引文件 stat | **部分成立** | 已索引文件今天确实只被 `isDirectory`/`isFile` 各 stat 一次、不读 mtime；但遍历本身已在付 stat，D6 后 mtime 为副产品。4.4/4.6 措辞已改为条件式 |
| 抬升语义与"即时性"矛盾 | **成立** | D3 改为"完整遍历即覆盖（可升可降）"，两条路径 scope 相同，删除/改旧也能即时生效 |
| `MediaFolder` 有 `coverDateModified` | **成立** | 2.1 改为"没有文件夹级时间字段" |
| 两处 "Phase 2" 语义不同 | **成立** | 2.1 拆分 `walkMediaFiles` 与 `findUnindexedFilesLight` 两行 |
| D7 需同步改 `saveFolders` 签名与调用点 | **成立** | 4.7 补充签名与两处调用点 |
| `count` 是高水位 | **成立** | §5 标注"仅诊断，不得展示" |
| `mtime == 0` 归因不准 | **成立** | 4.8 改为 stat 失败/异常文件系统两类 |
| `renameTo` 原子性 | **成立** | 4.9 改用 `Files.move(ATOMIC_MOVE)` 并处理失败 |
| 路径归一/软链接 | **成立（加固）** | 4.8、§7 补充 |
| `id` 是死字段 | **部分成立** | 保留但明确"仅诊断 PARENT 漂移，可缺失" |

## 15. 实施偏差（v3，2026-11-15）

实现时按"最小改动、不新增入口"收敛，与 §4.4/§4.5 的差异记录如下：

| ADR 原定 | 实际实现 | 原因 |
|----------|----------|------|
| 新增 `FolderDateSource` 偏好（拍摄时间/文件时间） | **取消**：时间排序直接用文件时间索引，索引缺失才回退媒体库时间 | 避免新增设置项与双份状态；"严格按文件时间排"就是用户诉求 |
| 设置页「重建文件夹时间索引」按钮 | **取消**：改为 TTL=30s 的自动重建（首页首次发射后 + ON_RESUME） | 不新增 UI；用户改完时间切回 App 即自动重排 |
| 打开文件夹时增量更新索引 | **未做**：只在重建时整体替换 | 增量写入后没有重排时机，收益为零 |
| 递归聚合（含子目录） | 直接子文件 + 向**已知祖先**传播 | 一次扫描即可覆盖多级目录，且每个文件只 stat 一次 |

实现位置：`FolderTimeRebuilder`（重建）、`FolderTimeIndex`（持久化）、
`MediaRepository.getAllFolders`（排序键）、`FolderListViewModel`（TTL 触发）。

## 16. 修订（v4，2026-11-15）

按"不新增后台扫描、复用打开文件夹时的遍历"重做触发方式：

- **打开文件夹即更新**：`getMediaByFolder` 的 Phase 2 本来就要遍历目录，现在顺带算出该目录子树的 max / min / count，写入 `folder_time_index.json`（**仅在遍历完整结束时**写入）。
- **回到首页零 IO 重排**：`ON_RESUME` 只比较 `FolderTimeIndex.revision()`，变了才在内存里按索引重排；**不重跑** `getAllFolders`。
- **手动刷新按钮**：顶栏刷新图标 → 一次 O(全机文件) 扫描 + 重排；这是唯一的全量扫描入口。
- **删除**：30s TTL 自动重建、`maybeRebuildTimeIndex`、重建后的 `loadFolders()` 全量重载。
- **模型**：`MediaFolder` 新增 `sortTimeSec`（媒体库时间回退值），`FolderCache` 持久化该字段；排序逻辑统一到 `FolderSorting.folderComparator`。

## 17. 修订（v5，2026-11-15）

恢复旧版的时间语义，索引值改为**有效时间**：

```
有效时间 = DATE_TAKEN > 0 ? DATE_TAKEN : 文件 mtime
```

- 相机照片（有 EXIF）仍然按拍摄时间排序 —— 与改造前完全一致；
- 没有 EXIF 的图片（漫画/下载/截图）用文件 mtime，文件管理器改过的时间能生效；
- 聚合口径回到「直接子文件」（与媒体库 PARENT 一致），子目录时间由父目录传播获得；
- `FolderTimeIndex.VERSION` 升到 2，旧版（纯 mtime）索引整份丢弃并重建；
- 手动重建通过 `MediaRepository.rebuildFolderTimeIndex`，按文件夹查询 `DATE_TAKEN` 后与 mtime 合并。

## 18. 修订（v6，2026-11-15）

- **取消子目录传播**：文件夹时间只由**直接子文件**决定，与旧版 `PARENT` 口径完全一致；
- 新增 `MediaTreeScannerEquivalenceTest`：在真实目录树上逐字节对比旧 `walkTopDown().maxDepth(4)` 与新扫描器的结果集合（含 `.nomedia`、隐藏目录、排除目录、深层目录），保证遍历行为无漂移；
- 冷启动读完索引后标记 `lastAppliedTimeIndexRevision`，避免升级后用旧缓存（无 `sortTime`）按名称重排一次。

## 19. 修订（v7，2026-11-15）— 放弃绕过媒体库

实测反馈推翻了 v1 的前提：**媒体库最终会拿到 MT 管理器改过的时间**，问题只是"不够及时"。
因此不再用索引替代排序键，改为"催媒体库更新"：

- **排序键回到旧版公式**（`max(拍摄时间, 媒体库修改时间)`），`effectiveSortTime()` 直接返回 `sortTimeSec`；
- **打开文件夹时**：遍历本来就要做，顺手比对"文件 mtime"与"媒体库 DATE_MODIFIED"，差超过 2 秒的登记下来，
  交给 `MediaScannerConnection.scanFile` 重扫；媒体库更新后由 ContentObserver 触发重排；
- **刷新按钮**：`MediaRepository.rescanStaleFileTimes` 全机比对 + 补扫（唯一的 O(N) 入口，手动触发）；
- 修复无效调用：旧的"把目录传给 scanFile"改为**按文件路径**重扫（用于清理已删除条目）；
- `FolderTimeIndex` / `FolderTimeRebuilder` 不再参与运行时（保留代码与测试，确认无引用后删除）；
- 新增 `isFileTimeStale`（容差 2 秒）与对应单测。
