# 서버–Agent 계약 설계 (4단계 A)

작성일 2026-12-03. 이 문서는 운영 서버와 설비 PC의 Agent가 주고받는 계약, 그리고 RPA 시나리오 파일 형식의 설계다. 구현 계획은 이 문서를 승인한 뒤 따로 작성한다.

## 1. 의도와 배경

반도체 생산설비 PC에서 엔지니어가 손으로 하는 UI 조작(대부분 설비 UI 요소 클릭)을 자동화한다. 운영 서버가 Agent에 시나리오 실행을 지시하고, Agent는 실행하며, 서버는 원격에서 Agent와 실행 상태를 관리한다. 서버는 TIB/RV 메시지를 수신하다가 설정한 조건에 맞으면 시나리오를 실행시키는 역할도 한다.

지금 Agent는 stdin/stdout으로 한 줄씩 받아 즉시 처리하는 포그라운드 프로세스다. 큐, 실행 상태, 원격 연결이 없고 중복 방지 기록은 메모리에만 있다(`docs/API.md`). 이 계약은 그 위에 올릴 운영 계층의 기준이다.

전체 작업은 네 개로 나뉜다. 이 문서는 A만 다룬다.

| | 내용 | 상태 |
|---|---|---|
| A. 계약 | 시나리오 형식, 서버–Agent 프로토콜, 상태 정의 | 이 문서 |
| B. Agent 실행 계층 | 감독 프로세스, 디스크 큐, 시나리오 실행기, 상태 보고, 시험용 모의 서버 | A 다음 |
| C. 시나리오 작성 도구 | 설비 화면에서 요소를 골라 시나리오를 만드는 도구 | B 다음 |
| D. 운영 서버 | 시나리오 저장·배포·승인, 설비 대장, 대시보드, TIB/RV 수신 | 별도 범위 |

## 2. 목표, 비목표, 하면 안 되는 것

**목표**

- B, C, D가 같은 기준으로 구현하고 검증할 수 있는 계약 문서와 기계 검증 가능한 형식 정의를 만든다.
- 설비를 움직이는 단계의 안전 규칙을 형식 자체에 넣어, 작성 도구·서버·Agent가 같은 기준으로 거부하게 한다.
- 네트워크 단절, Agent 재시작, 지시 재전송이 있어도 같은 실행이 두 번 실행되지 않게 한다.

**비목표**

- 서버 구현, 서버 화면, TIB/RV 연동 구현(D).
- 감독 프로세스와 실행기 구현(B). 작성 도구(C).
- 시나리오의 분기·반복·변수 계산. v1 시나리오는 위에서 아래로 한 번 실행하는 단계 목록이다.
- Agent끼리의 직접 통신. 두 PC를 오가는 작업의 순서는 서버가 관리한다.
- 사람의 확인을 기다리는 실행 상태나 Agent 잠금.
- 실행별 사람 승인. 승인은 시나리오를 서버에 등록할 때 한 번이다.
- 설비 PC에서의 로컬 실행. 모든 실행은 서버 지시로만 시작한다.
- Windows XP용 실행기. XP Agent는 현재 조회 전용이다. 계약은 XP 실행기가 나중에 구현할 수 있도록 HTTP/1.1과 JSON만 쓴다.
- Agent 업데이트의 실제 동작(5단계). 지시 형식만 예약한다.
- 실패 시 화면 캡처 첨부. 후속 후보로 남긴다.

**하면 안 되는 것**

- 결과가 불확실한 변경을 자동으로 재시도하거나 이어서 실행하는 것.
- 서버가 지시한 버전과 다른 시나리오를 실행하는 것.
- 접근성 동작이 실패했을 때 Agent가 스스로 물리 클릭으로 바꾸는 것(기존 원칙 유지).
- 설비 PC에 수신 포트를 여는 것.

## 3. 제약

- 설비 PC의 OS는 대부분 Windows 7~11이고 XP도 있다.
- 대부분의 설비 PC는 서버와 직접 통신한다. 안쪽 PC(서버–PC1–PC2 구조의 PC2)는 PC1의 3proxy를 거친다. 기존 Java Agent는 JVM 프록시 인자로 PC1을 지정해 서버로 나간다. PC1의 3proxy 설정은 대수가 많아 바꾸지 않는다.
- 컴퓨터 이름으로는 설비를 식별할 수 없다. 설비 PC의 IP는 고정이고 관리된다.
- 서버에서 조건이 맞은 뒤 Agent에 지시가 도착하기까지 1초 미만이 바람직하다.
- 기존 Agent의 NDJSON API, Locator 필드(`name`, `role`, `automationId`, `className`, 정확히 일치), 오류 코드는 그대로 쓴다.
- 기존 Agent는 요소의 값(UIA Value, 편집 내용)을 읽지 않는다. 따라서 화면 상태 조건은 요소의 존재와 식별 속성, 활성 여부로만 표현한다.

## 4. 접근 방식

### 4.1 계약 산출물의 형태

| 방식 | 내용 | 판단 |
|---|---|---|
| 문서만 | `docs/`에 계약 문서 | 구현이 문서와 어긋나도 자동으로 잡히지 않는다 |
| **문서 + JSON Schema + 예시 + 자동 시험** | 계약 문서, 형식 정의, 유효·무효 예시, 예시를 형식 정의로 검증하는 시험 | **채택.** B, C, D가 같은 정의로 검증한다 |
| 위 + OpenAPI | HTTP 명세 추가 | 서버 기술이 정해지지 않아 이르다. D에서 얹는다 |

