# Agent 실행 계층 B1(핵심) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 네트워크와 실제 워커 없이 시험할 수 있는 감독 프로세스의 핵심(기록 파일, 큐와 실행 상태, 시나리오 검사, 단계 실행기)을 만들고, 설계가 요구한 계약 변경을 반영한다.

**Architecture:** 새 패키지 `dev.desktop.supervisor`. `AgentCore`는 입출력 없는 상태 기계이고 모든 변화를 `Journal` 한 줄로 확정한다. `StepRunner`는 `WorkerPort`와 `ProcessTable` 인터페이스만 보고 시나리오를 실행하며, 시험에서는 `FakeWorker`가 그 자리를 채운다.

**Tech Stack:** Java 11, Jackson 2.20.1, JUnit 5.13.4, `com.networknt:json-schema-validator:1.5.9`(시험용 → 실행용으로 변경).

**Spec:** `docs/superpowers/specs/2026-12-04-agent-execution-layer-design.md` (이하 "설계"). 계약은 `docs/SERVER-AGENT-CONTRACT.md`.

## Global Constraints

- Java 11 문법만 쓴다(`record`, `switch` 식, 텍스트 블록 금지). `mvn -q verify`가 통과해야 한다.
- 새 의존성은 없다. `json-schema-validator`의 `<scope>test</scope>`만 지운다.
- 기존 `dev.desktop` 패키지의 파일은 이 계획에서 고치지 않는다.
- 새 코드는 `src/main/java/dev/desktop/supervisor/`, 시험은 `src/test/java/dev/desktop/supervisor/`에 둔다. 클래스는 패키지 전용(public 아님)을 기본으로 한다.
- 시각은 `java.time.Clock`을 주입받는다. `System.currentTimeMillis()`와 `Thread.sleep`을 핵심 코드에서 직접 부르지 않는다. 기다림은 주입받은 `Sleeper`(`void sleep(long ms) throws InterruptedException`)로 한다.
- 실행 값(`params`)과 치환된 문자열은 보고의 `message`, 예외 메시지, 로그에 넣지 않는다.
- 조작 요청은 실행당 단계당 한 번만 보낸다. 어떤 오류에도 다시 보내지 않는다.
- 문서는 한국어 "~다" 문체, 커밋 제목은 영어 명령형. 커밋 메시지 끝에 세션이 지정한 두 줄(`Co-Authored-By`, `Claude-Session`)을 붙인다.
- 사유·오류 코드 문자열은 계약 문서의 표기를 그대로 쓴다.

## Review Focus

1. **기록 파일의 마지막 줄이 반쯤 쓰인 채 전원이 꺼짐** → 그 줄만 버리고 정상 시작. (Task 2 `tornTailIsDropped`)
2. **서버가 같은 지시를 대기 응답과 보고 응답으로 동시에 보냄** → 한 번만 처리. (Task 3 `sameSeqFromTwoThreadsIsAppliedOnce`)
3. **`RunLoop`가 실행 전 검사를 하는 사이 그 실행이 취소됨** → 예외 없이 "이미 끝남"으로 돌아옴. (Task 3 `startRunReturnsFalseAfterCancel`)
4. **조건 확인 중 일부 백엔드가 실패해 창 목록이 불완전함** → `absent`가 참이 되지 않고 오류로 끝남. (Task 6 `partialWindowListIsAnErrorNotAbsent`)
5. **치환 값에 `{{`가 들어 있음** → 다시 치환하지 않고 글자 그대로 쓴다. (Task 5 `substitutedValueIsNotExpandedAgain`)

---

## File Structure

| 파일 | 책임 |
|---|---|
| `Json.java` | 공용 `ObjectMapper`, UTC 시각 문자열 |
| `Journal.java` | 한 줄 단위 덧붙이기, 디스크 확정, 읽기, 정리 |
| `JournalCorruptException.java` | 중간 줄 손상 |
| `RunState.java` | 상태 enum과 허용 전이 표 |
| `Reason.java` | `code`, `message`, `stepId` |
| `Assignment.java` | `equipmentId`, `equipmentModel`, `pcRole` |
| `AgentCore.java` | 큐, 실행 상태, 커서, 보고 대기열, 지시 처리 |
| `ScenarioStore.java` | 시나리오 파일 보관과 지문 |
| `ContractSchemas.java` | JAR 안의 형식 정의로 검사 |
| `ScenarioValidator.java` | 형식·의미·실행 값 검사, 치환, `RunPlan` 생성 |
| `RunPlan.java` | 치환을 마친 단계 목록(불변) |
| `Preflight.java` | 설계 7.2의 검사 순서 |
| `WorkerPort.java`, `ProcessTable.java`, `Sleeper.java` | 바깥과의 경계 |
| `WorkerErrors.java` | 워커 오류 코드 분류 |
| `TargetResolver.java` | 설계 9.1 |
| `ConditionEvaluator.java` | 설계 9.2 |
| `StepRunner.java` | 설계 9.3~9.5 |
| (시험) `FakeWorker.java`, `FakeProcessTable.java`, `ManualClock.java` | 시험용 대역 |

---

### Task 1: 계약 변경 반영

설계 12절의 표를 계약 문서, 형식 정의, 예시에 반영한다. 워커 오류 목록 확정은 Task 7에서 한다.

**Files:**
- Modify: `docs/SERVER-AGENT-CONTRACT.md`, `docs/superpowers/specs/2026-12-03-server-agent-contract-design.md`(같은 문장), `contract/schemas/poll.schema.json`
- Create: `contract/examples/valid/poll.request/worker-stopped.json`, `contract/examples/valid/events.request/local-stop.json`
- Test: 기존 `ContractExamplesTest`, `ContractDocTest`

- [ ] **Step 1: 예시 두 개를 먼저 만든다(실패하는 시험)**

`worker-stopped.json`은 `contract/examples/valid/poll.request/running.json`을 복사해 `state: "IDLE"`, `worker: "STOPPED"`, `currentRunId: null`, `queuedRunIds: []`로 바꾼다.
`local-stop.json`은 보고 두 건이다: `runStateChanged`(`run-20261204-0001`, `STOPPED`, `reason` = `LOCAL_STOP_REQUESTED`, `stepId: "load"`)와 `runStateChanged`(`run-20261204-0002`, `CANCELED`, `reason` = `LOCAL_STOP_REQUESTED`, `stepId` 없음).

- [ ] **Step 2: 실패 확인**

Run: `mvn -q test -Dtest='Contract*Test'`
Expected: `worker-stopped.json`이 `enum`에서 FAIL.

- [ ] **Step 3: `poll.schema.json`의 `worker` enum에 `"STOPPED"`를 더한다**

- [ ] **Step 4: 계약 문서를 고친다**

