# Agent 실행 계층 B2(서버 연결) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** B1의 핵심(`AgentCore`, `StepRunner`)을 서버에 연결한다. 등록, 대기 요청, 보고 전송, 시나리오 동기화, 실행 루프, 시작 프로그램(`Main`), 그리고 상대역인 모의 서버를 만든다.

**Architecture:** `ServerClient`가 계약의 다섯 요청을 HTTPS로 보내고 응답을 형식 정의로 검사한다. `Supervisor`가 `PollLoop`, `EventSender`, `RunLoop` 세 스레드를 띄우고 신원(등록, 폐기, 재등록)을 관리한다. 세 스레드는 `AgentCore`의 메서드만 부른다. 모의 서버는 시험 소스에 두고 JDK의 `HttpsServer`로 만든다. 워커는 B3 전까지 가짜(`FakeWorker`)로 시험하고, `Main`은 "워커 없음"으로 답하는 자리 표시를 쓴다.

**Tech Stack:** Java 11, `java.net.http.HttpClient`, `com.sun.net.httpserver.HttpsServer`(시험), Jackson, json-schema-validator 1.5.9, JUnit 5, `keytool`(시험용 인증서).

**Spec:** `docs/superpowers/specs/2026-12-04-agent-execution-layer-design.md` (4.1, 4.2, 5.1, 5.3, 6.3, 7.1, 10, 11.1, 13의 4·5·6·8). 계약은 `docs/SERVER-AGENT-CONTRACT.md`.

## Global Constraints

- 패키지는 `dev.desktop.supervisor`(운영), `dev.desktop.mockserver`(시험 소스). 새 운영 의존성은 추가하지 않는다.
- HTTP/1.1, 기준 경로 `/api/v1`, 본문 UTF-8 JSON. 등록을 뺀 모든 요청에 `Authorization: Bearer <토큰>`.
- `serverUrl`은 `https://`만 받는다. 인증서 검증을 끄는 설정은 없다. `serverCertFile`(PEM)이 있으면 그 인증서만 신뢰하고, 없으면 JVM 기본 신뢰 저장소를 쓴다.
- 대기 요청 기한은 `waitSeconds` + 10초. 실패 재시도는 1초에서 두 배씩 최대 30초, 성공하면 1초로 돌아간다.
- 보고 요청은 대기 요청과 다른 `HttpClient`(다른 연결)로 보낸다. 보고는 요청당 최대 256건. 실행 중에는 5초마다 빈 요청이라도 보낸다.
- 시나리오 응답은 256 KiB(`ScenarioStore.MAX_BYTES`)를 넘으면 끝까지 받지 않고 버린다.
- 토큰과 등록 키는 로그, 예외 메시지, `toString()`에 넣지 않는다.
- Agent는 서버 응답을 `ContractSchemas`로 검사한다(`register.response`, `poll.response`, `events.response`, `scenario-list`, `error`). 형식에 맞지 않는 응답은 실패한 요청으로 다룬다. 지시는 `AgentCore`가 하나씩 판단한다.
- `AgentCore`의 잠금을 쥔 채 네트워크나 워커를 기다리지 않는다.
- 감독 프로세스 버전 문자열(`agentVersion`)은 `0.1.0`(`pom.xml`의 버전)이다.
- 커밋 제목은 영어 명령형, 문서는 한국어 "~다"체. 코드 주석은 영어.

## Review Focus

1. 서버가 형식에 맞지 않는 응답(빈 본문, HTML 오류 페이지, 필드 누락)을 줄 때: 지시를 처리하지 않고 재시도해야 한다. 죽거나 커서를 올리면 안 된다. → Task 2 `malformedResponseIsAFailedRequest`.
2. 보고 확인이 누락되거나 연결이 응답 도중 끊길 때: 같은 보고를 다시 보내고 서버에는 한 번만 반영돼야 한다. → Task 5 `eventsAreResentUntilAcked`.
3. `TOKEN_REVOKED`가 실행 도중에 올 때: 실행 중인 실행은 끝까지 가고, 그 뒤에 재등록해야 한다. → Task 6 `revokedTokenWaitsForTheRunningRun`.
4. 기록 파일이 손상됐거나 쓰기에 실패한 상태: 대기 요청만 `BLOCKED`로 보내고 지시 처리, 보고 전송, 실행을 하지 않아야 한다. → Task 6 `corruptJournalOnlyPolls`.
5. 실행 루프 안에서 예상하지 못한 예외가 날 때: 그 실행을 `UNKNOWN`으로 닫고 다음 실행으로 넘어가야 한다. 스레드가 조용히 죽으면 안 된다. → Task 5 `unexpectedFailureClosesTheRunAsUnknown`.

---

### Task 1: 설정, PC 정보, 신원 파일

