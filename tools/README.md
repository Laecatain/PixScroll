# PixScroll 视频分类实验

这是一个不修改 Android 主流程的桌面端规则分类原型。它读取 PixScroll 风格的视频清单，按文件名、路径、尺寸和大小生成可解释的多维标签 JSON。

## 输入

支持 JSON 数组，或包含 `videos` 数组的对象。每条记录可包含：

- `mediaKey` / `uri`
- `name`
- `path` 或 `folderPath`
- `size`
- `dateModified`
- `width` / `height`

## 运行

```powershell
python -B tools/classify_video_manifest.py tools/sample_video_manifest.json classification-local.json
python -B tools/preview_video_classification_import.py tools/sample_video_manifest.json classification-local.json
python -B -m tools.test_classify_video_manifest
python -B -m tools.test_preview_video_classification_import
```

输出包含 `schemaVersion`、`classifierVersion` 和 `results`。每个标签带有 `id`、维度、置信度、来源和命中证据，便于后续导入手机和替换为桌面模型结果。

`rules-v4` 在同一文件名或目录段内识别 `Live Action`、`Screen Record` 和 `Screen Recording` 的连写、空格、点、下划线及连字符变体。命中证据采用规则关键词，原文件名、路径和媒体键保持不变。`Live-Action` 单独出现只表示真人，另有独立的 `action` 或 `fight` 时仍保留动作题材。

输出文件必须是新文件，工具不会覆盖已有清单或报告。单个 JSON 文件限 32 MiB，视频或结果数组不超过 5 万条，解析时最多接受 50 万个 JSON 对象；较大的库请分批运行。预检检查媒体匹配与固定标签 ID，不判断模型预测是否正确，也不代替 Android 最终校验。本节的规则命令不读取视频、不依赖模型；画面分析见下节。`confidence` 是启发式规则分数，不是实测准确率；内容形态未命中或同时命中多项时标为 `REVIEW`。

## 桌面画面标签与匿名人物候选

