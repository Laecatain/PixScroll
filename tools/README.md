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

输出文件必须是新文件，工具不会覆盖已有清单或报告。单个 JSON 文件限 32 MiB，视频或结果数组不超过 5 万条，解析时最多接受 50 万个 JSON 对象；较大的库请分批运行。预检仅校验匹配，不校验标签语义。本节的规则命令不读取视频、不依赖模型；画面分析见下节。`confidence` 是启发式规则分数，不是实测准确率；内容形态未命中或同时命中多项时标为 `REVIEW`。

## 桌面画面标签与匿名人物候选

准备桌面 Python（安装 `opencv-python-headless`）、已安装的本地 Ollama 视觉模型，以及你主动选取的一小批本地视频。按 [Ollama 的本地模式说明](https://docs.ollama.com/faq.md#how-do-i-disable-ollama-cloud-features) 关闭云功能并重启服务，再运行。脚本只连接 `127.0.0.1`，拒绝云模型及本地列表中标记为远程的模型，不下载模型。请使用自己控制的本地服务和可信媒体文件，并关闭 Ollama 的请求正文调试日志（例如取消 `OLLAMA_DEBUG_LOG_REQUESTS`）；脚本无法强制本地服务不记录请求或不转发。

复制 [视觉清单样例](sample_visual_manifest.json) 并调整 `desktopFile`（所选目录内的相对路径）。`path`、`name`、`mediaKey`、`size`、`dateModified` 仍是手机原始记录；仅做桌面浏览时可省略匹配元数据，缺少匹配字段的报告不能通过导入预检。脚本不遍历整个媒体库，单批最多 50 条。请确保 `desktopFile` 指向手机视频的正确副本：脚本只比较文件大小，不验证内容哈希；误选同大小的文件仍可能附上错误标签，导入预检也无法发现。

```powershell
python -B -m tools.analyze_video_visuals manifest.json D:\Videos visual-result.json --model 本机模型完整名称
```

要开启匿名人物分组，在同一命令末尾加 `--face-detector D:\Models\yunet.onnx --face-recognizer D:\Models\sface.onnx`，使用自行准备的 [YuNet、SFace 模型](https://docs.opencv.org/4.x/d0/dd4/tutorial_dnn_face.html)。不加参数就不会提取人脸特征。建议只在你有权处理、确实想比较的真人视频上开启。模型可能误检画中的脸，也可能漏掉侧脸、遮挡或没抽到的人；结果是候选，不是身份认定。

- 默认从每个视频取最多 3 帧（可选 1–5），输出规则标签及 `visualAnalysis.tags`。只允许预设的画面词，如白发、猫耳、舞台、机甲，不保存模型自由文本；两帧命中为 `SUGGESTED`，单帧为 `REVIEW`，不是概率。没有可解码帧时标记 `NO_FRAMES`，少于请求帧数时标记 `LIMITED_SAMPLE`；模型请求失败会中止，避免把失败误报成无标签。人物分组每帧最多提取四张较大的合格人脸。
- 人物比对只在内存进行，只报告出现在两个或更多视频中的疑似分组。不会猜姓名或角色名；不保存分析帧或向量。`personGroupCandidates` 里的编号只在同一份报告的 `personGrouping.scope` 内有效；重新跑或跨批不能合并同号分组。报告仍含原始媒体元数据和人物关联，不宜共享。
- 目前只生成本地 JSON，不会写入 Android。已有预检可验证原媒体能否匹配，不会校验视觉标签或人物关联。

运行不需模型的回归测试：`python -B -m tools.test_analyze_video_visuals`。

## 导入预检（只读，尚未接入 Android）

使用最新清单和桌面结果做匹配预检。`path`（或 PixScroll 的 `folderPath`）须为以 `/` 开头的 Android 完整文件路径，末段须与 `name` 完全一致，不接受目录、点路径段或互相矛盾的路径字段。`size` 是字节数，`dateModified` 两边使用同一时间口径和单位；匹配需要两者均为正整数。`mediaKey` 和 `uri` 是同一标识的别名，若同时提供须一致。唯一媒体键命中后仍校验路径、大小和时间；媒体键未命中时，仅接受三项同时匹配且候选唯一的结果。不会仅凭文件名匹配。报告会区分未找到、歧义、记录过期或无法验证，以及多条结果指向同一媒体。重命名或移动不尝试自动恢复；相同路径、大小、时间的文件替换也无法可靠识别。本地预检通过不代表已经写入手机。

清单和结果可能含私人文件名及路径；用真实清单时把输出放在仓库外，不要提交或共享。
