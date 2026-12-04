# 서버–Agent 계약

운영 서버와 설비 PC의 Agent가 주고받는 요청, 지시, 보고의 형식과 규칙, 그리고 RPA 시나리오 파일의 형식이다. 서버는 Agent에 시나리오 실행을 지시하고 Agent의 상태와 실행 결과를 원격에서 받는다. 이 문서는 계약만 정의한다. Agent의 실행 계층과 서버의 구현은 이 계약을 따른다. 결정의 배경과 버린 대안은 [설계 문서](superpowers/specs/2026-12-03-server-agent-contract-design.md)에 있다.

형식의 기준은 `contract/schemas/`의 JSON Schema다. 이 문서의 JSON 예시는 모두 `contract/examples/valid/`의 파일과 같은 내용이다. 디렉터리 규칙은 `contract/README.md`에 있다.

## 용어

| 용어 | 뜻 |
|---|---|
| Agent | 설비 PC 한 대에 설치된 프로그램 한 벌. 서버가 발급한 Agent ID로 구분한다 |
| 감독 프로세스 | Agent 가운데 서버와 통신하고 큐와 상태를 기록하는 프로세스 |
| 실행 워커 | 감독 프로세스가 띄우는 기존 Agent CLI. 설비 화면을 읽고 조작한다. [명령과 오류 코드](API.md) |
| 설비 | 설비 대장의 한 항목. 설비 ID와 설비 모델을 갖는다. 한 설비에 PC가 여러 대일 수 있다 |
| 설비 PC, PC 역할 | 설비에 속한 PC 한 대. 설비 모델이 정의한 역할 이름(예: `MAIN`, `SUB`)으로 구분한다. Agent는 설비 PC 하나에 연결된다 |
| 시나리오 | 설비 모델 하나의 PC 역할 하나를 대상으로 한 단계 목록. `scenarioId`와 `version`으로 구분한다 |
| 실행(Run) | 시나리오 한 번의 실행. 서버가 발급한 `runId`로 구분한다. 큐에 들어가는 단위다 |
| 지시(Instruction) | 서버가 Agent에 내리는 명령 한 건 |
| 보고(Event) | Agent가 서버에 알리는 사건 한 건 |

## 연결과 인증

모든 연결은 Agent가 서버로 연다. 서버는 Agent에 접속하지 않고 설비 PC는 수신 포트를 열지 않는다. 프록시 뒤의 PC는 기존처럼 JVM 프록시 설정으로 서버에 나간다.

통신은 TLS 위의 HTTP/1.1이고 본문은 UTF-8 JSON이다. Agent는 설정된 신뢰 인증서로 서버 인증서를 검증한다. 기준 경로는 `/api/v1`이다. 등록을 제외한 모든 요청은 `Authorization: Bearer <토큰>`을 싣는다.

| 요청 | 용도 |
|---|---|
| `POST /agents/register` | 등록. 인증은 공통 등록 키 |
| `POST /agents/{agentId}/poll` | 대기 요청. 하트비트, 지시 수신, 지시 수신 확인 |
| `POST /agents/{agentId}/events` | 보고 전송 |
| `GET /agents/{agentId}/scenarios` | 이 Agent의 설비 모델과 PC 역할을 대상으로 하는 시나리오 목록 |
| `GET /scenarios/{scenarioId}/versions/{version}` | 시나리오 파일 원문 |

오류 응답은 다음 형식이다.

```json
{
  "error": {"code": "TOKEN_REVOKED", "message": "The agent token was revoked."}
}
```

`contract/examples/valid/error/token-revoked.json`

| HTTP 상태 | 코드 | 뜻 |
|---|---|---|
| 400 | `INVALID_REQUEST` | 요청이 형식 정의에 맞지 않는다 |
| 401 | `TOKEN_REVOKED` | 토큰이 폐기됐다 |
| 403 | `ENROLLMENT_REJECTED` | 등록 키가 틀리다 |
| 404 | `NOT_FOUND` | 대상이 없다 |
| 409 | `MACHINE_MISMATCH` | PC 정보가 등록 때와 다르다 |

## 등록과 식별

### 쓰이는 값

| 값 | 발급 | 보관 | 역할 |
|---|---|---|---|
| 공통 등록 키 | 관리자가 서버에서 발급 | 설치 파일(모든 PC 동일) | 등록 자격 증명. 등록 요청에만 쓴다 |
| PC 정보 | Agent가 OS에서 읽음 | 요청마다 전송 | 컴퓨터 이름, MAC 목록, IP 목록, Windows 설치 고유 ID(MachineGuid), OS 버전. 표시와 복제 감지용이며 증명 수단이 아니다 |
| Agent ID, 전용 토큰 | 서버가 등록 시 발급 | 설비 PC 로컬 파일 | 등록 이후 모든 요청의 인증 |
| 희망 설비 ID(선택) | 설치하는 사람이 입력 | 설치 설정 | IP로 설비를 찾지 못했을 때 관리자에게 보여 주는 참고 값 |

컴퓨터 이름은 설비를 식별하는 기준이 아니다. 표시에만 쓴다.

### 등록 요청

토큰이 없는 Agent는 등록을 요청한다.

```json
{
  "enrollmentKey": "enroll-2026-fab1-3f9c2d7a",
  "machine": {
    "machineGuid": "6f1c2a9e-0b7d-4c55-9a3e-2d8f4b1c7e90",
    "macAddresses": [
      "00-1B-44-11-3A-B7"
    ],
    "ipAddresses": [
      "10.20.30.41"
    ],
    "hostname": "WIN-EQ",
    "os": "Windows 10 Pro 22H2 x64"
  },
  "agentVersion": "1.3.0"
}
```