**Files:**
- Create: `src/main/java/dev/desktop/supervisor/Config.java`, `MachineInfo.java`, `MachineInfoSource.java`, `Identity.java`, `IdentityStore.java`
- Test: `src/test/java/dev/desktop/supervisor/ConfigTest.java`, `MachineInfoTest.java`, `IdentityStoreTest.java`

**Interfaces:**
- Produces:
  - `final class Config { final URI serverUrl; final Path enrollmentKeyFile; final Path serverCertFile /* null */; final Path stateDir; final String claimedEquipmentId /* null */; final String workerBackend; final int waitSeconds; static Config load(Path file) throws IOException, ConfigException; String enrollmentKey() throws IOException; }` — `ConfigException extends Exception`(메시지에 잘못된 키 이름).
  - `final class MachineInfo { final String machineGuid; final List<String> macAddresses; final List<String> ipAddresses; final String hostname; final String os; ObjectNode registerNode(); ObjectNode pollNode(); }` — `registerNode`는 다섯 필드, `pollNode`는 `os`를 뺀 네 필드.
  - `interface MachineInfoSource { MachineInfo read() throws IOException; static MachineInfoSource system(); }`
  - `final class Identity { final String agentId; final String token; final String machineGuid; }`
  - `final class IdentityStore { IdentityStore(Path stateDir); Optional<Identity> read(); void write(Identity) throws IOException; void delete() throws IOException; }`

- [ ] **Step 1: 실패하는 시험을 쓴다**
  - `ConfigTest`: `loadsAllKeys`(설계 10.1의 예시 그대로, `claimedEquipmentId=`는 null), `defaultsWaitSecondsTo30AndBackendToMulti`, `rejectsHttpUrl`(`http://x` → `ConfigException`, 메시지에 `serverUrl`), `rejectsWaitSecondsOutside0To60`, `rejectsMissingStateDir`, `enrollmentKeyIsTrimmedAndLengthChecked`(파일 내용 `"  key-0123456789abcdef\n"` → 공백 제거, 16자 미만이면 `ConfigException`), `toStringHasNoKey`.
  - `MachineInfoTest`: `macFormatIsUpperHexWithDashes`(`MachineInfo.formatMac(new byte[]{0,0x1b,0x44,0x11,0x3a,(byte)0xb7})` → `"00-1B-44-11-3A-B7"`), `systemSourceProducesSchemaValidNodes`(`registerNode()`를 `{"enrollmentKey":"0123456789abcdef","machine":…,"agentVersion":"0.1.0"}`에 넣어 `register.request` 통과. 네트워크 장치가 없는 환경이면 `Assumptions`로 건너뛴다), `listsAreCapped`(MAC 16개, IP 32개 상한).
  - `IdentityStoreTest`: `roundTrip`, `missingFileIsEmpty`, `unreadableFileIsEmpty`(깨진 JSON → empty), `writeReplacesAtomically`(쓰기 뒤 `identity.json.tmp`가 남지 않는다), `fileIsOwnerOnlyOnPosix`(POSIX면 권한이 `rw-------`), `deleteIsIdempotent`.
- [ ] **Step 2: 실행해 실패를 확인한다** — `mvn -q test -Dtest='ConfigTest,MachineInfoTest,IdentityStoreTest'` → 컴파일 오류.
- [ ] **Step 3: 구현한다**
  - `Config.load`: `java.util.Properties`를 UTF-8로 읽는다. 필수 키는 `serverUrl`, `enrollmentKeyFile`, `stateDir`. 모르는 키는 `ConfigException`.
  - `MachineInfoSource.system()`: `machineGuid`는 Windows에서 `Advapi32Util.registryGetStringValue(HKEY_LOCAL_MACHINE, "SOFTWARE\\Microsoft\\Cryptography", "MachineGuid")`, 그 밖에는 `/etc/machine-id`의 첫 줄. MAC과 IP는 `NetworkInterface`에서 `isUp() && !isLoopback()`인 장치만, 정렬해서. `hostname`은 `InetAddress.getLocalHost().getHostName()`(실패하면 환경 변수 `COMPUTERNAME`/`HOSTNAME`), `os`는 `os.name + " " + os.version + " " + os.arch`.
  - `IdentityStore.write`: `identity.json.tmp`에 쓰고 `ATOMIC_MOVE`. POSIX면 만들 때 `rw-------`, Windows면 `AclFileAttributeView`로 현재 사용자만 남긴다.
- [ ] **Step 4: 통과를 확인한다** — 같은 명령 → 통과.
- [ ] **Step 5: 커밋** — `Add supervisor config, machine info and identity file`

### Task 2: 모의 서버와 `ServerClient`

