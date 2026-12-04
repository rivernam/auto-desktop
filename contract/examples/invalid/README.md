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
