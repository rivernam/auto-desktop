# 서버–Agent 계약 (4단계 A) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 운영 서버와 설비 PC Agent 사이의 계약을 문서, JSON Schema, 예시 파일, 그리고 예시를 Schema로 검증하는 자동 시험으로 만든다.

**Architecture:** 실행 코드는 없다. `contract/schemas/`의 JSON Schema(2020-12)가 형식의 기준이고, `contract/examples/`의 유효·무효 예시가 그 기준을 고정한다. 기존 Maven 빌드의 JUnit 시험 하나가 예시 디렉터리를 순회하며 Schema로 검증하고, 계약 문서의 JSON 예시가 예시 파일과 같은지도 확인한다.

**Tech Stack:** JSON Schema Draft 2020-12, `com.networknt:json-schema-validator:1.5.9`(test scope), JUnit Jupiter 5.13.4, Jackson 2.20.1, Java 11, Maven 3.9.

**Spec:** `docs/superpowers/specs/2026-12-03-server-agent-contract-design.md`. 각 작업을 시작하기 전에 해당 절을 읽는다. 이 계획은 설계의 규칙을 다시 적지 않고 절 번호로 가리킨다.

## Global Constraints

- Java 컴파일 대상은 11이다(`maven.compiler.release` 11). `var`는 쓸 수 있고 record, text block, switch 식은 쓸 수 없다.
- 새 의존성은 `com.networknt:json-schema-validator:1.5.9` 하나이고 `<scope>test</scope>`다. 배포 JAR(`target/desktop-agent.jar`)에 들어가면 안 된다.
- 기존 소스(`src/main`, `native`, `shared`, `legacy`, `workers`)는 수정하지 않는다.
- 모든 Schema는 `"$schema": "https://json-schema.org/draft/2020-12/schema"`를 쓰고 `"$id"`는 `https://auto-desktop.invalid/contract/<파일 이름>`이다.
- 모든 객체 Schema는 정의되지 않은 필드를 거부한다(`additionalProperties: false` 또는 `unevaluatedProperties: false`).
- 단계 종류와 지시 종류의 분기는 `if`/`then`으로 쓴다. `oneOf`는 쓰지 않는다. 무효 예시의 오류 위치가 한 곳으로 모이게 하기 위해서다.
- Schema는 `format` 키워드에 기대지 않는다. 형식 제한은 `pattern`으로 쓴다.
- 파일은 UTF-8, BOM 없음, 줄 끝 LF다. JSON 예시는 2칸 들여쓰기다.
- 문서(`docs/`, `contract/**/README.md`)는 한국어로 쓴다. 커밋 메시지는 기존 기록처럼 영어 명령형 한 줄이다.
- 문서 문장은 기존 `docs/API.md`의 문체(평서문 "~다")를 따른다.
- 커밋에는 모델 이름을 적지 않는다.

## Review Focus

설계가 암시하지만 기본 예시로는 걸리지 않는 입력이다. 각 줄의 시험은 괄호 안 작업의 무효·유효 예시로 들어간다.

1. 치환 자리가 허용되지 않은 위치에 있는 시나리오(`target.process`에 `{{name}}`). 형식 검사에서 거부돼야 한다. (작업 2)
2. 빈 Locator(`"element": {}`)와 `critical: true`인데 `pre`가 빈 배열인 단계. 둘 다 거부돼야 한다. (작업 2)
3. 한글 이름과 한글 Locator 값이 있는 시나리오, 실행 값 선언이 없는 시나리오. 통과해야 한다. (작업 2)
4. 대문자 16진수 `sha256`, 문자열로 적은 `seq`, 0인 `version`. 거부돼야 한다. (작업 3)
5. 예시 디렉터리 이름 오타나 README 표에 없는 무효 예시. 조용히 건너뛰지 않고 시험이 실패해야 한다. (작업 1)

---

## File Structure