**Files:**
- Create: `src/main/java/dev/desktop/supervisor/ServerClient.java`, `ServerException.java`, `TrustedCertificates.java`
- Create(시험 소스): `src/test/java/dev/desktop/mockserver/MockServer.java`, `TestCertificate.java`
- Test: `src/test/java/dev/desktop/supervisor/ServerClientTest.java`, `src/test/java/dev/desktop/mockserver/MockServerTest.java`

**Interfaces:**
- Consumes: `Config`, `MachineInfo`, `Identity`(Task 1), `ContractSchemas`(B1).
- Produces:
  - `final class ServerException extends Exception { final int status /* 0 = 응답 없음 */; final String code /* 오류 응답의 code, 없으면 null */; boolean tokenRevoked(); boolean machineMismatch(); }`
  - `final class TrustedCertificates { static SSLContext fromPem(Path pemOrNull) throws IOException, GeneralSecurityException; }`
  - `final class ServerClient { ServerClient(URI serverUrl, SSLContext tls); Identity register(String enrollmentKey, MachineInfo machine, String claimedEquipmentIdOrNull) throws ServerException; JsonNode poll(Identity id, ObjectNode request, int waitSeconds) throws ServerException; JsonNode events(Identity id, List<JsonNode> events) throws ServerException; JsonNode scenarioList(Identity id) throws ServerException; Optional<byte[]> scenario(Identity id, String scenarioId, int version) throws ServerException; static final String AGENT_VERSION = "0.1.0"; }` — `poll`과 그 밖의 요청은 서로 다른 `HttpClient`를 쓴다. `scenario`는 404면 empty, 256 KiB를 넘으면 `ServerException`(status 200, code `"TOO_LARGE"`). 일반 요청 기한은 10초.
  - `final class MockServer implements Closeable` (시험 소스, JUnit에 의존하지 않는다):
    - `static MockServer start(TestCertificate cert) throws IOException` — 포트 0으로 띄운다. `URI url()`.
    - 조작: `void enrollmentKey(String)`, `void assign(String agentId, String equipmentId, String model, String role)`, `void unassign(String agentId)`, `String addScenario(byte[] bytes)`(`scenarioId`·`version`은 파일에서 읽고 sha256을 돌려준다), `void removeScenario(String id, int version)`, `long enqueue(String agentId, ObjectNode instructionWithoutSeq)`(`seq`, `issuedAt`을 붙이고 `seq`를 돌려준다), `long runScenario(String agentId, String runId, String scenarioId, int version, Map<String,String> params)`, `long stopRun(agentId, runId)`, `long cancelRun(agentId, runId)`.
    - 조회: `List<String> agentIds()`, `String lastAgentId()`, `List<JsonNode> events(String agentId)`(받은 보고, `eventSeq` 순, 중복 제거), `JsonNode lastPoll(String agentId)`, `boolean awaitEvent(String agentId, Predicate<JsonNode>, long timeoutMs)`, `List<String> contractViolations()`, `long deliveryMillis(long seq)`(지시를 넣은 때부터 그 `seq` 이상의 `instructionCursor`를 실은 대기 요청이 도착한 때까지), `int pollCount(agentId)`.
    - 장애: `void delayResponses(long ms)`, `void dropConnections(boolean on)`(응답을 쓰지 않고 연결을 닫는다), `void revoke(String agentId)`(이후 401 `TOKEN_REVOKED`), `void mismatch(String agentId, boolean on)`(대기 요청에 409 `MACHINE_MISMATCH`), `void skipAcks(boolean on)`(보고를 받아 저장하되 응답에서 `ackedEventSeq`를 올리지 않는다), `void malformedResponses(boolean on)`(200에 `<html>`), `void pause()`/`void resume()`(리스닝 소켓을 닫았다가 같은 포트로 다시 연다. 상태는 유지).
    - 동작: 대기 요청은 지시가 있으면 즉시, 없으면 `waitSeconds`까지 붙잡는다. 한 Agent의 새 대기 요청이 오면 이전 요청을 빈 목록으로 끝낸다. 응답에는 요청의 `instructionCursor`보다 큰 지시를 최대 64건 싣는다. 보고 요청의 응답에도 같은 규칙으로 지시를 싣는다. 받은 요청과 보낸 응답을 모두 형식 정의로 검사해 어긋나면 `contractViolations`에 적고 400 `INVALID_REQUEST`로 답한다. `eventSeq`가 "마지막으로 받은 번호+1"로 시작하지 않는 새 보고는 받지 않고 `ackedEventSeq`만 답한다. 등록은 `agent-1`, `agent-2`… 와 48자 토큰을 발급한다.
  - `final class TestCertificate { static TestCertificate create(Path dir) throws Exception; SSLContext serverContext(); Path pem(); }` — `keytool -genkeypair -alias mock -keyalg EC -dname CN=localhost -ext san=dns:localhost,ip:127.0.0.1 -storetype PKCS12`로 만들고 `-exportcert -rfc`로 PEM을 낸다. JVM당 한 번만 만든다(`static shared()`).

