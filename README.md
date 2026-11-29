# 我的视频：Galaxy Watch 离线视频播放器 + Linux 无线传输

两部分：

- `app/`：Wear OS 圆屏视频播放器「我的视频」（包名 `com.frank.watchvideo`），播放手表 `Movies` 文件夹里的视频，不需要手机和网络。
- `tools/watch-transfer`：在 Linux 上通过 ADB 无线调试把视频传到手表，自动检查兼容性、校验完整性、让手表媒体库收录。

在 Samsung Galaxy Watch8（SM-L320，Wear OS / Android 16）上开发和使用。

## 播放器

| 操作 | 方式 |
|---|---|
| 打开 | 点应用图标，接着上次的视频和位置播放 |
| 显示/隐藏控制 | 轻点屏幕，3.5 秒后自动隐藏 |
| 播放/暂停 | 中间按钮 |
| 后退/快进 10 秒 | 左右按钮，或双击屏幕左侧/右侧 |
| 调进度 | 在屏幕上画圈：顺时针快进，逆时针后退；角度与时间成正比，每圈 = 视频长度的 1/8（30 秒～5 分钟） |
| 表圈 | 每格 5 秒 |
| 选视频 | 下方列表按钮，打开半透明侧栏，上下滑动或转表圈选择 |
| 画面 | 双击屏幕中间切换「完整画面 / 铺满屏幕」 |
| 放大 | 双指捏合放大缩小，或长按某处放大 2.5 倍；放大后单指拖动查看各处，长按或双击中间回到完整画面；童锁锁定后画面不会被碰动 |
| 返回 | 从屏幕最左边缘向右滑（和手表其他界面一样，画面跟手）：列表开着时收起列表，否则离开播放器（暂停并记住位置）；滑不到三分之一会弹回 |
| 童锁 | 控制界面顶部的锁。锁定后触摸、表圈、返回手势都不起作用，轻点只会短暂显示锁，点锁解锁 |

资源使用：只有一个窗口、一个播放器；离开应用即暂停、保存位置并释放解码器，后台不运行。打开文件和释放解码器在后台线程，不卡界面。跳转用关键帧，一次只有一个跳转在解码。缩略图按需在低优先级线程生成并缓存。

### 构建

不需要 Gradle，`build.sh` 直接调用 SDK 工具：

- JDK 17 或更新（默认 `~/.local/opt/jdk-21`，可用 `JAVA_HOME` 指定）
- Android SDK：`platforms/android-36`、`build-tools/36.0.0`（默认 `~/.local/opt/android-sdk`，可用 `ANDROID_SDK` 指定）
- 签名密钥库口令放在环境变量 `WATCH_VIDEO_STOREPASS`；密钥库默认 `~/.local/share/watch-video/release.keystore`，不存在时自动生成（不在仓库里）

```bash
WATCH_VIDEO_STOREPASS=... ./build.sh
adb -s <手表IP:端口> install -r build/watch-video.apk
```

首次打开时允许「视频」访问权限。

## watch-transfer

```bash
watch-transfer 视频.mp4 [更多文件或目录]
watch-transfer --dry-run 目录      # 只检查，不传输
watch-transfer --transcode 目录    # 不兼容的先转码为 H.264/AAC（原文件不动）
watch-transfer --rename 目录       # 手表上同名时另存，默认跳过、不覆盖
watch-transfer --reindex           # 让手表媒体库重新收录已有视频
```

- 手表地址用 `WATCH_SERIAL=IP:连接端口` 指定；无线调试重开后端口会变，脚本会通过 mDNS 按 IP 自动找到新端口（需已配对：`adb pair IP:配对端口 配对码`）。
- 兼容性上限取自手表解码器配置：H.264 最大 1920×1088、60 fps。超出时提示转码。
- 分段式 MP4（含 `moof` 片段、没有整体索引）在手表上无法快进，会自动无损重新封装（只换封装、不重新编码，核对数据包数量一致）。
- 每个文件先以隐藏的临时名传输，在手表上核对大小和 SHA-256 后才改为正式名，再等待媒体库收录；断线会自动重连并重试，绝不覆盖手表已有文件，不修改电脑上的原文件。
- 依赖：`adb`、`ffmpeg`/`ffprobe`、`python3`、coreutils。

### 测试

```bash
WATCH_SERIAL=IP:连接端口 tests/transfer-recovery.sh
```

在已连接的手表上检查断线恢复、不覆盖、不误删和特殊文件名等情况。只使用手表 `Download` 下一个本次新建的测试文件夹和电脑上一个本次新建的临时目录，结束时删除两者，不碰 `Movies` 或其他任何文件。