| 경로 | 책임 |
|---|---|
| `pom.xml` | test 의존성 하나 추가 |
| `src/test/java/dev/desktop/contract/ContractExamplesTest.java` | 예시 디렉터리를 순회해 Schema로 검증하는 유일한 시험 클래스 |
| `src/test/java/dev/desktop/contract/ContractDocTest.java` | 계약 문서의 JSON 예시가 유효 예시 파일과 같은지 확인 |
| `contract/README.md` | 디렉터리 규칙 설명 |
| `contract/schemas/common.schema.json` | 여러 Schema가 함께 쓰는 `$defs`(식별자, 시각, 오류, machine) |
| `contract/schemas/scenario.schema.json` | 시나리오 형식 |
| `contract/schemas/instruction.schema.json` | 지시 한 건 |
| `contract/schemas/register.schema.json` | `$defs/request`, `$defs/response` |
| `contract/schemas/poll.schema.json` | `$defs/request`, `$defs/response` |
| `contract/schemas/events.schema.json` | `$defs/request`, `$defs/response`, `$defs/event` |
| `contract/schemas/scenario-list.schema.json` | 시나리오 목록 응답 |
| `contract/schemas/error.schema.json` | HTTP 오류 응답 |
| `contract/examples/valid/<대상>/*.json` | 유효 예시 |
| `contract/examples/invalid/<대상>/*.json`, `contract/examples/invalid/README.md` | 무효 예시와 거부 이유 표 |
| `contract/examples/invalid-semantic/scenario/*.json`, `.../README.md` | Schema는 통과하지만 의미 검사로 거부해야 하는 시나리오 |
| `docs/SERVER-AGENT-CONTRACT.md` | 계약 문서 |
| `README.md`, `docs/ARCHITECTURE.md` | 계약 문서 링크 |

**예시 디렉터리 이름 규칙(`<대상>`):** `scenario`처럼 점이 없으면 `contract/schemas/<대상>.schema.json`의 루트로 검증한다. `poll.request`처럼 점이 있으면 `contract/schemas/poll.schema.json#/$defs/request`로 검증한다. 허용되는 대상은 `scenario`, `instruction`, `register.request`, `register.response`, `poll.request`, `poll.response`, `events.request`, `events.response`, `scenario-list`, `error`의 10개다.

---

### Task 1: 검증 시험 틀과 공통 정의

**Files:**
- Modify: `pom.xml` (dependencies에 한 항목 추가)
- Create: `src/test/java/dev/desktop/contract/ContractExamplesTest.java`
- Create: `contract/README.md`
- Create: `contract/schemas/common.schema.json`
- Create: `contract/schemas/error.schema.json`
- Create: `contract/examples/valid/error/token-revoked.json`
- Create: `contract/examples/invalid/error/lowercase-code.json`
- Create: `contract/examples/invalid/README.md`
- Create: `contract/examples/invalid-semantic/README.md` (표 머리만)

**Interfaces:**
- Produces:
  - 시험 클래스 `dev.desktop.contract.ContractExamplesTest`. 패키지 전용 정적 메서드 `static JsonSchema schemaFor(String target)`와 `static Path contractRoot()`를 둔다. 작업 4의 `ContractDocTest`가 `contractRoot()`를 쓴다.
  - `common.schema.json`의 `$defs`: `code`, `message`, `utcTime`, `sha256`, `agentId`, `runId`, `scenarioId`, `scenarioVersion`, `equipmentId`, `equipmentModel`, `pcRole`, `machine`, `error`. 뒤 작업의 Schema는 `common.schema.json#/$defs/<이름>`으로 참조한다.
  - `contract/examples/invalid/README.md`의 표 형식. 뒤 작업이 행을 추가한다.

`common.schema.json`의 `$defs` 값:

| 이름 | 규칙 |
|---|---|
| `code` | string, `^[A-Z][A-Z0-9_]{0,63}$` |
| `message` | string, 0~512자 |
| `utcTime` | string, `^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(\.[0-9]{1,9})?Z$` |
| `sha256` | string, `^[0-9a-f]{64}$` |
| `agentId`, `runId` | string, `^[A-Za-z0-9_-]{1,64}$` |
| `scenarioId` | string, `^[a-z0-9-]{1,64}$` |
| `scenarioVersion` | integer, 1 이상 |
| `equipmentId`, `equipmentModel` | string, `^[A-Za-z0-9._-]{1,64}$` |
| `pcRole` | string, `^[A-Z0-9_]{1,32}$` |
| `machine` | object. 필수 `machineGuid`(1~64자), `macAddresses`(1~16개, 중복 없음, 각 `^[0-9A-F]{2}(-[0-9A-F]{2}){5}$`), `ipAddresses`(1~32개, 중복 없음, 각 1~45자), `hostname`(1~255자). 선택 `os`(1~128자) |
| `error` | object. 필수 `code`, `message` |

`error.schema.json`은 `{"error": <common error>}` 하나만 허용한다.

- [ ] **Step 1: 의존성 추가**

`pom.xml`의 `junit-jupiter` 의존성 아래에 추가한다.

```xml
    <dependency>
      <groupId>com.networknt</groupId>
      <artifactId>json-schema-validator</artifactId>
      <version>1.5.9</version>
      <scope>test</scope>
    </dependency>
```

- [ ] **Step 2: 실패하는 시험 작성**

