# 형식 정의로 거부되는 예시

각 파일은 아래 표의 규칙 하나를 어긴다. 시험은 표의 위치와 키워드에서 오류가 나는지 확인한다.

| 파일 | 위치 | 키워드 | 어긴 규칙 |
|---|---|---|---|
| `error/lowercase-code.json` | `$.error.code` | `pattern` | 오류 코드는 대문자, 숫자, 밑줄이다 |
| `scenario/unknown-top-level-field.json` | `$` | `additionalProperties` | 정의되지 않은 필드 |
| `scenario/schema-version-2.json` | `$.schemaVersion` | `const` | `schemaVersion`은 1이다 |
| `scenario/version-zero.json` | `$.version` | `minimum` | 버전은 1 이상이다 |
| `scenario/no-steps.json` | `$.steps` | `minItems` | 단계는 1개 이상이다 |
| `scenario/missing-pc-role.json` | `$` | `required` | `pcRole`은 필수다 |
| `scenario/click-without-method.json` | `$.steps[1]` | `required` | `click`은 `method`가 필수다 |
| `scenario/click-unknown-method.json` | `$.steps[1].method` | `enum` | 방법은 `invoke`, `defaultAction`, `pointer`뿐이다 |
| `scenario/critical-without-pre.json` | `$.steps[4]` | `required` | `critical`이면 `pre`가 필수다 |
| `scenario/critical-without-post.json` | `$.steps[4]` | `required` | `critical`이면 `post`가 필수다 |
| `scenario/critical-empty-pre.json` | `$.steps[4].pre` | `minItems` | `pre`는 조건 1개 이상이다 |
| `scenario/empty-locator.json` | `$.steps[1].target.element` | `minProperties` | Locator는 필드 1개 이상이다 |
| `scenario/click-without-element.json` | `$.steps[1].target` | `required` | 조작 대상은 요소가 필수다 |
| `scenario/placeholder-in-process.json` | `$.steps[1].target.process` | `pattern` | 프로세스 이름에는 치환 자리를 쓸 수 없다 |
| `scenario/wait-with-coordinates.json` | `$.steps[2]` | `additionalProperties` | 단계에 정의되지 않은 필드(좌표)가 있다 |
| `instruction/unknown-type-without-issued-at.json` | `$` | `required` | 모르는 종류의 지시도 `seq`, `type`, `issuedAt`은 필수다 |
| `instruction/run-without-sha.json` | `$` | `required` | `runScenario`는 `sha256`이 필수다 |
| `instruction/run-uppercase-sha.json` | `$.sha256` | `pattern` | 지문은 소문자 16진수다 |
| `instruction/seq-as-string.json` | `$.seq` | `type` | `seq`는 정수다 |
| `instruction/stop-with-extra-field.json` | `$` | `additionalProperties` | `stopRun`에 정의되지 않은 필드가 있다 |
| `register.request/short-key.json` | `$.enrollmentKey` | `minLength` | 등록 키는 16자 이상이다 |
| `register.request/bad-mac.json` | `$.machine.macAddresses[0]` | `pattern` | MAC은 대문자 16진수 두 자리를 `-`로 잇는다 |
| `poll.request/wait-too-long.json` | `$.waitSeconds` | `maximum` | 대기는 60초 이하다 |
| `poll.request/missing-current-run.json` | `$` | `required` | `currentRunId`는 필수다(null 가능) |
| `poll.response/assignment-without-pc-role.json` | `$.assignment` | `required` | 지정 정보는 `pcRole`이 필수다 |
| `events.request/step-finished-without-outcome.json` | `$.events[0]` | `required` | `stepFinished`는 `outcome`이 필수다 |
| `events.request/unknown-run-state.json` | `$.events[0].state` | `enum` | 정의되지 않은 실행 상태 |
| `events.request/local-time.json` | `$.events[0].time` | `pattern` | 시각은 UTC(`Z`)다 |
| `scenario-list/version-zero.json` | `$.scenarios[0].version` | `minimum` | 버전은 1 이상이다 |
| `instruction/run-control-char-param.json` | `$.params.recipe` | `pattern` | 실행 값에는 제어 문자를 쓸 수 없다 |
| `scenario/enum-control-char.json` | `$.params.recipe.enum[0]` | `pattern` | 허용 값에는 제어 문자를 쓸 수 없다 |
