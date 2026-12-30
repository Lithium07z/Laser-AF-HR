# Laser AF-HR

[English](README.md) · [한국어](README.ko.md) · [日本語](README.ja.md) · [简体中文](README.zh-Hans.md) · [繁體中文](README.zh-Hant.md)

手机能否从后置摄像头对焦时上报的数据中检测到指尖脉搏？Laser AF-HR 是一个 Android 实验项目，尝试在三星 Camera2 元数据中寻找周期性信号。它会显示波形、记录对应的原始采样点，并在信号通过质量检查时给出每分钟搏动次数（BPM）。

**脉搏估算结果未经验证。** 规律的波形也可能来自干扰。请勿将结果用于医疗决策。本应用不测量血氧饱和度（SpO₂）。

[下载手机版 APK](https://github.com/Lithium07z/Laser-AF-HR/releases/download/v1.0.0/Laser-AF-HR-v1.0.0.apk) · [查看 v1.0.0 发布页面](https://github.com/Lithium07z/Laser-AF-HR/releases/tag/v1.0.0)

v1.0.0 APK 早于仅使用激光自动对焦（LAF）元数据的改动，仍包含一项读取相机像素的可选实验。如需仅使用 LAF 的应用，请[构建当前的 `main` 分支](#构建应用)。

这里仅提供手机应用的 APK，要求 Android API 29 或更高版本。从源码全新构建的 APK 使用不同的本地调试签名，无法直接覆盖安装。如需换用另一种版本，请先备份记录，再卸载已安装的应用。

[构建应用](#构建应用) · [开始记录](#开始记录) · [传输到电脑](#传输到电脑) · [分析记录](#分析记录)

## 我的 Galaxy 能用吗？

要确认 Galaxy S21–S25 能否使用，请在手机当前安装的固件上检测后置摄像头。应用会根据实际收到的元数据选择摄像头。估算算法基于一部 **Galaxy S24 Ultra**（`SM-S928N`）的记录开发。v1.0.0 APK 仅在电脑上测试过，整个系列的兼容性仍有待验证。

运行**相机检测**，然后打开**日志**。检测会查看 `samsung.android.listener.hrm.hrmValues` 中是否有新数值，并单独检查距离数据。多个相机帧可能携带相同的数值，因此仅凭高帧率很难判断可用采样点的数量。

| 相机检测结果 | 建议操作 |
| --- | --- |
| 已检测到 HRM 更新和距离 | 可以先试试默认的 30 秒记录。距离数据有助于应用判断手指是否接触传感器。 |
| 已检测到 HRM 更新 · 距离未知 | 仍可尝试记录，但请仔细确认手指的位置。 |
| 没有可用的 HRM 数据、HRM 更新过慢或已停止 | 请查看日志。如果出现相应提示，可点击**开始测量**记录原始数据以供诊断。如果收到的采样点过少，应用只会保存诊断报告。 |

## 构建应用

请在 Windows 的 PowerShell 中运行以下命令。[构建脚本](android/build.ps1)直接使用 Android SDK 工具。手机应用和手表应用都要求 Android API 级别 29 或更高版本。

- 将 `JAVA_HOME` 设为 JDK 的安装路径。本项目在电脑上构建时使用的是 JDK 20。
- 将 `ANDROID_HOME` 或 `ANDROID_SDK_ROOT` 设为包含 **Platform 34** 和 **Build Tools 34.0.0** 的 SDK 路径，并将 Platform Tools（`adb`）添加到 `PATH`。
- 确保可以通过 `python` 命令运行 Python 3（已在 3.13 上测试）。构建过程和电脑端接收程序仅使用 Python 标准库。

```powershell
git clone https://github.com/Lithium07z/Laser-AF-HR.git
Set-Location Laser-AF-HR
.\android\build.ps1
```

脚本会创建本地调试密钥，并用它为 `android/out/lafhr.apk` 签名。在手机上启用 USB 调试，连接电脑并授权该电脑，然后从设备列表中选择手机的序列号。

```powershell
adb devices -l
$phone = Read-Host "Phone serial"
adb -s $phone install -r .\android\out\lafhr.apk
```

## 开始记录

1. 打开 **Laser AF-HR** 并授予相机权限。如果只想将记录保留在手机上，请关闭**选项 → 自动发送 LAF 记录到电脑**。此选项**默认开启**。
2. 将**测量模式**保持为**记录 30 秒**，然后点击**开始测量**。首次使用时，应用会检查摄像头是否受支持，找到可用的数据流后会自动继续。
3. 用指尖轻轻盖住手机背面的激光自动对焦（LAF）传感器。在 S24 Ultra 上，请盖住闪光灯正上方的黑色圆圈。应用内的位置示意图仅适用于该机型。在其他手机上尝试前，请先确认传感器布局。
4. 保持手机静止，并让应用停留在前台。打开其他应用会停止测量。结束后可打开**历史记录**查看摘要。

在准备阶段、接触不良或受到干扰时，应用可能不显示 BPM。查看中位数时，请同时留意 BPM 的显示次数。如果中位数仅来自少数几个通过检查的分析窗口，就很难反映记录其余部分的情况。

| 模式 | 记录内容 |
| --- | --- |
| **实时测量** | 使用滚动缓冲区。摘要涵盖最近 60 秒。 |
| **记录 30 秒**或**记录 60 秒** | 按所选帧率和自动对焦设置进行定时记录。 |
| **帧率对比**或**对焦模式对比** | 分多个阶段依次改变一项相机设置。请通过 `meta.stages` 比较各阶段的设置。 |

所有模式都只使用 Camera2 上报的 LAF 元数据。应用会直接释放预览图像，不读取像素，也不保存图像，并会请求关闭闪光灯。缺少元数据时，应用不会改用相机像素。

## 传输到电脑

[接收程序](tools/server.py)监听 `127.0.0.1:8000`。请在仓库根目录运行它，并让此终端保持打开。

```powershell
python -u .\tools\server.py
```

在设置了 `$phone` 的终端中，先确认接收程序返回 `ok`，再通过 ADB 将手机的本地端口转发到电脑。

```powershell
Invoke-RestMethod http://127.0.0.1:8000/health
adb -s $phone reverse tcp:8000 tcp:8000
```

启用自动传输后，应用会将已完成的 LAF 记录发送到 `http://127.0.0.1:8000/upload`。相机检测结果和诊断报告会留在手机上，除非手动发送。**已保存 · 上传失败**表示手机上的本地文件可用，可通过**历史记录 → 发送到电脑**重试。

电脑会将 JSON 保存在 `.local_artifact/` 下。手机会要求接收程序返回文件名，并核对行数和 SHA-256 摘要是否与发送的数据一致。接收程序能识别内容完全相同的重复上传。使用完毕后，可运行 `adb -s $phone reverse --remove tcp:8000` 移除端口映射。

**记录属于隐私数据，请勿公开。** JSON 可能包含设备和系统版本信息、时间戳、传感器原始数值以及估算结果。请勿将记录、图表、手表 CSV 或签名密钥提交到仓库，也不要附在公开的 issue 中。

## 分析记录

在电脑上安装分析所需的软件包。不带参数运行 [LAF 分析工具](tools/analyze_laf.py)，即可处理最近修改且包含 `lafRows` 的 JSON 文件。工具会在输入文件旁生成文件名以 `_v6.png` 结尾的图表。如果只需要文本输出，请使用 `--no-plot`。

```powershell
python -m pip install numpy scipy matplotlib
python .\tools\analyze_laf.py
```

要分析特定文件，请将其路径作为参数传入。可根据 `meta.columns` 解读原始数据行，并通过 `hrmDup` 识别重复的采样点。将 `liveEstimates` 与离线结果对比，可以看出手机采用了哪些分析窗口的结果，哪些未予显示。[Java 估算算法](android/src/kr/kjh/lafhr/SignalProcessor.java)使用 `h0`、`h5` 和 `h6`，并通过 [PhaseLock](android/src/kr/kjh/lafhr/PhaseLock.java) 对周期性干扰建模。这些厂商字段的物理含义仍不确定。

### 与手表数据对比（可选）

使用 `.\android\build.ps1 -Watch` 构建[手表记录应用](android/watch/)，并将 `android/watch/out/lafwatch.apk` 安装到配备心率传感器的手表上。授予传感器权限后，先启动手表记录，再开始手机记录，并让两个应用都停留在前台。手机记录结束后，再停止手表记录。

将手表生成的 `watch_*.csv` 复制到 `.local_artifact/`，与手机的 JSON 放在一起。通过 ADB 连接手表后，在仓库根目录运行以下命令。

```powershell
adb devices -l
$watch = Read-Host "Watch serial"
New-Item -ItemType Directory -Force .\.local_artifact | Out-Null
adb -s $watch pull /sdcard/Android/data/kr.kjh.lafwatch/files/. .\.local_artifact\
```

[对比工具](tools/watch_reference.py)会将指定的时钟偏移量加到手表的每个时间戳上。仅当两台设备的时钟一致时，才使用 0。

```powershell
python .\tools\watch_reference.py .\.local_artifact --watch-offset-ms 0
```

相互重叠的手机分析窗口可能重复使用相同的手表事件。手表的处理延迟未知，因此仅凭结果一致并不能证明准确性。

## 运行测试

安装 JDK 和分析软件包后，无需手机或已保存的记录，即可运行合成数据检查和本地传输测试。

```powershell
python -B -m unittest discover -s tests -v
python -B .\tools\replay_contact.py
```

## 许可证

Laser AF-HR 采用 [Apache License 2.0](LICENSE)（`Apache-2.0`）授权。