`contract/examples/valid/register.request/direct-pc.json`

`claimedEquipmentId`는 선택이다. 서버는 Agent ID와 토큰을 발급한다.

```json
{
  "agentId": "agent-7f3a",
  "token": "tok_4f8e1c0b9a7d4e6f8a2b3c5d7e9f0a1b2c3d4e5f"
}
```

`contract/examples/valid/register.response/issued.json`

### 설비 연결 규칙

설비 대장의 설비마다 설비 PC 항목이 하나 이상 있다. 각 항목은 PC 역할, `sourceIp`(서버가 관찰할 접속 주소), 선택적으로 `innerIp`(프록시 뒤 PC의 내부 주소)를 갖는다. 서버–PC1–PC2 구조에서 PC1과 PC2는 같은 설비의 서로 다른 PC 역할이다.

1. 서버는 등록 요청의 접속 주소를 직접 관찰한다. Agent가 보낸 값이 아니다.
2. `innerIp`가 없는 항목은 `sourceIp`가 관찰한 주소와 같고 Agent가 보고한 IP 목록에 그 주소가 있을 때 일치한다.
3. `innerIp`가 있는 항목은 `sourceIp`가 관찰한 주소와 같고 Agent가 보고한 IP 목록에 `innerIp`가 있으며 `sourceIp`는 없을 때 일치한다.
4. 일치하는 항목이 정확히 하나이고 그 항목에 활성 Agent가 없으면 자동으로 연결한다.
5. 그 밖의 경우(일치 없음, 둘 이상, 이미 활성 Agent 있음)는 "설비 미지정"으로 두고 관리자가 지정한다.
6. 설비가 지정되지 않은 Agent는 대기 요청만 보낸다. 서버는 이 Agent에 실행 지시를 내리지 않고, Agent도 받으면 `NOT_ASSIGNED`로 거부한다.

한 설비 PC 항목에는 활성 Agent가 하나만 있다.

### 등록 이후의 검증

- 대기 요청에는 MachineGuid와 MAC 목록이 들어간다. 등록 때와 다르면 서버는 `409 MACHINE_MISMATCH`로 응답한다. Agent는 `BLOCKED` 상태가 되어 새 실행을 받지 않고 대기 요청만 계속한다. 관리자가 서버에서 승인하거나 폐기한다.
- 서버가 토큰을 폐기하면 `401 TOKEN_REVOKED`로 응답한다. Agent는 토큰을 지우고 등록 절차를 다시 밟는다. 새 Agent ID가 발급되며 설비 연결 규칙을 다시 따른다.
- `MACHINE_MISMATCH`나 `TOKEN_REVOKED`를 받은 시점에 실행 중인 실행은 끝까지 진행한다. 대기 중인 실행은 `CANCELED`(`AGENT_BLOCKED`)로 끝낸다. `TOKEN_REVOKED`의 경우 아직 보내지 못한 보고는 로컬 기록에만 남기고 새 Agent ID로는 보내지 않는다.

## 대기 요청

Agent는 대기 요청을 항상 하나 걸어 둔다. 이 요청이 하트비트이고 지시를 받는 통로다.

```json
{
  "machine": {
    "machineGuid": "6f1c2a9e-0b7d-4c55-9a3e-2d8f4b1c7e90",
    "macAddresses": [
      "00-1B-44-11-3A-B7"
    ],
    "ipAddresses": [
      "10.20.30.41"
    ],
    "hostname": "WIN-EQ"
  },
  "agentVersion": "1.3.0",
  "state": "RUNNING",
  "worker": "UP",
  "currentRunId": "run-20261203-0007",
  "queuedRunIds": [
    "run-20261203-0008",
    "run-20261203-0009"
  ],
  "instructionCursor": 43,
  "waitSeconds": 30
}
```

`contract/examples/valid/poll.request/running.json`

| 필드 | 내용 |
|---|---|
| `machine` | `machineGuid`, `macAddresses`, `ipAddresses`, `hostname` |
| `agentVersion` | 감독 프로세스 버전 |
| `state` | `IDLE`, `RUNNING`, `BLOCKED`(`MACHINE_MISMATCH` 등으로 실행 불가) 중 하나 |
| `worker` | 실행 워커 상태. `UP`, `DOWN`(띄우려 했으나 실패), `RESTARTING`, `STOPPED`(쓸 일이 없어 내려 둠. 다음 실행 때 띄운다) |
| `currentRunId` | 실행 중인 실행. 없으면 null |
| `queuedRunIds` | 대기 중인 실행의 순서 목록. 최대 64개 |
| `instructionCursor` | 디스크에 기록을 마친 지시의 가장 큰 연속 일련번호. 받은 지시가 없으면 0 |
| `waitSeconds` | 서버가 응답을 붙잡을 최대 시간. 0~60, 생략하면 30 |

```json
{
  "assignment": {
    "equipmentId": "CVD-03",
    "equipmentModel": "ModelX",
    "pcRole": "MAIN"
  },
  "instructions": [
    {
      "seq": 41,
      "type": "runScenario",
      "issuedAt": "2026-12-03T05:14:07Z",
      "runId": "run-20261203-0007",
      "scenarioId": "recipe-load",
      "version": 3,
      "sha256": "d81381335874be1a9f2a931cf20f7fcf56f2faa38d70da55730775586facbf19",
      "params": {
        "recipe": "RCP-A12"
      }
    }
  ],
  "serverTime": "2026-12-03T05:14:07Z"
}
```

`contract/examples/valid/poll.response/assigned-with-run.json`