| 위치 | 변경 |
|---|---|
| 대기 요청 표 `worker` | `UP`, `DOWN`(띄우려 했으나 실패), `RESTARTING`, `STOPPED`(쓸 일이 없어 내려 둠) |
| 지시 표 `cancelRun` | 사유 코드 `CANCEL_REQUESTED` 명시 |
| 지시 거부 표 | `INVALID_INSTRUCTION` 행 추가: 아는 종류인데 필드가 형식에 맞지 않음. `runScenario`이고 `runId`를 읽을 수 있으면 `REJECTED`도 함께 보고 |
| 보고 표 `workerRestarted` | "지시, 비정상 종료, 무응답으로 다시 띄웠을 때. 허용 목록을 바꾸려고 다시 띄운 것은 보고하지 않는다" |
| 큐와 실행 규칙 3번째 항목 | "설비 지정 여부, `BLOCKED` 여부, 큐 길이, `runId` 중복만 보고" |
| 재시작 | 두 항목 모두 "조작을 워커에 넘기기 전이었으면 `FAILED`, 넘긴 뒤였으면 `UNKNOWN`"으로. 사유 코드는 그대로 |
| 재시작 뒤 키·버튼 해제 문장 | "감독 프로세스가 새 워커를 통해" |
| 대상 규칙 첫 항목 | "이름이 `process`인 실행 중 프로세스를 모두 후보로 본다. 하나도 없으면 `PROCESS_NOT_FOUND`다." 둘째 항목은 "후보들의 창 가운데"로 |
| 실행 사유 코드 표 | `AMBIGUOUS_PROCESS` 삭제. `SCREEN_LOCKED`, `WORKER_UNAVAILABLE`(실행 전 검사 탈락 행), `CANCEL_REQUESTED`(`cancelRun`), `LOCAL_STOP_REQUESTED`(현장 중지) 추가 |
| 새 절 "현장 중지"(실행 상태 절 끝) | 설계 11.3의 현장 중지 5개 항목 가운데 서버가 알아야 하는 것: 실행 중 → `STOPPED`, 대기 중 → `CANCELED`, 둘 다 `LOCAL_STOP_REQUESTED`, 잠금 상태 없음. 예시 `local-stop.json`을 싣는다 |

계약 설계 문서(2026-12-03)에서는 `AMBIGUOUS_PROCESS`가 나오는 두 줄만 같은 내용으로 고친다.

- [ ] **Step 5: 통과 확인**

Run: `mvn -q test -Dtest='Contract*Test'` → PASS. `grep -rn AMBIGUOUS_PROCESS docs/SERVER-AGENT-CONTRACT.md contract` → 결과 없음.

- [ ] **Step 6: Commit** — `Apply execution-layer changes to the server-agent contract`

---

### Task 2: Journal

**Files:**
- Create: `Json.java`, `Journal.java`, `JournalCorruptException.java`
- Test: `JournalTest.java`

**Interfaces — Produces:**

```java
final class Json {
    static final ObjectMapper MAPPER;                 // FAIL_ON_TRAILING_TOKENS 켬
    static String utc(Instant t);                     // "2026-12-04T01:02:03.004Z" (밀리초 3자리 고정)
}
final class Journal implements Closeable {
    static final long COMPACT_BYTES = 8L * 1024 * 1024;
    /** 파일을 읽어 줄마다 consumer를 부른 뒤 덧붙이기 상태로 연다. 없으면 만든다. */
    static Journal open(Path file, Clock clock, Consumer<ArrayNode> recordsOfOneLine)
            throws IOException, JournalCorruptException;
    /** records를 한 줄로 쓰고 force(true)까지 마친 뒤 돌아온다. */
    void append(ArrayNode records) throws IOException;
    long sizeBytes();
    /** snapshotRecords 한 줄만 가진 새 파일로 원자적으로 교체한다. n은 1부터 다시 센다. */
    void compact(ArrayNode snapshotRecords) throws IOException;
}
```

줄 형식: `{"n":<long>,"time":"<utc>","records":[...]}` + `\n`. 인코딩 UTF-8.

- [ ] **Step 1: 실패하는 시험을 쓴다** (`@TempDir` 사용)

| 시험 | 단언 |
|---|---|
| `appendedLinesAreReplayedInOrder` | 3번 append → 닫고 다시 open → consumer가 같은 내용으로 3번, 순서대로 |
| `tornTailIsDropped` | 정상 2줄 뒤에 `{"n":3,"time":"x","rec`(줄바꿈 없음)를 직접 덧붙임 → open 성공, consumer 2번, 파일 길이가 2줄 끝으로 잘림, 다음 append의 `n`은 3 |
| `unparsableLastLineWithNewlineIsDropped` | 마지막 줄이 `garbage\n` → 위와 같음 |
| `corruptMiddleLineThrows` | 2번째 줄을 `garbage`로 바꾼 3줄 파일 → `JournalCorruptException`, 파일 바이트는 그대로 |
| `gapInNThrows` | `n`이 1, 3 → `JournalCorruptException` |
| `everyTruncationPointReplaysAPrefix` | 5줄을 쓴 파일을 0..length의 **모든 바이트 길이**로 잘라 각각 open → 예외 없음, consumer 횟수 = 그 길이 안에 완전히 들어간 줄 수 |
| `compactReplacesFileWithOneLine` | 5줄 → `compact(snapshot)` → 다시 open하면 consumer 1번(= snapshot), `sizeBytes()`가 줄어듦, 임시 파일이 남지 않음 |
| `appendAfterCloseThrows` | `IOException` |

- [ ] **Step 2: 실패 확인** — `mvn -q test -Dtest=JournalTest` → 컴파일 실패.

- [ ] **Step 3: 구현한다**

`FileChannel`(`CREATE, READ, WRITE`)로 열고, 읽기는 전체를 한 번에 읽어 `\n`으로 나눈다(8 MiB 상한이 있으므로 충분하다). 잘라 내기는 `channel.truncate`. `compact`는 `<file>.tmp`에 쓰고 `force(true)` 뒤 `Files.move(ATOMIC_MOVE, REPLACE_EXISTING)`, 그다음 새 파일을 다시 연다.

- [ ] **Step 4: 통과 확인** — `mvn -q test -Dtest=JournalTest` → PASS.

- [ ] **Step 5: Commit** — `Add the supervisor journal`

---

### Task 3: AgentCore

**Files:**
- Create: `RunState.java`, `Reason.java`, `Assignment.java`, `AgentCore.java`
- Test: `RunStateTest.java`, `AgentCoreTest.java`, `AgentCoreRecoveryTest.java`
- Test support: `ManualClock.java`

**Interfaces — Consumes:** Task 2의 `Journal`, `Json`.

**Interfaces — Produces:**