`ContractExamplesTest`에 `@TestFactory` 세 개와 `@Test` 두 개를 둔다. 예시 파일마다 `DynamicTest` 하나를 만들고 표시 이름은 `contract/`부터의 상대 경로다.

```java
// 허용 대상. 이 순서와 내용 그대로.
static final List<String> TARGETS = List.of("scenario", "instruction", "register.request",
        "register.response", "poll.request", "poll.response", "events.request",
        "events.response", "scenario-list", "error");

@TestFactory Stream<DynamicTest> validExamplesPass()
// contract/examples/valid/<target>/*.json 마다: schemaFor(target).validate(node) 가 비어 있다.

@TestFactory Stream<DynamicTest> invalidExamplesFailForTheListedReason()
// contract/examples/invalid/<target>/*.json 마다:
//  1) README 표에 "<target>/<file>" 행이 있다. 없으면 fail("README에 없는 무효 예시: ...").
//  2) 오류 집합이 비어 있지 않다.
//  3) 오류 가운데 getInstanceLocation().toString() 이 표의 "위치"와 같고
//     getType() 이 표의 "키워드"와 같은 것이 하나 이상 있다.
//     실패 메시지에는 실제 오류 전부의 (위치, 키워드)를 싣는다.

@TestFactory Stream<DynamicTest> semanticExamplesPassTheSchema()
// contract/examples/invalid-semantic/scenario/*.json 마다: Schema 검증은 통과한다.

@Test void exampleDirectoriesUseKnownTargets()
// valid/, invalid/ 바로 아래의 디렉터리 이름이 모두 TARGETS 에 있다.
// invalid-semantic/ 바로 아래의 디렉터리는 "scenario" 뿐이다.

@Test void everyReadmeRowNamesAnExistingFile()
// invalid/README.md 와 invalid-semantic/README.md 표의 모든 "파일" 값에 해당하는 파일이 있다.
```

`contractRoot()`는 `Path.of("contract").toAbsolutePath()`다(Surefire의 작업 디렉터리는 프로젝트 루트다). README 표는 `|`로 시작하는 줄 가운데 머리 줄과 구분 줄(`|---`)을 뺀 행이고, 첫 세 칸이 `파일`, `위치`, `키워드`다. 칸 값의 앞뒤 공백과 백틱을 떼고 읽는다. 위치가 문서 루트면 표에는 `$`라고 적는다(networknt의 루트 위치 표기).

- [ ] **Step 3: 실패 확인**

Run: `mvn -q test -Dtest=ContractExamplesTest`
Expected: FAIL. `contract/` 디렉터리가 없어 `NoSuchFileException` 또는 컴파일 오류.

- [ ] **Step 4: `schemaFor(String target)` 구현**

`JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012, builder -> builder.schemaMappers(m -> m.mapPrefix("https://auto-desktop.invalid/contract/", contractRoot().resolve("schemas").toUri().toString())))`로 공장을 한 번 만든다. `target`에 점이 없으면 `$id` `https://auto-desktop.invalid/contract/<target>.schema.json`을, 점이 있으면 `.../<앞>.schema.json#/$defs/<뒤>`를 `factory.getSchema(SchemaLocation.of(...))`로 얻는다. `TARGETS`에 없는 이름이면 `IllegalArgumentException`이다.

- [ ] **Step 5: 공통 Schema, 오류 Schema, 예시, README 작성**

위 표대로 `common.schema.json`과 `error.schema.json`을 쓴다.

`contract/examples/valid/error/token-revoked.json`:

```json
{
  "error": {"code": "TOKEN_REVOKED", "message": "The agent token was revoked."}
}
```

`contract/examples/invalid/error/lowercase-code.json`은 위와 같되 `code`가 `"token_revoked"`다.

`contract/examples/invalid/README.md`:

```markdown
# 형식 정의로 거부되는 예시

각 파일은 아래 표의 규칙 하나를 어긴다. 시험은 표의 위치와 키워드에서 오류가 나는지 확인한다.

| 파일 | 위치 | 키워드 | 어긴 규칙 |
|---|---|---|---|
| `error/lowercase-code.json` | `$.error.code` | `pattern` | 오류 코드는 대문자, 숫자, 밑줄이다 |
```

`contract/examples/invalid-semantic/README.md`는 제목, "형식 정의는 통과하지만 Agent의 의미 검사가 거부해야 하는 시나리오다. B의 검증기가 이 묶음을 시험에 쓴다." 한 문장, 그리고 `| 파일 | 어긴 규칙 | 기대 코드 |` 머리만 있는 표다.

`contract/README.md`에는 디렉터리 구성, 위의 예시 디렉터리 이름 규칙, `mvn -q test -Dtest='Contract*Test'` 실행 방법을 적는다.