| 필드 | 내용 |
|---|---|
| `assignment` | `equipmentId`, `equipmentModel`, `pcRole`. 설비 미지정이면 null |
| `instructions` | `instructionCursor`보다 큰 일련번호의 지시 목록. 순서대로 |
| `serverTime` | 서버 시각(UTC) |

- 서버는 전달할 지시가 있으면 즉시 응답하고, 없으면 `waitSeconds`까지 붙잡은 뒤 빈 목록으로 응답한다.
- Agent는 응답을 받는 즉시 다음 대기 요청을 보낸다. 요청이 실패하면 1초에서 시작해 최대 30초까지 늘려 가며 다시 시도한다.
- 서버는 한 Agent의 대기 요청을 하나만 붙잡는다. 새 요청이 오면 이전 요청은 빈 목록으로 응답해 끝낸다.
- 서버는 마지막 대기 요청 도착 뒤 `waitSeconds`의 2배에 10초를 더한 시간 동안 다음 요청이 없으면 그 Agent를 "응답 없음"으로 표시한다.
- `assignment`가 이전 응답과 달라지면 Agent는 시나리오 보관함을 새 설비 모델과 PC 역할에 맞춰 다시 동기화한다. 대기 중이던 실행은 `CANCELED`(`ASSIGNMENT_CHANGED`)로 끝낸다. 실행 중인 실행은 끝까지 진행한다.

### 지시의 전달 보장

- 서버는 Agent마다 1부터 증가하는 `seq`를 지시에 붙인다.
- Agent는 받은 지시를 디스크에 기록한 뒤에만 `instructionCursor`를 올린다. 서버는 커서보다 큰 지시를 커서가 올라올 때까지 다시 보낸다.
- Agent는 이미 기록한 `seq`의 지시를 다시 받으면 아무 보고 없이 무시한다.
- 이미 받은 `runId`의 `runScenario`를 다른 `seq`로 받으면 실행하지 않고 `instructionRejected`(`DUPLICATE_RUN`)만 보낸다. 그 `runId`의 실행 상태는 바꾸지 않으며 `runStateChanged`도 보내지 않는다.
- Agent가 모르는 `type`의 지시는 실행하지 않고 `instructionRejected`(`UNSUPPORTED_INSTRUCTION`)를 보낸 뒤 커서를 올린다.

## 지시

모든 지시는 `seq`, `type`, `issuedAt`을 갖는다.

| `type` | 필드 | 동작 |
|---|---|---|
| `runScenario` | `runId`, `scenarioId`, `version`, `sha256`, `params`(이름→문자열. 값이 없으면 `{}`) | 큐 끝에 넣는다 |
| `stopRun` | `runId` | 실행 중이면 현재 단계가 끝난 뒤 멈춘다. 대기 중이면 `cancelRun`과 같다. 이미 끝났으면 무시한다 |
| `cancelRun` | `runId` | 대기 중이면 `CANCELED`(`CANCEL_REQUESTED`)로 끝낸다. 실행 중이거나 끝났으면 무시한다 |
| `syncScenarios` | 없음 | 시나리오 목록을 다시 받아 보관함을 맞춘다 |
| `restartWorker` | 없음 | 실행 워커를 종료하고 다시 띄운다 |
| `updateAgent` | `version`, `url`, `sha256`, `signature` | 형식만 예약했다. 이 버전의 Agent는 `UNSUPPORTED_INSTRUCTION`으로 거부한다 |

`stopRun`은 실행 중인 단계를 중간에 끊지 않는다. 현재 단계는 실행 후 확인까지 마치거나 제한 시간에 걸려 끝나고, 다음 단계를 시작하지 않는다. 멈춘 실행의 사유 코드는 `STOP_REQUESTED`다.

지시를 수행할 수 없으면 Agent는 `instructionRejected`를 보낸다.

| 코드 | 경우 |
|---|---|
| `UNSUPPORTED_INSTRUCTION` | 모르는 지시 종류 |
| `NOT_ASSIGNED` | 설비가 지정되지 않은 Agent가 `runScenario`를 받음 |
| `AGENT_BLOCKED` | `BLOCKED` 상태에서 `runScenario`를 받음. 대기 실행을 취소하는 사유로도 쓴다 |
| `QUEUE_FULL` | 큐가 64개로 가득 참 |
| `DUPLICATE_RUN` | 이미 받은 `runId` |
| `INVALID_INSTRUCTION` | 아는 종류의 지시인데 필드가 형식에 맞지 않음. `runScenario`이고 `runId`를 읽을 수 있으면 그 실행의 `REJECTED`도 함께 보고한다 |

`runScenario`가 큐에 들어가지 못하면 `REJECTED` 상태의 `runStateChanged`와 `instructionRejected`를 함께 보낸다. `DUPLICATE_RUN`만 예외로 `instructionRejected`만 보낸다.

## 보고

Agent는 실행 상태가 바뀔 때와 단계가 시작하고 끝날 때 보고를 보낸다. 각 보고는 Agent가 1부터 증가시키는 `eventSeq`, `time`(Agent 시각, UTC), `type`, 종류별 필드를 갖는다.