- [ ] **Step 1: 실패하는 시험을 쓴다**
  - `MockServerTest`(JDK `HttpClient`로 직접 호출): `registerIssuesIdAndToken`, `wrongEnrollmentKeyIs403`, `pollHoldsUntilInstructionArrives`(`waitSeconds` 5로 건 뒤 200 ms 뒤 `enqueue` → 1초 안에 응답, 지시 1건), `newPollEndsThePreviousOne`, `pollResendsUntilCursorMoves`, `eventsAreDeduplicatedAndAcked`, `invalidRequestIsRecordedAsViolation`(`worker: "BROKEN"` → 400, `contractViolations` 1건), `wrongTokenIs401`.
  - `ServerClientTest`: `registerReturnsIdentity`, `pollSendsBearerTokenAndReturnsInstructions`, `eventsReturnsAck`, `scenarioListAndFetchRoundTrip`(받은 바이트의 sha256이 `addScenario`가 준 값과 같다), `missingScenarioIsEmpty`, `oversizeScenarioIsRejectedWithoutReadingAll`(300 KiB 파일 → `ServerException` code `TOO_LARGE`), `revokedTokenIsReported`(`tokenRevoked()` 참), `machineMismatchIsReported`, `malformedResponseIsAFailedRequest`(`malformedResponses(true)` → `ServerException`, status 200), `droppedConnectionIsStatusZero`, `untrustedCertificateFails`(`TrustedCertificates.fromPem(null)`로 만든 클라이언트는 모의 서버에 붙지 못한다), `exceptionTextHasNoToken`.
- [ ] **Step 2: 실패 확인** — `mvn -q test -Dtest='MockServerTest,ServerClientTest'` → 컴파일 오류.
- [ ] **Step 3: `MockServer`, `TestCertificate` 구현** — `HttpsServer` + 캐시 스레드 풀. 상태는 `synchronized` 하나로 보호하고 대기는 `wait/notifyAll`.
- [ ] **Step 4: `ServerClient`, `TrustedCertificates`, `ServerException` 구현** — `HttpClient.newBuilder().version(HTTP_1_1).sslContext(tls).connectTimeout(10 s)`. 시나리오는 `BodyHandlers.ofInputStream()`으로 받아 256 KiB+1바이트에서 멈춘다.
- [ ] **Step 5: 통과 확인** — 같은 명령 → 통과.
- [ ] **Step 6: 커밋** — `Add the mock server and the server client`

### Task 3: `AgentCore` 보강과 시나리오 동기화

**Files:**
- Modify: `src/main/java/dev/desktop/supervisor/AgentCore.java`, `WorkerPort.java`, `src/test/java/dev/desktop/supervisor/FakeWorker.java`
- Create: `src/main/java/dev/desktop/supervisor/ScenarioSync.java`
- Test: `AgentCoreTest.java`(추가), `src/test/java/dev/desktop/supervisor/ScenarioSyncTest.java`

**Interfaces:**
- Consumes: `ServerClient`, `MockServer`(Task 2), `ScenarioStore`, `AgentCore`(B1).
- Produces:
  - `AgentCore.onChange(Runnable listener)` — 기록 한 줄이 확정될 때마다 잠금 안에서 부른다. 듣는 쪽은 신호만 주고 바로 돌아와야 한다. 여러 개 등록할 수 있다.
  - `AgentCore.resetIdentity(String)` 변경 — 대기 중인 실행을 `CANCELED`(`AGENT_BLOCKED`)로 끝내는 기록을 같은 줄의 앞에 넣는다(옛 신원으로 받은 실행을 새 신원으로 시작하지 않는다).
  - `AgentCore.pollState()` → `"BLOCKED"`(`blocked()`), `"RUNNING"`(실행 중), 그 밖에 `"IDLE"`.
  - `WorkerPort.status()` — `default String status() { return "STOPPED"; }`. `FakeWorker`는 `"UP"`.
  - `final class ScenarioSync implements ScenarioFetcher { ScenarioSync(ServerClient client, Supplier<Identity> identity, ScenarioStore store, AgentCore core); boolean sync(); Optional<byte[]> fetch(String scenarioId, int version) throws IOException; }` — `sync()`는 목록을 받아 보관함에 없거나 지문이 다른 것만 받고, 지문이 맞을 때만 저장하고 `core.scenarioSynced`를 부르고, 목록에 없는 파일을 지운다. 하나라도 실패하면 false(받은 것은 유지, 지우기는 목록을 받았을 때만 한다). `fetch`는 `ServerException`을 `IOException`으로 바꾼다. 신원이 없으면 `sync`는 false, `fetch`는 `IOException`.