- [ ] **Step 6: 통과 확인**

Run: `mvn -q test -Dtest=ContractExamplesTest`
Expected: PASS. 동적 시험 2개(유효 1, 무효 1)와 `@Test` 2개.

- [ ] **Step 7: 시험이 잘못된 구성을 잡는지 확인**

`contract/examples/valid/eror/` 디렉터리를 임시로 만들고 시험을 돌려 `exampleDirectoriesUseKnownTargets`가 실패하는지 본다. 이어서 README의 표 행을 임시로 지우고 `invalidExamplesFailForTheListedReason`이 "README에 없는 무효 예시"로 실패하는지 본다. 둘 다 되돌린다.

- [ ] **Step 8: 배포 JAR에 검증 라이브러리가 없는지 확인**

Run: `mvn -q -DskipTests package && unzip -l target/desktop-agent.jar | grep -c networknt`
Expected: `0`

- [ ] **Step 9: Commit**

```bash
git add pom.xml contract src/test/java/dev/desktop/contract
git commit -m "Add the contract schema test harness and shared definitions"
```

---

### Task 2: 시나리오 Schema와 예시

**Files:**
- Create: `contract/schemas/scenario.schema.json`
- Create: `contract/examples/valid/scenario/recipe-load.json`, `alarm-ack.json`, `korean-names.json`
- Create: `contract/examples/invalid/scenario/*.json` (아래 표의 14개)
- Create: `contract/examples/invalid-semantic/scenario/*.json` (아래 표의 3개)
- Modify: `contract/examples/invalid/README.md`, `contract/examples/invalid-semantic/README.md`

**Interfaces:**
- Consumes: 작업 1의 `common.schema.json#/$defs/{scenarioId, scenarioVersion, equipmentModel, pcRole}`, 시험 틀.
- Produces: `scenario.schema.json`. `$defs`로 `locator`, `target`, `condition`, `step`을 둔다(이름 고정. B가 참조한다).

설계 10절을 그대로 옮긴다. 설계에 없어 여기서 정하는 값:

| 필드 | 규칙 |
|---|---|
| `name` | 1~128자 |
| `params` | 객체, 항목 0~32개. 이름 `^[A-Za-z0-9_]{1,32}$`(`propertyNames`). 값은 `type`(const `"string"`), `maxLength`(1~256), 선택 `enum`(1~64개, 중복 없음, 각 1~256자) |
| `target.process` | 1~255자, `^[^\\/{}]+$` (경로 구분자와 중괄호 금지. 치환 자리 금지를 겸한다) |
| `target.window.title` | 1~256자 |
| `target.backend` | enum `UIA`, `JAB`, `MSAA` |
| `locator`(`element`, `scope`) | `name`, `role`, `automationId`, `className`만. `minProperties` 1. 각 값 1~256자 |
| `setValue.value` | 0~4096자 |
| `timeoutMs` | 정수 1~600000 |
| 단계 `id` | `^[a-z0-9-]{1,64}$` |
| `pre` | 조건 1~16개 |
| `post` | 필수 `timeoutMs`, `conditions`(1~16개) |
| `critical` | boolean |

단계별 허용 필드(그 밖의 필드는 거부):

| `do` | 필수 | 선택 |
|---|---|---|
| `click` | `id`, `do`, `target`(`element` 필수), `method`(enum `invoke`, `defaultAction`, `pointer`) | `critical`, `pre`, `post` |
| `setValue` | `id`, `do`, `target`(`element` 필수), `value` | `critical`, `pre`, `post` |
| `waitFor` | `id`, `do`, `condition`, `timeoutMs` | 없음 |
| `check` | `id`, `do`, `condition` | 없음 |

`critical`이 `true`이면 `pre`와 `post`가 필수다. 조건의 `target`에서는 `element`가 선택이다.

- [ ] **Step 1: 예시 작성 (실패하는 시험)**

유효 예시:

- `recipe-load.json`: 설계 10.1의 예시 그대로.
- `alarm-ack.json`: `params` 필드가 없는 시나리오. `pcRole` `SUB`, 단계는 `check` 하나와 `critical`이 없는 `click`(`method` `defaultAction`, `backend` `MSAA`, `scope` 있음) 하나.
- `korean-names.json`: `name`과 창 제목, Locator `name`이 한글이고 `setValue` 단계(`value`에 `{{lot}}`)와 `enum`이 있는 실행 값 선언을 가진 시나리오.

무효 예시. 각각 `recipe-load.json`이나 `alarm-ack.json`에서 한 곳만 바꾼다. README 표에 같은 행을 추가한다.