```json
{
  "events": [
    {
      "eventSeq": 101,
      "time": "2026-12-03T05:14:07.210Z",
      "type": "runStateChanged",
      "runId": "run-20261203-0007",
      "state": "QUEUED"
    },
    {
      "eventSeq": 102,
      "time": "2026-12-03T05:14:07.380Z",
      "type": "runStateChanged",
      "runId": "run-20261203-0007",
      "state": "RUNNING"
    },
    {
      "eventSeq": 103,
      "time": "2026-12-03T05:14:07.381Z",
      "type": "stepStarted",
      "runId": "run-20261203-0007",
      "stepId": "ready",
      "index": 0
    },
    {
      "eventSeq": 104,
      "time": "2026-12-03T05:14:07.502Z",
      "type": "stepFinished",
      "runId": "run-20261203-0007",
      "stepId": "ready",
      "index": 0,
      "outcome": "OK",
      "elapsedMs": 121
    },
    {
      "eventSeq": 105,
      "time": "2026-12-03T05:14:09.940Z",
      "type": "runStateChanged",
      "runId": "run-20261203-0007",
      "state": "SUCCEEDED"
    }
  ]
}
```

`contract/examples/valid/events.request/run-succeeded.json`

응답은 `ackedEventSeq`와 `instructions`다. 지시 형식은 대기 요청의 응답과 같고, 서버는 이 응답을 붙잡지 않고 즉시 보낸다.

```json
{
  "ackedEventSeq": 104,
  "instructions": [
    {
      "seq": 42,
      "type": "stopRun",
      "issuedAt": "2026-12-03T05:14:20Z",
      "runId": "run-20261203-0007"
    }
  ]
}
```

`contract/examples/valid/events.response/acked-with-stop.json`

- Agent는 보고를 디스크에 기록한 뒤 보낸다. `ackedEventSeq`까지는 지워도 된다. 확인받지 못한 보고는 순서대로 다시 보낸다. 한 요청에 최대 256건이다.
- 서버는 이미 받은 `eventSeq`를 무시한다.
- 서버와 연결이 끊긴 동안 실행 중인 시나리오는 계속 진행한다. 보고는 쌓아 두었다가 다시 연결되면 순서대로 보낸다.
- 실행 중에는 Agent가 단계가 끝날 때마다, 그리고 단계가 길어도 5초마다 보고 요청을 보낸다. 보낼 보고가 없으면 빈 배열을 보낸다. 서버는 그 응답으로 `stopRun`을 전달할 수 있다.
- 보고의 `message`에는 화면에서 읽은 업무 데이터나 실행 값을 넣지 않는다.

| `type` | 필드 | 시점 |
|---|---|---|
| `runStateChanged` | `runId`, `state`, 선택 `reason`(`code`, `message`, 선택 `stepId`) | 실행 상태가 바뀔 때 |
| `stepStarted` | `runId`, `stepId`, `index`(0부터) | 단계 시작 |
| `stepFinished` | `runId`, `stepId`, `index`, `outcome`(`OK`, `FAILED`, `UNKNOWN`), `elapsedMs`, 선택 `error`(`code`, `message`) | 단계 종료 |
| `instructionRejected` | `seq`, `code`, `message` | 지시를 수행할 수 없을 때 |
| `scenarioSynced` | `scenarioId`, `version`, `sha256` | 보관함에 시나리오를 받아 저장했을 때 |
| `workerRestarted` | `cause`(`INSTRUCTION`, `CRASH`, `UNRESPONSIVE`) | 지시, 비정상 종료, 무응답으로 실행 워커를 다시 띄웠을 때. 허용 목록을 바꾸려고 다시 띄운 것은 보고하지 않는다 |

결과를 확인하지 못한 단계는 다음처럼 보고한다.

```json
{
  "events": [
    {
      "eventSeq": 131,
      "time": "2026-12-03T06:02:31.004Z",
      "type": "stepFinished",
      "runId": "run-20261203-0011",
      "stepId": "load",
      "index": 4,
      "outcome": "UNKNOWN",
      "elapsedMs": 15230,
      "error": {
        "code": "POSTCONDITION_UNCONFIRMED",
        "message": "The post conditions were not confirmed within the time limit."
      }
    },
    {
      "eventSeq": 132,
      "time": "2026-12-03T06:02:31.006Z",
      "type": "runStateChanged",
      "runId": "run-20261203-0011",
      "state": "UNKNOWN",
      "reason": {
        "code": "POSTCONDITION_UNCONFIRMED",
        "message": "The post conditions were not confirmed within the time limit.",
        "stepId": "load"
      }
    }
  ]
}
```

`contract/examples/valid/events.request/step-unknown.json`

## 실행 상태

큐에 들어가는 단위는 시나리오 한 번의 실행이다. 개별 단계는 큐에 들어가지 않는다.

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

허용되는 상태 전이는 위 그림이 전부다. `FAILED`, `STOPPED`, `UNKNOWN`의 `reason`에는 멈춘 `stepId`가 들어간다. 서버는 `stepFinished` 기록으로 어디까지 실행됐는지 안다.

### 큐와 실행 규칙

