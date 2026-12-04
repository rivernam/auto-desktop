# 서버–Agent 계약의 형식 정의와 예시

계약의 설명은 [서버–Agent 계약](../docs/SERVER-AGENT-CONTRACT.md)에 있다. 이 디렉터리는 그 계약을 기계로 검증할 수 있게 한 것이다.

| 경로 | 내용 |
|---|---|
| `schemas/` | JSON Schema(Draft 2020-12). 형식의 기준이다 |
| `examples/valid/<대상>/` | 형식 정의를 통과하는 예시 |
| `examples/invalid/<대상>/` | 형식 정의가 거부하는 예시. 거부 이유는 `examples/invalid/README.md`의 표에 있다 |
| `examples/invalid-semantic/scenario/` | 형식 정의는 통과하지만 Agent의 의미 검사가 거부해야 하는 시나리오 |

## 대상 이름

예시 디렉터리 이름이 검증할 형식 정의를 정한다.

- 점이 없는 이름은 `schemas/<대상>.schema.json`의 루트로 검증한다. 예: `scenario`.
- 점이 있는 이름은 앞부분 파일의 `$defs`에서 뒷부분 이름으로 검증한다. 예: `poll.request`는 `schemas/poll.schema.json#/$defs/request`다.

대상은 `scenario`, `instruction`, `register.request`, `register.response`, `poll.request`, `poll.response`, `events.request`, `events.response`, `scenario-list`, `error`다. 다른 이름의 디렉터리가 있으면 시험이 실패한다.

## 검증

```sh
mvn -q test -Dtest='Contract*Test'
```

예시를 추가하면 다음 실행에서 자동으로 검증된다. 무효 예시는 `examples/invalid/README.md`의 표에 행을 추가해야 한다. 표의 위치와 키워드는 검증기가 보고하는 값이다.