```java
enum RunState { QUEUED, RUNNING, SUCCEEDED, FAILED, STOPPED, UNKNOWN, CANCELED, REJECTED;
    boolean terminal();
    /** from이 null이면 "지시 수신"에서 출발: QUEUED, REJECTED만 허용. */
    static boolean allowed(RunState from, RunState to);
}
final class Reason { final String code; final String message; final String stepId; /* stepId는 null 가능 */ }
final class Assignment { final String equipmentId, equipmentModel, pcRole; /* equals/hashCode */ }

final class AgentCore implements Closeable {
    static final int QUEUE_LIMIT = 64;
    static AgentCore open(Path stateDir, Clock clock) throws IOException;   // journal.ndjson 사용

    // --- 서버에서 온 것 ---
    void onInstructions(JsonNode instructionsArray);        // seq 순서 규칙(설계 6.1)을 적용
    void onAssignment(Assignment assignmentOrNull);
    void onEventsAcked(long ackedEventSeq);
    void setBlocked(boolean blocked);                       // MACHINE_MISMATCH 진입/해제
    void resetIdentity(String newAgentIdOrNull);            // identityReset 기록
    void recordIdentity(String agentId);

    // --- 현장 ---
    void localStop();

    // --- RunLoop / StepRunner ---
    Optional<QueuedRun> peekNext();                         // 큐 맨 앞. 실행 중이면 empty
    boolean startRun(String runId);                         // QUEUED→RUNNING. 이미 끝났으면 false
    boolean failBeforeStart(String runId, Reason reason);   // QUEUED→FAILED
    void stepStarted(String runId, String stepId, int index);
    void dispatched(String runId, String stepId, boolean pointer);
    void stepFinished(String runId, String stepId, int index, String outcome, long elapsedMs, Reason errorOrNull);
    void finishRun(String runId, RunState terminal, Reason reasonOrNull);
    boolean stopRequested(String runId);
    void workerRestarted(String cause);                     // 보고만 만든다
    void scenarioSynced(String scenarioId, int version, String sha256);

    // --- 읽기 ---
    boolean corrupt();                                      // JOURNAL_CORRUPT로 멈춘 상태
    boolean blocked();                                      // corrupt 또는 setBlocked(true)
    long instructionCursor();
    Optional<String> currentRunId();
    List<String> queuedRunIds();
    Optional<Assignment> assignment();
    Optional<String> agentId();
    List<JsonNode> pendingEvents(int max);                  // 확인받지 못한 보고, eventSeq 순서
    boolean syncRequested();  void syncDone();
    boolean restartWorkerRequested();  void restartWorkerDone();
    boolean releaseInputPending();  void releaseInputDone();  // 설계 5.3-6, 8.5
    void compactIfLarge() throws IOException;               // 설계 5.4
}
final class QueuedRun { final String runId, scenarioId, sha256; final int version; final Map<String,String> params; }
```

모든 public 메서드는 `synchronized`이고, 상태를 바꾸는 메서드는 `Journal.append`가 돌아온 뒤에 메모리 상태를 바꾼다. `corrupt()`이면 상태를 바꾸는 메서드는 아무것도 하지 않는다(읽기 메서드는 마지막으로 읽힌 상태를 돌려준다. 손상 줄 앞까지 재생한 결과다).

기록 종류(`k`)와 필드는 설계 5.2의 표를 따른다: `instruction`, `run`(`runId`, `state`, 선택 `reason`), `event`, `ack`(`ackedEventSeq`), `assignment`(값 또는 null), `blocked`(`on`), `identity`(`agentId`), `identityReset`, `dispatched`(`runId`, `stepId`, `pointer`), `localStop`, `snapshot`.

보고의 `message` 문구는 영어 한 문장으로 코드마다 고정한다(예: `QUEUE_FULL` → `"The run queue is full."`). 문구 표는 `AgentCore`의 `private static final Map<String,String> MESSAGES`에 둔다.

- [ ] **Step 1: `RunStateTest`를 쓴다**

`allowedTransitionsMatchTheContract`: 아래 쌍만 `true`, 8×9의 나머지 조합은 모두 `false`.
`null→QUEUED`, `null→REJECTED`, `QUEUED→CANCELED`, `QUEUED→FAILED`, `QUEUED→RUNNING`, `RUNNING→SUCCEEDED`, `RUNNING→FAILED`, `RUNNING→STOPPED`, `RUNNING→UNKNOWN`.

- [ ] **Step 2: `AgentCoreTest`를 쓴다**

시험 도우미: `instr(seq, type, fields...)`, `run(seq, runId)`(= `runScenario`, `scenarioId: "s"`, `version: 1`, `sha256`: 64자 `a`, `params: {}`), `events(core)`(= `pendingEvents(1000)`을 `type`/`state`/`code` 요약 문자열 목록으로). 기본 상태는 `onAssignment(new Assignment("E1","M","MAIN"))`를 마친 것이다.

| 시험 | 단언 |
|---|---|
| `runScenarioIsQueued` | 커서 1, `queuedRunIds == [r1]`, 보고 `runStateChanged QUEUED` 1건, `eventSeq == 1` |
| `sameSeqIsIgnored` | 같은 지시 두 번 → 보고 1건 그대로 |
| `gapInSeqIsNotProcessed` | seq 1 뒤에 seq 3 → 커서 1, 큐 1개. 이어서 seq 2,3 → 커서 3 |
| `duplicateRunIdIsRejectedWithoutStateChange` | seq 2가 같은 `runId` → `instructionRejected DUPLICATE_RUN`만 추가, `runStateChanged` 추가 없음 |
| `unassignedAgentRejects` | `onAssignment(null)` 뒤 → `REJECTED` + `instructionRejected NOT_ASSIGNED`, 그 `runId`를 다시 보내면 `DUPLICATE_RUN` |
| `blockedAgentRejects` | `setBlocked(true)` → `AGENT_BLOCKED` |
| `sixtyFifthRunIsRejected` | 64개 뒤 → `QUEUE_FULL` |
| `unknownTypeIsRejectedAndCursorAdvances` | `type: "futureThing"` → `UNSUPPORTED_INSTRUCTION`, 커서 오름 |
| `updateAgentIsUnsupported` | 같음 |
| `malformedRunScenarioWithRunId` | `version` 없음 → `REJECTED` + `INVALID_INSTRUCTION`, `runId` 기억됨 |
| `malformedRunScenarioWithoutRunId` | `instructionRejected INVALID_INSTRUCTION`만 |
| `cancelQueuedRun` | `CANCELED` + `CANCEL_REQUESTED`; 실행 중·종결·모르는 `runId`에는 보고 없음 |
| `stopQueuedRunCancelsIt` | `CANCELED` + `STOP_REQUESTED` |
| `stopRunningRunSetsFlagOnly` | `startRun` 뒤 `stopRun` → 보고 추가 없음, `stopRequested(r1) == true` |
| `startRunReturnsFalseAfterCancel` | `peekNext`로 r1을 얻고, `cancelRun` 처리 뒤 `startRun(r1) == false`, `failBeforeStart(r1, …) == false`, 예외 없음 |
| `peekNextIsEmptyWhileRunning` | |
| `finishRunAdvancesQueue` | r1 `SUCCEEDED` 뒤 `peekNext == r2`. r1을 `UNKNOWN`으로 끝내도 r2는 그대로 `QUEUED` |
| `stepEventsCarryIndexAndOutcome` | `stepStarted`/`stepFinished` 보고의 필드가 계약 예시(`run-succeeded.json`)와 같은 키를 가짐 |
| `everyEmittedEventIsSchemaValid` | 이 시험 클래스가 만든 모든 보고를 `{"events":[…]}`로 싸서 `ContractExamplesTest.schemaFor("events.request")`로 검사 → 오류 0 |
| `assignmentChangeCancelsQueuedRuns` | 대기 2개 + 실행 중 1개 → 대기 2개 `CANCELED ASSIGNMENT_CHANGED`, 실행 중은 그대로, `syncRequested() == true`. 같은 값으로 다시 부르면 변화 없음 |
| `blockingCancelsQueuedRuns` | `CANCELED AGENT_BLOCKED` |
| `ackDropsEvents` | 보고 3건, `onEventsAcked(2)` → `pendingEvents`는 `eventSeq 3`만. 더 작은 값이나 같은 값은 무시 |
| `localStopStopsCurrentAndCancelsQueued` | 실행 중 r1 + 대기 r2,r3 → `stopRequested(r1)`, r2·r3 `CANCELED LOCAL_STOP_REQUESTED`. 그 뒤 r4를 받으면 `QUEUED`. `finishRun(r1, STOPPED, …)`의 사유 코드는 호출자가 준다 |
| `localStopWithNothingRunningIsNoop` | 보고·기록 없음 |
| `sameSeqFromTwoThreadsIsAppliedOnce` | 두 스레드가 `CountDownLatch`로 동시에 같은 seq 1..50을 `onInstructions` → 보고 `QUEUED` 정확히 50건, 커서 50 |
| `identityResetClearsCursorAndEventsButKeepsRunIds` | r1 수신 뒤 `resetIdentity(null)` → 커서 0, `pendingEvents` 비어 있음, 다음 보고의 `eventSeq == 1`, seq 1로 r1을 다시 받으면 `DUPLICATE_RUN` |