- 한 번에 하나만 실행한다. 큐는 받은 순서다. 큐의 최대 길이는 64이고 넘으면 `REJECTED`(`QUEUE_FULL`)다.
- 큐, 실행 상태, 받은 `runId` 전체는 디스크에 기록한다. Agent는 한 번 받은 `runId`를 재시작 뒤에도 다시 실행하지 않는다.
- `runScenario`를 받으면 설비 지정 여부, `BLOCKED` 여부, 큐 길이, `runId` 중복만 보고 `QUEUED`로 넣는다. 형식과 값 검사는 실행 차례가 왔을 때 한다.
- 실행 차례가 오면 보관함에서 `scenarioId`와 `version`을 찾아 `sha256`을 대조한다. 없거나 다르면 서버에서 받아 다시 대조한다. 그래도 맞지 않거나 받지 못하면 `FAILED`(`SCENARIO_UNAVAILABLE` 또는 `SCENARIO_HASH_MISMATCH`)다.
- 이어서 시나리오 형식 검사, 설비 모델과 PC 역할이 `assignment`와 같은지, `params` 검사를 한다. 맞지 않으면 `FAILED`(`SCENARIO_INVALID`, `MODEL_MISMATCH`, `PC_ROLE_MISMATCH`, `PARAMS_INVALID`)다. 한 단계도 실행하지 않는다.
- 실행 전 검사에서 탈락한 실행은 `QUEUED`에서 바로 `FAILED`가 된다. 검사를 모두 통과한 뒤에 `RUNNING`이 된다.
- 자동 재시도는 없다. `FAILED`, `UNKNOWN`, `STOPPED` 뒤에 다시 하려면 서버가 새 `runId`로 지시한다.
- 실행 하나가 종결되면 어떤 상태로 끝났든 큐의 다음 실행을 시작한다. 각 실행은 서로 독립이다. `UNKNOWN`으로 끝나도 대기 중인 실행을 취소하지 않고 Agent를 잠그지도 않는다. 사람의 확인을 기다리는 상태는 없다.
- 그래서 각 시나리오는 스스로를 보호해야 한다. 시나리오 맨 앞에 설비가 이 시나리오를 시작해도 되는 상태인지 확인하는 `check` 단계를 두는 것을 작성 규칙으로 권장한다. `UNKNOWN` 뒤에 그 설비의 실행을 계속 지시할지는 서버의 정책이다.

### 재시작

- 감독 프로세스가 시작할 때 디스크에 `RUNNING`으로 남은 실행이 있으면 끝낸다. 멈춘 단계에서 조작을 실행 워커에 넘기기 전이었으면 `FAILED`(`AGENT_RESTARTED`), 넘긴 뒤였으면 `UNKNOWN`(`AGENT_RESTARTED`)이다. 대기 중이던 실행은 큐에 남아 차례대로 실행된다.
- `restartWorker`나 실행 워커의 비정상 종료·무응답으로 워커를 다시 띄울 때, 실행 중이던 실행은 같은 기준으로 `FAILED`(`WORKER_RESTARTED`) 또는 `UNKNOWN`(`WORKER_RESTARTED`)으로 끝낸다.
- 감독 프로세스는 실행 워커를 강제 종료한 뒤, 새로 띄운 워커를 통해 이전 워커가 누르고 있었을 수 있는 키와 마우스 버튼의 해제를 보낸다.

### 현장 중지

설비 PC 앞의 사람은 Agent가 화면에 띄운 실행 중 표시의 "중지" 버튼으로 자동 조작을 멈출 수 있다.

- 실행 중인 실행은 `stopRun`과 같이 현재 단계를 마친 뒤 `STOPPED`로 끝난다.
- 그 순간 대기 중이던 실행은 모두 `CANCELED`로 끝난다.
- 두 경우 모두 사유 코드는 `LOCAL_STOP_REQUESTED`다.
- Agent는 잠기지 않는다. 그 뒤에 받은 실행은 평소처럼 실행한다. 다시 지시할지는 서버의 정책이다.

```json
{
  "events": [
    {
      "eventSeq": 140,
      "time": "2026-12-04T02:10:11.120Z",
      "type": "runStateChanged",
      "runId": "run-20261204-0001",
      "state": "STOPPED",
      "reason": {
        "code": "LOCAL_STOP_REQUESTED",
        "message": "An operator stopped the run at the equipment PC.",
        "stepId": "load"
      }
    },
    {
      "eventSeq": 141,
      "time": "2026-12-04T02:10:11.121Z",
      "type": "runStateChanged",
      "runId": "run-20261204-0002",
      "state": "CANCELED",
      "reason": {
        "code": "LOCAL_STOP_REQUESTED",
        "message": "An operator stopped the run at the equipment PC."
      }
    }
  ]
}
```

`contract/examples/valid/events.request/local-stop.json`

## 시나리오 배포

시나리오는 세 시점에 Agent의 보관함과 맞춘다.

| 시점 | 동작 |
|---|---|
| Agent 시작, `assignment` 변경 | `GET /agents/{agentId}/scenarios`로 목록을 받아 보관함에 없거나 지문이 다른 것만 내려받는다 |
| 서버에서 시나리오 저장 | 서버가 `syncScenarios`를 보낸다. Agent는 목록을 다시 받아 맞춘다 |
| 실행 직전 | 지시의 `version`과 `sha256`을 보관함과 대조한다. 다르면 그 버전을 받아온 뒤 실행한다 |

지문(`sha256`)은 서버가 내려준 파일 바이트 그대로의 SHA-256을 소문자 16진수로 적은 것이다. 같은 `scenarioId`와 `version`의 내용은 바뀌지 않는다. 시나리오 파일은 256 KiB 이하다.

## 시나리오 형식