### 4.2 대화에서 정한 주요 결정

| 주제 | 결정 | 버린 대안과 이유 |
|---|---|---|
| 연결 방향 | Agent가 서버로 연결 | 서버가 Agent로 연결: 설비 PC마다 설비를 움직일 수 있는 수신 포트와 서버의 주소 목록 관리가 필요하다. 기존 JVM 프록시 경로로 Agent 발신이 설정 변경 없이 된다 |
| 통신 방식 | HTTPS 롱폴링 | WebSocket: 재연결과 누락 메시지 처리가 복잡하고 프록시에서 긴 연결이 끊길 수 있다. 메시지 브로커: 인프라가 늘어난다. B의 실측에서 지시 전달 1초 미만을 못 맞추면 WebSocket을 다시 검토한다. 지시와 보고의 형식은 전송 방식과 분리해 정의한다 |
| 승인 | 시나리오 등록 시 한 번 | 실행별 승인: 현장에 그런 절차가 없고 무인 실행이 안 된다. 대신 설비 동작 단계의 실행 전 조건과 실행 후 확인을 필수로 한다 |
| 시나리오 배포 | Agent 시작 시 동기화 + 저장 시 배포 + 실행 직전 버전·지문 확인 | 실행 지시에 시나리오 전체 포함: 기존 운영 방식과 다르고 지시가 무겁다. 사전 배포만: 배포를 놓친 설비가 옛 버전을 실행할 수 있다 |
| Agent 식별 | 공통 등록 키로 자동 등록, 서버가 Agent ID와 토큰 발급, 설비는 서버가 관찰한 IP로 연결 | 컴퓨터 이름: 식별 불가. 설치 시 설비 ID 입력을 기본으로: PC마다 손이 간다(보완 수단으로만 둔다) |
| 결과 미상 뒤의 처리 | 그 실행만 멈춘다. 대기 실행은 그대로 실행하고 Agent를 잠그지 않는다 | 사람이 확인할 때까지 잠금: 사람이 실행을 계속 지켜볼 수 없어 운영이 안 된다. 대기 실행 취소: 시나리오는 서로 독립이다 |
| 두 PC를 오가는 작업 | 시나리오를 PC별 구간으로 나누고 서버가 구간을 순서대로 지시 | 두 Agent가 직접 통신하며 한 시나리오를 함께 실행: 안쪽 PC는 서로 통신 경로가 보장되지 않고 상태 관리가 복잡하다 |
| 실행 계층의 구조 | 감독 프로세스(통신·큐·상태) + 실행 워커(기존 Agent) | Java와 C++에 각각 구현: 같은 규칙을 두 번 설계한다. 감독 프로세스는 Java로 하나만 만든다(자체 TLS라 구형 OS의 암호화 기능에 묶이지 않는다). 상세는 B의 설계에서 정한다 |

## 5. 용어

| 용어 | 뜻 |
|---|---|
| Agent | 설비 PC 한 대에 설치된 프로그램 한 벌. 서버가 발급한 Agent ID로 구분한다 |
| 감독 프로세스 | Agent 가운데 서버와 통신하고 큐와 상태를 기록하는 프로세스 |
| 실행 워커 | 감독 프로세스가 띄우는 기존 Agent CLI. 설비 화면을 읽고 조작한다 |
| 설비 | 설비 대장의 한 항목. 설비 ID와 설비 모델을 갖는다. 한 설비에 PC가 여러 대일 수 있다 |
| 설비 PC, PC 역할 | 설비에 속한 PC 한 대. 설비 모델이 정의한 역할 이름(예: `MAIN`, `SUB`)으로 구분한다. Agent는 설비 PC 하나에 연결된다 |
| 구간(Part) | 시나리오 가운데 한 PC 역할에서 이어서 실행하는 단계 묶음 |
| 시나리오 | 설비 모델 하나를 대상으로 한 구간 목록. `scenarioId`와 `version`으로 구분한다 |
| 작업(Job) | 시나리오 한 번의 전체 실행. 서버가 발급한 `jobId`로 구분하고 서버가 구간 순서를 관리한다 |
| 실행(Run) | 시나리오의 한 구간을 Agent 하나가 한 번 실행하는 것. 서버가 발급한 `runId`로 구분한다. 큐에 들어가는 단위다 |
| 지시(Instruction) | 서버가 Agent에 내리는 명령 한 건 |
| 보고(Event) | Agent가 서버에 알리는 사건 한 건 |

## 6. Agent 등록과 식별

### 6.1 쓰이는 값

| 값 | 발급 | 보관 | 역할 |
|---|---|---|---|
| 공통 등록 키 | 관리자가 서버에서 발급 | 설치 파일(모든 PC 동일) | 등록 자격 증명. 등록 요청에만 쓴다 |
| PC 정보 | Agent가 OS에서 읽음 | 요청마다 전송 | 컴퓨터 이름, MAC 목록, IP 목록, Windows 설치 고유 ID(MachineGuid), OS 버전. 표시와 복제 감지용이며 증명 수단이 아니다 |
| Agent ID, 전용 토큰 | 서버가 등록 시 발급 | 설비 PC 로컬 파일 | 등록 이후 모든 요청의 인증 |
| 희망 설비 ID(선택) | 설치하는 사람이 입력 | 설치 설정 | IP로 설비를 찾지 못했을 때 관리자에게 보여 주는 참고 값 |

### 6.2 설비 연결 규칙