- [ ] **Step 3: `AgentCoreRecoveryTest`를 쓴다**

| 시험 | 단언 |
|---|---|
| `stateSurvivesReopen` | 대기 2개, 보고 일부 ack, assignment → 닫고 `open` → 커서, 큐, `pendingEvents`, `assignment`, `agentId`가 같음 |
| `runningWithoutDispatchBecomesFailedOnReopen` | `startRun`, `stepStarted` 뒤 닫음 → 다시 열면 `FAILED AGENT_RESTARTED`, `reason.stepId`가 그 단계, `releaseInputPending() == false` |
| `runningAfterDispatchBecomesUnknownOnReopen` | `dispatched(r1, "load", true)` 뒤 → `UNKNOWN AGENT_RESTARTED`, `releaseInputPending() == true`. `pointer: false`면 `false` |
| `dispatchOfAnEarlierFinishedStepDoesNotCount` | 1단계 dispatched+finished, 2단계 `stepStarted`만 → `FAILED` |
| `queuedRunsSurviveARestartOfARunningOne` | 위 뒤에 `peekNext == r2` |
| `everyTruncationPointIsConsistent` | 준비: seq 1..6(실행 3개, 취소 1, 중복 1, 모르는 종류 1)을 처리하고 r1을 끝까지 실행한 기록 파일. 이 파일을 **모든 줄 경계와 각 줄의 중간**에서 잘라 각각 `open` → (a) 예외 없음 (b) 커서가 k이면 seq ≤ k의 지시가 낸 보고가 모두 `pendingEvents` 또는 ack된 범위에 있음 (c) seq 1..6을 처음부터 다시 `onInstructions`로 줘도 어떤 `runId`도 `QUEUED` 보고를 두 번 내지 않음 (d) `eventSeq`가 1부터 빈틈 없이 이어짐 |
| `corruptJournalBlocks` | 가운데 줄을 망가뜨림 → `open` 성공, `corrupt()`, `blocked()`, `onInstructions`가 커서를 올리지 않고 보고를 만들지 않음, 파일 바이트 불변 |
| `compactKeepsEverythingThatMatters` | 실행 200개를 끝내고 ack한 뒤 `Journal.COMPACT_BYTES`를 넘도록 채움(시험에서는 패키지 전용 `compactNow()`를 직접 부른다) → 다시 열어도 커서 유지, 끝난 `runId` 200개 모두 `DUPLICATE_RUN`, 대기 중 실행과 미확인 보고 유지 |

- [ ] **Step 4: 실패 확인** — `mvn -q test -Dtest='RunStateTest,AgentCore*Test'`

- [ ] **Step 5: 구현한다**

내부 구조: `private void apply(ObjectNode record)`가 기록 하나를 메모리 상태에 반영하는 유일한 곳이다. 재생과 실시간 처리가 같은 `apply`를 쓴다. public 메서드는 ① 지금 상태로 기록 목록을 만들고 ② `journal.append` ③ 각 기록을 `apply`한다. 보고를 만들 때 `eventSeq`와 `time`은 ①에서 정해 기록에 넣는다.

- [ ] **Step 6: 통과 확인** — 같은 명령 → PASS.

- [ ] **Step 7: Commit** — `Add the supervisor core state machine`

---

### Task 4: ScenarioStore

**Files:**
- Create: `ScenarioStore.java`
- Test: `ScenarioStoreTest.java`

**Interfaces — Produces:**

```java
final class ScenarioStore {
    static final int MAX_BYTES = 256 * 1024;
    ScenarioStore(Path dir);                                    // <stateDir>/scenarios
    static String sha256Hex(byte[] bytes);                      // 소문자 16진수
    Optional<byte[]> read(String scenarioId, int version) throws IOException;
    /** 지문이 expectedSha256과 같을 때만 저장하고 true. 크기 초과·불일치는 저장하지 않고 false. */
    boolean save(String scenarioId, int version, byte[] bytes, String expectedSha256) throws IOException;
    Map<String, String> list() throws IOException;              // "id@version" → sha256
    void retainOnly(Set<String> idAtVersion) throws IOException;
}
```

- [ ] **Step 1: 시험을 쓴다**

| 시험 | 단언 |
|---|---|
| `savedBytesAreReadBackUnchanged` | 줄바꿈과 한글이 든 바이트가 그대로 |
| `hashMismatchIsNotSaved` | `false`, `read`는 empty |
| `oversizeIsNotSaved` | `MAX_BYTES + 1` → `false` |
| `sha256MatchesTheContractExample` | `contract/examples/valid/scenario/recipe-load.json`의 지문 == `contract/examples/valid/instruction/` 가운데 `scenarioId`가 `recipe-load`인 `runScenario` 예시의 `sha256` |
| `listAndRetainOnly` | 3개 저장 → `retainOnly` 뒤 1개, 빈 `scenarioId` 디렉터리 삭제 |
| `pathTraversalIdIsRejected` | `scenarioId`가 `^[a-z0-9-]{1,64}$`가 아니면 `IllegalArgumentException`(`save`, `read` 모두) |
| `leftoverTempFileIsIgnored` | `1.json.tmp`만 있으면 `read`는 empty, `list`에 없음 |

- [ ] **Step 2: 실패 확인 → Step 3: 구현(임시 파일 + `ATOMIC_MOVE`) → Step 4: 통과 확인**

Run: `mvn -q test -Dtest=ScenarioStoreTest`

- [ ] **Step 5: Commit** — `Add the scenario store`

---

### Task 5: 형식 검사, 의미 검사, 실행 계획