```json
{
  "schemaVersion": 1,
  "scenarioId": "recipe-load",
  "version": 3,
  "name": "레시피 불러오기",
  "equipmentModel": "ModelX",
  "pcRole": "MAIN",
  "params": {
    "recipe": {
      "type": "string",
      "maxLength": 64
    }
  },
  "steps": [
    {
      "id": "ready",
      "do": "check",
      "condition": {
        "state": "exists",
        "target": {
          "process": "EqMain.exe",
          "window": {
            "title": "Main"
          },
          "element": {
            "automationId": "lblState",
            "name": "IDLE"
          }
        }
      }
    },
    {
      "id": "open-list",
      "do": "click",
      "method": "invoke",
      "target": {
        "process": "EqMain.exe",
        "window": {
          "title": "Main"
        },
        "element": {
          "role": "Button",
          "name": "Recipe"
        }
      }
    },
    {
      "id": "list-shown",
      "do": "waitFor",
      "timeoutMs": 10000,
      "condition": {
        "state": "exists",
        "target": {
          "process": "EqMain.exe",
          "window": {
            "title": "Recipe List"
          }
        }
      }
    },
    {
      "id": "pick",
      "do": "click",
      "method": "invoke",
      "target": {
        "process": "EqMain.exe",
        "window": {
          "title": "Recipe List"
        },
        "element": {
          "role": "ListItem",
          "name": "{{recipe}}"
        }
      }
    },
    {
      "id": "load",
      "do": "click",
      "method": "pointer",
      "critical": true,
      "target": {
        "process": "EqMain.exe",
        "window": {
          "title": "Recipe List"
        },
        "element": {
          "role": "Button",
          "name": "Load"
        }
      },
      "pre": [
        {
          "state": "exists",
          "target": {
            "process": "EqMain.exe",
            "window": {
              "title": "Main"
            },
            "element": {
              "automationId": "lblState",
              "name": "IDLE"
            }
          }
        }
      ],
      "post": {
        "timeoutMs": 15000,
        "conditions": [
          {
            "state": "exists",
            "target": {
              "process": "EqMain.exe",
              "window": {
                "title": "Main"
              },
              "element": {
                "automationId": "lblRecipe",
                "name": "{{recipe}}"
              }
            }
          }
        ]
      }
    }
  ]
}
```

`contract/examples/valid/scenario/recipe-load.json`

### 최상위 필드

| 필드 | 규칙 |
|---|---|
| `schemaVersion` | 1. Agent는 모르는 값이면 `SCENARIO_INVALID`로 거부한다 |
| `scenarioId` | 영문 소문자·숫자·`-`, 1~64자 |
| `version` | 1 이상의 정수 |
| `name` | 표시용. 1~128자 |
| `equipmentModel` | 대상 설비 모델(1~64자, 제어 문자 불가). Agent의 `assignment.equipmentModel`과 같아야 실행한다 |
| `pcRole` | 대상 PC 역할(영문 대문자·숫자·`_`, 1~32자). Agent의 `assignment.pcRole`과 같아야 실행한다 |
| `params` | 실행 값 선언. 생략할 수 있다 |
| `steps` | 1~500개 |

정의되지 않은 필드가 있으면 거부한다. 시나리오 하나는 PC 한 대에서만 실행한다. 두 PC를 오가는 작업은 PC별 시나리오로 나눈다. 분기와 반복은 없고 단계는 위에서 아래로 한 번 실행한다.

### 실행 값

실행할 때마다 달라지는 값은 시나리오에 선언하고 `runScenario.params`로 받는다.

- 선언은 이름(영문·숫자·`_`, 1~32자)마다 `type`(`string`만 있다), `maxLength`(1~256, 필수, 유니코드 코드 포인트 수), 선택 `enum`(허용 값 목록, 1~64개)이다. 정규식은 쓰지 않는다.
- 값은 1자 이상이어야 하고 제어 문자(U+0000~U+001F, U+007F)를 포함할 수 없다.
- `runScenario.params`는 선언된 이름을 빠짐없이, 선언된 이름만 가져야 한다. 길이, 문자 제한, `enum`을 만족해야 한다. 아니면 `PARAMS_INVALID`다.
- 치환 자리는 `{{이름}}`이다. `target.window.title`, `target.element`와 `target.scope`의 각 필드 값, `setValue`의 `value`에만 쓸 수 있다. 선언하지 않은 이름을 쓰면 시나리오가 유효하지 않다.
- 치환은 문자열을 그대로 끼워 넣는 것이다. 치환 결과는 다시 치환하지 않는다.
- 실행 값은 보고와 로그에 싣지 않는다.

### 대상

| 필드 | 규칙 |
|---|---|
| `process` | 실행 파일 이름(예: `EqMain.exe`). 대소문자를 구분하지 않고 정확히 일치. 필수. 경로 구분자와 치환 자리를 쓸 수 없다 |
| `window.title` | 창 제목. 정확히 일치. 필수 |
| `backend` | 선택. `UIA`, `JAB`, `MSAA` 중 하나. 없으면 `UIA` |
| `scope` | 선택. 요소를 찾을 범위가 되는 컨테이너의 Locator |
| `element` | Locator. `name`, `role`, `automationId`, `className` 중 하나 이상, 정확히 일치. 조건의 대상에서는 생략할 수 있고, 그러면 창 자체가 대상이다 |

- 이름이 `process`인 실행 중 프로세스를 모두 후보로 본다. 하나도 없으면 `PROCESS_NOT_FOUND`다. Java 프로그램처럼 같은 이름으로 여럿 뜨는 프로세스는 창 제목으로 구분한다.
- 후보들의 창 가운데 제목이 일치하는 것이 정확히 하나여야 한다. 없으면 `WINDOW_NOT_FOUND`, 둘 이상이면 `AMBIGUOUS_WINDOW`다.
- 요소는 실행 워커의 규칙을 따른다. 없으면 `ELEMENT_NOT_FOUND`, 둘 이상이면 `AMBIGUOUS_ELEMENT`, 스냅샷이 잘려 유일함을 보장할 수 없으면 `INCOMPLETE_SNAPSHOT`이다.
- 좌표로 대상을 지정하는 방법은 없다.

### 조건

조건은 `state`와 `target`이다. `waitFor`, `check`, `pre`, `post`가 쓴다.

