# 의미 검사로 거부되는 시나리오

형식 정의는 통과하지만 Agent의 의미 검사가 거부해야 하는 시나리오다. B의 검증기가 이 묶음을 시험에 쓴다.

| 파일 | 어긴 규칙 | 기대 코드 |
|---|---|---|
| `scenario/duplicate-step-id.json` | 단계 `id`가 시나리오 안에서 유일해야 한다 | `SCENARIO_INVALID` |
| `scenario/undeclared-placeholder.json` | 선언하지 않은 실행 값 `{{missing}}`을 쓴다 | `SCENARIO_INVALID` |
| `scenario/enum-longer-than-max-length.json` | `enum`의 값이 `maxLength`보다 길다 | `SCENARIO_INVALID` |