**Files:**
- Modify: `pom.xml` — `json-schema-validator`의 `<scope>test</scope>` 삭제. `<build><resources>`에 `contract/schemas`를 `targetPath` `contract/schemas`로 추가(기존 기본 리소스 디렉터리 `src/main/resources`도 명시해 유지).
- Create: `ContractSchemas.java`, `RunPlan.java`, `ScenarioValidator.java`, `Preflight.java`
- Modify: `src/test/java/dev/desktop/contract/ContractExamplesTest.java` — `schemaFor`가 `ContractSchemas.schemaFor`에 위임하도록 바꿔 형식 정의를 읽는 코드가 한 곳만 남게 한다.
- Test: `ScenarioValidatorTest.java`, `PreflightTest.java`

**Interfaces — Consumes:** Task 3의 `Assignment`, `QueuedRun`, `Reason`; Task 4의 `ScenarioStore`.

**Interfaces — Produces:**

```java
final class ContractSchemas {
    /** target은 "scenario", "poll.response", "events.request" 등 계약의 대상 이름. 클래스패스의 /contract/schemas/에서 읽는다. */
    static JsonSchema schemaFor(String target);
    static boolean valid(String target, JsonNode node);
}
final class RunPlan {
    final String scenarioId; final int version; final String name;
    final List<Step> steps;
    final Set<String> actionProcesses;       // 조작 단계의 process 이름, 소문자
    final Set<String> requiredActions;       // "invoke","defaultAction","pointer","activate","setValue"
    static final class Step { final String id; final String kind;      // click|setValue|waitFor|check
        final String method;                 // click일 때 invoke|defaultAction|pointer, 아니면 null
        final Target target;                 // 조작 단계
        final String value;                  // setValue
        final boolean critical;
        final List<Condition> pre;           // 없으면 빈 목록
        final List<Condition> post; final long postTimeoutMs;
        final Condition condition; final long timeoutMs;   // waitFor/check
    }
    static final class Target { final String process, windowTitle, backend /*null 가능*/;
        final Map<String,String> scope /*null 가능*/, element /*null 가능*/; }
    static final class Condition { final String state; final Target target; }
}
final class ScenarioValidator {
    static final class Invalid extends Exception { final String code; }   // SCENARIO_INVALID | PARAMS_INVALID
    /** 형식 → 의미 → 실행 값 검사 → 치환. 메시지에 실행 값을 넣지 않는다. */
    static RunPlan plan(byte[] scenarioBytes, Map<String,String> params) throws Invalid;
    static JsonNode parseAndValidate(byte[] scenarioBytes) throws Invalid;  // 형식+의미만 (C의 작성 도구도 쓸 수 있게)
}
interface ScreenLockProbe { boolean locked(); }
final class Preflight {
    static final class Failed extends Exception { final Reason reason; }
    /** 설계 7.2의 순서 1~6. 서버에서 다시 받는 일은 fetcher가 한다(B2가 채운다. B1 시험에서는 람다). */
    static RunPlan check(QueuedRun run, Optional<Assignment> assignment, ScenarioStore store,
                         ScreenLockProbe lock, ScenarioFetcher fetcher) throws Failed, IOException;
}
interface ScenarioFetcher { Optional<byte[]> fetch(String scenarioId, int version) throws IOException; }
```

치환 규칙: 자리 형식은 `{{이름}}`, 이름은 `^[A-Za-z0-9_]{1,32}$`. 허용 위치는 `target.window.title`, `scope`와 `element`의 각 값, `setValue.value`. 한 번의 왼쪽→오른쪽 훑기로 바꾸고 결과를 다시 훑지 않는다. `{{` 뒤에 맞는 `}}`가 없거나 이름이 형식에 맞지 않으면 `SCENARIO_INVALID`. 허용 위치가 아닌 문자열(`name`, `process`, 단계 `id` 등)에 `{{`가 있으면 `SCENARIO_INVALID`.

실행 값 검사: 이름 집합이 선언과 정확히 같음, 길이 1 이상 `maxLength` 이하(코드 포인트 수), 제어 문자(U+0000~U+001F, U+007F) 없음, `enum`이 있으면 그 안에 있음.

- [ ] **Step 1: `ScenarioValidatorTest`를 쓴다**

| 시험 | 단언 |
|---|---|
| `validExamplesPlan` (`@TestFactory`) | `contract/examples/valid/scenario/*.json` 각각: 선언된 실행 값마다 `enum`의 첫 값 또는 `"x"`를 주면 `plan` 성공 |
| `schemaInvalidExamplesAreRejected` (`@TestFactory`) | `contract/examples/invalid/scenario/*.json` 각각 → `Invalid`, `code == "SCENARIO_INVALID"` |
| `semanticExamplesAreRejected` (`@TestFactory`) | `contract/examples/invalid-semantic/scenario/*.json` 각각 → `SCENARIO_INVALID` |
| `notJsonIsRejected`, `unknownSchemaVersionIsRejected` | `SCENARIO_INVALID` |
| `unclosedPlaceholderIsRejected` | `element.name: "{{recipe"` |
| `placeholderInProcessIsRejected`, `placeholderInScenarioNameIsRejected` | `SCENARIO_INVALID` |
| `missingParam`, `extraParam`, `emptyValue`, `tooLongValue`, `controlCharacter`, `notInEnum` | 각각 `PARAMS_INVALID` |
| `maxLengthCountsCodePoints` | `maxLength: 2`에 `"😀😀"` 통과, `"😀😀😀"` 거부 |
| `placeholdersAreSubstituted` | `recipe-load.json` + `recipe=RCP-A12` → `pick` 단계의 `target.element.get("name")`가 `"RCP-A12"` |
| `substitutedValueIsNotExpandedAgain` | 값 `"{{recipe}}"`를 주면 결과가 글자 그대로 `"{{recipe}}"` |
| `invalidMessageDoesNotContainParamValues` | 값 `"SECRET-VALUE"`로 `PARAMS_INVALID`를 일으켜 `getMessage()`에 그 문자열이 없음 |
| `planCollectsActionProcessesAndActions` | `EqMain.exe`에 `invoke`, `Recipe.exe`에 `pointer`, `Viewer.exe`는 `check`만 → `actionProcesses == {eqmain.exe, recipe.exe}`, `requiredActions == {invoke, pointer, activate}` |
| `scenarioSchemaIsReadFromClasspath` | `ContractSchemas.class.getResource("/contract/schemas/scenario.schema.json") != null` |

- [ ] **Step 2: `PreflightTest`를 쓴다**

