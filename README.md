# HomeCam 记录仪

闲置手机当记录仪：**Android App（录制端 + 查看端同一个 APK）** + **Windows 电脑端客户端（EXE，内嵌服务端）**。

多台手机通过 [Tailscale](https://tailscale.com/) 虚拟局域网互通：每台手机在 App 里填**电脑的 Tailscale 地址**即可自动注册、上传；电脑端显示并缓存所有手机的录像；任意一台手机都能看到全部手机列表，查看任意一台的实时画面 / 实时音频 / 本地缓存 / 云端缓存。

- 不写死任何 IP/设备：谁都可以用，只要手机和电脑登录同一个 Tailscale 账号（同一 tailnet）
- 电脑端是 Windows 安装版客户端：安装时选择录像缓存路径，安装后可在「设置」里随时修改（自动迁移已有录像）、可开机自启动
- 多手机：每台手机设置自己的设备名称，同名手机电脑端自动区分文件夹；所有手机同步同一份设备列表

## 下载 / 安装包

仓库只托管源码，**不提交 APK / EXE 安装包**。请按「构建」章节自行构建：

- Android App：`app/build/outputs/apk/release/app-release.apk`（录制端和查看端共用，Android 7.0+）
- Windows 电脑端：`dist/HomeCam-PC-Setup-<版本>.exe`（Windows 10/11 64 位安装包）

局域网自用分发：把构建好的 APK/安装包放进 `dist/`，运行 `python tools/serve_tailscale.py`，
会把 `dist/` 通过本机 Tailscale IP 的 HTTP 端口 8888 提供下载，并打印下载地址；
若本机 Python 装了 `segno`（`pip install segno`），还会自动生成小尺寸二维码 `<文件名>-qr.png`。

## 一、准备：Tailscale

1. 手机和电脑都安装 [Tailscale](https://tailscale.com/download) 并登录**同一个账号**。
2. 电脑安装后在命令行执行 `tailscale ip -4` 记下电脑的 Tailscale IP（一般是 `100.x.x.x`）；客户端主界面也会直接显示并支持一键复制。

## 二、电脑端部署（Windows）

1. 运行 `HomeCam-PC-Setup-1.1.0.exe`：
   - 安装时会让你**选择录像缓存路径**（默认：存在 `D:\HomeCam\videos` 就用它，否则 `%USERPROFILE%\HomeCam\videos`）；
   - 默认勾选「开机自动启动」（登录 Windows 后自动在系统托盘后台运行）；
   - 安装程序自动放行 Windows 防火墙 TCP 8090 端口。
2. 安装完成后客户端界面会显示：
   - **手机 App 里填写的电脑端地址**：`http://<电脑的 Tailscale IP>:8090`（可点「复制地址」）；
   - **手机设备列表**：每台手机的在线状态、Tailscale IP、视频数、音频数、占用空间、最后活跃时间、存储文件夹。
3. 「设置」里可以随时：
   - **修改录像缓存路径**（可选把原目录中的录像自动迁移到新目录）；
   - 修改服务端口（默认 8090，需与手机 App 里填写的端口一致，并自行在防火墙放行）；
   - 开启/关闭开机自启动。
4. 关闭窗口会最小化到系统托盘，后台继续接收录像；右键托盘图标可退出。数据目录在 `%APPDATA%\HomeCam`（`config.json` 配置、`devices.json` 手机注册表、`server.log` 日志、`integrity.jsonl` 完整性清单）。

> 从旧版（`start_server.bat` / `homecam_server.py`）升级：先停掉旧服务（避免占用 8090 端口），再安装客户端；把缓存路径选为原来的 `D:\HomeCam\videos` 即可继续使用已有录像。

## 三、手机端部署（录制端 / 查看端是同一个 App）

1. 安装构建好的 HomeCam APK（如 `app/build/outputs/apk/release/app-release.apk`）到各台手机（允许未知来源）。
2. 打开 App（**默认不占摄像头、不录制**）→ 轻点右侧圆形悬浮球（球内实时显示录制/上传统计）→ 进入**控制页面** → 点击最上方的「**电脑端地址**」卡片，打开设置弹窗（控制页已没有旧的右上角「设置」按钮）：
   - **电脑端地址**：填电脑的 Tailscale IP，如 `100.64.1.23`（不带端口默认 8090；也可填 `100.64.1.23:8090` 或 `http://100.64.1.23:8090`）；
   - **本机设备名称**：如 `Redmi 6`、`客厅手机`（显示在电脑端和其他手机上，用来区分多台手机）；
   - 点「保存并关闭」会自动测试连接。连接成功后，本机自动注册到电脑端，其它手机在列表里也能看到它。
   - **多台手机都填同一个电脑端地址**即可；App 每 15 秒自动心跳一次，电脑端列表与每台手机的「手机列表」会自动同步。
3. 控制页面（独立页面，顶部栏只有返回箭头和标题/版本号；系统返回键也可回到预览主界面）：
   - 最上方是**电脑端地址卡片**（显示「已连接 / 连不上」，点按打开设置弹窗：电脑端地址 + 本机设备名称；页面唯一设置入口）；
   - 下面是**手机列表**（来自电脑端 `/devices` 动态同步，**本机永远排第一**，后面是其他已登记手机）：
     - 每台手机一张卡片，显示这台手机的**全部信息与操作**：
       - 名称、本机标记、连接状态（● 在线 / … 连接中 / ○ 连不上 / ○ 未上报地址）、Tailscale IP；
       - 电量/充电功率 + 状态更新时间（其他手机显示每次拉取到状态的时间）；
       - 8 项统计：本次已录制 / 累计已录制 / 已录视频 / 已录音频 / 本地待上传 / 正在上传中 / 上传速度 / 上传成功；
       - 录制按钮：**开始/停止视频录制**、**开始/停止音频录制**、**切换前后摄像头**；
       - 查看按钮：**实时画面**、**实时音频**、**本地缓存**、**云端缓存**。
     - **本机**：数据直接读本地状态并直接控制；
     - **其他手机**：约每 1.5 秒拉一次该手机的 `/status`，**连得上就显示实时数据并可远程控制**（点按钮调用该手机 `/control`，如开始/停止录制、切换摄像头）；连不上时该卡片数据置灰为 `—`，只能看云端缓存。
     - **电脑端连不上时不显示缓存列表**：只保留本机卡片，并在手机列表上方提示「电脑端连不上，无法获取手机列表」，避免误以为还连着。
4. 录制端使用（要当记录仪的那台手机）：
   - 点「开始视频录制」：授权相机/麦克风/通知，录视频+声音，画面左下角烧录 `年-月-日 时:分:秒` 水印；
   - 点「开始音频录制」：不开相机、不录视频，只生成纯音频 `.m4a`，更省电省流量；
   - 录制中可随时切换另一种模式（会先保存收尾当前片段）；
   - 停止录制后服务保留「待机」模式继续把本地没上传的片段传完，之后自动补传；没在录制时打开 App / 开机 / 保活检查发现本地还有没传的片段也会自动补传。
5. MIUI 等国产系统防杀（重要）：设置 → 应用管理 → 记录仪 → 省电策略选「无限制」、允许自启动；最近任务里给 App 加锁。
6. 手机竖放（录制方向固定竖屏）。

## 四、关键逻辑

- **上传**：每保存完一个 1 分钟片段（视频 mp4 与纯音频 m4a 各自）、或手机联网恢复时、或每 15 秒，都会按文件名（时间）从旧到新逐个 `PUT /upload` 到电脑端；电脑端写入成功后返回 `OK`，手机才删除本地文件；失败（没联网/电脑没开/没配地址）就保留本地，等待重试。
- **多手机注册**：手机每 15 秒 `GET /register?client=设备唯一ID&device=请求文件夹&label=设备名&ip=Tailscale IP&port=8080`；电脑端按 `client` 分配/保持存储文件夹（第一台用设备名清理后的名字，重名自动加 `-xxxx` 后缀；改名只改显示名不改文件夹），并记录在线状态。手机端从 `GET /devices` 拉取所有已登记手机 + 电脑端磁盘上已有的旧文件夹。
- **多手机查看与控制**：控制页面每张手机卡片独立显示该手机状态；非本机卡片约每 1.5 秒请求该手机 `/status`（录制/上传统计、电量等），点击录制按钮调用该手机 `/control?action=start_video|start_audio|stop|switch_camera`；连得上即可查看实时画面/音频/本地缓存并控制录制（仅音频录制时不能切换摄像头）。
- **整分钟切段**：按手机墙上时钟（与画面水印同一时间）在整分钟边界切 mp4 与 m4a：如 21:04:35 开始录制 → 首段 `21-04-35` 只录到 21:05:00，之后 `21-05-00`… 每段完整一分钟，停止时最后一段到停止时刻。视频模式同时另存一份同时间起止、同文件名的纯音频 `.m4a`（与 mp4 内音轨同一路取证级原始音轨：AAC-LC 256kbps 单声道 48kHz，约 1.9MB/分钟）。
- **录制参数**：1080×1920 竖屏 30fps；优先 H.265/HEVC 600kbps（约 4.5~5MB/分钟）；不支持 HEVC 的机型回退 H.264 600kbps + AAC。
- **完整性校验**：上传前手机计算文件 SHA-256 放 `X-Content-Sha256`，电脑端流式复核不符即拒收；落盘成功写 `integrity.jsonl`（时间/设备/类型/文件名/大小/SHA-256）。
- **存储保护**：每存完一个 1 分钟片段后检查手机可用存储，若 < 500MB，按时间从最旧的文件（mp4/m4a）开始删，直到 ≥ 500MB 或没有文件可删。
- **查看端播放增强（纯 DSP，不改任何存档文件）**：实时音频、实时画面声音、历史纯音频（本地/云端 m4a）播放时在手机内存里处理：100Hz 高通 → 4 秒滑动最小值底噪估计 → 噪声门 → 自动增益到约 -16dBFS（安静时最多放大 60 倍）→ 平滑增益包络 + 软限幅；三个播放页都有「人声增强」勾选，取消即原声直通。
- **实时音频**：录制端 `/live.pcm` 推 24kHz 单声道 16bit 原始 PCM（约 48KB/s），不走视频流；旧版 22.05kHz 自动兼容。
- **实时画面**：录制端把录像编码器的 H.264/HEVC 输出帧同时分发给查看端（`GET /live.h264`，14 字节头分包，30fps、约 0.6Mbps，新查看端接入时请求关键帧），查看端 `MediaCodec` 硬解到 SurfaceView；旧版 `/live.mjpg` 兼容保留。
- **缓存列表**：`/files?type=video|audio` + `X-Total-Count` 分页；查看端缓存页顶部有「视频缓存 / 音频缓存」切换，支持播放、多选批量下载到手机「下载/HomeCam」。
- **后台/息屏不停**：Camera2 + GL + MediaCodec 全在 `CamService` 前台服务里，配 PARTIAL_WAKE_LOCK + WifiLock；开机广播 `BOOT_COMPLETED` / 15 分钟保活任务自动恢复。
- **摄像头被占用**：相机被微信视频通话等占用时自动关闭并约每 0.8 秒重试，释放后自动恢复预览与录制，已录片段不受影响。

## 五、项目结构

```
HomeCam/
├── app/                      Android App（Kotlin，录制端 + 查看端）
│   └── src/main/java/com/ljs/homecam/
│       ├── MainActivity.kt       预览主界面 / 圆形悬浮球 / 录制状态
│       ├── ControlActivity.kt    控制页面（电脑地址卡片 + 多手机卡片：每台手机全部数据与录制/查看控制）
│       ├── Prefs.kt              可配置电脑端地址、设备名、设备唯一 ID、统计
│       ├── Devices.kt            动态手机列表（GET /devices 解析 + 本机合并）
│       ├── NetInfo.kt            Tailscale IP 查找
│       ├── CamService.kt         前台服务（录制/待机/仅音频）
│       ├── net/Uploader.kt       注册心跳 + 上传（多手机客户端参数）
│       ├── net/HomeHttpServer.kt 手机端 HTTP 服务（实时流/缓存列表/状态）
│       ├── cam/RecorderEngine.kt 录制引擎（切段/水印/美颜无…纯录像编码）
│       ├── audio/                实时 PCM 播放 / 人声增强 / 解码
│       └── viewer/               实时画面、实时音频、缓存列表、播放器页面
├── pc/                       电脑端（Python，可打包为 Windows EXE）
│   ├── homecam_server.py         服务核心（标准库，无第三方依赖）
│   ├── homecam_pc.py             Windows 客户端 GUI + 系统托盘
│   ├── build_pc.py               一键构建 EXE + 安装包
│   ├── requirements.txt          打包依赖（pyinstaller / pystray / Pillow）
│   ├── version_info.txt          EXE 版本信息
│   ├── assets/homecam.ico        图标
│   ├── installer/HomeCam.iss     Inno Setup 6 安装包脚本（中文向导）
│   ├── installer/ChineseSimplified.isl
│   └── start_server.bat          源码方式运行服务（调试用）
├── dist/                     本机构建产物（APK / 安装包 / 二维码，不提交仓库）
├── tools/serve_tailscale.py  Tailscale 内网安装包下载服务（自用分发）
├── keystore.properties.example   安卓签名配置示例（正式发行版需自备签名）
└── README.md
```

## 六、接口（电脑端，默认端口 8090）

| 接口 | 说明 |
|---|---|
| `GET /ping` | 存活探测，返回 `pong` |
| `GET /status` | 服务信息 JSON（版本/端口/缓存目录/设备数/运行时长） |
| `GET /devices` | 手机列表 JSON：`[{folder,name,ip,port,client,online,lastSeen,videos,audios}]`（含磁盘上已有的手机文件夹） |
| `GET/POST /register?client=&device=&label=&ip=&port=` | 手机注册/心跳，返回 `{"ok":true,"folder":"电脑端分配的文件夹"}` |
| `PUT/POST /upload?name=&device=&client=&label=&ip=&port=` | 上传片段（带 `X-Content-Sha256`；旧版不带 `client` 也兼容） |
| `GET /files?device=&type=video\|audio&offset=&limit=` | 列出某台手机的缓存（JSON 数组 + `X-Total-Count`） |
| `GET/HEAD /file?device=&type=&name=` | 下载/播放（支持 HTTP Range） |

存储目录：`<缓存路径>/<手机文件夹>/video/*.mp4`、`<缓存路径>/<手机文件夹>/audio/*.m4a`。

### 手机端内置服务（端口 8080，仅绑定 Tailscale 网卡 IP）

| 接口 | 说明 |
|---|---|
| `GET /status` | 本机录制状态 JSON：`recording`、`audioOnly`、`elapsedSec`、`cumSec`、`videoSegments`、`audioSegments`、`pendingVideo`、`pendingAudio`、`uploadingCount`、`uploadBps`、`uploadedVideo`、`uploadedAudio`、`camera`、`battery`/`charging`/`chargingFull`/`chargeW`、`lastError`、`uploadStatus` 等 |
| `GET /control?action=start_video\|start_audio\|stop\|switch_camera` | 远程控制录制（其他手机的查看端调用），返回 `{"ok":true}` 或 `{"ok":false,"error":"..."}` |
| `GET /files?type=video\|audio&offset=&limit=`、`GET/HEAD /file?type=&name=` | 本机缓存列表 / 下载播放（支持 Range） |
| `GET /live.h264`、`GET /live.pcm`、`GET /live.mjpg` | 实时画面（H.264/HEVC 低延迟流）、实时音频（PCM）、旧版 MJPEG 兼容 |

## 七、构建（源码）

### Android APK

需要 JDK 17 + Android SDK（Platform 34、Build-Tools 34）。

```bash
# local.properties 写入你的 SDK 路径：sdk.dir=/path/to/android-sdk
# 如需签名的 release 包：复制 keystore.properties.example 为 keystore.properties 并填写
./gradlew :app:assembleRelease
# 产物：app/build/outputs/apk/release/app-release.apk
```

### Windows 电脑端 EXE + 安装包

需要 Python 3.9+ 和 [Inno Setup 6](https://jrsoftware.org/isdl.php)（`winget install JRSoftware.InnoSetup`）。

```bash
cd pc
pip install -r requirements.txt
python build_pc.py
# 绿色版：pc/dist/HomeCamPC/HomeCamPC.exe（整个文件夹一起拷贝）
# 安装包：dist/HomeCam-PC-Setup-1.1.0.exe
```

源码直接运行服务（不打包）：

```bash
python pc/homecam_server.py --save-dir D:\HomeCam\videos --port 8090
# 或双击 pc/start_server.bat
```

## 八、安全与已知限制

- 电脑端服务**无密码鉴权**，依赖 Tailscale 私有网络隔离；不要把 8090 端口直接映射到公网。手机端内置服务只绑定 Tailscale 网卡 IP（`100.64.0.0/10`），在没有 Tailscale 的普通局域网/公共 WiFi 下不会被访问。
- 查看实时画面/音频/本地缓存需要目标手机**装有 App 且已打开过**（处于待机/录制的前台服务，会上报 Tailscale IP）；电脑端离线时只能看上次同步的列表与已缓存的云端文件。
- 手机横放时画面会侧着（按竖屏放置设计）。
- 电脑必须开机且客户端在运行，手机才会上传；没开时手机会把录像留在本地（可用空间低于 500MB 才触发清理）。
- 手机端实时画面：录制端需处于视频录制状态；仅音频模式或未录制时请用「实时音频」。

## License

[MIT](LICENSE)