| `state` | 참인 경우 |
|---|---|
| `exists` | 대상이 정확히 하나 있다 |
| `absent` | 대상이 없다. 프로세스나 창이 없어도 참이다 |
| `enabled` | 대상이 정확히 하나 있고 활성 상태다 |
| `disabled` | 대상이 정확히 하나 있고 비활성 상태다 |

실행 워커는 요소의 값을 읽지 않는다. 화면에 표시된 글자를 확인하려면 그 글자를 `name`으로 갖는 요소의 존재로 표현한다. 위 예시의 `ready` 단계는 `automationId`가 `lblState`이고 `name`이 `IDLE`인 요소가 있는지 본다. 대상이 둘 이상이거나 스냅샷이 잘려 판정할 수 없으면 조건은 거짓이 아니라 오류이며, 단계는 그 오류 코드로 끝난다.

### 단계

모든 단계는 `id`(시나리오 안에서 유일, 영문 소문자·숫자·`-`, 1~64자)와 `do`를 갖는다.

| `do` | 필드 | 동작 |
|---|---|---|
| `click` | `target`(요소 필수), `method`(필수), 선택 `critical`, `pre`, `post` | `method`가 `invoke`나 `defaultAction`이면 접근성 동작, `pointer`면 요소 중앙의 물리 클릭이다. Agent는 방법을 바꾸지 않는다 |
| `setValue` | `target`(요소 필수), `value`, 선택 `critical`, `pre`, `post` | 접근성 값 설정 |
| `waitFor` | `condition`, `timeoutMs`(필수, 1~600000) | 조건이 참이 될 때까지 기다린다. 제한 시간을 넘으면 `FAILED`(`WAIT_TIMEOUT`) |
| `check` | `condition` | 한 번 확인한다. 거짓이면 `FAILED`(`CHECK_FAILED`) |

`pointer` 클릭은 클릭 전에 대상 창을 전경으로 활성화한다. 활성화는 `pre` 확인 뒤, 클릭 직전에 한다. 활성화에 실패하면 클릭을 보내지 않고 `FAILED`다.

설비를 움직이는 단계에는 `critical: true`를 단다.

- `pre`는 조건 1~16개다. 조작 직전에 모두 참이어야 한다. 하나라도 거짓이면 조작을 보내지 않고 `FAILED`(`STEP_PRECONDITION_FALSE`)다. 실행 워커의 오류 `PRECONDITION_FAILED`(비활성·읽기 전용 요소)와는 다른 코드다.
- `post`는 `timeoutMs`(1~600000)와 조건 1~16개다. 조작 뒤 제한 시간 안에 모두 참이 되어야 한다. 되지 않으면 `UNKNOWN`(`POSTCONDITION_UNCONFIRMED`)이다.
- `critical: true`인 단계는 `pre`와 `post`가 모두 있어야 한다. 없으면 시나리오가 유효하지 않다.
- `critical`이 아닌 단계의 `pre`와 `post`는 선택이다. 있으면 같은 규칙으로 동작한다.
- `critical` 표시는 시나리오 작성자가 정한다. 형식 정의는 어떤 단계가 설비를 움직이는지 알 수 없으므로 표시를 강제하지 않는다. 표시가 빠지지 않았는지는 시나리오 등록 승인에서 검토한다.

### 단계 결과와 실행 상태

| 일어난 일 | 단계 `outcome` | 실행 상태 |
|---|---|---|
| 대상을 찾지 못함, 조건 거짓, 창 활성화 실패 | `FAILED` | `FAILED` |
| 실행 워커가 조작을 보내기 전에 거부함(아래 목록) | `FAILED` | `FAILED` |
| 조작 요청에 대한 그 밖의 모든 오류, 기한 초과, 응답 없음 | `UNKNOWN` | `UNKNOWN` |
| 조작은 정상 반환했으나 `post` 미확인 | `UNKNOWN` | `UNKNOWN` |
| 그 밖의 정상 종료 | `OK` | 다음 단계로 |

실행 워커가 조작을 보내기 전에 거부한 것으로 보는 오류는 다음뿐이다.

- 응답에 `inputSent: true`가 있으면 코드와 무관하게 `UNKNOWN`이다. 물리 클릭은 포인터를 옮긴 뒤에 거부될 수 있다.
- `PERMISSION_DENIED`, `PATTERN_UNSUPPORTED`, `PRECONDITION_FAILED`, `STALE_REFERENCE`, `INVALID_REQUEST`, `DUPLICATE_COMMAND`, `UNKNOWN_OPERATION`, `SESSION_LIMIT`.
- 물리 입력 거부 코드(`INPUT_UNAVAILABLE`, `INPUT_DESKTOP_UNAVAILABLE`, `INTEGRITY_MISMATCH`, `FOREGROUND_MISMATCH`, `WINDOW_OBSCURED`, `USER_INPUT_CONFLICT`, `BOUNDS_UNVERIFIED`, `INPUT_BLOCKED`) 가운데 응답에 `inputSent: false`가 있는 것.

이 목록에 없는 오류 코드는 새로 생긴 것을 포함해 모두 `UNKNOWN`으로 처리한다. `INTERNAL_ERROR`는 `inputSent` 값과 무관하게 `UNKNOWN`이다. 이 목록은 Java 실행 워커의 오류 발생 위치 전체와 대조해 확정했다. `pointer` 클릭 전의 창 활성화가 실패하면 클릭을 보내지 않으므로 코드와 무관하게 `FAILED`다.

### 의미 검사

형식 정의로 표현할 수 없는 규칙은 Agent가 실행 전 검사에서 확인하고 `SCENARIO_INVALID`로 거부한다. 단계 `id`의 중복, 선언하지 않은 실행 값의 사용, `maxLength`보다 긴 `enum` 값이 해당한다. 해당 예시는 `contract/examples/invalid-semantic/README.md`에 있다.