- [ ] **Step 1: 실패하는 시험을 쓴다**
  - `AgentCoreTest`: `listenerRunsAfterEachCommittedLine`(지시 2건 → 2번 이상 불림, 기록이 없는 호출에는 안 불림), `resetIdentityCancelsQueuedRuns`(대기 2건 → 재설정 뒤 `queuedRunIds()` 비고, 재시작해도 비어 있고, 그 `runId`를 다시 받으면 `DUPLICATE_RUN`), `pollStateFollowsTheCore`.
  - `ScenarioSyncTest`: `downloadsMissingAndReportsThem`(서버에 2개 → `store.list()` 2개, `scenarioSynced` 보고 2건), `skipsWhatIsAlreadyStored`(다시 `sync` → 보고 0건 추가), `removesWhatTheServerNoLongerLists`, `hashMismatchIsNotStored`(목록의 지문과 다른 바이트를 주는 서버 → 저장 안 됨, false), `serverDownReturnsFalseAndKeepsTheStore`, `fetchReturnsBytesOrEmpty`.
- [ ] **Step 2: 실패 확인** — `mvn -q test -Dtest='AgentCoreTest,ScenarioSyncTest'`.
- [ ] **Step 3: 구현.**
- [ ] **Step 4: 통과 확인** — `mvn -q test -Dtest='AgentCore*Test,ScenarioSyncTest,StepRunnerTest'`.
- [ ] **Step 5: 커밋** — `Add scenario sync and core hooks for the server loops`

### Task 4: `PollLoop`과 `EventSender`

**Files:**
- Create: `src/main/java/dev/desktop/supervisor/PollLoop.java`, `EventSender.java`, `Backoff.java`, `Session.java`
- Test: `src/test/java/dev/desktop/supervisor/BackoffTest.java`, `PollLoopTest.java`, `EventSenderTest.java`

**Interfaces:**
- Consumes: Task 1~3 전부.
- Produces:
  - `final class Backoff { long nextDelayMs(); void reset(); }` — 1000, 2000, 4000 … 30000에서 멈춘다.
  - `final class Session { Session(AgentCore core, IdentityStore identities, ServerClient client, Config config, MachineInfoSource machine); Identity identityOrNull(); Identity ensureRegistered() throws InterruptedException; void onTokenRevoked() throws InterruptedException; void stop(); }`
    - 생성자에서 설계 5.3의 4번을 한다: `identity.json`의 `agentId`와 `core.agentId()`가 둘 다 있고 같을 때만 그 신원을 쓴다. 한쪽만 있거나 다르면 `core.resetIdentity(null)`(기록에 신원이 있었을 때)과 `identities.delete()`를 한다.
    - `ensureRegistered`: 신원이 없으면 성공할 때까지 `Backoff`로 등록을 되풀이한다. 성공하면 `identities.write` → `core.recordIdentity` 순서로 한다.
    - `onTokenRevoked`: `core.setBlocked(true)` → 실행 중인 실행이 끝날 때까지 기다림(250 ms 간격) → `core.resetIdentity(null)` → `identities.delete()` → 신원을 비운다. 다음 `ensureRegistered`가 다시 등록한다.
    - 기록이 손상됐거나(`core.corrupt()`) 쓰기에 실패한 상태(`core.journalFailed()`)에서는 등록·재설정 기록을 쓰지 못한다. 이때 신원 파일이 있으면 그대로 쓰고, 없으면 등록하지 않고 기다린다.
  - `final class PollLoop implements Runnable { PollLoop(AgentCore core, Session session, ServerClient client, MachineInfoSource machine, WorkerPort worker, int waitSeconds); }` — 한 바퀴: `session.ensureRegistered()` → 요청 본문(`machine`, `agentVersion`, `state` = `core.pollState()`, `worker` = `worker.status()`, `currentRunId`(없으면 null), `queuedRunIds`, `instructionCursor`, `waitSeconds`) → `client.poll`. 200이면 `core.setBlocked(false)`(손상 상태가 아니면), `core.onAssignment`, `core.onInstructions`, `Backoff.reset()`. 409 `MACHINE_MISMATCH`면 `core.setBlocked(true)` 뒤 `Backoff`. 401 `TOKEN_REVOKED`면 `session.onTokenRevoked()`. 그 밖의 실패는 `Backoff`. `UncheckedIOException`(기록 쓰기 실패)은 로그만 남기고 계속 돈다(이후 `BLOCKED`로 보고된다).
  - `final class EventSender implements Runnable { EventSender(AgentCore core, Session session, ServerClient client); void wake(); }` — `core.pendingEvents(256)`이 있으면 보낸다. 응답의 `ackedEventSeq`로 `core.onEventsAcked`, `instructions`로 `core.onInstructions`. 보낼 것이 없으면 `wake()`나 5초를 기다리고, 5초가 지났는데 실행 중이면 빈 요청을 보낸다. 실패하면 `Backoff`. 신원이 없거나 기록이 손상·쓰기 실패 상태면 보내지 않는다. 401은 `Backoff`만 한다(재등록은 `PollLoop`이 한다).