| 파일 | 위치 | 키워드 | 어긴 규칙 |
|---|---|---|---|
| `scenario/unknown-top-level-field.json` | `$` | `additionalProperties` | 정의되지 않은 필드 |
| `scenario/schema-version-2.json` | `$.schemaVersion` | `const` | `schemaVersion`은 1 |
| `scenario/version-zero.json` | `$.version` | `minimum` | 버전은 1 이상 |
| `scenario/no-steps.json` | `$.steps` | `minItems` | 단계는 1개 이상 |
| `scenario/missing-pc-role.json` | `$` | `required` | `pcRole` 필수 |
| `scenario/click-without-method.json` | `$.steps[1]` | `required` | `click`은 `method` 필수 |
| `scenario/click-unknown-method.json` | `$.steps[1].method` | `enum` | 방법은 세 가지뿐 |
| `scenario/critical-without-pre.json` | `$.steps[4]` | `required` | `critical`이면 `pre` 필수 |
| `scenario/critical-without-post.json` | `$.steps[4]` | `required` | `critical`이면 `post` 필수 |
| `scenario/critical-empty-pre.json` | `$.steps[4].pre` | `minItems` | `pre`는 조건 1개 이상 |
| `scenario/empty-locator.json` | `$.steps[1].target.element` | `minProperties` | Locator는 필드 1개 이상 |
| `scenario/click-without-element.json` | `$.steps[1].target` | `required` | 조작 대상은 요소 필수 |
| `scenario/placeholder-in-process.json` | `$.steps[1].target.process` | `pattern` | 프로세스 이름에는 치환 자리를 쓸 수 없다 |
| `scenario/wait-with-coordinates.json` | `$.steps[2]` | `additionalProperties` | 좌표 등 정의되지 않은 단계 필드(`"x": 10`) |

위치 표기는 networknt가 내는 그대로(`$.steps[1].method` 형식) 적는다. `required`와 `additionalProperties`는 빠지거나 남는 필드의 부모 위치에서 난다. 키워드가 `unevaluatedProperties`로 나오면 Schema를 `additionalProperties`로 고치지 말고 표의 키워드를 실제 값으로 맞춘다.

의미 검사 예시(Schema는 통과). `invalid-semantic/README.md` 표에 추가한다.

| 파일 | 어긴 규칙 | 기대 코드 |
|---|---|---|
| `scenario/duplicate-step-id.json` | 단계 `id`가 시나리오 안에서 유일해야 한다 | `SCENARIO_INVALID` |
| `scenario/undeclared-placeholder.json` | 선언하지 않은 실행 값 `{{missing}}`을 쓴다 | `SCENARIO_INVALID` |
| `scenario/enum-longer-than-max-length.json` | `enum`의 값이 `maxLength`보다 길다 | `SCENARIO_INVALID` |

- [ ] **Step 2: 실패 확인**

Run: `mvn -q test -Dtest=ContractExamplesTest`
Expected: FAIL. `scenario.schema.json`이 없어 `scenario` 대상의 동적 시험이 모두 실패한다.

- [ ] **Step 3: `scenario.schema.json` 작성**

`$defs/step`은 공통 필수(`id`, `do`)와 `do`의 enum을 두고, `allOf` 안에 `do`별 `if`/`then` 네 개와 `critical` `if`/`then` 하나를 둔다. 단계의 필드 폐쇄는 `then`마다 `properties`와 `additionalProperties: false`를 온전히 적는 방식으로 한다(`then` 안에서 `id`, `do`도 다시 나열한다).

- [ ] **Step 4: 통과 확인**

Run: `mvn -q test -Dtest=ContractExamplesTest`
Expected: PASS. `scenario` 대상에서 유효 3, 무효 14, 의미 3.

- [ ] **Step 5: 무효 예시가 한 규칙만 어기는지 확인**

무효 예시마다 바꾼 한 곳을 되돌린 내용이 유효 예시와 같은지 `diff`로 본다(파일마다 바뀐 줄이 한 덩어리여야 한다). 어긋나는 파일은 고친다.

- [ ] **Step 6: Commit**

```bash
git add contract
git commit -m "Define the scenario schema with valid and invalid examples"
```

---

### Task 3: 프로토콜 Schema와 예시

**Files:**
- Create: `contract/schemas/instruction.schema.json`, `register.schema.json`, `poll.schema.json`, `events.schema.json`, `scenario-list.schema.json`
- Create: `contract/examples/valid/{instruction,register.request,register.response,poll.request,poll.response,events.request,events.response,scenario-list}/*.json`
- Create: `contract/examples/invalid/{instruction,register.request,poll.request,poll.response,events.request,scenario-list}/*.json`
- Modify: `contract/examples/invalid/README.md`