准备桌面 Python（安装 `opencv-python-headless`）、已安装的本地 Ollama 视觉模型，以及你主动选取的一小批本地视频。按 [Ollama 的本地模式说明](https://docs.ollama.com/faq.md#how-do-i-disable-ollama-cloud-features) 关闭云功能并重启服务，再运行。脚本只连接 `127.0.0.1`，拒绝云模型及本地列表中标记为远程的模型，不下载模型。请使用自己控制的本地服务和可信媒体文件，并关闭 Ollama 的请求正文调试日志（例如取消 `OLLAMA_DEBUG_LOG_REQUESTS`）；脚本无法强制本地服务不记录请求或不转发。

复制 [视觉清单样例](sample_visual_manifest.json) 并调整 `desktopFile`（所选目录内的相对路径）。`path`、`name`、`mediaKey`、`size`、`dateModified` 仍是手机原始记录；仅做桌面浏览时可省略匹配元数据，缺少匹配字段的报告不能通过导入预检。脚本不遍历整个媒体库，单批最多 50 条。请确保 `desktopFile` 指向手机视频的正确副本。老清单或手填清单若没有摘要，只能初步核对文件大小；首次选错同大小副本时，后续计算的桌面摘要无法证明手机内容。所有视觉模式在分析前后校验内容，使用稳定副本；不修改原有规则命令和报告。

```powershell
python -B -m tools.analyze_video_visuals manifest.json D:\Videos visual-result.json --model 本机模型完整名称
```

要开启匿名人物分组，在同一命令末尾加 `--face-detector D:\Models\yunet.onnx --face-recognizer D:\Models\sface.onnx`，使用自行准备的 [YuNet、SFace 模型](https://docs.opencv.org/4.x/d0/dd4/tutorial_dnn_face.html)。不加参数就不会提取人脸特征。建议只在你有权处理、确实想比较的真人视频上开启。模型可能误检画中的脸，也可能漏掉侧脸、遮挡或没抽到的人；结果是候选，不是身份认定。

- 默认从每个视频取最多 3 帧（可选 1–5），输出规则标签及 `visualAnalysis.tags`。固定画面标签只保留动画画面、游戏界面及插画等核心类型；造型、动作和场景用短语候选 `visualAnalysis.openTags` 输出，手机上需手动接受才成为筛选标签。旧报告中的固定描述标签仍可读取；两帧命中为 `SUGGESTED`，单帧为 `REVIEW`，不是概率。没有可解码帧时标记 `NO_FRAMES`，少于请求帧数时标记 `LIMITED_SAMPLE`；模型请求失败会中止，避免把失败误报成无标签。人物分组每帧最多提取四张较大的合格人脸。
- 人物比对只在内存进行，只报告出现在两个或更多视频中的疑似分组。不会猜姓名或角色名；不保存分析帧或向量。`personGroupCandidates` 里的编号只在同一份报告的 `personGrouping.scope` 内有效；重新跑或跨批不能合并同号分组。报告仍含原始媒体元数据和人物关联，不宜共享。
- 桌面命令只生成本地 JSON，不会直接写入 Android；手机端需手动预检和确认。两端预检会拒绝帧数与分析状态矛盾、标签支持帧数超出采样等异常报告。旧报告可省略采样帧数。预检不判定标签或人物关联是否正确，详见[离线分类质量评估](../docs/video-classification-quality.md)。

运行不需模型的回归测试：`python -B -m tools.test_analyze_video_visuals`。

## 桌面清单、报告与增量

```powershell
python -B -m tools.desktop_video_library inventory D:\Videos desktop-batch-1.json --batch 1
python -B -m tools.desktop_video_library report visual-result.json visual-report.html
python -B -m tools.analyze_video_visuals manifest.json D:\Videos next-result.json --model 本机模型完整名称 --previous visual-result.json
python -B -m tools.test_desktop_video_library
```

目录清单只扫描所选目录的直接视频文件，按名称排序，每批最多 50 条。它没有手机原路径，**只能用于桌面试验**。

用 `report` 将一份分类结果（批处理时选单个 `part-xxxxx.json`，不要选 `index.json`）转成独立 HTML。用启用 JavaScript 的现代浏览器直接打开即可，不请求网络资源。输入仍限 32 MiB、5 万条结果和 50 万个 JSON 对象。页面在本地一次读取精简数据，结果和标签选项各自分页，每页最多 100 项，可输入页码跳转。HTML 含文件名、候选标签及人物关联，请妥善保管。

- 文件名、浏览范围和勾选项在整份报告上同时生效，改变条件会回到结果首页。查找标签或翻动标签页不会取消已有勾选。“清除筛选”恢复全部记录。
- 开放候选按 Android 的规范化和小写规则去重，保留首次出现的规范化写法，标注“候选”。固定标签、开放候选和人物组分别筛选。手机上需先接受开放候选。
- “待手机核验”表示报告通过桌面结构检查，记录具备路径、文件名、大小和修改时间等匹配信息。缺少匹配信息或报告不符合导入结构时仅供桌面浏览。HTML 不读取手机清单，无法确认实际匹配、目标冲突或写入结果。请在手机上预检并确认导入原 JSON。
- `NO_FRAMES` 整条跳过，仍可按文件名查找，规则标签和人物组不进入筛选。重复媒体键优先计入重复项，无帧状态仍保留。批处理已排除的记录不在分包内，需查阅批处理索引。

`--previous` 只复用本机可信报告中完整的画面分析：视频内容 SHA-256、模型摘要、抽帧配置与流程版本需一致。仍需读取视频字节，节省的是推理，不是文件读取；请使用稳定副本。人物分组不能与增量复用同跑，不自动跨批合并。

视觉流程 v3 要求本地模型同时返回 `tags` 和 `openTags` 数组，允许两者都为空，也保留混合回复中通过校验的标签。开放标签规范化后须以字母或数字开头，最多 32 个 UTF-16 单元。如果某帧提供了候选却全部无效，该视频分析失败。普通模式中止且不生成报告，队列和批处理可继续处理其余视频，重跑时重试失败项。

升级后 `--previous` 和队列不会复用 v2 的视觉结果，首次运行需要重新分析。原有报告和队列记录不会被删除。

## 可选：自适应抽帧和断点续跑

两个开关可单独使用。不加开关仍按固定帧数分析，模型请求失败会中止，不创建数据库。以下示例中，第二次运行沿用队列，报告另取新文件名：

```powershell
python -B -m tools.analyze_video_visuals linked.json D:\Videos first.json --model 本机模型完整名称 --adaptive --frames 5 --queue D:\Private\visual.sqlite3
python -B -m tools.analyze_video_visuals linked.json D:\Videos retry.json --model 本机模型完整名称 --adaptive --frames 5 --queue D:\Private\visual.sqlite3
python -B -m unittest tools.test_adaptive_frames tools.test_video_queue tools.test_video_queue_cli tools.test_analyze_video_visuals
```

- `--adaptive` 把 `--frames` 当上限。按时长从 0、3、12、60、300 秒起分别计划 1、2、3、4、5 帧，受已知总帧数限制。每段最多探测 3 帧，优先保留清晰且不重复的画面；无法定位时可退回有限的开头片段。短片达到实际目标 `requestedFrames` 就算完整；全被质量过滤也记为 `NO_FRAMES`，不代表一定解码失败。自适应配置 `adaptive-v1` 不复用固定抽帧缓存。
- `--queue` 指定专用本地 `.db`、`.sqlite` 或 `.sqlite3` 路径，首次运行不要预建空文件。需有本地模型摘要，不可与 `--previous` 或人物分组并用。队列、输入和输出分开，勿同时运行多个写入者。每批最多 50 条；清单结构、路径、大小和摘要格式须先整批通过预检。
- 每个视频单独提交，终端显示复用、完成、部分、空帧、失败数。摘要不匹配、空帧和分析失败的行不进报告；`LIMITED_SAMPLE` 保留在当次报告。没有可用行时不写报告并以非零状态退出。重跑时仅复用同一媒体身份和元数据、规则版本、内容 SHA-256、模型摘要及配置下的完整结果，重试失败、空帧、部分和中断项。
- 数据库存储摘要键、状态和完整画面标签，不存帧、人物向量、原始路径或异常文本。标签仍可能透露私人内容，队列不是加密存储；请把它和 SQLite 附属文件放在仓库外的私有非同步目录，只使用自己生成的可信队列。

增量报告与 SQLite 队列只有在 `tags` 和 `openTags` 都是有效数组时才复用画面分析。显式的 `openTags: []` 表示没有候选，缺少这个字段的缓存会重新分析对应视频。此限制只用于缓存复用，旧版独立报告仍可预检。

## 可选：大清单调度、自动分包与独立复验

在仓库根目录使用 Python 3.11+。每次只读一份非空手机清单，仍限 32 MiB、5 万条、50 万个 JSON 对象。输出目录必须**尚不存在**，父目录须已存在；每次重跑换一个新目录。原有单报告命令及默认行为不变。

```powershell
python -B -m tools.batch_video_classification rules pixscroll-videos.json D:\Private\rules-01
python -B -m tools.batch_video_classification verify D:\Private\rules-01
python -B -m tools.batch_video_classification visual linked.json D:\Videos D:\Private\visual-01 --model 本机模型完整名称 --queue D:\Private\visual.sqlite3 --adaptive --frames 5
python -B -m tools.batch_video_classification verify D:\Private\visual-01
python -B -m unittest tools.test_batch_video_classification
```

- `rules` 对手机原清单按顺序跑规则，不读取视频。`visual` 需要**一份已关联清单**（每行有 `desktopFile`），不会自动拼接多份关联输出。按输入顺序每批至多 50 条，必须指定 `--queue`，沿用上节断点、摘要、本地模型及隐私限制；`--adaptive` 可选，默认固定 3 帧。此命令不做人物分析或跨批人物合并。
- 两种模式都要求可核验的手机媒体键、文件名、完整路径、正数大小及修改时间；在整份清单中拒绝重复媒体键或重复的原路径/大小/时间组合。视觉模式还会在推理前检查全清单的副本认领、存在性、大小与摘要格式；文件缺失等预检错误直接中止。未提供可信 SHA-256 时仍不能证明手机与桌面内容相同。
- 执行批次不等于导入包。按每包实际序列化 UTF-8 字节（含封套、分隔符、换行）、JSON 对象和结果条数动态切分，分别不超过 32 MiB、50 万、5 万。**手机只逐个预检并导入 `part-00001.json` 等独立报告，不导入 `index.json`**。Android 私有分类存档另有累计上限：整个存档 32 MiB、50 万个对象，各顶层记录数组最多 5 万条，含既有分类和纠正数据。分包不能绕过累计限制，也不能保证匹配当前手机库或全部保存成功。
- `index.json` 最后发布。`states` 按原清单从 0 开始逐行对应，`done`/`reused` 完整，`partial`（LIMITED_SAMPLE）保留，`empty`（无帧）和 `failed`（含摘要不符或推理失败）不进报告，合计为 `missingRows`。生成和复验退出码：0 完整，1 有可用包但存在缺失或部分采样，2 致命错误（含全无可用结果、校验失败）。未发布索引的残留目录不可导入；重试视觉任务沿用队列、换新输出目录。
- `verify` 不读视频、原清单或队列。请保持目录内仅有索引与报告；复验固定文件名、缺包/多包、各包 SHA-256、字节/对象/行数、全局身份、固定标签、状态序列摘要、部分采样位置与汇总。摘要不是签名，须信任索引来源，不能防止索引与报告一起被重写，也不能证明与原清单一致。请使用私有本地目录，避免并发写入。

## 批量关联手机清单与桌面副本

可选指纹流程：手机「视频标签实验 → 导出指纹清单」输入从 1 开始的批次号，确认读取后串行计算，可取消。可验证视频按路径、媒体标识升序排列，每批最多 50 条。新建 `pixscroll-fingerprints-批次号.json`；每份文件都是独立清单，桌面处理该文件用默认 `--batch 1`，不要再次指定手机批次号。指纹需读取视频内容，清单也请妥善保管。

`quickSha256` 只能用作预筛，不能证明内容相同；只有完整 `sha256` 唯一匹配才能自动关联。可改名的是桌面副本，手机端路径、文件名等匹配信息必须保留，指纹不用于绕过手机导入校验。例：

```powershell
python -B -m tools.associate_video_copies pixscroll-fingerprints-2.json D:\Videos --output linked.json
```

普通清单示例：

```powershell
python -B -m tools.associate_video_copies pixscroll-videos.json D:\Videos --batch 1
python -B -m tools.associate_video_copies pixscroll-videos.json D:\Videos --batch 1 --accept '0=clip.mp4' --output linked.json
```

预览只列候选，不修改输入。`--accept` 可重复，左边是预览里从 0 开始的原清单行号。普通手机清单没有内容摘要，同名同大小也需要明确确认；如果清单已有可信 SHA-256，唯一内容匹配才自动关联。重复认领同一副本标为冲突。将 `linked.json` 用作桌面分析输入；只扫描指定目录的直接视频文件，不做 USB 自动同步。

新关联清单总是写 `desktopSha256`（批准时桌面文件的完整 SHA-256），不会用它填补手机 `sha256`。后续固定、自适应、人物、增量和队列分析均会复核；摘要冲突不送入模型。视觉报告总是带实际 `desktopSha256`，仅当原清单有 `sha256` 时另传 `phoneSha256`，两个字段必须一致。报告自称的手机摘要不能作为可信依据：桌面预检以独立提供的当前手机清单为准；新版 Android 对成对摘要的匹配项经显式确认后复核设备视频，旧报告缺少 `phoneSha256` 时不会因此自动读视频。手动绑定只保护批准后不被换片，不能说明初次选择正确。

同一输入跨 50 条边界也检查重复：重复媒体键、原路径/大小/修改时间组合、其他批次按摘要或弱条件也能认领的文件，保守标为 `CONFLICT`，不写入关联结果。独立输入之间不保存隐式账本；可对同一根目录的多份既有可信 linked 清单显式复验（合计最多 5 万条），校验同一实体文件、媒体键、原始指纹重复与内容摘要。复验只读，必须提供所有要比较的文件；不跨电脑跟踪，不禁止两个不同文件拥有相同内容。

```powershell
python -B -m tools.associate_video_copies linked-1.json D:\Videos --verify-linked linked-2.json linked-3.json
```

## Android 手动导入

播放、移出人物组、合并和拆分前会重新读取可见清单。视频的 URI、文件名、完整路径、大小和修改时间须一致。整组操作遇到重复 URI 会停止。离开前台或收到媒体库变更通知时，页面作废旧清单并取消仍在核验的操作，回到前台后重新读取。已开始的同步保存可能完成。即使元数据一致，也无法排除同路径、同大小、同修改时间的内容替换。

**清单和桌面报告都不是纠错备份。** 卸载应用或清除数据前，请在「视频标签」里单独创建[加密备份](../docs/classification-backup-prototype.md)，用恢复预检核对记录数，再取消即可，不必写回。请另存密码；备份不包含视频，也不按文件名重新关联换机后的视频。恢复只补缺失记录，冲突保留本机版本。

打开图库顶部的「视频标签」，导出清单。只包含可核对文件信息的可见、已索引视频，不含视频内容；系统文件选择器可选本地位置，请避免云同步目录。把需分析的条目分批（每批最多 50 条），用下方命令批量预览及确认桌面副本（也可手动填写 `desktopFile`），保留手机元数据不动。对电脑分析结果使用「预检结果」，核对匹配/冲突数后确认保存。可按文件名、多个标签和一个匿名人物组筛选，也可排除或恢复某个视频的标签。仅更新画面/规则标签的导入不会清除同一已验证视频的旧人物组；同一人物报告原样导入可重复，不同文件不会因组号相同而合并。分类与纠正记录保存在应用私有、排除系统备份的位置；可手动清除标签、人物关联与纠正记录，不影响视频。

手机列表只显示与当前可见视频匹配的分类记录。固定标签与已接受的开放标签分行显示，同名标签各自独立。文件名、固定标签、开放标签和人物组需同时满足，点「清除筛选」可一次取消全部条件，不会删除标签或纠错。重名视频会附带可区分它们的目录提示，筛选后仍保留。目录只用于显示。

「预检结果」会提示本次采用、由桌面标为 `REVIEW` 的固定画面标签次数。同一标签在不同视频中分别计数。它们按现有规则参与筛选，手动排除仍有效。预检会跳过未匹配、重复、无帧或保留旧画面结果的条目。提示不写入存档。开放候选需在「纠正标签」里逐视频审核，只有已接受的名称参与筛选。改成同一名称可以合并该视频的标签。

选中人物组后打开「人物组纠错」。移出单条只影响该视频。拆分会把当前列表中勾选的视频放入一个新组，其余可核验的同组视频放入另一个新组，包括被筛选隐藏的成员。合并会处理两组全部可核验成员，重叠视频只算一次。确认框会显示影响范围，取消不会写入。确认时若分组成员或分类记录变化，需重新选择。纠错只改变本机分组，保留其他组关联，重新导入不会自动撤销这些决定。

手机清单仅在宽高都可用时附带 `width`、`height`，供横竖屏和高清规则使用，不参与视频身份匹配。人物组拆分只移动当前筛选结果中已勾选的视频，合并仍作用于两组内所有可核验的成员。

## 桌面导入预检（只读）

预检和批次复验也检查报告的扩展字段。容器最多嵌套 24 层，每个对象最多 128 个成员，每个数组最多 50,000 项，字符串和键名最长 16,384 个 UTF-16 代码单元。已知字段还须满足各自更严格的限制。

批处理的规则包和视觉包都禁止携带人物分组作用域（`personGrouping` 或 `reportId`）。独立人物报告仍兼容两种写法。Android 按行处理人物候选，缺少 `personGroupCandidates` 时保留原自动组。在有效人物作用域内，完整报告显式提供空数组可清除该行原自动组，已保存的手动纠错仍优先。

同一来源键重复出现或多行指向同一目标时，相关行均按 `DUPLICATE_RESULT` 排除。其余 `visualAnalysis.status = NO_FRAMES` 的行按 `SKIPPED_NO_FRAMES` 跳过整条，报告中的其他有效行仍可导入。桌面报告格式仍为 v1，Android 本机存档支持 v1 和 v2。纯规则或 `LIMITED_SAMPLE` 重导时更新规则，若旧记录含可识别的视觉标签或候选，则保留旧视觉结果。部分采样保留已有非空人物组，首次部分采样可导入。完整分析可替换原自动视觉结果。

桌面命令会验证固定标签、开放候选（最多 8 个，支持帧 1–256）、人物作用域 UUID、候选组格式及重复（最多 64 组）。与手机一致，开放候选中的重名由手机规范化合并，部分不合规名称会被手机过滤。匹配到的当前手机清单 `sha256` 与报告 `desktopSha256` 不同时，标记 `DIGEST_MISMATCH`，不计匹配；重复优先。没有独立手机摘要时，`MATCHED` 仅表示元数据匹配。预检不代替手机当前内容及本机存档容量检查。

离线合成回归：`python -B -m unittest tools.test_video_binding tools.test_associate_video_copies tools.test_video_queue_cli`。

使用最新清单和桌面结果做匹配预检。`path`（或 PixScroll 的 `folderPath`）须为以 `/` 开头的 Android 完整文件路径，末段须与 `name` 完全一致，不接受目录、点路径段或互相矛盾的路径字段。`size` 是字节数，`dateModified` 两边使用同一时间口径和单位；匹配需要两者均为正整数。`mediaKey` 和 `uri` 是同一标识的别名，若同时提供须一致。唯一媒体键命中后仍校验路径、大小和时间；媒体键未命中时，仅接受三项同时匹配且候选唯一的结果。不会仅凭文件名匹配。报告会区分未找到、歧义、记录过期或无法验证，以及多条结果指向同一媒体。重命名或移动不尝试自动恢复；相同路径、大小、时间的文件替换也无法可靠识别。本地预检通过不代表已经写入手机。

清单和结果可能含私人文件名及路径；用真实清单时把输出放在仓库外，不要提交或共享。
