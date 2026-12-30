# Laser AF-HR

[English](README.md) · [한국어](README.ko.md) · [日本語](README.ja.md) · [简体中文](README.zh-Hans.md) · [繁體中文](README.zh-Hant.md)

手機能否從後置相機對焦時回報的資料中偵測到指尖脈搏？Laser AF-HR 是一項 Android 實驗，嘗試在三星 Camera2 中繼資料中尋找週期性訊號。它會顯示波形、記錄對應的原始取樣點，並在訊號通過品質檢查時提供每分鐘搏動次數（BPM）。

**脈搏估算結果未經驗證。** 規律的波形也可能來自干擾。請勿將結果用於醫療決策。本應用程式不測量血氧飽和度（SpO₂）。

[下載手機版 APK](https://github.com/Lithium07z/Laser-AF-HR/releases/download/v1.0.0/Laser-AF-HR-v1.0.0.apk) · [查看 v1.0.0 發布頁面](https://github.com/Lithium07z/Laser-AF-HR/releases/tag/v1.0.0)

v1.0.0 APK 早於僅使用雷射自動對焦（LAF）中繼資料的改動，仍包含一項讀取相機像素的選用實驗。若需要僅使用 LAF 的應用程式，請[建置目前的 `main` 分支](#建置應用程式)。

這裡僅提供手機應用程式的 APK，需要 Android API 29 以上版本。從原始碼全新建置的 APK 使用不同的本機偵錯簽章，無法直接覆蓋安裝。若要改用另一種版本，請先備份記錄，再解除安裝目前的應用程式。

[建置應用程式](#建置應用程式) · [開始記錄](#開始記錄) · [傳輸至電腦](#傳輸至電腦) · [分析記錄](#分析記錄)

## 我的 Galaxy 能用嗎？

若要確認 Galaxy S21–S25 能否使用，請在手機目前安裝的韌體上檢測後置相機。應用程式會根據實際收到的中繼資料選擇相機。估算演算法是根據一支 **Galaxy S24 Ultra**（`SM-S928N`）的記錄開發的。v1.0.0 APK 僅在電腦上測試過，整個系列的相容性仍有待驗證。

執行**相機檢測**，然後開啟**日誌**。檢測會查看 `samsung.android.listener.hrm.hrmValues` 中是否有新數值，並另外檢查距離資料。多個相機影格可能帶有相同的數值，因此單憑高影格率很難判斷可用取樣點的數量。

| 相機檢測結果 | 建議做法 |
| --- | --- |
| 已偵測到 HRM 更新和距離 | 可以先試試預設的 30 秒記錄。距離資料有助於應用程式判斷手指是否接觸感測器。 |
| 已偵測到 HRM 更新 · 距離未知 | 仍可嘗試記錄，但請仔細確認手指的位置。 |
| 沒有可用的 HRM 資料、HRM 更新過慢或已停止 | 請查看日誌。若出現相關提示，可點選**開始測量**記錄原始資料以供診斷。若收到的取樣點過少，應用程式只會儲存診斷報告。 |

## 建置應用程式

請在 Windows 的 PowerShell 中執行下列指令。[建置指令碼](android/build.ps1)直接使用 Android SDK 工具。手機與手錶應用程式皆需要 Android API 級別 29 以上版本。

- 將 `JAVA_HOME` 設為 JDK 的安裝路徑。本專案在電腦上建置時使用的是 JDK 20。
- 將 `ANDROID_HOME` 或 `ANDROID_SDK_ROOT` 設為包含 **Platform 34** 與 **Build Tools 34.0.0** 的 SDK 路徑，並將 Platform Tools（`adb`）加入 `PATH`。
- 確認可透過 `python` 指令執行 Python 3（已使用 3.13 測試）。建置流程與電腦端接收程式僅使用 Python 標準函式庫。

```powershell
git clone https://github.com/Lithium07z/Laser-AF-HR.git
Set-Location Laser-AF-HR
.\android\build.ps1
```

指令碼會建立本機偵錯金鑰，並以此簽署 `android/out/lafhr.apk`。在手機上啟用 USB 偵錯，連接電腦並授權該電腦，再從裝置清單中選擇手機的序號。

```powershell
adb devices -l
$phone = Read-Host "Phone serial"
adb -s $phone install -r .\android\out\lafhr.apk
```

## 開始記錄

1. 開啟 **Laser AF-HR** 並授予相機權限。若只想將記錄保留在手機上，請關閉**選項 → 自動傳送 LAF 記錄至電腦**。此選項**預設為開啟**。
2. 將**測量模式**保持在**記錄 30 秒**，然後點選**開始測量**。首次使用時，應用程式會檢查相機是否受支援，找到可用的資料串流後便會自動繼續。
3. 用指尖輕輕蓋住手機背面的雷射自動對焦（LAF）感測器。在 S24 Ultra 上，請蓋住閃光燈正上方的黑色圓圈。應用程式內的位置示意圖僅適用於該機型。在其他手機上嘗試前，請先確認感測器的配置。
4. 保持手機靜止，並讓應用程式維持在前景。開啟其他應用程式會停止測量。結束後可開啟**歷史記錄**查看摘要。

在準備階段、接觸不良或受到干擾時，應用程式可能不會顯示 BPM。查看中位數時，請一併留意 BPM 的顯示次數。如果中位數僅來自少數通過檢查的分析區間，就很難反映記錄其餘部分的情況。

| 模式 | 記錄內容 |
| --- | --- |
| **即時測量** | 使用滾動緩衝區。摘要涵蓋最近 60 秒。 |
| **記錄 30 秒**或**記錄 60 秒** | 依所選影格率與自動對焦設定進行定時記錄。 |
| **影格率比較**或**對焦模式比較** | 分多個階段依序改變一項相機設定。請透過 `meta.stages` 比較各階段的設定。 |

所有模式都只使用 Camera2 回報的 LAF 中繼資料。應用程式會直接釋放預覽影像，不讀取像素，也不儲存影像，並會要求關閉閃光燈。缺少中繼資料時，應用程式不會改用相機像素。

## 傳輸至電腦

[接收程式](tools/server.py)會監聽 `127.0.0.1:8000`。請在儲存庫根目錄執行，並讓此終端機保持開啟。

```powershell
python -u .\tools\server.py
```

在設定了 `$phone` 的終端機中，先確認接收程式傳回 `ok`，再透過 ADB 將手機的本機連接埠轉送至電腦。

```powershell
Invoke-RestMethod http://127.0.0.1:8000/health
adb -s $phone reverse tcp:8000 tcp:8000
```

啟用自動傳輸後，應用程式會將已完成的 LAF 記錄傳送至 `http://127.0.0.1:8000/upload`。相機檢測結果與診斷報告會留在手機上，除非手動傳送。**已儲存 · 上傳失敗**表示手機上的本機檔案可用，可透過**歷史記錄 → 傳送至電腦**重試。

電腦會將 JSON 儲存在 `.local_artifact/` 下。手機會要求接收程式傳回檔名，並核對列數及 SHA-256 雜湊值是否與傳送的資料相符。接收程式可辨識內容完全相同的重複上傳。使用完畢後，可執行 `adb -s $phone reverse --remove tcp:8000` 移除連接埠對應。

**記錄屬於隱私資料，請勿公開。** JSON 可能包含裝置與系統版本資訊、時間戳記、感測器原始數值及估算結果。請勿將記錄、圖表、手錶 CSV 或簽署金鑰提交至儲存庫，也不要附在公開的 issue 中。

## 分析記錄

在電腦上安裝分析所需的套件。不加參數執行 [LAF 分析工具](tools/analyze_laf.py)，即可處理最近修改且包含 `lafRows` 的 JSON 檔案。工具會在輸入檔案旁產生檔名以 `_v6.png` 結尾的圖表。若只需要文字輸出，請使用 `--no-plot`。

```powershell
python -m pip install numpy scipy matplotlib
python .\tools\analyze_laf.py
```

若要分析特定檔案，請將其路徑作為參數傳入。可依 `meta.columns` 解讀原始資料列，並透過 `hrmDup` 辨識重複的取樣點。將 `liveEstimates` 與離線結果比較，即可看出手機採用了哪些分析區間的結果，哪些則未顯示。[Java 估算演算法](android/src/kr/kjh/lafhr/SignalProcessor.java)使用 `h0`、`h5` 與 `h6`，並透過 [PhaseLock](android/src/kr/kjh/lafhr/PhaseLock.java) 為週期性干擾建立模型。這些廠商欄位的物理意義仍不確定。

### 與手錶資料比較（選用）

使用 `.\android\build.ps1 -Watch` 建置[手錶記錄程式](android/watch/)，並將 `android/watch/out/lafwatch.apk` 安裝到配備心率感測器的手錶上。授予感測器權限後，先啟動手錶記錄，再開始手機記錄，並讓兩個應用程式都維持在前景。手機記錄結束後，再停止手錶記錄。

將手錶產生的 `watch_*.csv` 複製到 `.local_artifact/`，與手機的 JSON 放在一起。透過 ADB 連接手錶後，在儲存庫根目錄執行下列指令。

```powershell
adb devices -l
$watch = Read-Host "Watch serial"
New-Item -ItemType Directory -Force .\.local_artifact | Out-Null
adb -s $watch pull /sdcard/Android/data/kr.kjh.lafwatch/files/. .\.local_artifact\
```

[比較工具](tools/watch_reference.py)會將指定的時鐘偏移量加到手錶的每個時間戳記上。只有在兩部裝置的時鐘一致時，才使用 0。

```powershell
python .\tools\watch_reference.py .\.local_artifact --watch-offset-ms 0
```

相互重疊的手機分析區間可能重複使用相同的手錶事件。手錶的處理延遲未知，因此單憑結果一致無法證明準確性。

## 執行測試

安裝 JDK 與分析套件後，不需手機或已儲存的記錄，即可執行合成資料檢查與本機傳輸測試。

```powershell
python -B -m unittest discover -s tests -v
python -B .\tools\replay_contact.py
```

## 授權條款

Laser AF-HR 依 [Apache License 2.0](LICENSE)（`Apache-2.0`）授權。