설비 대장의 설비마다 설비 PC 항목이 하나 이상 있다. 각 항목은 PC 역할, `sourceIp`(서버가 관찰할 접속 주소), 선택적으로 `innerIp`(프록시 뒤 PC의 내부 주소)를 갖는다. 서버–PC1–PC2 구조에서 PC1과 PC2는 같은 설비의 서로 다른 PC 역할이다.

1. 서버는 등록 요청의 접속 주소를 직접 관찰한다. Agent가 보낸 값이 아니다.
2. `innerIp`가 없는 항목은 `sourceIp`가 관찰한 주소와 같고 Agent가 보고한 IP 목록에 그 주소가 있을 때 일치한다.
3. `innerIp`가 있는 항목은 `sourceIp`가 관찰한 주소와 같고 Agent가 보고한 IP 목록에 `innerIp`가 있으며 `sourceIp`는 없을 때 일치한다.
4. 일치하는 항목이 정확히 하나이고 그 항목에 활성 Agent가 없으면 자동으로 연결한다.
5. 그 밖의 경우(일치 없음, 둘 이상, 이미 활성 Agent 있음)는 "설비 미지정"으로 두고 관리자가 지정한다.
6. 설비가 지정되지 않은 Agent는 대기 요청(하트비트)만 보낸다. 서버는 이 Agent에 실행 지시를 내리지 않고, Agent도 받으면 거부한다.

한 설비 PC 항목에는 활성 Agent가 하나만 있다.

### 6.3 이후 요청의 검증

- 모든 요청은 `Authorization: Bearer <토큰>`을 싣는다. 통신은 TLS만 허용하고, Agent는 설정된 신뢰 인증서로 서버 인증서를 검증한다.
- 대기 요청에는 MachineGuid와 MAC 목록이 들어간다. 등록 때와 다르면 서버는 `409 MACHINE_MISMATCH`로 응답한다. Agent는 새 실행을 받지 않고 대기 요청만 계속한다. 관리자가 서버에서 승인하거나 폐기한다.
- 서버가 토큰을 폐기하면 `401 TOKEN_REVOKED`로 응답한다. Agent는 토큰을 지우고 등록 절차를 다시 밟는다. 새 Agent ID가 발급되며 설비 연결은 6.2를 다시 따른다.
- 등록 키가 틀리면 `403 ENROLLMENT_REJECTED`다.
- `MACHINE_MISMATCH`나 `TOKEN_REVOKED`를 받은 시점에 실행 중인 실행은 끝까지 진행한다. 대기 중인 실행은 `CANCELED`(`AGENT_BLOCKED`)로 끝낸다. `TOKEN_REVOKED`의 경우 아직 보내지 못한 보고는 로컬 기록에만 남기고 새 Agent ID로는 보내지 않는다.

## 7. 통신

기준 경로는 `/api/v1`이다. 본문은 UTF-8 JSON이다. 오류 응답은 `{"error":{"code":"...","message":"..."}}`다.

| 요청 | 용도 |
|---|---|
| `POST /agents/register` | 등록. 인증은 등록 키 |
| `POST /agents/{agentId}/poll` | 대기 요청. 하트비트, 지시 수신, 지시 수신 확인 |
| `POST /agents/{agentId}/events` | 보고 전송 |
| `GET /agents/{agentId}/scenarios` | 이 Agent의 설비 모델에 해당하고 이 Agent의 PC 역할을 쓰는 구간이 있는 시나리오 목록(ID, 버전, 지문) |
| `GET /scenarios/{scenarioId}/versions/{version}` | 시나리오 파일 원문 |

### 7.1 등록

요청: `enrollmentKey`, `machine`(`hostname`, `macAddresses`, `ipAddresses`, `machineGuid`, `os`), `agentVersion`, 선택 `claimedEquipmentId`.
응답: `agentId`, `token`.

### 7.2 대기 요청

요청 본문:

| 필드 | 내용 |
|---|---|
| `machine` | `machineGuid`, `macAddresses`, `ipAddresses`, `hostname` |
| `agentVersion` | 감독 프로세스 버전 |
| `state` | `IDLE`, `RUNNING`, `BLOCKED`(MACHINE_MISMATCH 등으로 실행 불가) 중 하나 |
| `worker` | 실행 워커 상태: `UP`, `DOWN`, `RESTARTING` |
| `currentRunId` | 실행 중인 실행. 없으면 null |
| `queuedRunIds` | 대기 중인 실행의 순서 목록 |
| `instructionCursor` | 디스크에 기록을 마친 지시의 가장 큰 연속 일련번호 |
| `waitSeconds` | 서버가 응답을 붙잡을 최대 시간. 0~60, 기본 30 |

응답 본문:

| 필드 | 내용 |
|---|---|
| `assignment` | `equipmentId`, `equipmentModel`, `pcRole`. 설비 미지정이면 null |
| `instructions` | `instructionCursor`보다 큰 일련번호의 지시 목록. 순서대로 |
| `serverTime` | 서버 시각(UTC, ISO 8601) |

규칙:

- 서버는 전달할 지시가 있으면 즉시 응답하고, 없으면 `waitSeconds`까지 붙잡은 뒤 빈 목록으로 응답한다.
- Agent는 응답을 받는 즉시 다음 대기 요청을 보낸다. 요청이 실패하면 1초에서 시작해 최대 30초까지 늘려 가며 다시 시도한다.
- 서버는 한 Agent의 대기 요청을 하나만 붙잡는다. 새 요청이 오면 이전 요청은 빈 목록으로 응답해 끝낸다.
- 서버는 마지막 대기 요청 도착 뒤 `waitSeconds`의 2배에 10초를 더한 시간 동안 다음 요청이 없으면 그 Agent를 "응답 없음"으로 표시한다.
- `assignment`가 이전 응답과 달라지면 Agent는 시나리오 보관함을 새 모델에 맞춰 다시 동기화한다. 대기 중이던 실행은 `CANCELED`(사유 `ASSIGNMENT_CHANGED`)로 끝낸다. 실행 중인 실행은 끝까지 진행한다.

### 7.3 지시의 전달 보장

- 서버는 Agent마다 1부터 증가하는 `seq`를 지시에 붙인다.
- Agent는 받은 지시를 디스크에 기록한 뒤에만 `instructionCursor`를 올린다. 서버는 커서보다 큰 지시를 커서가 올라올 때까지 다시 보낸다.
- Agent는 이미 기록한 `seq`의 지시를 다시 받으면 아무 보고 없이 무시한다.
- 이미 받은 `runId`의 `runScenario`를 다른 `seq`로 받으면 실행하지 않고 `instructionRejected`(`DUPLICATE_RUN`)만 보낸다. 그 `runId`의 실행 상태는 바꾸지 않으며 `runStateChanged`도 보내지 않는다.
- Agent가 모르는 `type`의 지시는 실행하지 않고 `instructionRejected` 보고(코드 `UNSUPPORTED_INSTRUCTION`)를 보낸 뒤 커서를 올린다.

### 7.4 보고

요청 본문은 `events` 배열이다. 각 보고는 Agent가 1부터 증가시키는 `eventSeq`, `time`(Agent 시각, UTC), `type`, 그리고 종류별 필드를 갖는다. 응답은 `ackedEventSeq`와 `instructions`(7.2와 같은 형식, 붙잡지 않고 즉시)다.

- Agent는 보고를 디스크에 기록한 뒤 보낸다. `ackedEventSeq`까지는 지워도 된다. 확인받지 못한 보고는 순서대로 다시 보낸다.
- 서버는 이미 받은 `eventSeq`를 무시한다.
- 서버와 연결이 끊긴 동안 실행 중인 시나리오는 계속 진행한다. 보고는 쌓아 두었다가 다시 연결되면 순서대로 보낸다.
- 실행 중에는 Agent가 단계가 끝날 때마다, 그리고 단계가 길어도 5초마다 보고 요청을 보낸다(보낼 보고가 없으면 빈 배열). 서버는 그 응답으로 `stopRun`을 전달할 수 있다.

보고 종류:

| `type` | 필드 | 시점 |
|---|---|---|
| `runStateChanged` | `runId`, `jobId`, `state`, 선택 `reason`(`code`, `message`, `stepId`) | 실행 상태가 바뀔 때 |
| `stepStarted` | `runId`, `stepId`, `index` | 단계 시작 |
| `stepFinished` | `runId`, `stepId`, `index`, `outcome`(`OK`, `FAILED`, `UNKNOWN`), `elapsedMs`, 선택 `error`(`code`, `message`) | 단계 종료 |
| `instructionRejected` | `seq`, `code`, `message` | 지시를 수행할 수 없을 때 |
| `scenarioSynced` | `scenarioId`, `version`, `sha256` | 보관함에 시나리오를 받아 저장했을 때 |
| `workerRestarted` | `cause`(`INSTRUCTION`, `CRASH`, `UNRESPONSIVE`) | 실행 워커를 다시 띄웠을 때 |

보고의 `message`에는 화면에서 읽은 업무 데이터나 실행 값을 넣지 않는다.

## 8. 지시

모든 지시는 `seq`, `type`, `issuedAt`을 갖는다.

| `type` | 필드 | 동작 |
|---|---|---|
| `runScenario` | `runId`, `jobId`, `scenarioId`, `version`, `sha256`, `partId`, `params`(이름→문자열) | 시나리오의 `partId` 구간 실행을 큐 끝에 넣는다. 9절의 상태 규칙을 따른다 |
| `stopRun` | `runId` | 실행 중이면 현재 단계가 끝난 뒤 멈춘다. 대기 중이면 `cancelRun`과 같다. 이미 끝났으면 무시한다 |
| `cancelRun` | `runId` | 대기 중이면 `CANCELED`로 끝낸다. 실행 중이거나 끝났으면 무시한다 |
| `syncScenarios` | 없음 | 시나리오 목록을 다시 받아 보관함을 맞춘다 |
| `restartWorker` | 없음 | 실행 워커를 종료하고 다시 띄운다. 9.3을 따른다 |
| `updateAgent` | `version`, `url`, `sha256`, `signature` | **형식만 예약.** v1 Agent는 `UNSUPPORTED_INSTRUCTION`으로 거부한다 |

서버는 작업의 첫 구간을 그 PC 역할의 Agent에 지시하고, `SUCCEEDED` 보고를 받은 뒤에 다음 구간을 해당 Agent에 지시한다. 구간이 `SUCCEEDED`가 아닌 상태로 끝나면 다음 구간을 지시하지 않는다. 같은 작업의 모든 구간에는 같은 `jobId`, `version`, `sha256`, `params`를 쓴다. Agent끼리는 통신하지 않으며 Agent는 `jobId`를 보고에 그대로 싣기만 한다.

`stopRun`은 실행 중인 단계를 중간에 끊지 않는다. 현재 단계는 실행 후 확인까지 마치거나 제한 시간에 걸려 끝나고, 다음 단계를 시작하지 않는다.

