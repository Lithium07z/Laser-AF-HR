# Laser AF-HR

[English](README.md) · [한국어](README.ko.md) · [日本語](README.ja.md) · [简体中文](README.zh-Hans.md) · [繁體中文](README.zh-Hant.md)

휴대전화 후면 카메라가 초점을 맞추면서 내보내는 데이터로 손끝의 맥박을 감지할 수 있을까요? Laser AF-HR은 삼성 Camera2 메타데이터에서 주기적인 신호를 찾는 Android 실험 앱입니다. 파형을 표시하고 그 바탕이 되는 샘플을 기록하며, 신호가 품질 검사를 통과하면 분당 박동 수(BPM)를 보여 줍니다.

**맥박 추정치는 검증되지 않았습니다.** 간섭 때문에 규칙적인 파형이 나타날 수도 있습니다. 결과를 의학적 판단에 사용하지 마세요. 이 앱은 혈중 산소 포화도(SpO₂)를 측정하지 않습니다.

[앱 빌드하기](#앱-빌드하기) · [측정해 보기](#측정해-보기) · [PC로 전송하기](#pc로-전송하기) · [기록 분석하기](#기록-분석하기)

## 다운로드

[휴대전화용 APK(v1.0.0) 다운로드](https://github.com/Lithium07z/Laser-AF-HR/releases/download/v1.0.0/Laser-AF-HR-v1.0.0.apk) · [릴리스 노트](https://github.com/Lithium07z/Laser-AF-HR/releases/tag/v1.0.0)

v1.0.0 APK는 레이저 자동 초점(LAF) 메타데이터만 사용하도록 바꾸기 전에 만든 버전이라, 카메라 픽셀을 읽는 선택 실험이 남아 있습니다. LAF만 사용하는 앱이 필요하면 [현재 `main` 브랜치를 빌드](#앱-빌드하기)하세요.

이 APK는 휴대전화 전용이며 Android API 레벨 29 이상이 필요합니다. 소스에서 새로 빌드한 앱은 다른 로컬 디버그 키로 서명되므로, 이 APK와 서로 바꿔 설치하려면 기존 앱을 먼저 제거해야 합니다. 제거하기 전에 기록을 백업하세요.

## 내 갤럭시에서 작동하는지 확인하기

갤럭시 S21–S25에서 작동하는지 확인하려면 현재 설치된 펌웨어에서 후면 카메라를 직접 검사해 보세요. 앱은 실제로 수신한 메타데이터를 바탕으로 카메라를 선택합니다. 추정 알고리즘은 **갤럭시 S24 Ultra(`SM-S928N`)** 한 대에서 얻은 기록으로 개발했습니다. v1.0.0 APK는 PC에서만 테스트했습니다. 시리즈 전반의 호환성은 아직 확인되지 않았습니다.

**기기 진단**을 실행하고 **로그**를 열어 보세요. 이 진단은 `samsung.android.listener.hrm.hrmValues`에 새로운 값이 들어오는지 확인하고, 거리 정보는 따로 검사합니다. 여러 카메라 프레임에 같은 값이 담길 수 있으므로, 프레임 속도가 높다는 것만으로는 사용할 수 있는 샘플이 얼마나 되는지 알기 어렵습니다.

| 기기 진단 결과 | 다음 단계 |
| --- | --- |
| HRM 갱신과 거리 확인 | 기본 모드인 **30초 기록**으로 측정해 보세요. 거리 정보는 앱이 손끝 접촉을 감지하는 데 도움이 됩니다. |
| HRM 갱신 확인 · 거리 정보 없음 | 그래도 측정해 볼 수 있습니다. 손끝 위치를 꼼꼼히 확인하세요. |
| HRM 갱신이 없거나 느리거나 멈춤 | 로그를 확인하세요. 안내가 나오면 **측정 시작**을 눌러 진단용 원시 데이터를 기록할 수 있습니다. 들어온 샘플이 너무 적으면 앱은 진단 보고서만 저장합니다. |

## 앱 빌드하기

아래 명령은 Windows의 PowerShell에서 실행하세요. [빌드 스크립트](android/build.ps1)는 Android SDK 도구를 직접 사용합니다. 휴대전화 앱과 워치 앱 모두 Android API 레벨 29 이상이 필요합니다.

- `JAVA_HOME`을 JDK 설치 경로로 설정하세요. PC 빌드에는 JDK 20을 사용했습니다.
- `ANDROID_HOME`이나 `ANDROID_SDK_ROOT`를 **Platform 34**와 **Build Tools 34.0.0**이 설치된 SDK 경로로 설정하세요. Platform Tools(`adb`)는 `PATH`에 추가하세요.
- Python 3을 `python`으로 실행할 수 있게 해 두세요(3.13에서 테스트). 빌드와 PC 수신 서버는 Python 표준 라이브러리만 사용합니다.

```powershell
git clone https://github.com/Lithium07z/Laser-AF-HR.git
Set-Location Laser-AF-HR
.\android\build.ps1
```

스크립트는 로컬 디버그 키를 만들어 `android/out/lafhr.apk`에 서명합니다. 휴대전화에서 USB 디버깅을 켜고 PC에 연결한 다음, 이 PC에서의 디버깅을 허용하세요. 기기 목록에서 휴대전화의 시리얼 번호를 확인해 입력하세요.

```powershell
adb devices -l
$phone = Read-Host "Phone serial"
adb -s $phone install -r .\android\out\lafhr.apk
```

## 측정해 보기

1. **Laser AF-HR**을 열고 카메라 권한을 허용하세요. 기록을 휴대전화에만 보관하려면 **옵션 → LAF 기록 PC 자동 전송**을 끄세요. 이 옵션은 **기본으로 켜져 있습니다**.
2. **측정 모드**는 **30초 기록** 그대로 두고 **측정 시작**을 누르세요. 처음 사용할 때는 앱이 카메라 지원 여부를 먼저 확인하고, 사용할 수 있는 스트림을 찾으면 자동으로 측정을 이어 갑니다.
3. 후면의 레이저 자동 초점(LAF) 센서를 손끝으로 가볍게 덮으세요. S24 Ultra에서는 플래시 바로 위의 검은 원을 덮으면 됩니다. 앱의 위치 안내 그림은 이 모델에만 해당합니다. 다른 휴대전화에서는 먼저 센서 배치를 확인한 뒤 시도하세요.
4. 휴대전화를 움직이지 말고 앱을 화면에 띄워 두세요. 다른 앱을 열면 측정이 중지됩니다. 측정이 끝나면 **기록**을 열어 요약을 확인하세요.

신호를 준비하는 동안이나 접촉이 좋지 않을 때, 간섭이 있을 때는 앱이 BPM을 표시하지 않을 수 있습니다. 중앙값과 함께 BPM이 얼마나 자주 표시되었는지도 확인하세요. 품질 검사를 통과한 구간이 몇 개뿐이라면, 그 중앙값으로는 나머지 기록에 대해 거의 알 수 없습니다.

| 측정 모드 | 기록 내용 |
| --- | --- |
| **실시간** | 최근 데이터만 남기는 순환 버퍼입니다. 요약은 최근 60초를 대상으로 합니다. |
| **30초 기록** 또는 **60초 기록** | 선택한 프레임 속도와 자동 초점 설정으로 정해진 시간 동안 기록합니다. |
| **프레임 속도 비교** 또는 **초점 모드 비교** | 카메라 설정 하나만 바꿔 가며 여러 단계를 기록합니다. 단계별 설정은 `meta.stages`에서 비교하세요. |

모든 모드는 Camera2가 보고하는 LAF 메타데이터만 사용합니다. 앱은 픽셀을 읽지 않고 미리보기 이미지를 닫으며, 이미지를 저장하지 않고 플래시를 끄도록 요청합니다. 메타데이터가 없어도 카메라 픽셀로 대신 측정하지 않습니다.

## PC로 전송하기

[수신 서버](tools/server.py)는 `127.0.0.1:8000`에서 연결을 기다립니다. 저장소 루트에서 실행하고 이 터미널은 열어 두세요.

```powershell
python -u .\tools\server.py
```

`$phone`을 설정한 터미널에서 수신 서버가 `ok`를 반환하는지 확인한 다음, ADB로 휴대전화의 로컬 포트를 PC에 연결하세요.

```powershell
Invoke-RestMethod http://127.0.0.1:8000/health
adb -s $phone reverse tcp:8000 tcp:8000
```

자동 전송이 켜져 있으면 앱은 완료된 LAF 기록을 `http://127.0.0.1:8000/upload`로 보냅니다. 기기 진단 결과와 진단 보고서는 직접 전송하지 않는 한 휴대전화에만 남습니다. **기기 저장 · 전송 실패**가 표시되면 파일이 휴대전화에 저장되어 있다는 뜻입니다. **기록 → PC로 전송**을 눌러 다시 시도하세요.

PC는 `.local_artifact/` 아래에 JSON을 저장합니다. 휴대전화는 응답에 파일 이름이 있고 행 수와 SHA-256 다이제스트가 보낸 내용과 일치해야 전송에 성공한 것으로 처리합니다. 수신 서버는 동일한 내용의 재전송을 인식합니다. 작업을 마치면 `adb -s $phone reverse --remove tcp:8000`으로 포트 연결을 해제하세요.

**기록은 비공개로 보관하세요.** JSON에는 기기 및 빌드 정보, 타임스탬프, 원시 센서값과 추정치가 포함될 수 있습니다. 기록, 그래프, 워치 CSV, 서명 키를 커밋이나 공개 이슈에 올리지 마세요.

## 기록 분석하기

PC에 분석 패키지를 설치하세요. [LAF 분석기](tools/analyze_laf.py)를 인수 없이 실행하면 `lafRows`가 들어 있는 JSON 가운데 가장 최근에 수정된 파일을 처리합니다. 이름이 `_v6.png`로 끝나는 그래프를 입력 파일과 같은 폴더에 저장합니다. 텍스트만 출력하려면 `--no-plot`을 사용하세요.

```powershell
python -m pip install numpy scipy matplotlib
python .\tools\analyze_laf.py
```

특정 파일을 분석하려면 경로를 인수로 전달하세요. 원시 행은 `meta.columns`를 참고해 해석하고, 반복된 샘플은 `hrmDup`으로 구분하세요. `liveEstimates`를 오프라인 결과와 비교하면 휴대전화가 어떤 구간을 채택하고 어떤 구간을 보류했는지 알 수 있습니다. [Java 추정기](android/src/kr/kjh/lafhr/SignalProcessor.java)는 `h0`, `h5`, `h6`을 사용하며 주기적인 간섭을 [PhaseLock](android/src/kr/kjh/lafhr/PhaseLock.java)으로 모델링합니다. 이러한 제조사 전용 필드의 물리적 의미는 아직 확실하지 않습니다.

### 워치 심박수와 비교하기

이 과정은 선택 사항입니다. `.\android\build.ps1 -Watch`로 [워치 기록 앱](android/watch/)을 빌드하고, 심박 센서가 있는 워치에 `android/watch/out/lafwatch.apk`를 설치하세요. 센서 접근을 허용한 뒤 휴대전화 측정보다 워치를 먼저 시작하고, 두 앱을 모두 화면에 띄워 두세요. 휴대전화 측정이 끝난 다음 워치를 중지하세요.

생성된 `watch_*.csv`를 워치에서 `.local_artifact/`로 복사해 휴대전화 JSON과 함께 두세요. 워치를 ADB로 연결하고 저장소 루트에서 다음 명령을 실행하세요.

```powershell
adb devices -l
$watch = Read-Host "Watch serial"
New-Item -ItemType Directory -Force .\.local_artifact | Out-Null
adb -s $watch pull /sdcard/Android/data/kr.kjh.lafwatch/files/. .\.local_artifact\
```

[비교 도구](tools/watch_reference.py)는 워치의 각 타임스탬프에 지정한 시계 오프셋을 더합니다. 두 시계가 일치할 때만 0을 사용하세요.

```powershell
python .\tools\watch_reference.py .\.local_artifact --watch-offset-ms 0
```

서로 겹치는 휴대전화 분석 구간에는 같은 워치 이벤트가 중복해서 쓰일 수 있습니다. 워치의 처리 지연을 알 수 없으므로, 두 값이 일치한다는 사실만으로는 정확도를 입증할 수 없습니다.

## 테스트 실행하기

JDK와 분석 패키지를 설치했다면 휴대전화나 저장된 기록 없이도 합성 데이터 검사와 로컬 전송 테스트를 실행할 수 있습니다.

```powershell
python -B -m unittest discover -s tests -v
python -B .\tools\replay_contact.py
```

## 라이선스

Laser AF-HR에는 [Apache License 2.0](LICENSE)(`Apache-2.0`)이 적용됩니다.
