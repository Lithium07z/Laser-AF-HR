# Laser AF-HR

[English](README.md) · [한국어](README.ko.md) · [日本語](README.ja.md) · [简体中文](README.zh-Hans.md) · [繁體中文](README.zh-Hant.md)

Can a phone detect a fingertip pulse from the data its rear camera reports
while focusing? Laser AF-HR is an Android experiment that looks for a
periodic signal in Samsung Camera2 metadata. It shows a waveform, records
the underlying samples and reports a rate in beats per minute (BPM) when
the signal passes its quality checks.

**Pulse estimates are unvalidated.** A regular waveform can
come from interference. Do not use the result for medical decisions.
The app does not measure blood oxygen saturation (SpO₂).

[Screenshots](#screenshots) · [Build the app](#build-the-app) · [Try a recording](#try-a-recording) · [Transfer to a PC](#transfer-to-a-pc) · [Analyze a recording](#analyze-a-recording)

## Download

[Download the phone APK (v1.0.0)](https://github.com/Lithium07z/Laser-AF-HR/releases/download/v1.0.0/Laser-AF-HR-v1.0.0.apk) · [Release notes](https://github.com/Lithium07z/Laser-AF-HR/releases/tag/v1.0.0)

The v1.0.0 APK predates the change to laser autofocus (LAF) metadata only
and still includes an optional experiment that reads camera pixels. For the
LAF-only app, [build the current `main` branch](#build-the-app).

This APK is for phones only and requires Android API level 29 or later.
A local source build has a different debug signing key, so switching
builds means uninstalling the app first. Back up your recordings before
you uninstall.

## Screenshots

The **Ready** screen highlights the laser autofocus sensor above the flash
on a Galaxy S24 Ultra. The other two screens show separate recordings at
**00:12**. Both show a waveform. In the middle, the app shows a dash because
the signal is weak. On the right, it displays a **Filtered estimate**.

<p align="center">
  <a href="docs/screenshots/ready.png"><img src="docs/screenshots/ready.png" width="32%" alt="Ready screen showing where to place a fingertip above the flash on a Galaxy S24 Ultra"></a>
  <a href="docs/screenshots/weak-signal.png"><img src="docs/screenshots/weak-signal.png" width="32%" alt="Weak signal during a 30-second recording, with a waveform and a dash in place of BPM"></a>
  <a href="docs/screenshots/filtered-estimate.png"><img src="docs/screenshots/filtered-estimate.png" width="32%" alt="A second recording at 12 seconds, with a waveform and a filtered estimate of 96.6 BPM"></a>
</p>

Select an image to enlarge it. Status messages may vary by app version.

## Will it work on my Galaxy?

To check a Galaxy S21–S25, test the rear cameras on the installed firmware.
The app selects a camera based on the metadata it actually receives.
The estimator was developed with recordings from one **Galaxy S24 Ultra
(`SM-S928N`)**. The v1.0.0 APK has been tested on a PC only.
Compatibility across the series remains unverified.

Run **Camera check** and open **Log**. The check looks for fresh values in
`samsung.android.listener.hrm.hrmValues` and checks depth separately.
Several camera frames can carry the same values, so a high frame rate
alone tells you little about the number of usable samples.

| Camera check result | What to do |
| --- | --- |
| HRM updates and depth found | Try the default 30-second recording. Depth helps the app detect contact. |
| HRM updates found, depth unknown | You can still try a recording. Check finger placement carefully. |
| Missing, slow or stopped HRM updates | Check the log. If prompted, **Start** can record raw data for diagnosis. If too few samples arrive, the app saves only a diagnostic report. |

## Build the app

Run the commands below in PowerShell on Windows. The [build script](android/build.ps1)
uses the Android SDK tools directly. The phone and watch
apps require Android API level 29 or later.

- Set `JAVA_HOME` to a JDK installation. The PC build used JDK 20.
- Set `ANDROID_HOME` or `ANDROID_SDK_ROOT` to an SDK with **Platform 34**
  and **Build Tools 34.0.0**. Put Platform Tools (`adb`) on your `PATH`.
- Make Python 3 available as `python` (tested with 3.13). The build and PC receiver use only
  the Python standard library.

```powershell
git clone https://github.com/Lithium07z/Laser-AF-HR.git
Set-Location Laser-AF-HR
.\android\build.ps1
```

The script creates a local debug key and signs `android/out/lafhr.apk`.
Enable USB debugging on the phone, connect it and authorize the PC.
Choose the phone's serial from the device list.

```powershell
adb devices -l
$phone = Read-Host "Phone serial"
adb -s $phone install -r .\android\out\lafhr.apk
```

## Try a recording

1. Open **Laser AF-HR** and grant camera access. To keep recordings on
   the phone, turn off **Options → Send LAF recordings to PC automatically**.
   This option is **on by default**.
2. Leave **Mode** at **30 seconds**. Tap **Start**. On first use the app
   checks camera support and continues automatically if it finds a usable
   stream.
3. Lightly cover the rear laser autofocus (LAF) sensor with a fingertip.
   On the S24 Ultra, use the black circle above the flash. The placement
   drawing is specific to that model. Check the layout of other phones
   before trying them.
4. Keep the phone still and the app in the foreground. Opening another
   app stops the run. Open **History** afterward to inspect the summary.

The app can withhold BPM during warm-up, poor contact or interference.
Check how often it showed a rate alongside the median. A median based on
a few accepted windows says little about the rest of the recording.

| Mode | What it records |
| --- | --- |
| **Live** | A rolling buffer. The summary covers the last 60 seconds. |
| **30 seconds** or **60 seconds** | A timed recording at the selected frame rate and autofocus setting. |
| **FPS sweep** or **AF sweep** | Multiple stages that vary one camera setting. Compare the settings in `meta.stages`. |

Every mode uses only the LAF metadata that Camera2 reports. The app closes
preview images without reading their pixels, saves no images and requests
the flash off. When the metadata is missing, there is no camera-pixel
fallback.

<details>
<summary>See the mode, frame rate and autofocus menus</summary>

Under **Capture settings**, tap **Mode** to choose one of the five LAF
modes. These screenshots show the settings used for both recordings above
on a Galaxy S24 Ultra. The available frame rates and autofocus options
depend on the selected camera.

<p align="center">
  <a href="docs/screenshots/modes.png"><img src="docs/screenshots/modes.png" width="32%" alt="Mode menu with 30 seconds selected. Other choices are Live, 60 seconds, FPS sweep and AF sweep."></a>
  <a href="docs/screenshots/frame-rate.png"><img src="docs/screenshots/frame-rate.png" width="32%" alt="Frame rate menu with 60 fps selected and 30, 24 and 15 fps available"></a>
  <a href="docs/screenshots/autofocus.png"><img src="docs/screenshots/autofocus.png" width="32%" alt="Autofocus menu with Continuous video selected and Continuous photo, Auto and Off available"></a>
</p>

</details>

## Transfer to a PC

The [receiver](tools/server.py) listens on `127.0.0.1:8000`. Run it from
the repository root and leave this terminal open.

```powershell
python -u .\tools\server.py
```

In the terminal where you set `$phone`, check that the receiver returns
`ok` and forward the phone's local port to the PC over ADB.

```powershell
Invoke-RestMethod http://127.0.0.1:8000/health
adb -s $phone reverse tcp:8000 tcp:8000
```

With automatic transfer enabled, the app sends completed LAF recordings
to `http://127.0.0.1:8000/upload`. Camera checks and diagnostic reports
stay on the phone unless you send them manually. **Saved · Upload failed**
means the local file is available. Use **History → Send to PC** to retry.

The PC saves JSON under `.local_artifact/`. The phone requires a filename and
checks that the row count and SHA-256 digest match what it sent. The
receiver recognizes identical retries. Remove the mapping when finished with
`adb -s $phone reverse --remove tcp:8000`.

**Keep recordings private.** JSON can contain device and build details,
timestamps, raw sensor values and estimates. Keep recordings, plots, watch
CSVs and signing keys out of commits and public issue reports.

## Analyze a recording

Install the analysis packages on the PC. Run the [LAF analyzer](tools/analyze_laf.py)
without arguments to process the most recently modified JSON containing
`lafRows`. It writes a `_v6.png` plot beside the input. Use `--no-plot` for
text output only.

```powershell
python -m pip install numpy scipy matplotlib
python .\tools\analyze_laf.py
```

For a specific file, pass its path as an argument. Use `meta.columns` to
interpret the raw rows and `hrmDup` to identify repeated samples. Compare `liveEstimates` with the offline result
to see which windows the phone accepted or withheld. The
[Java estimator](android/src/kr/kjh/lafhr/SignalProcessor.java) uses
`h0`, `h5` and `h6` and models periodic interference with
[PhaseLock](android/src/kr/kjh/lafhr/PhaseLock.java). The physical meaning
of these vendor fields remains uncertain.

### Optional watch comparison

Build the [watch recorder](android/watch/) with
`.\android\build.ps1 -Watch`. Install `android/watch/out/lafwatch.apk`
on a watch with a heart rate sensor. Grant sensor access, start the
watch before the phone recording and keep both apps in the foreground.
Stop the watch after the phone finishes.

Copy the resulting `watch_*.csv` from the watch to `.local_artifact/`
alongside the phone JSON. With the watch connected over ADB, use the
following commands from the repository root.

```powershell
adb devices -l
$watch = Read-Host "Watch serial"
New-Item -ItemType Directory -Force .\.local_artifact | Out-Null
adb -s $watch pull /sdcard/Android/data/kr.kjh.lafwatch/files/. .\.local_artifact\
```

The [comparison tool](tools/watch_reference.py) adds the specified clock
offset to each watch timestamp. Use zero only if the clocks agree.

```powershell
python .\tools\watch_reference.py .\.local_artifact --watch-offset-ms 0
```

Overlapping phone windows can reuse watch events. The watch's processing
delay is unknown, so agreement alone cannot establish accuracy.

## Run the tests

With the JDK and analysis packages installed, run the synthetic checks
and local transfer tests without a phone or saved recordings.

```powershell
python -B -m unittest discover -s tests -v
python -B .\tools\replay_contact.py
```

## License

Laser AF-HR is licensed under the [Apache License, Version 2.0](LICENSE) (`Apache-2.0`).
