# 单视频固定标签补标方案

**已实现 v2 本机存储、加密备份兼容和恢复后的只读展示与筛选。** 目前可从已验证的备份恢复手动标签。新增、移除和撤销补标留待下一阶段。每个视频的补标和排除保存在同一条本机纠错记录，桌面报告只提供自动结果。首次写入补标前需向用户说明版本兼容性。

[质量样例](video-classification-quality.md)中第 6 条的实际预期是「游戏实况、游戏界面」。现有操作可以排除误报的「动画」，剩下「游戏界面」。用户应能点「补充固定标签」→「游戏实况」→「保存」，然后同时按两个固定标签筛出该视频。另一条同名视频不变。

## 下一阶段的编辑交互

- 沿用[纠正标签弹窗](../app/src/main/java/com/example/reader/ui/classification/VideoClassificationScreen.kt)。仅对当前可验证且有导入行的视频开放。新增入口展开后展示缺失的内容形态，点选一项后展示预期变化，取消不写入。保存后可继续补其他项。允许动画与真人共存，不推断或连带排除其他标签。
- 首批只允许补「动画、真人、游戏实况、3D 动画、录屏、直播片段、音乐视频」。这是针对已发现漏标的范围建议。按本地固定 ID 白名单校验，禁止补「未分类」。来源、技术属性、细分题材和视觉标签暂不开放手动添加，原有排除与恢复仍可用。开放标签、匿名人物组不参与固定补标。
- 显示「手动补充」「自动＋手动」来源。列表里固定与开放标签即使同名也保留各自的筛选语义，必要时标注来源。沿用[现有筛选](../app/src/main/java/com/example/reader/ui/classification/ClassificationFilters.kt)的全包含条件。操作导致当前视频移出筛选时，保留弹窗与已选条件，提示可撤销或取消筛选。
- 写入仅作用于当前视频。没有全局词典、模型训练、跨视频批改或未导入视频的独立建档。

| 当前情形 | 可执行操作 | 保存后的效果 |
| --- | --- | --- |
| 自动缺失，无决定 | 补充 | 追加手动标签 |
| 仅自动命中 | 排除 | 记录排除，保留自动原值 |
| 已排除，自动仍命中 | 恢复 | 取消排除，继续跟随自动结果 |
| 已排除，自动已缺失 | 取消排除，或明确选择「取消排除并补充」 | 前者回到无决定，后者一次性改为手动补标 |
| 仅手动命中 | 移除补标 | 回到无决定，不屏蔽将来的自动命中 |
| 手动与自动都命中 | 移除补标，或明确选择「移除补标并排除」 | 前者保留当前自动命中，后者原子切换为排除 |

## 生效规则与身份

前 3 项已接入，后 2 项是后续固定标签编辑会话的要求。

1. 在 [ClassificationState.classificationFor](../app/src/main/java/com/example/reader/data/classification/ClassificationModels.kt) 先按完整 `VideoIdentity` 核验当前导入行。无有效行时返回空结果，孤立纠错仍存档。按导入顺序去掉排除项，再按用户选择顺序追加补标，重复只展示一次。手动内容形态生效时仅在有效结果里隐藏 `UNKNOWN`，移除最后一项后重算。没有补标的旧记录保持原有行为。
2. 手动决定保持到用户明确更改。重导后来命中同一标签时保留手动意图，以后报告再漏掉也继续生效。禁止把手动结果写回 `classifications`，避免改变[视觉保护和导入合并](../app/src/main/java/com/example/reader/data/classification/ClassificationRepository.kt)的依据。桌面报告不能指定本机纠错。
3. 仅普通报告导入复用 [rekeyCorrections](../app/src/main/java/com/example/reader/data/classification/ClassificationMatcher.kt) 整行迁移。旧键已消失、完整元数据唯一可核验、目标确实匹配、只有一个旧归属且目标无纠错时才可迁移。原 URI 被别的视频复用、重复认领或目标未匹配时保留原决定。恢复备份和界面编辑均不寻找替代 URI。
4. 进入、保存、撤销都重读可见清单，要求 URI 唯一且完整身份一致。参考[开放标签会话](../app/src/main/java/com/example/reader/data/classification/OpenLabelReview.kt)在仓库互斥锁内核对实例、修订号、有效分类行及预期有序纠错行。固定标签的排除和恢复也须经过同一检查。过期操作提示刷新，离开页面或失去权限时关闭会话。媒体清单与本机文件不能共同原子提交，已开始的同步保存可能完成。
5. 弹窗内只撤销最近一次成功修改，恢复整行两组标签及原映射位置。无变化不消耗凭据，失败保留可重试凭据。关闭、其他写入、重导改变状态、重置或备份恢复后失效。凭据只留在内存，不保存整库。删除最后一个决定时删除整行，并提示以后补充式恢复旧备份可能带回旧决定。

## 存档和备份边界

**保留四张表。** 让 `corrections[VideoIdentity]` 的值同时持有有序排除集合和有序补标集合。下例为本机 v2 纠错行，完整存档仍含其他表。

```json
{"mediaKey":"test:1","name":"a.mp4","path":"/a.mp4","size":200,"dateModified":100,"labels":["ANIMATION"],"addedLabels":["GAMEPLAY"]}
```