- [ ] **Step 1: 실패하는 시험을 쓴다** (모의 서버 사용. 각 시험은 스레드를 직접 띄우고 `finally`에서 인터럽트한다. `awaitEvent`/폴링 헬퍼로 기다린다.)
  - `BackoffTest`: `doublesUpTo30Seconds`, `resetGoesBackToOneSecond`.
  - `PollLoopTest`: `registersThenPolls`(신원 파일이 생기고 `core.agentId()`가 같다), `deliversInstructionsAndAdvancesCursor`(지시 3건 → 다음 대기 요청의 `instructionCursor` 3), `duplicateDeliveryRunsOnce`(같은 지시가 실린 응답을 두 번 받아도 `runStateChanged QUEUED`는 1건 — 합격 기준 6의 일부), `assignmentChangeIsApplied`, `machineMismatchBlocksAndRecovers`(409 → 대기 요청 `state: BLOCKED`, 대기 실행 `CANCELED`(`AGENT_BLOCKED`); 해제 → `IDLE`), `revokedTokenReRegisters`(`revoke` → 새 `agentId`로 대기 요청, 커서 0), `identityFileWithoutJournalIdentityReRegisters`(신원 파일만 있는 상태 디렉터리 → 새로 등록), `pollRequestIsSchemaValid`(`contractViolations()` 비어 있음), `retriesAfterServerPause`(`pause` 1.5초 → `resume` 뒤 대기 요청이 다시 온다).
  - `EventSenderTest`: `sendsPendingEventsInOrder`, `eventsAreResentUntilAcked`(`skipAcks(true)`로 받게 한 뒤 끄면 서버에 중복 없이 한 번씩, Agent의 `pendingEvents`는 비워짐), `droppedResponseIsRetried`(`dropConnections`), `instructionsInTheEventsResponseAreHandled`, `sendsNothingWithoutIdentity`.
- [ ] **Step 2: 실패 확인** — `mvn -q test -Dtest='BackoffTest,PollLoopTest,EventSenderTest'`.
- [ ] **Step 3: 구현.**
- [ ] **Step 4: 통과 확인.**
- [ ] **Step 5: 커밋** — `Add the poll loop, the event sender and identity handling`

### Task 5: `RunLoop`과 `Supervisor`

**Files:**
- Create: `src/main/java/dev/desktop/supervisor/RunLoop.java`, `Supervisor.java`
- Create(시험): `src/test/java/dev/desktop/supervisor/SupervisorFixture.java`
- Test: `src/test/java/dev/desktop/supervisor/RunLoopTest.java`, `SupervisorTest.java`

**Interfaces:**
- Consumes: Task 1~4, `Preflight`, `StepRunner`, `ScenarioStore`(B1).
- Produces:
  - `final class RunLoop implements Runnable { RunLoop(AgentCore core, ScenarioStore store, ScenarioSync sync, WorkerPort worker, ProcessTable processes, ScreenLockProbe lock, Clock clock, Sleeper sleeper); void wake(); }` — 한 바퀴:
    1. 기록이 손상·쓰기 실패 상태면 아무것도 하지 않고 기다린다.
    2. 실행 중이 아니고 `core.syncRequested()`면 `core.syncDone()` 뒤 `sync.sync()`. 실패하면 30초 뒤에 다시 한다.
    3. `core.peekNext()`가 있으면 `Preflight.check(run, core.assignment(), store, lock, sync)`. `Preflight.Failed`면 `core.failBeforeStart`. `IOException`이면 `FAILED`(`SCENARIO_UNAVAILABLE`). 통과하면 `core.startRun`이 참일 때만 `new StepRunner(...).run(runId, plan)`.
    4. 3에서 `RuntimeException`이 나고 기록이 쓸 수 있는 상태면, 그 실행이 아직 대기 중이면 `failBeforeStart`(`INTERNAL_ERROR`), 실행 중이면 `finishRun(UNKNOWN, INTERNAL_ERROR)`로 닫고 계속 돈다.
    5. 할 일이 없으면 `wake()`나 1초를 기다린다.
  - `final class Supervisor implements Closeable { Supervisor(Config config, SSLContext tls, MachineInfoSource machine, WorkerPort worker, ProcessTable processes, ScreenLockProbe lock, Clock clock); void start() throws IOException; AgentCore core(); void close(); }` — `start`: `AgentCore.open(stateDir)` → `compactIfLarge()` → `Session`, `ScenarioSync`, 세 스레드(이름 `poll`, `events`, `run`, 데몬)를 띄우고 `core.onChange`로 `EventSender`와 `RunLoop`을 깨운다. `close`: 세 스레드를 인터럽트하고 2초까지 기다린 뒤 `core.close()`. 실행 중인 실행을 끝내는 기록은 쓰지 않는다(강제 종료와 같은 상태로 남긴다).
  - `SupervisorFixture`(시험): 임시 상태 디렉터리, `MockServer`, `FakeWorker`, `FakeProcessTable`, 등록 키 파일, `Config`를 만들고 `start()`/`restart()`/`close()`를 준다. `valid/scenario/recipe-load.json`을 서버에 올리고 `FakeWorker`에 그 시나리오가 요구하는 창과 요소를 만든다.