**Interfaces:**
- Consumes: 작업 1의 `common.schema.json` `$defs`와 시험 틀.
- Produces: 다섯 Schema. `poll.schema.json#/$defs/response`와 `events.schema.json#/$defs/response`의 `instructions`는 `instruction.schema.json`을 `$ref`한다. `events.schema.json#/$defs/event`는 보고 한 건이다.

설계 7절, 8절, 11절을 옮긴다. 설계에 없어 여기서 정하는 값:

| 필드 | 규칙 |
|---|---|
| `enrollmentKey` | 16~256자 |
| `token` | 32~512자 |
| `agentVersion` | 1~32자 |
| `claimedEquipmentId` | `equipmentId`와 같은 규칙. 선택 |
| register 요청의 `machine` | 공통 `machine`에 더해 `os` 필수 |
| `state` | enum `IDLE`, `RUNNING`, `BLOCKED` |
| `worker` | enum `UP`, `DOWN`, `RESTARTING` |
| `currentRunId` | `runId` 또는 null. 필수 |
| `queuedRunIds` | `runId` 0~64개, 중복 없음 |
| `instructionCursor` | 정수 0 이상 |
| `waitSeconds` | 정수 0~60. 선택 |
| `assignment` | null 또는 `equipmentId`, `equipmentModel`, `pcRole` 모두 필수인 객체. 필수 필드 |
| `instructions` | 지시 0~64개 |
| `serverTime`, `issuedAt`, `time` | `utcTime` |
| `seq`, `eventSeq` | 정수 1 이상 |
| `events` | 보고 0~256개 |
| `ackedEventSeq` | 정수 0 이상 |
| `runScenario.params` | 객체, 항목 0~32개, 이름 `^[A-Za-z0-9_]{1,32}$`, 값 string 1~256자. 필수(값이 없으면 `{}`) |
| `updateAgent` | `version` 1~32자, `url` 1~2048자, `sha256`, `signature` 1~1024자 |
| `index` | 정수 0 이상 (단계의 0부터 센 순번) |
| `elapsedMs` | 정수 0 이상 |
| `outcome` | enum `OK`, `FAILED`, `UNKNOWN` |
| 실행 `state` | enum `QUEUED`, `RUNNING`, `SUCCEEDED`, `FAILED`, `STOPPED`, `UNKNOWN`, `CANCELED`, `REJECTED` |
| `reason` | 필수 `code`, `message`. 선택 `stepId`(`^[a-z0-9-]{1,64}$`) |
| `cause` | enum `INSTRUCTION`, `CRASH`, `UNRESPONSIVE` |
| scenario-list | `{"scenarios": [...]}`. 항목 0~1000개, 각 `scenarioId`, `version`, `sha256` 필수 |

지시의 `type` enum은 `runScenario`, `stopRun`, `cancelRun`, `syncScenarios`, `restartWorker`, `updateAgent`다. 보고의 `type` enum은 `runStateChanged`, `stepStarted`, `stepFinished`, `instructionRejected`, `scenarioSynced`, `workerRestarted`다. 종류별 필수 필드는 설계 7.4와 8절의 표다. 오류 코드 값은 `code` 패턴만 검사하고 enum으로 묶지 않는다(기존 Agent의 오류 코드를 그대로 전달하기 때문이다).

- [ ] **Step 1: 예시 작성 (실패하는 시험)**

유효 예시(대상 디렉터리별):

- `instruction/`: 종류마다 하나씩 6개. `run-scenario.json`의 `scenarioId`, `version`은 `recipe-load`, 3이고 `sha256`은 `contract/examples/valid/scenario/recipe-load.json` 파일의 실제 SHA-256이다(`sha256sum`으로 계산). `params`는 `{"recipe": "RCP-A12"}`다.
- `register.request/`: `direct-pc.json`(IP 하나), `inner-pc-with-claim.json`(`claimedEquipmentId` 있음, IP 둘).
- `register.response/`: `issued.json`.
- `poll.request/`: `idle.json`(`currentRunId` null, 빈 큐, `instructionCursor` 0), `running.json`(실행 하나와 대기 둘).
- `poll.response/`: `unassigned.json`(`assignment` null, 빈 지시), `assigned-with-run.json`(`assignment` 있음, `runScenario` 지시 하나).
- `events.request/`: `run-succeeded.json`(`runStateChanged` QUEUED→RUNNING, `stepStarted`, `stepFinished` OK, `runStateChanged` SUCCEEDED를 `eventSeq` 순서대로), `step-unknown.json`(`stepFinished` UNKNOWN과 `error`, `runStateChanged` UNKNOWN과 `reason.stepId`), `rejections-and-sync.json`(`instructionRejected`, `scenarioSynced`, `workerRestarted`), `empty.json`(빈 배열).
- `events.response/`: `acked.json`(빈 지시), `acked-with-stop.json`(`stopRun` 지시 하나).
- `scenario-list/`: `two-scenarios.json`, `empty.json`.

