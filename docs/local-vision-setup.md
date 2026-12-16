# PixScroll 桌面端本地视觉：Windows 准备与验收

**先试 4B，显存或延迟不合格再试 2B。** 只做本地抽帧和标签候选，不在手机上部署模型。当前还不能跑实测；下文的安装、配置、下载和推理步骤均为后续操作，尚未执行。

## 选型与现场核查（2026-12-16）

| 用途 | Ollama 官方完整标签 | 官方包大小（含视觉投影器） | 页面摘要前缀 |
|---|---|---:|---|
| 首选 | [qwen3-vl:4b-instruct-q4_K_M](https://ollama.com/library/qwen3-vl:4b-instruct-q4_K_M) | 3.3 GB | `84f7ed8042fa` |
| 轻量替代 | [qwen3-vl:2b-instruct-q4_K_M](https://ollama.com/library/qwen3-vl:2b-instruct-q4_K_M) | 1.9 GB | `afc393e3572c` |

两者都是带视觉投影器的 Q4_K_M 指令版，官方要求 Ollama ≥ 0.12.7。项目只需短中文标签和三个核心类型，先给细节识别留出较高模型容量，不用 Thinking 版消耗短输出预算。2B 少约 1.4 GB，适合显存紧张时对照。包大小不是峰值显存：还有图像编码、上下文缓存、计算缓冲和 Windows 桌面开销。不能据此承诺全量 GPU、速度或准确率；不从更大的 8B 或浮动的 `latest` 开始。标签可能更新，实验以本机完整 digest 为准。

- 给定 i5-13500H、16 GB RAM。只读查询显示 Windows 构建 26300，RTX 4050 Laptop 总计 6141 MiB、当时空闲 5441 MiB，计算能力 8.9，驱动 610.74；`nvcc` 为 12.6.85。满足 [Windows 驱动要求](https://docs.ollama.com/windows)和 [NVIDIA 计算能力要求](https://docs.ollama.com/gpu)。工具包版本不能证明模型已用上 GPU。
- 内置 Python 3.12.14（64 位）隔离查询找不到 `cv2`；本次 PowerShell 的 `Get-Command` 找不到 `py`、`python`、`ollama`。直连 `127.0.0.1:11434` 的 `/api/version` 和 `/api/tags` 均连接失败（curl 7）。这不证明未安装；当前无法确认服务版本、已有模型、离线配置或推理表现。

## 对接边界

[视觉客户端](../tools/visual_video_tags.py) 先 GET `/api/tags`，精确匹配 `models[].name`，排除带有效 `remote_model` 或 `remote_host` 的条目，拒绝含 `:cloud` 或 `@` 的名称。只连 `127.0.0.1`，默认端口 11434。每次 POST `/api/chat` 只发一张长边不超过 960 像素的 JPEG（`messages[].images` 内的 Base64）和固定提示，不发路径、音轨或整段视频。连接超时参数 120 秒，响应上限 1 MiB。

按 Ollama 的[图片接口](https://docs.ollama.com/capabilities/vision)和[结构化输出](https://docs.ollama.com/capabilities/structured-outputs)，客户端设 `stream:false`、`temperature:0`、`num_predict:256`，用 `format` 传 JSON Schema，从 `message.content` 再解析 JSON。期望例如 `{"tags":["GAME_HUD"],"openTags":["小地图"]}`。两字段都要求是数组；`tags` 只接受 `ANIMATED_FRAME`、`GAME_HUD`、`ILLUSTRATION`，`openTags` 每帧最多五个可见中文短语，不确定可为空。解析器会忽略未知核心标签、过滤开放词，甚至容忍缺失的 `openTags`，所以程序不报错不等于原始返回完全合规。官方支持这两种接口，不等于已验证具体模型与本机版本的组合。

[分析入口](../tools/analyze_video_visuals.py) 每批最多 50 条，`--frames` 为 1–5，默认均匀取 3 帧，`--adaptive` 才按内容调整。核心标签至少两帧支持为 `SUGGESTED`，单帧仅 `REVIEW`；开放词按支持帧数等排序，每视频最多保留八个。二者都不是身份判断或自动确认。

## 后续部署（获准后分步执行）

1. 先确认是否已有 [Ollama for Windows](https://ollama.com/download/windows)，缺少才安装官方稳定版。按[本地模式说明](https://docs.ollama.com/faq)让**服务端**使用 `OLLAMA_NO_CLOUD=1`、`OLLAMA_HOST=127.0.0.1:11434`，不启用 `OLLAMA_DEBUG_LOG_REQUESTS`。建议基线 `OLLAMA_CONTEXT_LENGTH=4096`、`OLLAMA_NUM_PARALLEL=1`、`OLLAMA_MAX_LOADED_MODELS=1`。记录原设置，完全退出托盘程序再从开始菜单启动，确认日志 `Ollama cloud disabled: true`。不要另起第二个服务。新开 PowerShell，确认 CLI 也指向同一本机地址；服务版本不足或不可达则先停止排查，不传图片。

```powershell
$api = 'http://127.0.0.1:11434/api'
Invoke-RestMethod "$api/version" -TimeoutSec 5
$model = 'qwen3-vl:4b-instruct-q4_K_M'
(Invoke-RestMethod "$api/tags" -TimeoutSec 5).models | Where-Object name -CEQ $model
```

2. 已有符合要求的本地模型不必重新拉取。缺少时才联网执行 `ollama pull $model`，再查上面的 `/api/tags`，保存完整 `name`、`digest`、`size`，确认无远程标记；用 `ollama show $model` 核实 `vision`。不要用云端补位。下载与推理分开，可在依赖备齐后断网验证。

3. 使用独立的 [Python 3.12 x64](https://www.python.org/downloads/windows/) 与[虚拟环境](https://docs.python.org/3.12/library/venv.html)，不要改内置解释器。以下从仓库根目录运行，假设已具备 `py -3.12`（否则用独立解释器绝对路径），`D:\PixVisionLab` 为仓库外、不同步的专用新目录。只装一种 [OpenCV wheel](https://pypi.org/project/opencv-python-headless/)，模型由 Ollama 运行，不必装 PyTorch、CUDA 版 OpenCV 或 Ollama Python SDK。

```powershell
$lab = 'D:\PixVisionLab'
py -3.12 -m venv "$lab\venv"
$python = "$lab\venv\Scripts\python.exe"
& $python -m pip install --only-binary=:all: opencv-python-headless
& $python -c 'import cv2,numpy; print(cv2.__version__, numpy.__version__)'
& $python -m pip freeze
& $python -B -m tools.test_analyze_video_visuals
```

记录依赖版本以便重建。单元测试不验证真实模型；若 `cv2` 导入失败，先核对解释器、wheel 和 Windows 运行库，不要切模型。

## 可复现实验与回退

先用内存生成的红圆白底图跑真实客户端，不读视频。下面在同一 PowerShell 中执行；只检查合成图的原始结构，不打印原始回复。空标签允许通过结构验证，不证明识图正确。

```powershell
@'
import json, sys, time
import cv2, numpy as np
from tools.visual_video_tags import LocalVisualTagger, CORE_TAGS
class Probe(LocalVisualTagger):
    def request(self, path, data=None):
        res = super().request(path, data)
        if path == '/api/chat':
            obj = json.loads(res['message']['content'])
            assert isinstance(obj['tags'], list) and all(x in CORE_TAGS for x in obj['tags'])
            words = obj['openTags']
            assert isinstance(words, list) and len(words) <= 5 and all(isinstance(x, str) for x in words)
        return res
client = Probe(cv2, sys.argv[1])
img = np.full((360, 640, 3), 255, np.uint8)
cv2.circle(img, (320, 180), 90, (0, 0, 255), -1)
for i in range(4):
    start = time.perf_counter()
    fixed, words = client.tags(img)
    print(i, round(time.perf_counter()-start, 2), sorted(fixed), words)
'@ | & $python -B - $model
ollama ps
```

- 每个模型单独测试，开始前用 `ollama ps` 确认未常驻。分开记录首次与后三次耗时中位数、CPU/GPU 分布、另一终端 `nvidia-smi -l 1` 的显存采样峰值。四次结构检查全部通过、无超时或内存错误才进入下一步。若只返回空数组或凭空出现游戏界面，补做正负样本复核。
- 只用获准的公开或自制测试片段，按[示例清单](../tools/sample_visual_manifest.json)准备 `manifest.json`；`desktopFile` 必须在所选目录内且为相对路径，原路径或媒体键唯一。建议三个核心类型各 3 条，另加 3 条无核心类型负例；事前标注可见类型和可接受的开放词。两模型使用同一批文件、顺序、版本、供电模式和帧数，不开自适应、缓存复用、队列或人物分组。输出必须是新路径。

```powershell
$out = Join-Path $lab ('report-' + [guid]::NewGuid() + '.json')
& $python -B -m tools.analyze_video_visuals "$lab\manifest.json" "$lab\clips" $out --model $model --frames 3 --port 11434
```

- 保存脚本版本、环境版本、`visualModel`、`incrementalConfig.digest`、`desktopSha256`（有摘要时）、总耗时和每条 `visualAnalysis`。单列 `NO_FRAMES`、`LIMITED_SAMPLE` 排查解码或定位，不算模型阴性。对完整样本按视频与核心类型统计 `SUGGESTED` 的精确率和召回率，另记 `REVIEW` 数、开放词可见且准确的比例、姓名或敏感信息误出次数。建议试验门槛：零隐私违规，核心精确率 ≥ 90%，召回率 ≥ 70%；分母为零或样本缺失先补测。小样本只作筛选，不是质量保证。
- 4B 显存不足、频繁卸载到 CPU 导致过慢或超时，先排除并发占用；仍不合格则 `ollama stop $model`，将 `$model` 改为 `qwen3-vl:2b-instruct-q4_K_M`，从检查本地标签起重做。减少帧数只能减少请求数，不能解决单帧峰值。两者合格时优先核心精确率，再比较召回率、开放词质量和耗时。若服务、结构、质量或隐私仍不合格，停止视觉分析，保留原有文件名分类和人工复核，不导入失败报告。结束后卸载驻留模型；如需撤销实验配置，先退出专用服务，再恢复记录的原设置，未经确认不清理已有模型或数据。

**隐私边界：**回环地址不保证服务可信，脚本也不能阻止服务记录或转发请求。不要暴露端口、接入代理转发或开启正文调试。提示和字符过滤不能保证去除姓名、画面文字或敏感推断。清单、报告及可选 SQLite 队列可能包含原路径、媒体键、摘要和标签，应限本机本人访问，不上传、不提交。默认不提供人脸模型；更多增量与队列限制见[桌面工具说明](../tools/README.md)。
