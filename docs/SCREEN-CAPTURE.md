# Windows 화면 캡처

## Windows 방식 선택

Java는 JNA, C++는 Win32 호출로 같은 GDI 경로를 구현한다. 선택한 화면 픽셀을 32비트 top-down DIB에 `BitBlt(SRCCOPY | CAPTUREBLT)`하고 동기화 후 복사한다. Java는 ImageIO로, C++는 Windows Imaging Component(WIC)로 인코딩한다. 캡처 모듈은 원본 픽셀과 물리 화면 영역을 반환하므로 이후 이미지 매칭이나 OCR에서 인코더 없이 재사용할 수 있다.

| 방식 | OS와 좌표 | 비용과 용도 |
|---|---|---|
| AWT Robot | JDK와 Windows 지원 조합에 따른다. 고DPI에서는 사용자 공간과 장치 해상도 이미지가 구분된다. | Java에서 쉽게 쓸 수 있으며 화면을 읽어 `BufferedImage`를 만든다. 같은 네이티브 경로의 C++ 비교에는 적합하지 않다. [Oracle Robot API](https://docs.oracle.com/en/java/javase/11/docs/api/java.desktop/java/awt/Robot.html) |
| GDI BitBlt | API는 Windows 2000부터 있다. 이 Agent의 목표는 Windows 7 이상이며 Windows 7 이전은 배포, 런타임, 권한 검사도 별도로 검증해야 한다. | 요청마다 디스플레이 픽셀을 CPU 메모리로 복사한다. 전체 화면을 반복할 때 해상도와 픽셀 복사량에 민감하다. 두 런타임에서 같은 방식을 적용하기 쉽다. [Microsoft BitBlt](https://learn.microsoft.com/en-us/windows/win32/api/wingdi/nf-wingdi-bitblt) |
| DXGI Desktop Duplication | Windows 8부터 출력 장치별 API를 제공한다. | GPU 프레임과 이동·변경 영역 정보를 사용해 반복 캡처의 작업을 줄일 수 있다. CPU에서 인코딩하거나 픽셀을 읽으려면 GPU에서 다시 읽어야 한다. 출력 회전과 장치 변경 복구가 필요하다. [Microsoft Desktop Duplication](https://learn.microsoft.com/en-us/windows/win32/direct3ddxgi/desktop-dup-api) |
| Windows Graphics Capture | Windows 10 1803에서 시작했고, HWND·HMONITOR 대상 Win32 상호 운용은 1903부터 제공된다. | D3D 프레임 풀에서 창이나 모니터 프레임을 받는다. 스트리밍이나 개별 창에 적합하며, 장치·창 크기 변경 처리와 CPU 픽셀 전송 비용이 있다. [Microsoft WGC](https://learn.microsoft.com/en-us/windows/uwp/audio-video-camera/screen-capture) · [CreateForWindow](https://learn.microsoft.com/windows/win32/api/windows.graphics.capture.interop/nf-windows-graphics-capture-interop-igraphicscaptureiteminterop-createforwindow) |

Windows 7·8의 시스템 DPI, Windows 8.1의 프로세스 DPI, Windows 10 이상의 스레드 DPI를 OS가 제공하는 범위에서 사용한다. 모니터별 DPI를 지원하는 OS에서 Agent가 시스템 DPI 인식만 확보했다면 디스플레이가 하나일 때만 캡처한다. 물리 좌표를 확인할 수 없는 구성과 미러 드라이버가 포함되어 활성 디스플레이 개수를 검증하지 못한 구성은 오류로 반환한다. Java 11 이상 런타임의 OS 지원과 C++ 실행 파일의 OS·아키텍처 호환성을 함께 확인해야 한다.

## 권한과 좌표

두 CLI 모두 `--allow-capture desktop`으로 가상 화면, 모니터 및 영역을 허용한다. 창에는 이 옵션과 `--allow-capture window --allow-pid PID`가 모두 필요하다. 창 캡처는 합성된 화면의 사각형을 읽는다. 둥근 모서리, 비정형 창 영역 등에는 주변 앱의 픽셀이 포함될 수 있으므로 전체 화면 권한을 요구한다. 지정한 HWND와 허용된 PID의 시작 시각, 대상과 Agent의 무결성 수준을 확인한다. 캡처 옵션은 물리 입력이나 접근성 변경 권한을 부여하지 않는다.

`snapshot`은 접근성 트리와 `ref`를 발급한다. `captureScreen`은 픽셀 위치와 전송용 `captureId`를 발급한다. 접근성 백엔드와 별도로 동작하며 캡처 요청에 `backend`를 지정하면 `INVALID_REQUEST`다.

이미지 원점 `(0,0)`은 응답의 물리 화면 위치 `(x,y)`에 해당한다. 이미지 픽셀 `(u,v)`를 클릭하려면 `pointerClick`의 `point.space="screen"`에 `(x+u,y+v)`를 사용한다. 반대로 `clickElement` 응답의 화면 위치에서 이미지 원점을 빼면 이미지 안의 좌표가 된다. 너비와 높이는 픽셀 단위이며 오른쪽과 아래쪽 끝은 범위에서 제외한다. 주 모니터 왼쪽이나 위의 화면 좌표는 음수일 수 있다.

## NDJSON 요청

| op | 요청 | 성공 결과 |
|---|---|---|
| `listCaptureMonitors` | 선택적 `timeoutMs` | `virtualBounds`와 `monitors`. 각 모니터에는 `monitorId`, `primary`, `x`, `y`, `width`, `height`가 있다. 토폴로지가 바뀌면 다시 조회한다. |
| `captureScreen` | `scope`, 선택적 `format`, `timeoutMs`, JPEG 전용 `quality` 및 아래 범위별 필드 | `captureId`, `x`, `y`, `width`, `height`, `format`, `bytes`, `chunkBytes`, `captureMicros`, `encodeMicros`. 원본 픽셀에는 `stride`가 추가된다. |
| `readCapture` | `captureId`, 0부터 시작하는 바이트 `offset` | `captureId`, `offset`, `nextOffset`, `eof`, Base64 문자열 `data`. |

| scope | 추가 필드와 동작 |
|---|---|
| `desktop` | 활성 모니터들을 둘러싸는 가상 화면 전체를 읽는다. 모니터가 없는 간격은 0으로 채운다. |
| `monitor` | `monitorId`로 지정한 활성 모니터를 읽는다. |
| `window` | `listWindows`에서 얻은 최상위 `windowId`와 해당 `processId`를 쓴다. DWM에서 보이는 프레임을 구하며, 구할 수 없으면 Win32 창 사각형을 사용한다. |
| `region` | 정수 `x`, `y`, 양의 `width`, `height`를 쓴다. 영역은 가상 화면 안에 있고 실제 모니터와 교차해야 한다. 모니터가 없는 간격은 0으로 채운다. |

`format`은 `png`(기본), `jpeg`, `bgrx`를 지원한다. JPEG `quality`는 정수 1~100, 기본 90이며 인코더별 출력 바이트가 다를 수 있다. `bgrx`는 위에서 아래로 저장한 Blue, Green, Red, 0 순의 4바이트 픽셀이고 줄 간격은 `width × 4`다.

```jsonl
{"id":"1","op":"listCaptureMonitors"}
{"id":"2","op":"captureScreen","scope":"region","x":100,"y":100,"width":400,"height":300,"format":"bgrx"}
{"id":"3","op":"readCapture","captureId":"CAPTURE-ID","offset":0}
```

`CAPTURE-ID`는 두 번째 응답의 값으로 교체한다. 각 청크를 디코딩하고 `nextOffset`을 다음 요청에 넣으며 `eof: true`에서 끝낸다. 청크 원본은 최대 45KiB, Base64 본문은 최대 60KiB라서 응답이 65,536바이트 NDJSON 제한 안에 들어간다. 이미지당 최대 16,777,216픽셀 및 출력 64MiB다. 마지막 성공 이미지 한 장을 세션 메모리에 보관한다. 새 성공 결과가 이전 이미지 ID를 무효화한다. `releaseCapture`로 현재 ID를 즉시 해제할 수 있다. 성공 후 60초부터 읽을 수 없으며, Agent는 이후 캡처 API 요청을 받거나 종료할 때 메모리의 참조를 해제한다. 파일 경로나 이미지 데이터는 로그에 남기지 않는다.

`getCapabilities.screenCapture`의 `allowedScopes`는 시작 옵션으로 허용한 범위이고, `backend`, `formats`, `maxPixels`, `maxBytes`, `chunkBytes`, `retentionMs`도 반환한다. `screenshot`은 허용된 캡처 범위가 있으면 true다. 실제 사용 가능 여부는 캡처 시점의 입력 데스크톱과 토폴로지에 따른다.

## 실패 처리

| 오류 | 의미 |
|---|---|
| `INVALID_REQUEST` | 필드 형식, 범위, 조합 또는 청크 오프셋이 잘못됐다. |
| `PERMISSION_DENIED` | 시작 옵션, PID 수명 또는 대상 무결성 검사를 통과하지 못했다. |
| `WINDOW_NOT_FOUND`, `MONITOR_NOT_FOUND` | 조회한 대상이 더 이상 존재하지 않거나 HWND 소유자가 다르다. |
| `CAPTURE_UNAVAILABLE` | 대화형 입력 데스크톱, DPI 또는 표시 영역을 확인할 수 없다. 최소화, 숨김, 클로킹, 겹치는 상위 창, 레이어드 창 또는 확인 가능한 캡처 보호가 있는 창도 이 오류에 해당한다. |
| `CAPTURE_CHANGED` | 캡처 전후 모니터 토폴로지 또는 창 영역 검사에서 변경을 감지했다. |
| `CAPTURE_TOO_LARGE`, `CAPTURE_FAILED` | 크기 제한을 초과했거나 네이티브 캡처·인코딩이 실패했다. |
| `TIMEOUT`, `CAPTURE_BUSY` | `timeoutMs`는 1~10,000, 기본 5,000이다. 기한이 지나면 결과를 게시하지 않는다. GDI나 인코더 호출이 아직 끝나지 않았으면 후속 캡처는 `CAPTURE_BUSY`로 즉시 거부한다. 실행 중인 Win32 호출은 안전하게 강제 중단할 수 없으므로 한 번에 하나만 유지하고 반환 즉시 리소스를 정리한다. |
| `CAPTURE_NOT_FOUND` | 현재 세션에서 읽을 수 있는 ID가 아니다. |

창 가림은 앞쪽 창의 사각형과 겹치는지를 확인하는 보수적 검사다. 창·모니터의 전후 상태를 비교하며, 두 검사 사이에 상태가 바뀌었다가 원상 복구되는 경우까지 판별할 수는 없다. 완전히 검은 유효 이미지도 보수적으로 거부한다. DRM, 오버레이, 디스플레이 보호로 Windows가 일부 픽셀만 가린 경우 GDI의 반환값만으로는 빠진 부분을 식별할 수 없다. 포인터는 이미지에 합성하지 않는다.

## 검증 방법

`tools/tests/Test-ScreenCapture.py`는 Windows에서 두 CLI에 같은 NDJSON 요청을 보낸다. `--desktop`은 전송, 픽셀 형식, 좌표 및 오류를 검사한다. `--fixtures DIR`은 기존 Win32, WinForms, WPF, Swing, AWT 픽스처의 PNG를 로컬 결과 폴더에 남기고 화면 DC의 픽셀과 비교한다. `--clicks`는 WinForms 픽스처에 실제 클릭 두 번을 보내고 커서가 도달한 픽셀과 픽스처의 이벤트를 확인한다. `--display-change`는 한 모니터의 해상도를 시험용으로 바꾼 후 원복한다. `--seconds 60`은 활성 화면을 60초 동안 반복 캡처하고 각 요청의 측정값과 네이티브 자원 샘플을 JSON으로 남긴다.

```powershell
python tools/tests/Test-ScreenCapture.py --desktop --fixtures target/capture-fixtures --clicks --display-change --output target/capture-functional-java.json -- java '-XX:+UseSerialGC' '-Xms16m' -jar target/desktop-agent.jar
python tools/tests/Test-ScreenCapture.py --seconds 60 --output target/capture-benchmark-cpp.json -- target/capture-cpp-x64/Release/cpp-agent.exe
```

픽스처는 각각의 저장소 빌드 절차를 사용한다. Windows PowerShell의 WPF 픽스처는 소스 스크립트에서 실행한다. 이 시험은 지정된 픽스처에만 실제 입력을 보낸다.

## 측정 결과

2026-11-27, Windows 11 빌드 26200, Intel Core i7-12700, 모니터 1대(1920×1080, 96 DPI)에서 Temurin JDK 21과 C++ Release x64 및 x86을 순차 실행했다. 같은 화면에서 사각형 크기 3개와 포맷 3개를 조합했다. 캡처 지연에는 토폴로지·입력 데스크톱 검사, GDI 복사와 원본 픽셀 정리가 포함된다. FPS에는 인코딩과 메타데이터 응답 시간이 포함되며 청크 전송은 별도의 기능 시험에서 확인했다. CPU는 논리 코어 하나를 100%로 환산했다. 화면 내용과 인코더에 따라 결과가 달라질 수 있다.

| 구현 | BGRX 영역 | 캡처 p50 / p95 / p99 (ms) | FPS | CPU |
|---|---:|---:|---:|---:|
| Java | 640×360 | 15.9 / 20.5 / 25.6 | 59.2 | 44.4% |
| Java | 1280×720 | 24.3 / 26.2 / 27.0 | 40.0 | 41.7% |
| Java | 1920×1080 | 29.3 / 39.5 / 40.0 | 30.0 | 42.4% |
| C++ x64 | 640×360 | 16.3 / 18.8 / 19.1 | 60.0 | 9.8% |
| C++ x64 | 1280×720 | 16.1 / 17.5 / 18.1 | 60.0 | 22.2% |
| C++ x64 | 1920×1080 | 32.6 / 33.3 / 33.9 | 31.7 | 22.9% |
| C++ x86 | 640×360 | 16.1 / 18.8 / 19.0 | 60.0 | 15.0% |
| C++ x86 | 1280×720 | 16.1 / 17.4 / 18.0 | 60.0 | 36.3% |
| C++ x86 | 1920×1080 | 32.5 / 33.7 / 34.1 | 30.0 | 32.3% |

| 구현 | 1920×1080 JPEG 인코딩 p50 (ms) / FPS | 1920×1080 PNG 인코딩 p50 (ms) / FPS | 60초 표본 수 | 작업 집합 최대 / 사유 메모리 최대 (MiB) | 핸들 시작 / 끝 |
|---|---:|---:|---:|---:|---:|
| Java | 37.0 / 15.0 | 44.4 / 13.9 | 2,095 | 146.2 / 125.8 | 406 / 402 |
| C++ x64 | 9.9 / 30.0 | 27.8 / 20.0 | 2,629 | 32.2 / 16.1 | 190 / 203 |
| C++ x86 | 11.2 / 29.4 | 32.2 / 15.0 | 2,466 | 31.8 / 16.4 | 209 / 221 |

모든 반복 시험에서 요청 사이에 샘플링한 GDI 객체 수는 0이었다. 실패 요청을 각 조합의 반복 중간에 넣었다. Java 핸들은 398~413에서 오르내렸다. C++ 핸들은 JPEG 시작과 일부 해상도·인코더 구간에서 몇 개씩 올라갔고, 같은 조합에서 캡처마다 계속 늘어나는 패턴은 관찰되지 않았다. 이 측정은 1분 범위의 관찰이다. 원본 JSON에 포맷별 인코딩·캡처·왕복 지연 p50/p95/p99와 CPU, 메모리, GDI·USER 객체, 핸들 수가 들어 있다. [Java](test-results/2026-11-27-screen-capture-benchmark-java.json) · [C++ x64](test-results/2026-11-27-screen-capture-benchmark-cpp-x64.json) · [C++ x86](test-results/2026-11-27-screen-capture-benchmark-cpp-x86.json)

## 기능 확인 및 미실행 항목

2026-11-29에 Java, C++ x64, C++ x86 각각에서 Win32, WinForms, WPF, Swing, AWT의 화면을 캡처했다. 픽스처별로 화면 DC에서 읽은 BGR 색과 캡처 이미지의 동일 위치를 대조하고 PNG의 크기를 확인했다. 별도 데스크톱 시험에서 JPEG 크기와 원본 BGRX 청크 재조립, 권한 및 영역 오류, 타임아웃 후 복구를 확인했다. Win32 픽스처에서 가림, 최소화, 이동과 크기 변경, 당시 계약에서 검게 칠한 영역의 오류를 확인했다. 최신 계약에서는 불투명한 검은 픽셀이 정상 캡처된다. WinForms 캔버스의 `pointerClick`과 `clickElement`는 커서와 픽스처 이벤트에서 이미지 좌표에 대응했다. 같은 세션에서 디스플레이를 1920×1080에서 1280×720으로 바꾸고 원래 모드로 되돌릴 때 캡처 크기도 갱신됐다. [Java 원본 JSON](test-results/2026-11-29-screen-capture-functional-java.json) · [C++ x64 원본 JSON](test-results/2026-11-29-screen-capture-functional-cpp-x64.json) · [C++ x86 원본 JSON](test-results/2026-11-29-screen-capture-functional-cpp-x86.json)

Java Maven 검증은 141개 중 137개 통과, 옵션 통합 시험 4개 건너뜀, 실패 0개였다. C++ CTest는 x64와 x86 각각 3개 통과했고, 공급자 없이 실행한 기존 NDJSON 회귀 검사는 Java와 C++ x64 각각 9개 통과했다.

실기기 조건이 필요한 화면 잠금과 UAC 보안 데스크톱 전환, 다중 모니터의 음수 좌표·혼합 DPI, 디스플레이 물리 연결 변경, Windows 7·8.1·10 기동, GPU 오버레이·DRM 보호는 이 시험에서 실행하지 못했다. 모니터 한 대에서 실행한 해상도 변경 시험으로 디스플레이 재조회 경로를 확인했다.

## 공통 캡처 수명과 Linux

| op | 요청 | 성공 결과 |
|---|---|---|
| `releaseCapture` | `captureId` | `captureId`, `released: true`. 이후 그 ID의 읽기와 해제는 `CAPTURE_NOT_FOUND`. |

같은 요청·수명·청크 계약을 X11에서도 제공한다. 한 논리 루트 화면의 모니터 ID는 `x11:screen-0`이다. `getCapabilities.screenCapture.backend`는 `gdi` 또는 `x11`이고 `available`은 플랫폼과 세션 구성의 가용성을 표시한다. 실제 요청 시 디스플레이, 대상과 권한을 다시 확인한다. 바이트 값이 모두 0인 정상 이미지도 전달한다.

각 세션은 캡처 작업 스레드 하나를 재사용한다. 시간 초과 작업이 계속 실행 중일 때 새 작업을 시작하지 않는다. 새 프레임과 보존된 BGRX가 각각의 메모리를 소유하게 하여 안정적인 청크 읽기를 유지한다. `releaseCapture`는 Core가 보존한 버퍼를 놓는다. JVM 힙이나 OS 할당자가 프로세스의 작업 집합을 즉시 줄인다는 보장은 없다. [X11 구현과 시험](X11-POC.md)

## 공통 Core 변경 후 Windows 검증

Windows 11에서 Java와 C++ x64·x86의 Win32, WinForms, WPF, Swing, AWT 픽스처를 다시 실행했다. 클릭 좌표와 `Shift+A`의 실제 이벤트, 정상 검은 영역, 명시적 해제 뒤 읽기 거부 및 타임아웃 후 복구를 확인했다. Maven은 141개 중 137개 통과, 옵션 시험 4개 건너뜀, 실패 0이었다. CTest는 x64·x86 각각 3개, 읽기 전용 NDJSON 계약은 Java·C++ x64 각각 9개 통과했다. [Java 기능 JSON](test-results/2026-11-29-platform-windows-functional-java.json) · [C++ x64 기능 JSON](test-results/2026-11-29-platform-windows-functional-cpp-x64.json) · [C++ x86 기능 JSON](test-results/2026-11-29-platform-windows-functional-cpp-x86.json)

1920×1080에서 캡처 요청을 전송한 시점부터 모든 청크의 Base64 디코딩을 완료한 시점까지 측정했다. 640×360과 1920×1080에서 각 포맷을 5회씩 측정했다. 아래는 1080p 왕복의 중앙값이다.

| 빌드 | BGRX | PNG | JPEG |
|---|---:|---:|---:|
| 이전 Java | 189.9 ms | 84.2 ms | 86.8 ms |
| 현재 Java | 206.5 ms | 89.0 ms | 95.4 ms |
| 이전 C++ x64 | 208.5 ms | 65.3 ms | 33.2 ms |
| 현재 C++ x64 | 148.1 ms | 66.2 ms | 33.2 ms |
| 현재 C++ x86 | 160.0 ms | 66.3 ms | 48.9 ms |

이번 표본에서는 C++ x64의 BGRX 전체 전송이 짧아졌고 Java는 1080p에서 길어졌다. 스레드 재사용은 요청별 스레드 생성과 종료를 줄이지만, 이 비교에는 공통 청크 인코딩 경로 변경도 포함된다. 5회씩 실측한 결과만으로 각 변경의 효과나 성능 우열을 분리해 판단할 수 없다. [이전 Java](test-results/2026-11-30-platform-windows-e2e-java-baseline.json) · [현재 Java](test-results/2026-11-30-platform-windows-e2e-java.json) · [이전 C++ x64](test-results/2026-11-30-platform-windows-e2e-cpp-x64-baseline.json) · [현재 C++ x64](test-results/2026-11-30-platform-windows-e2e-cpp-x64.json) · [현재 C++ x86](test-results/2026-11-30-platform-windows-e2e-cpp-x86.json)

최종 호환성 점검에서 물리 입력 권한이 없는 Windows 기본 세션도 잘못된 HWND 문법에 기존 `INVALID_REQUEST`를 반환하는지 확인했다. 이미지 해제, 오프셋 검증 및 타임아웃 후 복구도 재검증했다. [Java](test-results/2026-11-30-platform-windows-contract-java.json) · [C++ x64](test-results/2026-11-30-platform-windows-contract-cpp-x64.json) · [C++ x86](test-results/2026-11-30-platform-windows-contract-cpp-x86.json)

C++의 기본·멀티 세션에서 HWND 오류 호환성을 추가로 확인했다. [x64·x86 원본 JSON](test-results/2026-11-30-platform-windows-cpp-hwnd.json)