- [ ] **Step 1: 실패하는 시험을 쓴다**
  - `RunLoopTest`(서버 없이 `ScenarioSync` 자리에 가짜 `ScenarioFetcher`를 쓸 수 있게 생성자가 `ScenarioFetcher`와 `BooleanSupplier syncNow`를 받는 패키지 전용 생성자를 둔다): `runsQueuedRunsInOrder`, `preflightFailureFailsWithoutSteps`, `canceledWhileCheckingIsNotStarted`, `syncRunsBetweenRunsNotDuringOne`, `unexpectedFailureClosesTheRunAsUnknown`(`FakeWorker.onRead`에서 `IllegalStateException` → 그 실행 `UNKNOWN`(`INTERNAL_ERROR`), 다음 실행은 정상), `journalFailureStopsRunning`.
  - `SupervisorTest`(모의 서버 + 가짜 워커, 끝에서 끝):
    - `runsAScenarioEndToEnd` — 지시 → 서버에 `QUEUED`, `RUNNING`, 단계 보고, `SUCCEEDED`가 순서대로. `contractViolations()` 비어 있음.
    - `stopRunStopsBetweenSteps`.
    - `reportsSurviveAServerOutage`(합격 기준 5) — 실행 2건을 넣고 첫 `RUNNING` 보고 뒤 `pause()`, 두 실행이 로컬에서 끝난 뒤 `resume()` → 서버의 보고가 `eventSeq` 1부터 빠짐없이, 중복 없이 이어진다.
    - `repeatedInstructionRunsOnce`(합격 기준 6) — 서버가 같은 지시를 계속 다시 보내게 만든다(`skipCursor(true)`: 요청의 커서를 무시하고 처음부터 다시 싣는다 — `MockServer`에 더한다). `FakeWorker.acts()`의 조작 요청 수가 한 번 실행한 수와 같다.
    - `killedSupervisorReportsOnce`(합격 기준 4) — 자식 JVM(`SupervisorChild`, 시험 소스의 `main`: 인자로 받은 서버 URL·PEM·상태 디렉터리로 `Supervisor`를 띄우고, `FakeWorker`가 조작 요청에서 영원히 멈춘다)을 띄워 실행 3건을 넣는다. 첫 실행의 `stepStarted`가 서버에 온 뒤 `destroyForcibly()`. 같은 상태 디렉터리로 시험 JVM 안에서 `Supervisor`를 다시 띄운다(멈추지 않는 `FakeWorker`). 기대: 첫 실행은 `UNKNOWN`(`AGENT_RESTARTED`) 보고가 정확히 1건, 나머지 둘은 `SUCCEEDED`, 어떤 `runId`도 `RUNNING` 보고가 두 번 없다.
    - `deliveryIsUnderOneSecond`(합격 기준 8) — `cancelRun`(없는 `runId`) 지시 100건을 하나씩 넣고 각각 `deliveryMillis(seq)`를 잰다. 가장 느린 값 < 1000. 값을 표준 출력에 적는다.
- [ ] **Step 2: 실패 확인** — `mvn -q test -Dtest='RunLoopTest,SupervisorTest'`.
- [ ] **Step 3: 구현.**
- [ ] **Step 4: 통과 확인** — 같은 명령. `SupervisorTest`를 5번 되풀이해 흔들리지 않는지 본다.
- [ ] **Step 5: 커밋** — `Add the run loop and the supervisor`

### Task 6: 신원·장애 시나리오, `Main`, 모의 서버 명령줄, 문서

**Files:**
- Create: `src/main/java/dev/desktop/supervisor/Main.java`, `NoWorker.java`, `SupervisorLog.java`
- Create(시험 소스): `src/test/java/dev/desktop/mockserver/MockServerCli.java`
- Modify: `pom.xml`(모의 서버 JAR), `docs/superpowers/specs/2026-12-04-agent-execution-layer-design.md`(측정값, 상태 줄), `docs/ARCHITECTURE.md` 또는 `README`의 실행 방법 한 단락
- Test: `SupervisorTest.java`(추가), `src/test/java/dev/desktop/supervisor/MainTest.java`