무효 예시. README 표에 행을 추가한다.

| 파일 | 위치 | 키워드 | 어긴 규칙 |
|---|---|---|---|
| `instruction/unknown-type.json` | `$.type` | `enum` | 정의되지 않은 지시 종류 |
| `instruction/run-without-sha.json` | `$` | `required` | `runScenario`는 `sha256` 필수 |
| `instruction/run-uppercase-sha.json` | `$.sha256` | `pattern` | 지문은 소문자 16진수 |
| `instruction/seq-as-string.json` | `$.seq` | `type` | `seq`는 정수 |
| `instruction/stop-with-extra-field.json` | `$` | `additionalProperties` | `stopRun`에 정의되지 않은 필드 |
| `register.request/short-key.json` | `$.enrollmentKey` | `minLength` | 등록 키는 16자 이상 |
| `register.request/bad-mac.json` | `$.machine.macAddresses[0]` | `pattern` | MAC 형식 |
| `poll.request/wait-too-long.json` | `$.waitSeconds` | `maximum` | 대기는 60초 이하 |
| `poll.request/missing-current-run.json` | `$` | `required` | `currentRunId` 필수(null 가능) |
| `poll.response/assignment-without-pc-role.json` | `$.assignment` | `required` | 지정 정보는 `pcRole` 필수 |
| `events.request/step-finished-without-outcome.json` | `$.events[0]` | `required` | `stepFinished`는 `outcome` 필수 |
| `events.request/unknown-run-state.json` | `$.events[0].state` | `enum` | 정의되지 않은 실행 상태 |
| `events.request/local-time.json` | `$.events[0].time` | `pattern` | 시각은 UTC(`Z`) |
| `scenario-list/version-zero.json` | `$.scenarios[0].version` | `minimum` | 버전은 1 이상 |

- [ ] **Step 2: 실패 확인**

Run: `mvn -q test -Dtest=ContractExamplesTest`
Expected: FAIL. 새 대상의 Schema 파일이 없다.

- [ ] **Step 3: 다섯 Schema 작성**

지시와 보고의 종류별 분기는 작업 2의 단계와 같은 방식(`allOf` 안의 `if`/`then`, `then`마다 필드를 온전히 나열하고 폐쇄)으로 쓴다.

- [ ] **Step 4: 통과 확인**

Run: `mvn -q test -Dtest=ContractExamplesTest`
Expected: PASS. 모든 대상에 유효 예시가 하나 이상 있다.

- [ ] **Step 5: 모든 대상에 유효 예시가 있는지 시험으로 고정**

`ContractExamplesTest`에 추가한다.

```java
@Test void everyTargetHasAValidExample()
// TARGETS 의 각 이름에 대해 contract/examples/valid/<target>/ 에 .json 파일이 하나 이상 있다.
```

Run: `mvn -q test -Dtest=ContractExamplesTest`
Expected: PASS

- [ ] **Step 6: 예시의 지문이 실제 파일과 맞는지 시험으로 고정**

```java
@Test void runScenarioExampleCarriesTheScenarioFileHash()
// valid/instruction/run-scenario.json 의 sha256 ==
//   valid/scenario/recipe-load.json 파일 바이트의 SHA-256 소문자 16진수.
```

Run: `mvn -q test -Dtest=ContractExamplesTest`
Expected: PASS

- [ ] **Step 7: Commit**

```bash
git add contract src/test/java/dev/desktop/contract
git commit -m "Define the registration, poll, event and instruction schemas"
```

---

### Task 4: 계약 문서와 링크

**Files:**
- Create: `docs/SERVER-AGENT-CONTRACT.md`
- Create: `src/test/java/dev/desktop/contract/ContractDocTest.java`
- Modify: `README.md` (`## 문서` 목록에 한 줄)
- Modify: `docs/ARCHITECTURE.md` (단계 표의 4단계 행에 링크)

**Interfaces:**
- Consumes: 작업 1의 `ContractExamplesTest.contractRoot()`, 작업 2·3의 유효 예시 파일.
- Produces: 계약 문서. B, C, D가 읽는 사용자 문서다.

- [ ] **Step 1: 실패하는 시험 작성**