## 9. 실행 상태

### 9.1 상태

```
(runScenario 수신) → REJECTED
                   → QUEUED → CANCELED
                            → FAILED   (실행 전 검사에서 탈락. RUNNING을 거치지 않는다)
                            → RUNNING → SUCCEEDED
                                      → FAILED
                                      → STOPPED
                                      → UNKNOWN
```

| 상태 | 뜻 | 종결 |
|---|---|---|
| `QUEUED` | 큐에서 차례를 기다린다 | 아니오 |
| `RUNNING` | 단계를 실행 중이다 | 아니오 |
| `SUCCEEDED` | 모든 단계가 끝났다 | 예 |
| `FAILED` | 조작을 보내기 전에 멈췄다. 설비 상태는 이 실행 때문에 바뀌지 않았거나, 앞 단계까지만 반영됐다 | 예 |
| `STOPPED` | `stopRun`으로 단계 경계에서 멈췄다 | 예 |
| `UNKNOWN` | 조작을 실행 워커에 넘겼으나 결과를 확인하지 못했다. 설비에 반영됐는지 알 수 없다. 다시 보내지 않는다 | 예 |
| `CANCELED` | 시작 전에 취소됐다 | 예 |
| `REJECTED` | 큐에 넣지 않았다 | 예 |

`FAILED`, `STOPPED`, `UNKNOWN`의 `reason`에는 멈춘 `stepId`가 들어간다. 서버는 `stepFinished` 기록으로 어디까지 실행됐는지 안다.

### 9.2 규칙

- 한 번에 하나만 실행한다. 큐는 받은 순서다. 큐의 최대 길이는 64이고 넘으면 `REJECTED`(`QUEUE_FULL`)다.
- 큐, 실행 상태, 받은 `runId` 전체는 디스크에 기록한다. Agent는 한 번 받은 `runId`를 재시작 뒤에도 다시 실행하지 않는다.
- `runScenario`를 받으면 설비 지정 여부와 `BLOCKED` 여부를 보고, 아니면 `QUEUED`로 넣는다. 형식과 값 검사는 실행 차례가 왔을 때 한다.
- 실행 차례가 오면 보관함에서 `scenarioId`·`version`을 찾아 `sha256`을 대조한다. 없거나 다르면 서버에서 받아 다시 대조한다. 그래도 맞지 않거나 받지 못하면 `FAILED`(`SCENARIO_UNAVAILABLE` 또는 `SCENARIO_HASH_MISMATCH`)다.
- 이어서 시나리오 형식 검사, 설비 모델 일치, `partId` 구간의 존재와 그 구간의 PC 역할이 `assignment.pcRole`과 같은지, `params` 검사를 한다. 맞지 않으면 `FAILED`(`SCENARIO_INVALID`, `MODEL_MISMATCH`, `PART_NOT_FOUND`, `PC_ROLE_MISMATCH`, `PARAMS_INVALID`)다. 한 단계도 실행하지 않는다.
- 위 실행 전 검사에서 탈락한 실행은 `QUEUED`에서 바로 `FAILED`가 된다. 검사를 모두 통과한 뒤에 `RUNNING`이 된다. 허용되는 상태 전이는 9.1의 그림이 전부다.
- 자동 재시도는 없다. `FAILED`·`UNKNOWN`·`STOPPED` 뒤에 다시 하려면 서버가 새 `runId`로 지시한다.
- 실행 하나가 종결되면 어떤 상태로 끝났든 큐의 다음 실행을 시작한다. 각 실행은 서로 독립이다. `UNKNOWN`으로 끝나도 대기 중인 실행을 취소하지 않고 Agent를 잠그지도 않는다. 사람이 실행을 계속 지켜볼 수 없으므로 사람의 확인을 기다리는 상태를 두지 않는다.
- 그래서 각 시나리오는 스스로를 보호해야 한다. 시나리오의 첫 구간 맨 앞에 설비가 이 시나리오를 시작해도 되는 상태인지 확인하는 `check` 단계를 두는 것을 작성 규칙으로 권장한다. 작성 도구(C)가 이를 안내하고 등록 승인에서 검토한다. `UNKNOWN` 뒤에 그 설비의 실행을 계속 지시할지는 서버(D)의 정책이다.

### 9.3 재시작

- 감독 프로세스가 시작할 때 디스크에 `RUNNING`으로 남은 실행이 있으면 `UNKNOWN`(`AGENT_RESTARTED`)으로 끝낸다. 대기 중이던 실행은 큐에 남아 차례대로 실행된다.
- `restartWorker`나 실행 워커의 비정상 종료·무응답으로 워커를 다시 띄울 때, 실행 중이던 실행은 `UNKNOWN`(`WORKER_RESTARTED`)으로 끝낸다.
- 감독 프로세스는 실행 워커를 강제 종료한 뒤 워커가 누르고 있었을 수 있는 키와 마우스 버튼의 해제를 보낸다.

## 10. 시나리오 형식

### 10.1 예시