**Interfaces:**
- Consumes: 전부.
- Produces:
  - `Main.main(String[] args)` — `--config <파일>`. 순서: 설정 읽기(실패하면 종료 코드 2, 표준 오류에 한 줄) → `stateDir/lock`을 `FileChannel.tryLock`(못 잡으면 종료 코드 3) → `SupervisorLog.install(stateDir/logs)`(`java.util.logging.FileHandler`, `supervisor-%g.log`, 5 MiB × 5) → `Supervisor`를 `NoWorker`, 빈 `ProcessTable`, "잠기지 않음" 확인기로 띄운다 → 종료 신호까지 기다린다(종료 훅에서 `close`). `static int run(String[] args, CountDownLatch stop)`으로 시험할 수 있게 한다.
  - `final class NoWorker implements WorkerPort` — 모든 호출이 `WorkerFailure("WORKER_UNAVAILABLE", false)`. `status()`는 `"STOPPED"`. B3에서 `WorkerManager`로 바꾼다.
  - `MockServerCli.main` — `--port <n> --dir <인증서를 둘 디렉터리> --enrollment-key <키>`. 시작하면 URL과 PEM 경로를 출력하고 표준 입력에서 한 줄씩 명령을 받는다: `assign <agentId> <equipmentId> <model> <role>`, `scenario <파일>`, `run <agentId> <scenarioId> <version> [이름=값 …]`(runId를 만들어 출력), `stop <agentId> <runId>`, `cancel <agentId> <runId>`, `sync <agentId>`, `events <agentId>`, `agents`, `fault <delay ms|drop on/off|revoke agentId|mismatch agentId on/off|skip-acks on/off>`, `quit`.
  - `pom.xml`: `maven-jar-plugin` 실행 하나를 더해 `target/test-classes`의 `dev/desktop/mockserver/**`만 `target/mock-server.jar`로 묶는다(`package` 단계). 실행은 `java -cp target/desktop-agent.jar:target/mock-server.jar dev.desktop.mockserver.MockServerCli …`.

- [ ] **Step 1: 실패하는 시험을 쓴다**
  - `SupervisorTest` 추가: `revokedTokenWaitsForTheRunningRun`(실행 도중 `revoke` → 그 실행은 끝까지 가서 로컬 기록에 `SUCCEEDED`, 대기 실행은 `CANCELED`(`AGENT_BLOCKED`), 그 뒤 새 `agentId`로 대기 요청이 온다. 새 Agent로는 옛 보고가 오지 않는다), `corruptJournalOnlyPolls`(기록 파일 중간 줄을 깨뜨린 상태 디렉터리로 시작 → 대기 요청은 `state: BLOCKED`로 오고, 지시를 넣어도 커서가 오르지 않고 보고 요청이 한 건도 없다), `assignmentChangeCancelsQueuedAndResyncs`.
  - `MainTest`: `missingConfigExitsWith2`, `secondInstanceExitsWith3`(같은 상태 디렉터리로 두 번째 `run` → 3), `startsPollsAndStops`(모의 서버에 대기 요청이 오고, 래치를 풀면 0으로 끝난다. 인증서는 `serverCertFile`로 준다), `runWithoutWorkerFailsWithWorkerUnavailable`.
- [ ] **Step 2: 실패 확인** — `mvn -q test -Dtest='SupervisorTest,MainTest'`.
- [ ] **Step 3: 구현.**
- [ ] **Step 4: 통과 확인** — 같은 명령, 그다음 `mvn -q verify`.
- [ ] **Step 5: 손으로 한 번 돌려 본다** — `mock-server.jar`를 띄우고 `Main`을 붙여 `assign`, `scenario`, `run`을 넣는다. 기대: `events`에 `QUEUED` → `FAILED`(`WORKER_UNAVAILABLE`). 이때 감독 프로세스의 메모리(`/proc/<pid>/status`의 `VmRSS`)와 `desktop-agent.jar`의 크기를 잰다.
- [ ] **Step 6: 문서** — 설계 문서 7.3에 잰 값(JAR 크기, 감독 프로세스 메모리)을, 13절 아래에 합격 기준 8의 측정값을 적는다. 상태 줄을 "B1·B2 구현 완료, B3 남음"으로 바꾼다. 실행 방법(설정 파일, `Main`, 모의 서버 명령)을 `docs/ARCHITECTURE.md`에서 가리키는 짧은 절로 적는다.
- [ ] **Step 7: 커밋** — `Add the supervisor entry point and the mock server command line`