### 확장

새 단계 종류나 필드는 `schemaVersion`을 올려 추가한다. Agent는 자신이 지원하는 `schemaVersion`만 실행한다. 이 버전에서 제외한 후보는 키 입력, 선택, 분기와 반복, 화면 값 읽기다.

## 실행 사유 코드

`runStateChanged.reason.code`와 `stepFinished.error.code`에 쓰인다.

| 코드 | 경우 |
|---|---|
| `SCENARIO_UNAVAILABLE`, `SCENARIO_HASH_MISMATCH` | 지시한 버전을 받지 못했거나 지문이 다르다 |
| `SCREEN_LOCKED`, `SCENARIO_INVALID`, `MODEL_MISMATCH`, `PC_ROLE_MISMATCH`, `PARAMS_INVALID`, `WORKER_UNAVAILABLE` | 실행 전 검사 탈락(화면 잠김, 실행 워커를 띄울 수 없음 포함) |
| `PROCESS_NOT_FOUND`, `AMBIGUOUS_WINDOW`, `ELEMENT_NOT_FOUND` | 대상을 정하지 못했다 |
| `WINDOW_NOT_READABLE` | 창은 목록에 있는데 화면 내용을 읽지 못했다. 창이 없다는 뜻이 아니다 |
| `WAIT_TIMEOUT`, `CHECK_FAILED`, `STEP_PRECONDITION_FALSE` | 조건이 맞지 않아 조작 없이 멈췄다 |
| `POSTCONDITION_UNCONFIRMED` | 조작 뒤 확인에 실패했다 |
| `AGENT_RESTARTED`, `WORKER_RESTARTED` | 실행 중 재시작 |
| `ASSIGNMENT_CHANGED`, `AGENT_BLOCKED` | 대기 실행 취소 |
| `STOP_REQUESTED` | `stopRun` |
| `CANCEL_REQUESTED` | `cancelRun` |
| `LOCAL_STOP_REQUESTED` | 현장 중지 |

실행 워커의 오류 코드(`WINDOW_NOT_FOUND`, `AMBIGUOUS_ELEMENT`, `INCOMPLETE_SNAPSHOT`, `ACTION_OUTCOME_UNKNOWN`, `TARGET_NOT_RESPONDING` 등)는 그대로 전달한다. [실행 워커의 오류 코드](API.md)

## 확장과 검증 정책

- 형식 정의는 `/api/v1`과 `schemaVersion` 1의 형식을 그대로 적은 것이다. 지시를 제외한 요청, 응답, 보고, 시나리오는 정의되지 않은 필드를 허용하지 않는다. 필드를 더하려면 서버와 Agent의 형식 정의를 함께 올린다.
- 지시만 열려 있다. 형식 정의는 모르는 `type`의 지시를 `seq`, `type`, `issuedAt`만 갖추면 통과시킨다. Agent는 응답 전체를 버리지 않고 지시마다 판단한다. 아는 종류는 그 종류의 필드 규칙으로 검사하고, 모르는 종류는 `UNSUPPORTED_INSTRUCTION`으로 거부한 뒤 커서를 올린다. 서버가 새 지시 종류를 먼저 배포해도 구버전 Agent의 대기 요청이 막히지 않는다.
- 서버는 Agent가 보낸 요청과 보고를, Agent는 서버가 보낸 응답과 시나리오를 형식 정의로 검사한다. 시나리오는 서버가 저장할 때, 작성 도구가 내보낼 때, Agent가 실행하기 직전에 같은 형식 정의로 검사한다.

## 형식 제한

본문에 적지 않은 길이와 문자 제한이다. 기준은 형식 정의다.

| 값 | 제한 |
|---|---|
| `agentId`, `runId` | 영문·숫자·`_`·`-`, 1~64자 |
| `equipmentId`, `equipmentModel` | 1~64자. 제어 문자를 뺀 모든 문자(한글과 공백 포함) |
| `enrollmentKey` | 16~256자 |
| `token` | 32~512자 |
| `agentVersion` | 1~32자 |
| `macAddresses` | 1~16개. 대문자 16진수 두 자리를 `-`로 이은 형식(`00-1B-44-11-3A-B7`) |
| `ipAddresses` | 1~32개. 각 1~45자 |
| `hostname` | 1~255자 |
| `message` | 512자 이하 |
| 오류·사유 코드 | 대문자로 시작하는 대문자·숫자·`_`, 1~64자 |
| 시각 | UTC. `2026-12-03T05:14:07Z` 또는 소수 초 1~9자리 |
| 실행 값 선언 | 시나리오당 32개 이하 |
| `runScenario.params`의 값 | 1~256자. 제어 문자 불가 |
| `setValue`의 `value` | 4096자 이하 |
| Locator 필드 값, `window.title` | 1~256자 |
| 대기 응답과 보고 응답의 `instructions` | 64건 이하 |
| 시나리오 목록 | 1000건 이하 |

## 검증

```sh
mvn -q test -Dtest='Contract*Test'
```

`contract/examples/valid/`의 예시는 모두 형식 정의를 통과하고, `contract/examples/invalid/`의 예시는 `contract/examples/invalid/README.md`에 적힌 위치와 키워드에서 거부되는지 확인한다. 이 문서의 JSON 예시가 예시 파일과 같은지도 함께 확인한다.

지시 전달 1초 미만, 재시작 뒤 중복 실행 방지, 단절 뒤 보고 재전송은 Agent 실행 계층의 합격 기준이며 이 계약의 시험 범위가 아니다.