```json
{
  "schemaVersion": 1,
  "scenarioId": "recipe-load",
  "version": 3,
  "name": "레시피 불러오기",
  "equipmentModel": "ModelX",
  "params": {
    "recipe": {"type": "string", "maxLength": 64}
  },
  "parts": [
    {"id": "select", "pc": "MAIN", "steps": [
      {"id": "ready", "do": "check",
       "condition": {"state": "exists",
                     "target": {"process": "EqMain.exe", "window": {"title": "Main"},
                                "element": {"automationId": "lblState", "name": "IDLE"}}}},
      {"id": "open-list", "do": "click", "method": "invoke",
       "target": {"process": "EqMain.exe", "window": {"title": "Main"},
                  "element": {"role": "Button", "name": "Recipe"}}},
      {"id": "list-shown", "do": "waitFor", "timeoutMs": 10000,
       "condition": {"state": "exists",
                     "target": {"process": "EqMain.exe", "window": {"title": "Recipe List"}}}},
      {"id": "pick", "do": "click", "method": "invoke",
       "target": {"process": "EqMain.exe", "window": {"title": "Recipe List"},
                  "element": {"role": "ListItem", "name": "{{recipe}}"}}}
    ]},
    {"id": "confirm", "pc": "SUB", "steps": [
      {"id": "confirm-ok", "do": "click", "method": "invoke",
       "target": {"process": "EqSub.exe", "window": {"title": "Confirm"},
                  "element": {"role": "Button", "name": "OK"}}}
    ]},
    {"id": "load", "pc": "MAIN", "steps": [
      {"id": "load-click", "do": "click", "method": "pointer", "critical": true,
       "target": {"process": "EqMain.exe", "window": {"title": "Recipe List"},
                  "element": {"role": "Button", "name": "Load"}},
       "pre": [{"state": "exists",
                "target": {"process": "EqMain.exe", "window": {"title": "Main"},
                           "element": {"automationId": "lblState", "name": "IDLE"}}}],
       "post": {"timeoutMs": 15000, "conditions": [
                {"state": "exists",
                 "target": {"process": "EqMain.exe", "window": {"title": "Main"},
                            "element": {"automationId": "lblRecipe", "name": "{{recipe}}"}}}]}}
    ]}
  ]
}
```

### 10.2 최상위 필드

| 필드 | 규칙 |
|---|---|
| `schemaVersion` | 1. Agent는 모르는 값이면 `SCENARIO_INVALID`로 거부한다 |
| `scenarioId` | 영문 소문자·숫자·`-`, 1~64자 |
| `version` | 1 이상의 정수. 같은 `scenarioId`·`version`의 내용은 바뀌지 않는다 |
| `name` | 표시용. 1~128자 |
| `equipmentModel` | 대상 설비 모델. Agent의 `assignment.equipmentModel`과 같아야 실행한다 |
| `params` | 실행 값 선언. 없으면 빈 객체 |
| `parts` | 구간 1~16개. 적힌 순서대로 실행한다. 구간은 `id`(시나리오 안에서 유일, 단계 `id`와 같은 문자 규칙), `pc`(PC 역할 이름, 영문 대문자·숫자·`_`, 1~32자), `steps`(1개 이상)를 갖는다. PC 한 대만 쓰는 시나리오는 구간이 하나다. 이웃한 구간의 `pc`가 같아도 된다. 시나리오 전체의 단계 수는 500 이하다 |

정의되지 않은 필드가 있으면 거부한다. 파일 크기는 256 KiB 이하다. 지문(`sha256`)은 서버가 내려준 파일 바이트 그대로의 SHA-256(소문자 16진수)이다.

### 10.3 실행 값

- 선언: 이름(영문·숫자·`_`, 1~32자)마다 `type`은 `string`만 있고, `maxLength`(1~256, 필수, 유니코드 코드 포인트 수)와 선택 `enum`(허용 값 목록, 1~64개)을 둔다. 정규식은 쓰지 않는다. 서버·작성 도구·Agent의 정규식 구현이 달라 같은 값을 다르게 판정할 수 있기 때문이다.
- 값은 1자 이상이어야 하고 제어 문자(U+0000~U+001F, U+007F)를 포함할 수 없다.
- `runScenario.params`는 선언된 이름을 빠짐없이, 선언된 이름만 가져야 한다. 길이, 문자 제한, `enum`을 만족해야 한다. 아니면 `PARAMS_INVALID`다.
- 치환 자리는 `{{이름}}`이다. `target.window.title`, `target.element`와 `target.scope`의 각 필드 값, `setValue`의 `value`에만 쓸 수 있다. 선언하지 않은 이름을 쓰면 시나리오가 유효하지 않다.
- 치환은 문자열을 그대로 끼워 넣는 것이다. 치환 결과는 다시 치환하지 않는다.
- 실행 값은 보고와 로그에 싣지 않는다.

### 10.4 대상(target)

| 필드 | 규칙 |
|---|---|
| `process` | 실행 파일 이름(예: `EqMain.exe`). 대소문자를 구분하지 않고 정확히 일치. 필수 |
| `window.title` | 창 제목. 정확히 일치. 필수 |
| `backend` | 선택. `UIA`, `JAB`, `MSAA` 중 하나. 없으면 `UIA` |
| `scope` | 선택. 요소를 찾을 범위가 되는 컨테이너의 Locator |
| `element` | Locator. `name`, `role`, `automationId`, `className` 중 하나 이상, 정확히 일치. 조건(`condition`)의 대상에서는 생략할 수 있고, 그러면 창 자체가 대상이다 |

찾기 규칙:

- 이름이 `process`인 실행 중 프로세스가 정확히 하나여야 한다. 없으면 `PROCESS_NOT_FOUND`, 둘 이상이면 `AMBIGUOUS_PROCESS`다.
- 그 프로세스의 창 가운데 제목이 일치하는 것이 정확히 하나여야 한다. 없으면 `WINDOW_NOT_FOUND`, 둘 이상이면 `AMBIGUOUS_WINDOW`다.
- 요소는 기존 API의 규칙을 따른다. 없으면 `ELEMENT_NOT_FOUND`, 둘 이상이면 `AMBIGUOUS_ELEMENT`, 스냅샷이 잘려 유일함을 보장할 수 없으면 `INCOMPLETE_SNAPSHOT`이다.
- 좌표로 대상을 지정하는 방법은 없다.

### 10.5 조건(condition)

`{"state": ..., "target": ...}` 형식이다.

| `state` | 참인 경우 |
|---|---|
| `exists` | 대상이 정확히 하나 있다 |
| `absent` | 대상이 없다. 프로세스나 창이 없어도 참이다 |
| `enabled` | 대상이 정확히 하나 있고 활성 상태다 |
| `disabled` | 대상이 정확히 하나 있고 비활성 상태다 |

화면에 표시된 글자를 확인하려면 그 글자를 `name`으로 갖는 요소의 존재로 표현한다(예: `automationId`가 `lblState`이고 `name`이 `IDLE`인 요소가 `exists`). 대상이 둘 이상이거나 스냅샷이 잘려 판정할 수 없으면 조건은 거짓이 아니라 오류이며, 단계는 그 오류 코드로 끝난다.

### 10.6 단계

모든 단계는 `id`(시나리오 전체에서 유일, 영문 소문자·숫자·`-`, 1~64자)와 `do`를 갖는다.

| `do` | 필드 | 동작 |
|---|---|---|
| `click` | `target`(요소 필수), `method`(필수), 선택 `critical`, `pre`, `post` | `method`가 `invoke`·`defaultAction`이면 접근성 동작, `pointer`면 요소 중앙의 물리 클릭이다. Agent는 방법을 바꾸지 않는다. `pointer`는 클릭 전에 대상 창을 전경으로 활성화한다. 활성화는 `pre` 확인 뒤, 클릭 직전에 한다. 활성화에 실패하면 클릭을 보내지 않고 `FAILED`다 |
| `setValue` | `target`(요소 필수), `value`, 선택 `critical`, `pre`, `post` | 접근성 값 설정 |
| `waitFor` | `condition`, `timeoutMs`(필수, 1~600000) | 조건이 참이 될 때까지 기다린다. 제한 시간을 넘으면 `FAILED`(`WAIT_TIMEOUT`) |
| `check` | `condition` | 한 번 확인한다. 거짓이면 `FAILED`(`CHECK_FAILED`) |

`pre`와 `post`:

- `pre`는 조건 배열(1~16개)이다. 조작 직전에 모두 참이어야 한다. 하나라도 거짓이면 조작을 보내지 않고 `FAILED`(`STEP_PRECONDITION_FALSE`)다. 실행 워커의 기존 오류 `PRECONDITION_FAILED`(비활성·읽기 전용 요소)와 구분하려고 다른 이름을 쓴다.
- `post`는 `timeoutMs`(1~600000)와 조건 배열(1~16개)이다. 조작 뒤 제한 시간 안에 모두 참이 되어야 한다. 되지 않으면 `UNKNOWN`(`POSTCONDITION_UNCONFIRMED`)이다.
- `critical: true`인 단계는 `pre`와 `post`가 모두 있어야 한다. 없으면 시나리오가 유효하지 않다.
- `critical`이 아닌 단계의 `pre`와 `post`는 선택이다. 있으면 같은 규칙으로 동작한다.

단계 결과와 실행 상태:

| 일어난 일 | 단계 `outcome` | 실행 상태 |
|---|---|---|
| 대상을 찾지 못함, 조건 거짓, 창 활성화 실패 | `FAILED` | `FAILED` |
| 실행 워커가 조작을 보내기 전에 거부함(아래 목록) | `FAILED` | `FAILED` |
| 조작 요청에 대한 그 밖의 모든 오류, 기한 초과, 응답 없음 | `UNKNOWN` | `UNKNOWN` |
| 조작은 정상 반환했으나 `post` 미확인 | `UNKNOWN` | `UNKNOWN` |
| 그 밖의 정상 종료 | `OK` | 다음 단계로 |

실행 워커가 조작을 보내기 전에 거부한 것으로 보는 오류는 다음뿐이다. `PERMISSION_DENIED`, `PATTERN_UNSUPPORTED`, `PRECONDITION_FAILED`, `STALE_REFERENCE`, `INVALID_REQUEST`, `DUPLICATE_COMMAND`, 그리고 물리 입력 오류 가운데 응답에 `inputSent: false`가 있는 것. 이 목록에 없는 오류 코드는 새로 생긴 것을 포함해 모두 `UNKNOWN`으로 처리한다. 목록은 계약 문서에 그대로 싣고, B에서 기존 Agent의 오류 코드 전체와 대조해 확정한다.

`critical` 표시는 시나리오 작성자가 정한다. 형식 정의는 어떤 단계가 설비를 움직이는지 알 수 없으므로 표시를 강제하지 않는다. 표시가 빠지지 않았는지는 등록 승인에서 검토하고, 작성 도구(C)는 `click`과 `setValue` 단계를 만들 때마다 설비 동작 여부를 묻는다.

`waitFor`의 조건 확인 간격, 조작 한 건의 기본 제한 시간 같은 실행 세부는 B에서 정한다.

### 10.7 확장 규칙