| 시험 | 단언(`Failed.reason.code`) |
|---|---|
| `lockedScreenFailsFirst` | 보관함이 비어 있어도 `SCREEN_LOCKED` |
| `missingScenarioIsFetchedAndSaved` | fetcher가 바이트를 주면 성공, 보관함에 저장됨, fetcher 호출 1번 |
| `missingAndNotFetchable` | fetcher가 empty → `SCENARIO_UNAVAILABLE`. fetcher가 `IOException` → `SCENARIO_UNAVAILABLE` |
| `fetchedHashStillWrong` | `SCENARIO_HASH_MISMATCH` |
| `storedHashDiffersThenFetchSucceeds` | 보관본 지문이 다르면 fetcher를 부르고, 맞는 바이트가 오면 성공 |
| `invalidScenario` | `SCENARIO_INVALID` |
| `modelMismatch`, `pcRoleMismatch` | `MODEL_MISMATCH`, `PC_ROLE_MISMATCH` |
| `paramsInvalid` | `PARAMS_INVALID` |
| `unassignedAtRunTime` | `assignment`가 empty → `MODEL_MISMATCH` |
| `orderIsLockHashSchemaModelParams` | 다섯 가지를 모두 어긴 입력에서 하나씩 고쳐 가며 코드가 이 순서로 바뀜 |

- [ ] **Step 3: 실패 확인** — `mvn -q test -Dtest='ScenarioValidatorTest,PreflightTest'`

- [ ] **Step 4: 구현한다.** `ContractSchemas`는 `SchemaLoader`가 `https://auto-desktop.invalid/contract/` 접두사를 `classpath:contract/schemas/`로 바꾸게 한다. 형식 오류의 `Invalid` 메시지는 첫 오류의 JSON 위치와 키워드만 담는다(값은 담지 않는다).

- [ ] **Step 5: 통과 확인** — `mvn -q verify`. 이어서 `unzip -l target/desktop-agent.jar | grep -c 'contract/schemas/.*schema.json'` → 8.

- [ ] **Step 6: Commit** — `Validate scenarios and build run plans`

---

### Task 6: 대상 찾기와 조건 확인

**Files:**
- Create: `WorkerPort.java`, `ProcessTable.java`, `Sleeper.java`, `WorkerErrors.java`(이 태스크에서는 `WorkerFailure`만), `TargetResolver.java`, `ConditionEvaluator.java`
- Test support: `FakeWorker.java`, `FakeProcessTable.java`
- Test: `TargetResolverTest.java`, `ConditionEvaluatorTest.java`

**Interfaces — Consumes:** Task 5의 `RunPlan.Target`, `RunPlan.Condition`.

**Interfaces — Produces:**

```java
interface ProcessTable { /** 이름(대소문자 무시)이 같고 시작 시각을 읽을 수 있는 PID. */ Set<Integer> pidsOf(String processName); }
interface Sleeper { void sleep(long ms) throws InterruptedException; }

/** 워커 오류 응답, 기한 초과, 워커 종료를 하나로. */
final class WorkerFailure extends Exception {
    final String code;            // 워커의 error.code. 기한 초과는 "WORKER_TIMEOUT", 종료는 "WORKER_EXITED"
    final Boolean inputSent;      // 오류 객체에 없으면 null
}
interface WorkerPort {
    long generation();
    /** 읽기 요청. 성공하면 result 노드. op: listWindows|snapshot|findElement */
    JsonNode read(ObjectNode request) throws WorkerFailure;
    /** listWindows 전용: result와 응답 최상위의 backends(없으면 null)를 함께. */
    WindowList listWindows() throws WorkerFailure;
    /** 조작 대상 프로세스와 동작이 허용되도록 한다(필요하면 다시 띄운다). */
    void ensureAllowed(Set<String> processNames, Set<String> actions) throws WorkerFailure;
    /**
     * 조작 요청. 구현은 잠금 안에서 generation()==expectedGeneration을 확인하고,
     * beforeSend를 부르고, 요청을 보낸다. 세대가 다르면 beforeSend를 부르지 않고
     * WorkerFailure("WORKER_RESTARTED")를 던진다.
     */
    JsonNode act(long expectedGeneration, Runnable beforeSend, ObjectNode request) throws WorkerFailure;
}
final class WindowList { final List<Window> windows; final List<String> failedBackendCodes; }
final class Window { final String windowId; final int processId; final String name; }

final class TargetResolver {
    static final class NotResolved extends Exception { final String code; final boolean absence; }
        // absence == true: PROCESS_NOT_FOUND, WINDOW_NOT_FOUND, ELEMENT_NOT_FOUND
    static final class Resolved { final Window window; final JsonNode element /*창이 대상이면 null*/; }
    TargetResolver(WorkerPort worker, ProcessTable processes);
    Resolved resolve(RunPlan.Target target) throws NotResolved, WorkerFailure;
}
final class ConditionEvaluator {
    static final long POLL_MS = 250;
    enum Verdict { TRUE, FALSE }
    static final class ConditionError extends Exception { final String code; }
    ConditionEvaluator(TargetResolver resolver, Clock clock, Sleeper sleeper);
    Verdict check(RunPlan.Condition c) throws ConditionError;
    /** 모두 참이 되면 true, 제한 시간이 지나면 false. 한 번은 반드시 확인한다. */
    boolean waitAll(List<RunPlan.Condition> conditions, long timeoutMs) throws ConditionError, InterruptedException;
}
```

워커 요청 형식(기존 `docs/API.md`): `{"op":"snapshot","windowId":…,"maxDepth":32,"maxElements":2000[,"backend":…]}`, `{"op":"findElement","snapshotId":…,"locator":{…}[,"scopeRef":…]}`. `id`는 `WorkerPort` 구현이 붙인다(조작 요청만 호출자가 준다).

`FakeWorker`(시험용): 창과 요소를 코드로 꾸미는 작은 모형이다. `addWindow(pid, title)`, `addElement(windowId, Map<String,Object> props)`(`name`, `role`, `automationId`, `className`, `enabled`, 선택 `parentRef`), `failNext(op, code[, inputSent])`, `failListWindowsBackend(code)`, `onAct(Consumer<ObjectNode>)`(조작이 화면 모형을 바꾸게), `setGeneration(long)`, 그리고 기록 `requests()`(받은 요청 전부), `acts()`(조작 요청만). `findElement`는 실제 워커처럼 완전 일치 AND로 찾고 0개면 `ELEMENT_NOT_FOUND`, 2개 이상이면 `AMBIGUOUS_ELEMENT`를 던진다.

- [ ] **Step 1: `TargetResolverTest`를 쓴다**

| 시험 | 단언 |
|---|---|
| `processNameIsCaseInsensitive` | `EQMAIN.EXE`로 등록, `EqMain.exe`로 찾음 |
| `noProcess` | `PROCESS_NOT_FOUND`, `absence` |
| `noWindow`, `twoWindowsSameTitle` | `WINDOW_NOT_FOUND`(absence), `AMBIGUOUS_WINDOW`(absence 아님) |
| `twoProcessesSameNameAreDisambiguatedByTitle` | pid 10 "Main", pid 11 "Viewer", 둘 다 `javaw.exe` → "Viewer"는 pid 11의 창 |
| `windowOfAnotherProcessWithSameTitleIsIgnored` | 다른 이름 프로세스의 같은 제목 창은 후보가 아님 |
| `windowOnlyTargetSendsNoSnapshot` | `requests()`에 `snapshot` 없음 |
| `elementIsFoundWithDepth32And2000Elements` | `snapshot` 요청의 두 값 |
| `backendIsPassedOnlyWhenPresent` | `backend` 키 유무 |
| `scopeUsesScopeRefOnTheSameSnapshot` | `snapshot` 1번, `findElement` 2번, 두 번째에 `scopeRef` == 첫 결과의 `ref` |
| `elementErrorsKeepWorkerCodes` | `ELEMENT_NOT_FOUND`(absence), `AMBIGUOUS_ELEMENT`, `INCOMPLETE_SNAPSHOT` |
| `partialWindowListIsAnErrorNotAbsent` | 창이 없고 `failedBackendCodes == ["TIMEOUT"]` → `NotResolved("TIMEOUT")`, `absence == false`. 창을 찾았으면 실패한 백엔드가 있어도 성공 |