- `labels` 延续排除含义。v1 读入时手动集合为空。v2 每条纠错行要求两个数组齐全，允许一侧为空，禁止两侧都空、重复 ID、未知 ID、越界补标、正负交集和重复身份。每侧最多为自身允许的标签数。拒绝 v1 携带保留字段，防止伪装降级。正式路径沿用 `video-classification-v1.json`，通过内部版本辨认，避免两个存档分叉。
- 当前只有确认恢复并实际补入手动标签才会从 v1 升到 v2。若备份只补入排除项或全部补标行都冲突，v1 仍保持原版本。读取、浏览、预检、取消、无变化和保存失败都不升级。升级后保留 v2 版本标记，即使撤销最后一项也不自动降级。版本标记随快照和修订一起管理，明确的全量重置才可重新初始化。继续执行每表 5 万行、总计 50 万对象、32 MiB 上限及真实编码预算。锁内完成校验和同目录暂存、同步、原子替换，成功后才更新内存和修订。
- [本机读取器](../app/src/main/java/com/example/reader/data/classification/ClassificationStorage.kt)兼容旧版顶层扩展字段。固定纠错行改由[共享读取器](../app/src/main/java/com/example/reader/data/classification/FixedLabelCorrection.kt)校验，拒绝未知纠错字段和跨版本混写，包含版本号位于数组之后的情形。[严格快照](../app/src/main/java/com/example/reader/data/classification/ClassificationSnapshot.kt)会拒绝未知字段。因此不可直接向 v1 混写。旧版无法读取新格式，且旧版「清除数据」可绕过读取直接重置。首次升级前提供导出旧版加密备份的入口并提示风险。回退只能在支持新版的应用中先另存新档，再用升级前备份恢复旧状态，升级后的更改无法带回旧版。不要以覆盖或删除新档实现自动回退。
- 保留[加密封套](../app/src/main/java/com/example/reader/data/classification/ClassificationBackupFormat.kt)，内部快照按版本严格验证。新版本支持 v1 和 v2 的加密备份，导出前验证有序往返，恢复仍须先认证、预检、用户确认、锁内复核仓库归属和基准快照及修订。按[原恢复规则](../app/src/main/java/com/example/reader/data/classification/ClassificationRestore.kt)逐身份比较整条纠错，两个集合的顺序都参与判断。本机有排除、备份仅有补标也算一条冲突，保留本机，不拆分合并。四表计数保持不变，纠错行只计一次，另提示实际新增的补标数。
- 仅清除导入时保留两类决定。现有页面「清除数据」明确重置全部，确认文案已包含手动补标。解析失败不可自动重置。Debug SQLite 原型与迁移工具仅支持排除，现已显式拒绝 v2，避免共享读取器升级后静默丢数据。正式存储继续使用 JSON。

**回退限制**　恢复采用只补缺失策略，直接导入升级前备份不会覆盖已有记录或降低存档版本。确需回退时，须先在支持 v2 的版本中另存新备份，分别对新旧备份做解密预检，确认版本和可读性。仅在用户明确选择放弃当前状态并确认全量重置后，才可向空库恢复升级前的 v1 备份。重新核验恢复结果后再考虑回退应用版本。任一备份无法验证时保留当前存档。

恢复预检已提供「先导出当前备份」入口，选择后关闭原预检，需重新选择备份、验证并确认。将来首次从补标编辑器升级的确认文案建议如下。若用户选择导出备份，返回时重新检查原操作及仓库修订号，由用户再次确认。导出失败或取消不得顺带提交补标。已有补标的备份恢复到 v1 时，在原恢复确认框内提示同样的兼容风险。

> **升级视频标签存档？**
>
> 保存后，旧版 PixScroll 无法读取这份标签存档。回到旧版时，只能从升级前的备份找回当时的标签。视频文件不受影响。
>
> 先导出备份　取消　升级并保存

## 离线证据与实施顺序

[设计用例](../app/src/test/java/com/example/reader/data/classification/FixedLabelDesignTest.kt)调用现有筛选、迁键、v1 存储与恢复规划。验证同名开放标签不能满足固定筛选、两张独立纠错表可能分别迁到同一目标、v1 混写补标时本机及备份读取均拒绝且原文件不变，以及孤立纠错的顺序冲突。

[质量测试](../app/src/test/java/com/example/reader/data/classification/ClassificationQualityTest.kt)只在评分时临时加入标签。四次正确排除后为 7/8，给第 6 条补「游戏实况」可达 8/8，误给第 7 条则降到 6/8。该推演未写入补标，不代表真实准确率或功能已上线。

[本机回归](../app/src/test/java/com/example/reader/data/classification/ClassificationV2StorageTest.kt)、[快照与冲突测试](../app/src/test/java/com/example/reader/data/classification/ClassificationV2BackupTest.kt)和[实际加密往返](../app/src/test/java/com/example/reader/data/classification/ClassificationBackupRepositoryTest.kt)使用合成输入。未在设备上验证界面、SQLite 或 SAF。旧版拒读依据原有 v1 代码的版本判断，未运行旧 APK。

| 范围 | 验证内容 |
| --- | --- |
| 1. 存储和版本（已接入） | v1 受支持字段的值与顺序往返一致、v2 仅补标行和混合行、`schemaVersion` 在纠错表前后均拒绝跨版本混写、损坏拒绝、失败原档不变、超限、取消、旧版拒读、SQLite 隔离 |
| 2. 备份恢复（已接入） | v1/v2 加密往返、孤立决定、有序冲突、相反决定不合并、重复确认、预检后修改和升级失败 |
| 3. 计算已接入，编辑待实现 | 同标签重导出现再消失、排除互斥、未分类恢复、身份复用、歧义不迁、保存失败、撤销顺序及失效 |
| 4. 交互 | 最后接入弹窗。经授权后再做设备验收，覆盖筛选中移除、权限变化、切后台、低空间与真实文件提供方 |

离线复验可在项目根目录用本机 Gradle 执行 `gradle --offline testDebugUnitTest --tests "*ClassificationV2*" --tests "*ClassificationBackupRepositoryTest*" --tests "*FixedLabelDesignTest*" --tests "*ClassificationQualityTest*"`。
