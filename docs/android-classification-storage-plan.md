# Android 视频分类：累计扩容与安全迁移

**结论：现在保留 v1 JSON，不放宽外部输入限制。** 若需要跨批累计超过现有容量，优先改用平台 SQLite，同时改造查询和预检；不要先抬高 JSON 上限。下文方案是上线前的设计目标，并非已启用功能。仅文末列出的 debug 原型和离线检查已实现；未运行真实 Android SQLite 或真机测量。

## 现状：一个报告装得下，不等于合并后能保存

| 边界 | 当前限制及依据 |
|---|---|
| 单份报告 | [JSON 读写器](../app/src/main/java/com/example/reader/data/classification/ClassificationJson.kt#L12-L65)限制 UTF-8 输入 32 MiB、全文件 500,000 个对象（含根和跳过的对象）；[协议解析](../app/src/main/java/com/example/reader/data/classification/ClassificationWire.kt#L24-L108)要求 schemaVersion=1、results ≤50,000。每行人物组 ≤64、开放候选 ≤8、支持帧数 1–256，固定标签按枚举校验。报告内标签对象也计数。 |
| 累计存档 | [存储层](../app/src/main/java/com/example/reader/data/classification/ClassificationStorage.kt#L39-L152)读写同受 32 MiB、500,000 对象限制。分类、固定排除、人物覆盖、开放决定**四个数组各** ≤50,000 行，不是四者合计，也不是每次导入重新计数。每身份人物覆盖 ≤64 组、[开放决定](../app/src/main/java/com/example/reader/data/classification/OpenLabels.kt) ≤128 条。 |
| 清单导出 | [普通清单](../app/src/main/java/com/example/reader/data/classification/ClassificationWire.kt#L167-L194)最多 50,000 个可验证视频，输出也限 32 MiB；[指纹批次](../app/src/main/java/com/example/reader/data/classification/VideoFingerprint.kt#L15)每批 50，不是报告或累计库的上限。 |

存档对象数 = 1 + 四数组行数之和 + 导入人物成员数 + 开放候选数 + 覆盖人物成员数 + 开放决定条数。存档固定标签是字符串，不另计对象。按紧凑 v1 JSON 的 Python 合成估算（短 ASCII 路径，非真实媒体或设备数据）：50,000 行各 4 个固定标签、无人物约 11.8 MB；各加 8 个开放候选约 28.9 MB；再各排除一个 TRAVEL 约 38.3 MB、500,001 个对象，双超限。**拆报告不能腾出累计纠错空间**；预检匹配成功也非容量承诺。

- [仓库](../app/src/main/java/com/example/reader/data/classification/ClassificationRepository.kt#L184-L255)在 IO 线程用实例 Mutex 串行写入。[状态构造](../app/src/main/java/com/example/reader/data/classification/ClassificationModels.kt#L48-L101)浅复制四张 Map；即使单次排除也会产生新映射。普通更新相等则跳过保存，否则整档写同目录 `.new`、同步文件、原子替换，再发布 StateFlow。超限、写入或替换失败不发布新状态，旧档保留；需额外容纳完整新文件。若存档约 S 字节，连续 k 次独立有效修改的逻辑写量约 k×S（大小近似不变），不是实测闪存写量。
- 流式解析不等于内存恒定：预检保留报告列表和计划，匹配另建清单索引，应用时还有旧状态、重算计划、迁键和新映射。[分类页](../app/src/main/java/com/example/reader/ui/classification/VideoClassificationScreen.kt#L130-L144)收集全状态，对[完整可见清单](../app/src/main/java/com/example/reader/data/repository/MediaRepository.kt#L453-L475)构造结果、标签和分组，查询变化再过滤；LazyColumn 只减少行渲染。32 MiB 不是堆内存上限。

## 选型与启用门槛

| 方案 | 取舍 |
|---|---|
| 单文件 JSON | 现成、原子发布简单；小库继续用。建议预检按实际编码计数合并结果，超限阻止提交，说明哪项不足，不能静默删纠错。 |
| 分片 JSON | 可缩小局部重写，但 URI 轮换、跨组拆合、清空要跨片提交；需版本清单、索引、恢复和旧片回收，不建议作为过渡。 |
| 平台 SQLite | 无需新增库；事务、索引和分页合适。承担建表、版本升级、游标关闭和失效通知；仍有索引、日志写放大，不保证每次只写一页。 |
| Room | DAO 和编译期校验有价值，但[应用构建配置](../app/build.gradle.kts)未声明 Room 及其代码生成链。须另批依赖和处理器、验证离线构建与迁移；本阶段不引入。 |

**提议门槛，不是已测阈值：** 预计合并后任一累计预算达到 80%（25.6 MiB、400,000 对象或任一数组 40,000 行），或产品明确要求超过上限，即启动 SQLite 评估，保留纠错余量。未达线但目标机合成负载下单条纠错提交 p95 超过 250 ms，也启动评估。只有下文验收通过、独立批准上线且本机可用空间覆盖候选库、索引、日志、临时数据和安全余量（按压力测试峰值估算，保留旧档）才切换；不足则拒绝迁移，保留旧库。不把容量预警当作自动迁移授权。

## 建议的数据模型

使用 `noBackupFilesDir` 下专用绝对路径打开平台库，启用外键；按 minSdk 26 验证 SQL，使用绑定参数及事务内查询后更新或插入，不依赖新版 UPSERT，不用会触发级联删除的 REPLACE。以下 `i` 为身份外键，文本精确比较，数值用 64 位整数。

| 表与约束 | 语义 |
|---|---|
| `identity(i PK, mediaKey, name, path, size, dateModified)` | 后五列非空且联合唯一；另建后四列 stamp 索引。沿用 [VideoIdentity 校验](../app/src/main/java/com/example/reader/data/classification/ClassificationModels.kt#L123-L149)，不按 URI、文件名或哈希单独认人。 |
| `imported(i PK, mediaKey UNIQUE)` | `(i,mediaKey)` 复合外键指向 identity 同列唯一键；同 URI 仅一个当前分类。即使标签全空仍保留该行。 |
| `label(i,id)`、`reported_group(i,scope,localId)`、`tag(i,key,name,supportFrames)` | 父表 imported；主键分别为 `(i,id)`、`(i,scope,localId)`、`(i,key)`。按标签、组反查建索引。组用完整 UUID 和组号，不用显示名。 |
| `excluded(i,id)`、`person_override(i PK)`、`override_group(i,scope,localId)` | 排除键同 label，最后一项取消即无记录。覆盖成员键同报告组，父表为覆盖头。**无头＝沿用报告；有头零成员＝明确清空，不得回填**。本地组保留随机 UUID 和 `local-group`。 |
| `decision(i,candidateKey,candidate,acceptedName?,acceptedKey?)` | 主键 `(i,candidateKey)`；无行＝未审，有行且名称 NULL＝拒绝，否则接受或改名。允许多个候选合到同名；按 [openLabelKey](../app/src/main/java/com/example/reader/data/classification/OpenLabels.kt) 生成键，不用 SQLite NOCASE 替代。保留候选原规范名和决定顺序，避免同键显示名漂移。 |
| `meta` | 保存库版本、迁移来源摘要、基线和当前提交代次。纠错三类直接或经覆盖头依附 identity，不随 imported 删除。 |

清空导入仅删 imported 及其子项；仅明确重置才删全部纠错。身份回收须确认无任何引用。有效分类 = 完整身份匹配的导入行，固定标签减排除、人物按覆盖头取值；已接受开放标签独立于新建议，未审候选只在审核界面可见。

## 原子增量导入

1. 沿用协议、字段和资源限制。预检不写正式库；大批量可流式写入独立、私有、可丢弃的临时库，按行号统计重复与状态，结束后才认定版本与作用域有效。有分组作用域时仍按原始报告 SHA-256 前 16 字节生成 UUID，不直接信任声明值。预检令牌绑定仓库、会话、报告和计划，取消、过期或进程重启即失效并清理暂存。
2. 确认时重新取可见清单，按[现有匹配器](../app/src/main/java/com/example/reader/data/classification/ClassificationMatcher.kt)重算：已有键冲突不得回退；键缺失才允许唯一 stamp 且目标键唯一，无键行也参与歧义判断。重复键或目标先判重复，再跳过 NO_FRAMES。逐行状态或匹配内容变化、跨仓库、零匹配均不提交，要求重新预检。
3. 串行写者在**一个事务**内按最新状态规划再写，按键和 stamp 索引找受影响记录。仅更新匹配项，替换固定标签和候选；无作用域则沿用同身份或唯一可迁旧分类的人物，有作用域按新组替换。唯一迁移才退休旧分类键。三类纠错各自仅在目标已匹配、来源唯一、目标无该类纠错时整体迁键（包括空覆盖）；歧义留原处，URI 复用不继承。未匹配、冲突、重复、跳过项不被当作删除指令。
4. 校验约束、更新代次后提交，之后才通知查询刷新。分块绑定不分块提交；异常、提交前取消或空间不足整批回滚，提交结果不明时重读代次，不盲重放。单条纠错只改相关行；拆合组同样在一笔事务中复核可见成员并同时更新两侧。

## v1 无损迁移、恢复与回滚

1. **冻结写入。** 仓库独占迁移，保留原 `video-classification-v1.json` 字节不动。用严格 v1 读取规则逐项转存，不走报告匹配、不要求视频仍在清单中；保留四张映射、空集合、失联纠错、UUID、支持帧数与决定。兼容旧可选字段缺省；未知版本、损坏、重复键或无法无损表达的扩展停止并提示，绝不把读取异常当空档。
2. **构建后验证。** 在独立代次库事务中写入，记录来源摘要；关闭重开，检查完整性、外键、各表计数及逐身份规范化内容与 v1 一致，包括仅有纠错的身份。复核源未变。用同目录同步临时文件原子发布“活动库＋代次”指针，确保持久化后才开放写入；不移动打开中的数据库或单独复制 WAL 主文件。
3. **恢复。** 发布前失败继续以原档为准，清理确认未发布的候选及边车后可重试。启动按指针和库内代次校验；已发布不重复迁入。指针缺失但存在可能已启用的库、指针损坏、活动库丢失或校验失败均停写保全现场，不自动建空库、降级或破坏性重建；提供重试、经确认恢复或显式重置。配置非破坏性损坏处理。
4. **回滚。** 无新写且原档摘要一致，可冻结后原子切回；有新写则必须从一致快照反向生成 v1，按旧限制写临时文件、旧读器回读逐项比对，再原子替换并切指针。超限或不兼容则禁止降级，保留 SQLite 并前向修复。旧 APK 不识别指针，不支持直接覆盖降级。回滚窗口结束后按策略移除旧档；清空或重置时同步作废旧快照和暂存，防止重启复活数据。

## 隐私与 UI 读取边界

- [Manifest](../app/src/main/AndroidManifest.xml#L19) 允许应用备份，不能假设默认数据库目录安全。库、journal/WAL/SHM、指针、迁移副本和暂存均留在不备份私有目录，核查云备份和设备转移排除；不备份不等于加密或卸载可恢复。默认不外传，不记路径、URI、标签、组、摘要或报告原文，不存媒体或人脸向量。对外备份需另行授权，采用一致的版本化逻辑导出、加密和恢复前校验；清单不是纠错备份。
- 让仓库在后台分批建立带代次的可见身份索引，沿用隐藏目录、`.nomedia`、权限与文件属性校验，不以库行作为媒体访问授权。清单接口也须改为分批，否则仍有全量 List。权限或清单变化立即废弃旧页，重新核验后展示。
- UI 只持筛选条件、分页结果、摘要和有限选择；建议每页 100 条、最多缓存 3 页，按稳定顺序和唯一键续页。单页批查子表，标签和组列表也分页。固定与开放多选各自全包含，人物取有效组，文件名保持 Kotlin 忽略大小写的子串语义；查询变化取消旧任务。审核按身份取详情，拆分不得带入已被筛掉的视频。

## 上线前待验收（下述整体验收尚未完成）

以 [仓库测试](../app/src/test/java/com/example/reader/data/classification/ClassificationRepositoryTest.kt) 和 [纠错测试](../app/src/test/java/com/example/reader/data/classification/ClassificationCorrectionsTest.kt) 为行为基线，后续经批准仅用合成数据：

- [ ] 逐项测试 32 MiB、50,000 行、500,000 对象的边界与加一，区分报告和累计库；两批合法报告累计超过 50,000 后 SQLite 可重启读取和纠错，单份超限仍拒绝。
- [ ] 双后端对照 URI 轮换与复用、歧义、重复、NO_FRAMES、旧预检、无作用域重导、空覆盖、拆合、拒绝与改名、清空与重置；重复导入无新增重复行。
- [ ] 原始 v1、全字段、孤立纠错逐项往返一致；坏档不覆盖。注入磁盘满、取消、写入失败、迁移发布前后及事务提交前后进程中断，重启只能看到完整旧或新代次；验证回滚成功与超限阻断。
- [ ] 在最低支持版本和目标设备用 1 万、5 万、10 万合成身份记录峰值堆、临时磁盘峰值、逻辑写量、首屏和纠错 p95；核对索引计划、分页无重漏、单次纠错无全库重写、主线程无磁盘 IO。确认权限撤销后旧页不可见，日志、备份和设备转移无敏感副本。

## Debug 隔离原型与本轮离线验证

[原生 SQLite 原型](../app/src/debug/java/com/example/reader/data/classification/PrototypeStore.kt)和[建表 SQL](../app/src/debug/resources/classification/prototype.sql)仅在 debug 源集中，不接入正式仓库。[候选迁移](../app/src/debug/java/com/example/reader/data/classification/PrototypeMigration.kt)由调用方显式提供冻结的独立 v1 副本和独占、不备份私有目录中的规范绝对路径（目标后缀 `.candidate.db`）。严格拒绝缺失、未知扩展、重复或有损数据；事务初始化并保存源 SHA-256，关库重开后验完整性、外键、摘要、四张映射及集合顺序，包括空人物覆盖和失联纠错。复核源字节后仅对无边车的已关闭候选建立硬链接；目标或其边车已存在、文件系统不支持硬链接等均不覆盖或降级。没有自动迁移、活动指针、切换、恢复或反向导出；仍需全量读入状态，不代表已解决堆内存或分页问题。

JVM 验收通过 238 项，其中 [7 项迁移测试](../app/src/testDebug/java/com/example/reader/data/classification/PrototypeMigrationTest.kt)使用临时文件与可注入候选库替身，**没有执行 Android SQLite**。桌面[专用测试](../tools/test_classification_sqlite.py)使用 Python 标准库 sqlite3（本轮 SQLite 3.53.1），从项目根目录执行：

```sh
python -B -m unittest discover -s tools -p test_classification_sqlite.py
python -B tools/test_classification_sqlite.py
```

第一条仅跑 100 个合成身份（0.200 秒，通过）；第二条显式跑下表三档（合计 26.869 秒，通过）。每档在独立临时目录复用同一份 SQL，每身份含 2 个固定标签、1 个报告组、2 个候选、1 个排除、1 个覆盖头（每十个有一个为空）、3 个开放决定。每批最多 50,000 个身份，10 万档分两批直接写 SQL，不是从超限 v1 或外部报告导入。重开后检查单条纠错、约束失败时级联删除和代次变更回滚，再重开检查 `integrity_check`、`foreign_key_check` 及九张业务表逐行内容和顺序。

| 合成身份数 | 关闭后主库字节 | 建库写入（秒） | 操作与验证（秒） |
|---:|---:|---:|---:|
| 10,000 | 12,832,768 | 1.012 | 0.662 |
| 50,000 | 66,838,528 | 4.490 | 3.301 |
| 100,000 | 136,597,504 | 9.968 | 7.379 |

以上为单次桌面数据，含 Python 和宿主文件系统开销。主库大小不是峰值空间；操作与验证包括全量内容校验，不是单次纠错延迟。未测设备、Android 驱动、断电恢复、峰值堆或 p95，不据此放宽限制或启用切换。

## 后续验证：分页与共享快照

[分页原型](../app/src/debug/java/com/example/reader/data/classification/PrototypePaging.kt)按 `imported.pos` 续读，每页默认 100 条（1–200），只返回身份。数据库实例、提交代次、筛选条件或可见清单实例变化时拒绝旧令牌。权限或清单变化后，调用方必须重建可见索引、丢弃旧页。可见身份集合仍占 O(可见视频数) 内存；文件名由 Kotlin 按字面子串匹配，稀疏查询可能扫描全部候选。正式 UI 未接入，导入顺序也不保证与手机清单顺序一致。

- `python -B tools/test_classification_paging.py` 使用桌面内存 SQLite 和[同一查询](../app/src/debug/resources/classification/page.sql)。一次复验中 1 万、5 万、10 万个合成身份分别命中 9 千、4.5 万、9 万条，逐页核对 90、450、900 页无重漏。只计查询和逐行核对，分别 0.360、0.561、1.340 秒，不含建库、Kotlin 可见性过滤或设备开销。
- `./gradlew --offline testDebugUnitTest` 与 `python -B tools/test_classification_parity.py` 用同一组[合成快照](../app/src/testDebug/resources/classification/parity)验证 Kotlin JSON 仓库与桌面 SQLite 独立执行对应操作后重开结果一致。覆盖固定标签排除/恢复、开放标签拒绝/改名、空人物覆盖、无分组重导、URI 复用、保留失联纠错和失败回滚。该用例不是对 Android `PrototypeStore.patch` 的直接测试，不覆盖随机人物拆合、全部冲突与权限变化。
- 本轮 JVM 244 项及桌面 unittest 48 项通过。Android 驱动、真机延迟与正式存储切换仍未验证。

## 正式 JSON 与加密备份的离线规模测试（2026-12-16）

[手动 JVM 基准](../app/src/testDebug/java/com/example/reader/data/classification/ClassificationScaleBenchmark.kt)只在临时目录创建合成数据。用已缓存的 Gradle 8.7 离线执行 `:app:compileDebugUnitTestKotlin` 后，在 Debug 单测类路径上用 JDK 17 运行 `com.example.reader.data.classification.ClassificationScaleBenchmark` 的 main。每次传入一个参数，独立启动 JVM。常规两组传 `10000`、`50000`，VM 参数为 `-Xms64m -Xmx512m -XX:+UseG1GC`。大档测试传 `near`，固定堆对照使用 `-Xms192m -Xmx192m -XX:+UseG1GC -Xlog:gc`。不随普通单测运行，无设备或模型依赖。

### 正式读写和页面筛选

每条记录有两个固定标签，25% 有人物组，20% 有开放标签决定，10% 有固定排除，5% 有显式空人物覆盖。每次读、写或纠错各预热一次，计时五次取中位数。写入含同步和原子替换。单条纠错交替排除和恢复一个固定标签，最后重载检查内容与顺序。下表记录最终一轮桌面结果。

| 视频数 | JSON 字节 | 读取 ms | 保存 ms | 单条纠错 ms |
|---:|---:|---:|---:|---:|
| 10,000 | 2,453,669 | 236 | 130 | 152 |
| 50,000 | 12,507,669 | 1,267 | 379 | 834 |

绝对耗时跨进程波动明显，同样的 5 万条单条纠错在此前两轮为 462 和 351 ms。该操作仍需重写全档。以上桌面数据不能代替目标机 p95。

筛选两侧都从已核验身份的有效分类行开始，不计 URI 解析、MediaStore、筛选项聚合、Compose 重组和绘制。参照实现保留改动前的过滤顺序及逐行开放标签计算。每种条件预热五轮，交替执行两种实现 20 轮，每轮比对完整结果及顺序。下表为最后一轮基准的中位数和 p95，单位为毫秒。

| 筛选 | 1 万参照 | 1 万优化后 | 5 万参照 | 5 万优化后 |
|---|---:|---:|---:|---:|
| 文件名 | 23 / 31 | 7 / 11 | 104 / 124 | 32 / 38 |
| 两个开放标签 | 16 / 23 | 9 / 18 | 150 / 177 | 92 / 99 |
| 文件名、固定及开放标签 | 18 / 29 | 10 / 16 | 176 / 203 | 95 / 117 |
| 文件名、固定标签及人物组 | 19 / 31 | 6 / 10 | 159 / 213 | 57 / 82 |

空条件直接返回已有行列表。另一次对照中 5 万条文件名筛选中位数从 36.8 降到 12.4 ms。多条件筛选仍扫描可见分类行，不能据此认定界面流畅。

### 接近 32 MiB 的加密归档

`near` 将相同 5 万条数据的目录字段填长，生成 33,500,169 字节（31.95 MiB）的正式 JSON。用独立进程、固定 192 MiB 堆重复三次。每个阶段前请求一次 GC，阶段内每约 2 ms 采样 JVM 已用堆，取整到 MiB。结果包含未回收垃圾，可能漏掉瞬时峰值，不包含堆外内存或真实 SAF。导出基线均为 70 MiB。

| 导出实现 | 三次采样峰值（MiB） | 中位数（MiB） |
|---|---|---:|
| `39f6a7e` 的编码和加密实现 | 189、187、188 | 188 |
| 仅改用 64 KiB 明文块 | 189、190、189 | 189 |
| 分块并在严格回读时逐行核对原快照 | 165、164、163 | 164 |

分块消除了明文数组扩容与整份复制。逐行核对避免保留第二份解码后的四表，仍检查键、完整身份、行序、嵌套集合顺序和漏行。所有试验在加密前执行同等内容校验，沿用 v1 格式。正式版三次恢复预检峰值为 180、180、179 MiB，确认写入为 96、96、96 MiB。每轮从空目标恢复，确认前检查目标文件不存在，确认后比对 JSON 全部字节。宿主调度、堆参数和垃圾回收影响绝对值，不能外推手机安全上限。

优先补测已有大量本地数据时的恢复预检，以及目标设备上的单条纠错 p95、主线程耗时和堆峰值。5 万条已经触及单表上限，适合继续评估隔离的 SQLite 原型。正式存储仍为 JSON，保持现有容量限制和迁移前提。