- [ ] **Step 2: `ConditionEvaluatorTest`를 쓴다** (`ManualClock`; 시험용 `Sleeper`는 시계를 그만큼 앞으로 돌리고 등록된 "t 밀리초에 일어날 일"을 실행한다)

| 시험 | 단언 |
|---|---|
| `existsAndAbsent` | 네 조합 |
| `absentIsTrueWhenProcessIsGone` | |
| `enabledAndDisabled` | 요소 `enabled` true/false × 두 상태. 요소가 없으면 둘 다 `FALSE` |
| `windowTargetCountsAsEnabled` | |
| `ambiguityIsAnError` | `AMBIGUOUS_ELEMENT`, `AMBIGUOUS_WINDOW`, `INCOMPLETE_SNAPSHOT` → `ConditionError` |
| `waitAllReturnsAsSoonAsTrue` | 600 ms에 참이 됨 → `true`, 시계는 750 ms 이하 |
| `waitAllTimesOut` | `false`, 시계 ≥ timeout |
| `waitAllChecksAtLeastOnce` | `timeoutMs: 1`이고 이미 참 → `true` |
| `waitAllFailsFastOnAmbiguity` | 첫 확인에서 `ConditionError`, sleep 0번 |
| `transientErrorsAreRetried` | 첫 두 번 `TIMEOUT`, `TARGET_NOT_RESPONDING`, 세 번째에 참 → `true`. `STALE_REFERENCE`도 같음 |
| `transientErrorUntilTimeoutIsFalse` | 계속 `TIMEOUT` → `false`(예외 아님) |
| `checkDoesNotRetryTransientErrors` | `check`는 `TIMEOUT`을 `ConditionError("TIMEOUT")`으로 |

- [ ] **Step 3: 실패 확인 → Step 4: 구현 → Step 5: 통과 확인**

Run: `mvn -q test -Dtest='TargetResolverTest,ConditionEvaluatorTest'`

- [ ] **Step 6: Commit** — `Resolve targets and evaluate conditions through the worker port`

---

### Task 7: StepRunner와 워커 오류 분류

**Files:**
- Modify: `WorkerErrors.java`
- Create: `StepRunner.java`
- Modify: `docs/SERVER-AGENT-CONTRACT.md`("단계 결과와 실행 상태"의 오류 목록), `docs/superpowers/specs/2026-12-04-agent-execution-layer-design.md`(9.4 표, 확인 결과로)
- Test: `WorkerErrorsTest.java`, `StepRunnerTest.java`

**Interfaces — Consumes:** Task 3 `AgentCore`; Task 5 `RunPlan`; Task 6 전부.

**Interfaces — Produces:**

```java
final class WorkerErrors {
    /** 조작 요청의 실패가 "보내기 전 거부"로 확인된 것인가. 아니면 UNKNOWN으로 처리한다. */
    static boolean refusedBeforeDispatch(WorkerFailure f);
}
final class StepRunner {
    StepRunner(AgentCore core, WorkerPort worker, ProcessTable processes, Clock clock, Sleeper sleeper);
    /** RUNNING 상태의 실행을 끝까지 진행하고 finishRun까지 부른다. 종결 상태를 돌려준다. */
    RunState run(String runId, RunPlan plan) throws InterruptedException;
}
```

`refusedBeforeDispatch`가 `true`인 경우(출발 목록): `code`가 `PERMISSION_DENIED`, `PATTERN_UNSUPPORTED`, `PRECONDITION_FAILED`, `STALE_REFERENCE`, `INVALID_REQUEST`, `DUPLICATE_COMMAND`, `UNKNOWN_OPERATION`, `SESSION_LIMIT`, `WORKER_RESTARTED`(세대 불일치로 보내지 않음) 중 하나이거나, `code`가 `INPUT_UNAVAILABLE`, `INPUT_DESKTOP_UNAVAILABLE`, `INTEGRITY_MISMATCH`, `FOREGROUND_MISMATCH`, `WINDOW_OBSCURED`, `USER_INPUT_CONFLICT`, `BOUNDS_UNVERIFIED`, `INPUT_BLOCKED` 중 하나이고 `inputSent == Boolean.FALSE`. 그 밖에는 `false`(`INTERNAL_ERROR`는 `inputSent` 값과 무관하게 `false`).

워커 요청:

| 단계 | 요청 |
|---|---|
| `click`+`invoke` | `{"id":"<runId>:<i>:x","op":"invoke","ref":…}` |
| `click`+`defaultAction` | `op: "defaultAction"` |
| `setValue` | `op: "setValue"`, `value` |
| `click`+`pointer` | 먼저 `{"id":"<runId>:<i>:a","op":"activateWindow","windowId":…,"processId":…}`, 이어서 `{"id":"<runId>:<i>:x","op":"clickElement","ref":…}` |

`activateWindow`는 `WorkerPort.act`로 보내되 `beforeSend`는 빈 동작이다(설계 9.3: 활성화 실패는 `FAILED`). 조작 요청의 `beforeSend`는 `core.dispatched(runId, stepId, pointer)`다.

단계 결과에서 실행 상태로: 단계 `FAILED` → `finishRun(FAILED, reason(code, stepId))`, `UNKNOWN` → `finishRun(UNKNOWN, …)`, 모든 단계 `OK` → `SUCCEEDED`. `stepFinished`의 `error`는 실패·미상일 때만 넣는다.

- [ ] **Step 1: 워커 코드를 대조한다(조사 단계, 산출물은 표)**

출발 목록의 각 코드에 대해 `src/main/java/dev/desktop/`에서 그 코드를 던지는 모든 위치를 찾아, 조작 요청(`invoke`, `setValue`, `defaultAction`, `clickElement`, `activateWindow`) 경로에서 **네이티브 조작 호출이나 입력 전송보다 앞**에서만 던져지는지 확인한다. 결과를 설계 9.4 아래에 `코드 | 던지는 위치(file:line) | 판정` 표로 적는다. 앞이라고 확인하지 못한 코드는 목록에서 빼고, Step 2의 시험과 `refusedBeforeDispatch`에서도 뺀다. 계약 문서의 목록을 같은 내용으로 고치고 "구현할 때 확정한다"는 문장을 지운다.

- [ ] **Step 2: `WorkerErrorsTest`를 쓴다**