- 새 단계 종류나 필드는 `schemaVersion`을 올려 추가한다. Agent는 자신이 지원하는 `schemaVersion`만 실행한다.
- v1에서 제외한 후보: 키 입력(`keyPress`, `typeText`), 선택(`select`), 분기와 반복, 화면 값 읽기.

## 11. 오류 코드

HTTP 오류: `ENROLLMENT_REJECTED`(403), `TOKEN_REVOKED`(401), `MACHINE_MISMATCH`(409), `INVALID_REQUEST`(400), `NOT_FOUND`(404).

지시 거부(`instructionRejected`): `UNSUPPORTED_INSTRUCTION`, `NOT_ASSIGNED`, `AGENT_BLOCKED`, `QUEUE_FULL`, `DUPLICATE_RUN`. `AGENT_BLOCKED`는 대기 실행을 취소하는 사유(`runStateChanged.reason.code`)로도 쓴다.

실행 사유(`runStateChanged.reason.code`, `stepFinished.error.code`): `SCENARIO_UNAVAILABLE`, `SCENARIO_HASH_MISMATCH`, `SCENARIO_INVALID`, `MODEL_MISMATCH`, `PARAMS_INVALID`, `PROCESS_NOT_FOUND`, `AMBIGUOUS_PROCESS`, `AMBIGUOUS_WINDOW`, `ELEMENT_NOT_FOUND`, `WAIT_TIMEOUT`, `CHECK_FAILED`, `STEP_PRECONDITION_FALSE`, `POSTCONDITION_UNCONFIRMED`, `AGENT_RESTARTED`, `WORKER_RESTARTED`, `ASSIGNMENT_CHANGED`, `PC_ROLE_MISMATCH`, `PART_NOT_FOUND`, `STOP_REQUESTED`, 그리고 기존 Agent API의 오류 코드(`WINDOW_NOT_FOUND`, `AMBIGUOUS_ELEMENT`, `INCOMPLETE_SNAPSHOT`, `ACTION_OUTCOME_UNKNOWN`, `TARGET_NOT_RESPONDING` 등)를 그대로 전달한다.

`runScenario`가 큐에 들어가지 못한 경우 `REJECTED` 상태의 `runStateChanged`와 `instructionRejected`를 함께 보낸다. `DUPLICATE_RUN`만 예외로 `instructionRejected`만 보낸다(7.3).

## 12. 산출물

| 경로 | 내용 |
|---|---|
| `docs/SERVER-AGENT-CONTRACT.md` | 계약 문서. 이 설계의 6~11절을 사용자 문서로 정리하고 요청·응답 예시를 싣는다 |
| `contract/schemas/scenario.schema.json` | 시나리오 형식 |
| `contract/schemas/register.schema.json`, `poll.schema.json`, `events.schema.json`, `instruction.schema.json`, `scenario-list.schema.json` | 각 요청·응답 형식 |
| `contract/examples/valid/` | 유효한 예시. 시나리오(실행 값 있음·없음, `critical` 단계 있음, 구간 하나·여럿), 각 요청과 응답 |
| `contract/examples/invalid/` | 형식 정의로 거부돼야 하는 예시. 파일마다 거부 이유를 `contract/examples/invalid/README.md`의 표에 적는다 |
| `contract/examples/invalid-semantic/` | 형식 정의로는 잡지 못하고 의미 검사로 거부해야 하는 예시(단계 `id` 중복, 선언하지 않은 실행 값 사용 등). B의 검증기가 이 묶음을 시험에 쓴다 |
| 자동 시험 | 기존 Maven 빌드의 단위 시험. `valid/`는 모두 통과하고 `invalid/`는 모두 거부되는지 확인한다 |

형식 정의에 반드시 들어갈 규칙: 정의되지 않은 필드 거부, `critical: true`이면 `pre`와 `post` 필수, `click`의 `method` 필수, 필드별 길이와 문자 제한, 구간과 단계의 개수 제한.

`README.md`의 문서 목록과 `docs/ARCHITECTURE.md`의 4단계 행에 계약 문서 링크를 더한다.

## 13. 검증

- `mvn verify`에서 형식 시험이 통과한다.
- `invalid/`의 각 예시는 의도한 규칙 하나만 어긴다. 그 규칙을 지운 형식 정의로는 통과함을 작성 중에 확인한다.
- 계약 문서의 모든 JSON 예시는 `contract/examples/valid/`의 파일과 같은 내용이다.

A에는 실행 코드가 없다. 지시 전달 1초 미만, 재시작 뒤 중복 실행 방지, 단절 뒤 보고 재전송은 B의 합격 기준이다.

## 14. 구현자가 정할 것

- JSON Schema 버전과 검증 라이브러리(시험 범위 의존성).
- 형식 정의 파일 사이의 공통 정의(`$defs`) 분리 방식.
- 예시 파일의 이름과 개수(12절의 종류를 모두 포함할 것).
- 계약 문서의 절 구성과 문장.

## 15. 후속으로 남긴 것

- B: 감독 프로세스와 실행 워커의 프로세스 구조, 디스크 기록 형식, 대상 프로세스 PID 허용 방식, 모의 서버, 로그인 시 자동 시작.
- C: 작성 도구.
- D: 서버, 설비 대장 입력 화면, TIB/RV 조건, 사용자 권한, 등록 승인 절차, 작업의 구간 순서 관리, `UNKNOWN` 뒤의 실행 정책과 알림.
- 실패 시 화면 캡처 첨부, 실행별 승인 상태, 키 입력 단계, WebSocket 전송.
