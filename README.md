# LDAC 설정 고정 (LdacLock)

블루투스 기기가 **LDAC으로 연결됐을 때** 샘플링 주파수, 비트, 비트레이트를 원하는 값으로 자동으로 맞춰 주는 안드로이드 앱입니다.

LDAC을 강제로 켜지는 않습니다. 연결된 코덱이 AAC나 SBC면 아무것도 건드리지 않습니다.

## 동작

1. 앱에서 목표값을 고릅니다.
   - 샘플링: 44.1 / 48 / 88.2 / 96kHz
   - 비트: 16 / 24 / 32bit
   - 비트레이트: 990 / 660 / 330kbps / ABR(가변)
2. 기기 목록에서 대상 기기를 **등록**합니다. 기기마다 한 번만 하면 됩니다.
3. 등록한 기기가 연결되면 앱이 꺼져 있어도 시스템이 앱을 깨우고, 코덱이 LDAC이면 목표값으로 맞춘 뒤 약 45초 후 스스로 종료합니다.

기기가 지원하지 않는 값은 그 항목만 현재 값을 유지합니다.

## 원리

- 코덱 조회와 설정은 시스템 API(`BluetoothA2dp.getCodecStatus`, `setCodecConfigPreference`)라서 리플렉션으로 호출합니다.
- 일반 앱은 Companion Device Manager로 해당 기기와 연결(association)을 맺은 경우에만 이 API를 쓸 수 있습니다. "등록" 버튼이 이 과정입니다. 루트나 Shizuku는 필요 없습니다.
- 연결 감지는 `A2DP CONNECTION_STATE_CHANGED` 브로드캐스트를 매니페스트 리시버로 받습니다.

### 삼성 블루투스 스택에서 확인한 특이점

Galaxy S24+ (One UI 8.5, Android 16)에서 확인했습니다.

- 음악을 재생하는 중에도 LDAC 설정을 직접 요청하고, 1.5초 이상 기다린 뒤 변경 결과를 확인합니다. 샘플링 주파수가 여전히 다를 때만 양쪽에서 지원하는 코덱(aptX, AAC, SBC 순)을 한 번 거쳐 LDAC으로 돌아옵니다. 코덱을 재협상하는 동안 소리가 잠시 끊길 수 있습니다.
- LDAC 비트레이트(`codecSpecific1`)는 설정해도 0으로 읽힙니다. 앱은 이번 연결에서 마지막으로 설정한 값을 기억해서 비교합니다.

## 빌드

외부 라이브러리가 없는 순수 Java 앱입니다. JDK 17과 Android SDK(platform `android-36`, build-tools)가 있으면 Gradle 없이 빌드됩니다.

```powershell
$env:JAVA_HOME = "<JDK 17 경로>"
$env:ANDROID_HOME = "<Android SDK 경로>"
powershell -ExecutionPolicy Bypass -File build.ps1
```

결과물은 `LdacLock.apk`이고 디버그 키(`~/.android/debug.keystore`)로 서명됩니다.

Gradle 설정 파일도 들어 있지만(AGP 8.2.2) 이 파일들로는 빌드를 확인하지 않았습니다.

## 요구 사항

- Android 13 (API 33) 이상
- 권한: 근처 기기(블루투스 연결), 알림

## 알려진 한계

- 목표값은 모든 등록 기기에 공통입니다.
- 앱을 새로 열면 실제 비트레이트와 상관없이 "ABR(가변)"로 표시될 수 있습니다. 동작에는 영향이 없습니다.
- 같은 기기를 다른 코덱 자동 전환 앱에도 등록하면 서로 설정을 덮어쓸 수 있습니다.
- "강제 중지"하거나 삼성 "초절전 앱"에 들어가면 앱을 다시 열기 전까지 자동 적용이 멈춥니다.
- 기기별로 코덱 재협상 동작이 다를 수 있습니다. WF-1000XM5와 FIIO BTR25에서 테스트했습니다.

## 라이선스

[MIT](LICENSE)

아이콘의 자물쇠 도형은 Google Material Icons(Apache License 2.0)의 것입니다.