```java
class ContractDocTest {
    @Test void everyJsonBlockEqualsAValidExample()
    // docs/SERVER-AGENT-CONTRACT.md 의 ```json 으로 시작하는 모든 코드 블록을 Jackson 으로 읽는다.
    // 각 블록의 JsonNode 가 contract/examples/valid/**.json 가운데 하나의 JsonNode 와 equals 다.
    // 아니면 블록의 첫 줄 번호와 함께 실패한다. 블록은 1개 이상이어야 한다.

    @Test void everyReferencedExamplePathExists()
    // 문서 안의 `contract/...` 형태 경로(백틱 안, .json 또는 .md 로 끝남)가 모두 실제 파일이다.

    @Test void readmeAndArchitectureLinkTheContract()
    // README.md 와 docs/ARCHITECTURE.md 에 "SERVER-AGENT-CONTRACT.md" 문자열이 있다.
}
```

- [ ] **Step 2: 실패 확인**

Run: `mvn -q test -Dtest=ContractDocTest`
Expected: FAIL. 문서 파일이 없다.

- [ ] **Step 3: `docs/SERVER-AGENT-CONTRACT.md` 작성**

설계 문서의 5~11절을 사용자 문서로 옮긴다. 결정의 배경(설계 1~4절의 대안 비교)은 옮기지 않고 설계 문서로 링크한다. 절 구성:

1. 개요: 계약의 범위, 형식 정의와 예시의 위치(`contract/README.md` 링크), 용어 표(설계 5절).
2. 등록과 식별(설계 6절).
3. 통신: 요청 표, 대기 요청, 지시의 전달 보장, 보고(설계 7절).
4. 지시(설계 8절).
5. 실행 상태: 상태 그림, 상태 표, 규칙, 재시작(설계 9절).
6. 시나리오 형식(설계 10절).
7. 오류 코드(설계 11절). 설계 10.6의 "조작을 보내기 전의 거부" 목록을 여기에도 싣는다.
8. 검증 방법: 예시 디렉터리 규칙과 `mvn -q test -Dtest='Contract*Test'`.

문서의 JSON 예시는 예시 파일의 내용을 그대로 붙인다. 최소한 다음을 싣고, 블록마다 바로 아래에 파일 경로를 적는다: `valid/scenario/recipe-load.json`, `valid/register.request/direct-pc.json`, `valid/register.response/issued.json`, `valid/poll.request/running.json`, `valid/poll.response/assigned-with-run.json`, `valid/events.request/run-succeeded.json`, `valid/events.request/step-unknown.json`, `valid/events.response/acked-with-stop.json`, `valid/error/token-revoked.json`. 예시 파일에 없는 JSON 조각은 `json` 블록으로 쓰지 않는다(필드 설명은 표로 쓴다).

- [ ] **Step 4: 링크 추가**

`README.md`의 `## 문서` 목록 끝에 추가한다.

```markdown
- [서버–Agent 계약: 등록, 대기 요청, 지시, 실행 상태, 시나리오 형식](docs/SERVER-AGENT-CONTRACT.md)
```

`docs/ARCHITECTURE.md` 단계 표의 4단계 행 첫 칸 끝에 ` 서버와의 계약은 [서버–Agent 계약](SERVER-AGENT-CONTRACT.md)에 정의했다.`를 덧붙인다. 다른 행과 문장은 바꾸지 않는다.

- [ ] **Step 5: 통과 확인**

Run: `mvn -q test -Dtest='Contract*Test'`
Expected: PASS

- [ ] **Step 6: 설계와 대조**

설계 6~11절의 표와 목록을 한 줄씩 짚으며 문서에 있는지 본다. 특히 다음이 빠지지 않았는지 확인한다: 설비 연결 규칙 6개 항, `MACHINE_MISMATCH`·`TOKEN_REVOKED` 수신 시 실행 처리, `assignment` 변경 시 처리, `DUPLICATE_RUN`의 보고 예외, 큐 길이 64, `UNKNOWN` 뒤에도 큐를 계속 실행한다는 규칙, 시나리오 시작 `check` 권장, `pointer` 클릭의 창 활성화 시점, 실행 값을 보고와 로그에 싣지 않는다는 규칙, 256 KiB 제한과 지문 계산 방법.

- [ ] **Step 7: 전체 빌드 확인**

Run: `mvn -q verify 2>&1 | tail -20; echo exit=$?`
Expected: `exit=0`. 기존 시험의 통과·건너뜀 수는 바뀌지 않고 `Contract*Test`만 늘어난다.

- [ ] **Step 8: Commit**

```bash
git add docs/SERVER-AGENT-CONTRACT.md README.md docs/ARCHITECTURE.md src/test/java/dev/desktop/contract/ContractDocTest.java
git commit -m "Document the server-agent contract"
```
