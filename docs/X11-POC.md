# Linux X11 PoC

Java와 C++는 동일한 NDJSON 요청을 처리하며, 각 프로세스가 X11과 AT-SPI2에 직접 연결한다. Ubuntu 22.04의 로컬 X11 세션, EWMH 창 관리자, XRes 1.2, XTest, XScreenSaver, AT-SPI2 사용자 버스와 대상 툴킷 브리지가 필요하다. 자격 증명이 있는 현재 사용자 세션에서 실행한다. 원격 `DISPLAY`와 Wayland 세션은 이 경로의 지원 범위 밖이다. [AT-SPI2](https://gnome.pages.gitlab.gnome.org/at-spi2-core/libatspi/) · [Xlib](https://www.x.org/releases/X11R7.6/doc/libX11/specs/libX11/libX11.html) · [XTEST](https://www.x.org/releases/current/doc/libXtst/xtestlib.pdf)

## 빌드와 실행

Ubuntu 22.04에서 Java 11 이상과 Maven, C++17과 CMake를 사용한다. C++ 패키지는 `pkg-config`, `libx11-dev`, `libxtst-dev`, `libxres-dev`, `libxss-dev`, `libatspi2.0-dev`, `libglib2.0-dev`, `libpng-dev`, `libjpeg-dev`다. Java에서는 같은 시스템 라이브러리의 런타임 패키지를 JNA로 로드하고 이미지는 ImageIO로 인코딩한다.

```sh
mvn verify
cmake -S native/cpp-agent -B target/cpp-x11 -DCMAKE_BUILD_TYPE=Release
cmake --build target/cpp-x11 --parallel
ctest --test-dir target/cpp-x11 --output-on-failure
```

```sh
java -jar target/desktop-agent.jar --backend x11 --allow-pid "$PID" --allow-action defaultAction --allow-action pointer --allow-action keyboard --allow-capture desktop --allow-capture window
target/cpp-x11/cpp-agent --backend x11 --allow-pid "$PID" --allow-action defaultAction --allow-action pointer --allow-action keyboard --allow-capture desktop --allow-capture window
```

| 기능 | X11 동작 |
|---|---|
| 창 목록 | EWMH 클라이언트 창 목록에서 보이는 창을 찾는다. 창 토큰은 `x11:<XID>`이며 소유 PID는 XRes와 _NET_WM_PID가 일치하는 같은 사용자 프로세스에서 확인한다. |
| 접근성 | AT-SPI2 앱 PID와 최상위 요소의 이름 및 물리 영역을 X11 창과 연결한다. 프레임 장식을 포함하는 툴킷에서는 검증한 EWMH 프레임 영역도 사용한다. 단일 AT-SPI2 기본 동작이 있는 요소에 `invoke`, `defaultAction`을 제공한다. |
| 물리 입력 | EWMH 활성화, 포인터 입력, 키 조합 및 활성 키맵에서 바로 보낼 수 있는 텍스트를 XTest로 처리한다. 활성 창과 실제 포커스를 검증하고 포인터 조작은 대상 창의 가시 지점으로 제한한다. |
| 화면 캡처 | XGetImage로 논리 화면, 지정 영역, 대상 창의 가시 클라이언트 영역을 읽는다. 화면 ID는 `x11:screen-0`이다. PNG, JPEG, BGRX, 청크 읽기 및 해제는 공통 계약을 사용한다. |
| 권한 | 접근성 변경과 입력은 실행 시 허용한 동작과 PID가 필요하다. 화면 범위는 `--allow-capture desktop`, 창에는 `--allow-capture window`와 `--allow-pid`도 필요하다. |

X11에 연결한 같은 사용자 앱은 서버의 세션 권한을 공유한다. 같은 사용자 프로세스가 이미 X11 자격 증명을 가지고 있는 환경에서 서로를 보안 경계로 삼을 수는 없다. 테스트는 TCP가 꺼진 별도 Xvfb 서버와 독립 D-Bus 세션을 사용한다. XTest 전송은 OS가 받아 처리하는 이벤트이며 앱의 실제 상태는 별도로 확인한다. `typeText`는 매핑된 ASCII, 탭과 개행으로 제한한다. 클립보드·스캔 코드 입력과 Wayland 합성 입력은 PoC에서 지원하지 않는다.

XRes PID를 `/proc`의 PID와 대조하려면 Agent, X 서버, 대상 프로세스가 같은 PID 네임스페이스에 있어야 한다. 별도 컨테이너에 호스트 X 소켓만 마운트하면 이 조건을 충족하지 않을 수 있다. 캡처 Core는 작업 응답 기한을 적용한다. Xlib 자체가 멈추면 네이티브 연결을 닫는 경로까지 지연될 수 있으며, 이 경우 프로세스 단위 복구가 필요할 수 있다.

## 검증 재현

`tools/tests/x11.Dockerfile`은 Ubuntu 22.04 시험 이미지의 라이브러리와 툴 버전 계열을 정한다. 같은 환경에서 아래 명령은 Xvfb·Openbox·GTK3 픽스처를 시작하고 두 에이전트를 순서대로 실행한다. 네이티브 앱에 전달된 AT-SPI 동작과 XTest 이벤트의 상태, 화면 픽셀, 청크 재조립과 응답 지연을 JSON으로 남긴다.

```sh
sh tools/tests/test-x11.sh --java 'java -jar target/desktop-agent.jar' --cpp 'target/cpp-x11/cpp-agent' --iterations 8 --output target/x11-functional.json
```

## 검증 결과

WSL2 안의 Ubuntu 22.04 Docker 컨테이너에서 Xvfb 1024×768, Openbox, GTK3 픽스처, 별도 D-Bus 세션으로 Java 11과 GCC 11.4 빌드를 검증했다. Linux Maven은 141개 중 132개 통과, OS 또는 옵션에 따른 9개 건너뜀, 실패 0이었다. CTest는 2개 모두 통과했다.

두 Agent는 같은 GTK 앱에서 EWMH 창, AT-SPI 요소 및 scoped snapshot을 얻었다. AT-SPI 기본 동작과 두 XTest 클릭이 앱의 실제 카운터를 증가시켰고, 키보드 조합과 `typeText`가 입력값을 변경했다. 두 Agent의 `pointerClick`은 (512, 300), `clickElement`는 (513, 301)에 도달했다. 앱이 기록한 위치와 에이전트의 화면 좌표, 캡처 이미지 원점을 대조했다. 두 Agent의 창 캡처 영역도 일치했다. 검은 BGRX 영역의 모든 바이트와 Base64 청크를 검사했다. 권한 없는 조작, 원격 AT-SPI 버스, Wayland 표시가 있는 세션, Ctrl+Alt+F1과 Alt를 누른 상태의 F1을 거부했으며, 이미지 해제 후에는 이전 ID를 읽을 수 없었다. [Linux 시험 원본 JSON](test-results/2026-11-30-platform-linux-x11.json)

320×240과 640×480의 영역에서 포맷별 8회를 측정했다. 아래는 640×480 결과다. End-to-End는 캡처 요청부터 마지막 이미지 청크 디코딩까지이며, CPU는 논리 코어 하나를 100%로 환산한다.

| 구현 | BGRX p50 / CPU | PNG p50 / CPU | JPEG p50 / CPU | 640×480 JPEG 후 RSS |
|---|---:|---:|---:|---:|
| Java | 125.5 ms / 21.0% | 14.2 ms / 187.3% | 12.0 ms / 106.5% | 168.7 MiB |
| C++ | 141.4 ms / 10.4% | 23.4 ms / 50.1% | 13.0 ms / 28.9% | 11.8 MiB |

실제 Linux 장비에서의 로그인 세션, 물리 다중 모니터, Linux 잠금·디스플레이 장치 변경, CentOS 5와 Wayland는 미검증이다. 위 결과는 가상 X 서버에서 실제 GTK 앱의 프로토콜과 동작을 확인한 기록이다. [Windows 회귀 및 End-to-End 비교](SCREEN-CAPTURE.md#공통-core-변경-후-windows-검증)

C++ 별도 가드 시험은 응답이 멈춘 로컬 X 소켓에서 CLI 시작과 메모리 요청 처리, Xvfb 화면 보호기를 켰을 때 캡처 거부 및 해제 뒤 복구를 확인했다. [가드 시험 원본 JSON](test-results/2026-11-30-platform-linux-cpp-guards.json)