`refusedCodes` (`@ParameterizedTest`): Step 1에서 남은 코드마다 `true`. `inputCodesNeedInputSentFalse`: 입력 코드 × `inputSent` {false → true, true → false, null → false}. `everythingElseIsUnknown`: `ACTION_OUTCOME_UNKNOWN`, `TIMEOUT`, `TARGET_NOT_RESPONDING`, `INTERNAL_ERROR`(+`inputSent:false`), `WORKER_TIMEOUT`, `WORKER_EXITED`, `"SOMETHING_NEW"` → `false`.

- [ ] **Step 3: `StepRunnerTest`를 쓴다**

공통 준비: 임시 디렉터리의 `AgentCore`에 r1을 넣고 `startRun`. `FakeWorker`에 `EqMain.exe`(pid 10) "Main" 창과 버튼 "Load"(`enabled`). 도우미 `plan(steps…)`는 `ScenarioValidator.plan`으로 JSON에서 만든다. `outcomes(core)`는 `stepFinished` 보고의 `stepId:outcome[:code]` 목록.

| 시험 | 단언 |
|---|---|
| `allStepsOkSucceeds` | `check`, `click invoke`, `waitFor` → `SUCCEEDED`; 보고 순서가 `RUNNING`(준비에서) → 단계별 started/finished → `SUCCEEDED`; `index`가 0,1,2 |
| `checkFalseFails` | `FAILED`, `CHECK_FAILED`, `reason.stepId`, 뒤 단계의 `stepStarted` 없음, `acts()` 비어 있음 |
| `waitForTimeoutFails` | `WAIT_TIMEOUT` |
| `conditionErrorEndsStepWithThatCode` | `AMBIGUOUS_ELEMENT` → `FAILED` |
| `preFalseSendsNothing` | `STEP_PRECONDITION_FALSE`, `acts()` 비어 있음, `dispatched` 기록 없음 |
| `targetNotFoundSendsNothing` | `ELEMENT_NOT_FOUND` → `FAILED` |
| `invokeSendsExactlyOneActWithStepId` | `acts().size() == 1`, `id == "r1:0:x"`, `op == "invoke"`, `ref`가 `findElement` 결과의 것 |
| `setValueSendsValue` | 치환된 `value` |
| `pointerActivatesThenClicks` | `acts()`가 `activateWindow`(`r1:0:a`, `windowId`, `processId: 10`) → `clickElement`(`r1:0:x`) 순서 |
| `activationFailureFailsWithoutClick` | `activateWindow`가 `FOREGROUND_MISMATCH`(`inputSent:false`) → `FAILED`, `clickElement` 없음, `dispatched` 기록 없음 |
| `dispatchedIsJournaledBeforeTheActIsSent` | `FakeWorker.onAct` 안에서 기록 파일을 읽어 그 단계의 `dispatched`가 이미 있음을 확인 |
| `refusedActFails` (`@ParameterizedTest`, Step 1에서 남은 코드) | `FAILED`, 그 코드 |
| `otherActErrorsAreUnknown` (`ACTION_OUTCOME_UNKNOWN`, `TIMEOUT`, `WORKER_TIMEOUT`, `WORKER_EXITED`, `USER_INPUT_CONFLICT`+`inputSent:true`) | `UNKNOWN`, 그 코드, `acts().size() == 1`(다시 보내지 않음) |
| `postConfirmed` | `onAct`가 창 "Done"을 추가 → `OK` |
| `postUnconfirmedIsUnknown` | `UNKNOWN`, `POSTCONDITION_UNCONFIRMED`, 실행 `UNKNOWN`, 계약 예시 `step-unknown.json`과 같은 키 |
| `postConditionErrorIsUnknown` | `post` 확인 중 `AMBIGUOUS_WINDOW` → 단계 `UNKNOWN`, 코드 `AMBIGUOUS_WINDOW` |
| `ensureAllowedIsCalledBeforeEachActionStep` | `FakeWorker`가 받은 `ensureAllowed` 인자: 첫 호출은 `plan.actionProcesses`와 `requiredActions` 전체, 조작 단계마다 그 단계의 프로세스와 동작 |
| `ensureAllowedFailureFailsTheStep` | `WorkerFailure("WORKER_UNAVAILABLE")` → `FAILED`, `acts()` 비어 있음 |
| `generationChangeBeforeActSendsNothing` | `findElement` 뒤 `setGeneration(+1)` → `FAILED`, `WORKER_RESTARTED`, `acts()` 비어 있음, `dispatched` 기록 없음 |
| `stopIsHonoredBetweenSteps` | 1단계의 `onAct`에서 `stopRun` 지시를 넣음 → 1단계는 `post`까지 `OK`, 2단계 `stepStarted` 없음, `STOPPED`, 코드 `STOP_REQUESTED`, `reason.stepId` == 2단계 `id` |
| `localStopUsesItsOwnCode` | `core.localStop()` → `STOPPED`, `LOCAL_STOP_REQUESTED` |
| `stopBeforeFirstStep` | `STOPPED`, 어떤 `stepStarted`도 없음 |
| `elapsedMsComesFromTheClock` | `ManualClock`으로 300 ms 지남 → `elapsedMs == 300` |
| `eventsOfAWholeRunAreSchemaValid` | 이 클래스의 모든 실행이 만든 보고를 `events.request` 형식 정의로 검사 |
| `paramValuesNeverAppearInEvents` | `value: "{{v}}"`, `v=SECRET-VALUE`로 성공·실패 실행 → 모든 보고와 기록 파일의 `event` 기록에 `SECRET-VALUE` 없음(기록 파일의 `instruction` 기록에는 있어도 된다) |

- [ ] **Step 4: 실패 확인 → Step 5: 구현 → Step 6: 통과 확인**

Run: `mvn -q test -Dtest='WorkerErrorsTest,StepRunnerTest'`, 이어서 `mvn -q verify`.

- [ ] **Step 7: Commit** — `Run scenario steps through the worker port`

---

### Task 8: B1 마무리 확인

**Files:**
- Modify: `docs/ARCHITECTURE.md`(4단계 행에 실행 계층 설계 문서 링크), `docs/superpowers/specs/2026-12-04-agent-execution-layer-design.md`(상태 줄을 "B1 구현 완료"로)

- [ ] **Step 1: 합격 기준 1, 2, 3, 7을 시험 이름과 짝짓는다**

| 설계 13절 | 시험 |
|---|---|
| 1 | `RunStateTest.allowedTransitionsMatchTheContract`, `AgentCoreTest` |
| 2 | `ScenarioValidatorTest`의 세 `@TestFactory` |
| 3 | `JournalTest.everyTruncationPointReplaysAPrefix`, `AgentCoreRecoveryTest.everyTruncationPointIsConsistent` |
| 7 | `StepRunnerTest.otherActErrorsAreUnknown`, `postUnconfirmedIsUnknown` |

- [ ] **Step 2: 전체 확인**

Run: `mvn verify 2>&1 | tail -15` → `BUILD SUCCESS`, 실패 0. 건너뛴 시험은 계획 시작 전과 같은 9개(Windows 전용).
Run: `git status --short` → 비어 있음.

- [ ] **Step 3: Commit, push** — `Link the execution layer design from the architecture overview`, `git push -u origin ccr-e610398f-pb4qr5`
