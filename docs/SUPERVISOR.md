# 감독 프로세스 띄워 보기

감독 프로세스는 설비 PC에서 서버와 통신하고 실행 워커를 부리는 프로그램이다. 설계는 [실행 계층 설계](superpowers/specs/2026-12-04-agent-execution-layer-design.md)에 있다. 이 문서는 개발 PC에서 모의 서버를 상대로 띄워 보는 방법만 적는다.

지금 단계(B2)의 감독 프로세스는 서버 연결까지만 한다. 실행 워커를 띄우는 부분은 다음 단계(B3)에서 붙는다. 그래서 조작이 들어 있는 시나리오를 지시하면 `FAILED`(`WORKER_UNAVAILABLE`)로 끝난다. 등록, 대기 요청, 시나리오 동기화, 보고 전송은 실제로 동작한다.

## 빌드

```sh
mvn -q package -DskipTests
```

`target/desktop-agent.jar`(운영용)와 `target/mock-server.jar`(모의 서버, 시험용)가 생긴다. 모의 서버는 운영 JAR에 들어가지 않는다.

## 모의 서버

```sh
java -cp target/desktop-agent.jar:target/mock-server.jar dev.desktop.mockserver.MockServerCli --port 8443 --dir mock
```

Windows에서는 `:` 대신 `;`를 쓴다. 시작하면 `mock` 디렉터리에 시험용 인증서와 등록 키 파일을 만들고, 설정 파일에 넣을 세 줄(`serverUrl`, `serverCertFile`, `enrollmentKeyFile`)을 출력한다. 그 뒤로는 표준 입력에서 명령을 한 줄씩 받는다.

| 명령 | 하는 일 |
|---|---|
| `agents` | 등록된 Agent 목록 |
| `assign <agentId> <설비ID> <모델> <PC역할>` | 설비 지정 |
| `scenario <파일>` | 시나리오 등록. 지문을 출력한다 |
| `run <agentId> <scenarioId> <version> [이름=값 …]` | 실행 지시. 만든 `runId`를 출력한다 |
| `stop <agentId> <runId>`, `cancel <agentId> <runId>` | 멈춤, 취소 지시 |
| `sync <agentId>` | 시나리오 동기화 지시 |
| `events <agentId>` | 받은 보고 전체 |
| `poll <agentId>` | 마지막 대기 요청의 본문 |
| `violations` | Agent가 계약을 어긴 요청 목록. 비어 있어야 한다 |
| `fault delay <ms>`, `fault drop on\|off`, `fault skip-acks on\|off`, `fault revoke <agentId>`, `fault mismatch <agentId> on\|off` | 장애 흉내: 응답 지연, 연결 끊기, 보고 확인 누락, 토큰 폐기, PC 정보 불일치 |
| `quit` | 종료 |

모의 서버는 받은 요청과 보낸 응답을 모두 `contract/schemas/`의 형식 정의로 검사한다.

## 감독 프로세스

설정 파일(`agent.properties`)을 만든다. 앞의 세 줄은 모의 서버가 출력한 값이다.

```properties
serverUrl=https://localhost:8443
serverCertFile=/path/to/mock/mock-server.pem
enrollmentKeyFile=/path/to/mock/enroll.key
stateDir=/path/to/state
waitSeconds=30
```

```sh
java -XX:+UseSerialGC -Xms16m -Xmx64m -cp target/desktop-agent.jar dev.desktop.supervisor.Main --config agent.properties
```

| 종료 코드 | 뜻 |
|---|---|
| 0 | 정상 종료 |
| 2 | 설정을 쓸 수 없다(없는 파일, 잘못된 값, `https://`가 아닌 `serverUrl`, 모르는 키) |
| 3 | 같은 상태 디렉터리로 이미 다른 감독 프로세스가 떠 있다 |
| 70 | 내부 스레드 하나가 복구할 수 없는 오류로 죽었다. 반쯤 죽은 채 떠 있지 않고 끝낸다. 자동 시작 설정(B3)이 다시 띄운다 |

- `serverUrl`은 `https://`만 받는다. 인증서 검증을 끄는 설정은 없다. `serverCertFile`을 주면 그 인증서만 믿고, 주지 않으면 JVM의 기본 신뢰 저장소를 쓴다.
- 프록시는 JVM 인자(`-Dhttps.proxyHost`, `-Dhttps.proxyPort`)를 따른다.
- 로그는 `stateDir/logs/supervisor-0.log`부터 5 MiB씩 5개를 돌려 쓴다. 토큰과 등록 키는 로그에 남기지 않는다.
- 상태를 처음으로 되돌리려면 감독 프로세스를 끄고 `stateDir`을 통째로 지운다. 신원 파일도 함께 지워지므로 새로 등록된다.

## 확인 순서

1. 모의 서버를 띄우고 감독 프로세스를 띄운다. 모의 서버에서 `agents` → `[agent-1]`.
2. `assign agent-1 E1 M MAIN`, `scenario <파일>`(모델 `M`, 역할 `MAIN`인 시나리오).
3. `run agent-1 <scenarioId> <version>` → `events agent-1`에 `QUEUED`, `scenarioSynced`, `RUNNING`, `FAILED`(`WORKER_UNAVAILABLE`)가 보인다.
4. `violations` → `[]`.

## 측정값

2026-12-05, Linux 컨테이너, OpenJDK 21에서 잰 값이다. Windows 설비 PC의 값은 B3의 확인 스크립트로 다시 잰다.

| 항목 | 값 |
|---|---|
| `desktop-agent.jar` 크기 | 7.3 MB. 이 가운데 검증 라이브러리와 그것이 끌고 온 라이브러리가 약 0.8 MB다 |
| 감독 프로세스 메모리(RSS), `-XX:+UseSerialGC -Xms16m` | 약 106 MB (등록, 동기화, 실행 한 번 뒤) |
| 같은 조건에 `-Xmx64m -Xss256k -XX:TieredStopAtLevel=1` 추가 | 약 80 MB |
| 지시 전달 시간(서버에 넣은 때부터 Agent가 기록을 마친 것을 서버가 확인할 때까지), 100회 | 가장 느린 것 63 ms, 평균 47 ms |
