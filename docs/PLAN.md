# sonarlint-cli 기획서 (v0.1 초안)

> 상태: 초안 · 작성일 2026-12-08 · 참고: [SonarSource/sonarlint-core](https://github.com/SonarSource/sonarlint-core) (master `06b9502`, 최신 릴리스 `12.5.0.88532`)

## 1. 목표

AI 에이전트가 코드를 수정한 뒤 **원격에 push하기 전에 로컬에서** SonarQube for IDE(구 SonarLint)와 같은 규칙으로 린트 이슈를 잡도록 해주는 CLI.

핵심 요구사항

| # | 요구사항 | 이유 |
|---|----------|------|
| R1 | **변경된 파일/라인만** 분석·보고 | 에이전트가 자기가 건드리지 않은 기존 이슈에 휘말리지 않도록 |
| R2 | **기계가 읽기 쉬운 출력** (JSON, SARIF) + 사람이 읽는 텍스트 | 에이전트가 파싱해서 바로 수정 루프를 돌림 |
| R3 | **명확한 종료 코드** | `0` 통과 / `1` 이슈 있음 / `2` 실행 오류 → hook·CI에서 분기 |
| R4 | **수정 힌트 제공**: 규칙 설명, quick fix(텍스트 편집) | 에이전트가 "왜/어떻게" 고칠지 알 수 있게 |
| R5 | **빠른 반복 실행** | 에이전트는 수정 → 재검사를 여러 번 반복함 |
| R6 | 비대화식(non-interactive), 결정적(deterministic) 동작 | 프롬프트·브라우저 열기 등 IDE용 상호작용 없음 |

비목표(초기 범위 밖): IDE 기능(핫스팟 열기, 바인딩 제안 UI), 자동 수정 적용 엔진(초기엔 quick fix를 출력만 함), 전체 프로젝트 품질 게이트 대체.

## 2. sonarlint-core 분석 요약

### 2.1 구조
- **backend** (`backend/core`, `analysis-engine`, `plugin-commons` …): 플러그인(언어 분석기 JAR) 로딩, 분석 실행, 이슈 추적, connected mode 동기화.
- **rpc-protocol**: 클라이언트 ↔ 백엔드 JSON-RPC(lsp4j) 인터페이스.
  - 백엔드 측: `SonarLintRpcServer` → `initialize`, `getConfigurationService()`, `getAnalysisService()`, `getRulesService()` …
  - 클라이언트 측: `SonarLintRpcClient`(콜백) → `listFiles`, `getBaseDir`, `raiseIssues`, `log`, `getInferredAnalysisProperties`, `getFileExclusions` …
- **backend/cli** (`SonarLintServerCli`, 별칭 *slcore*): 백엔드를 **stdio JSON-RPC 서버**로 띄우는 엔트리포인트. picocli 사용. JRE 포함 배포판(dist) 프로필 존재.
- **client/rpc-java-client**: `SloopLauncher`(백엔드 프로세스 실행), `ClientJsonRpcLauncher`, `SonarLintRpcClientDelegate`(클라이언트가 구현할 인터페이스).

### 2.2 분석 흐름 (CLI 관점)
1. 백엔드 기동 → `initialize(InitializeParams)`
   - `embeddedPluginPaths`: 분석기 JAR 경로 목록 **(코어에는 분석기가 들어있지 않음 — 클라이언트가 제공)**
   - `enabledLanguagesInStandaloneMode`, `standaloneRuleConfigByKey`(규칙 on/off·파라미터), `storageRoot`, `workDir`, `languageSpecificRequirements`(Node.js 경로 등)
2. `configuration/didAddConfigurationScopes` → 프로젝트 루트를 하나의 *configuration scope*로 등록
3. 백엔드가 클라이언트 콜백 `getBaseDir`, `listFiles`(파일 URI·상대경로·내용) 호출
4. `analysis/analyzeFilesAndTrack(scopeId, analysisId, files, extraProperties, …)` → `AnalyzeFilesResponse(failedAnalysisFiles, rawIssues)`
   - 추적된 이슈는 `raiseIssues` 콜백(`RaisedIssueDto`: ruleKey, 메시지, severity/impacts, textRange, flows, **quickFixes**)으로도 전달
5. `rules/getEffectiveRuleDetails` → 규칙 설명(R4)
6. `shutdown`

### 2.3 배포 상태 (Maven Central 확인)
- `org.sonarsource.sonarlint.core:sonarlint-core`, `sonarlint-rpc-java-client`, `sonarlint-backend-cli`, `sonarlint-java-client-utils` → **12.5.0.88532** 공개됨.
- 분석기 플러그인(`sonar-java-plugin`, `sonar-javascript-plugin`, `sonar-python-plugin`, `sonar-php-plugin`, `sonar-kotlin-plugin`, `sonar-go-plugin`, `sonar-xml-plugin`, `sonar-html-plugin`, `sonar-iac-plugin`, `sonar-text-plugin` 등)은 Maven Central 또는 binaries.sonarsource.com에서 받을 수 있음. CFamily/C# 등 일부는 on-demand(binaries) 또는 connected 전용.

### 2.4 제약 / 리스크
- **라이선스**: sonarlint-core는 LGPL-3.0. 분석기 중 일부는 Sonar Source-Available License(SSAL) 등 재배포 제한이 있을 수 있음 → **분석기 JAR을 우리 배포물에 번들하지 않고 설치 시 다운로드**하는 방식을 기본으로 함 (라이선스 개별 확인 필요).
- **JVM 기동 + 플러그인 로딩 비용**: 수 초 단위. 반복 실행(R5)을 위해 데몬 모드 필요.
- **언어별 요구사항**: JS/TS/CSS는 Node.js 필요, Java는 정확도를 위해 `sonar.java.binaries`/`sonar.java.libraries`(컴파일 결과) 필요, C/C++은 `compile_commands.json` 필요.
- 코어 RPC API는 IDE 중심으로 진화 중 → 코어 버전을 고정하고, 업그레이드 시 `API_CHANGES.md` 확인.

## 3. 아키텍처

```
 ┌─────────────────────────── sonarlint-cli (JVM, picocli) ───────────────────────────┐
 │  Commands ── Target resolver (git diff) ── Config loader (.sonarlint/config.yml)    │
 │      │                                                                             │
 │      ▼                                                                             │
 │  CliRpcClient (SonarLintRpcClientDelegate 구현: listFiles/getBaseDir/log/raiseIssues)│
 │      │  JSON-RPC                                                                   │
 │      ▼                                                                             │
 │  sonarlint-core backend  ── 분석기 플러그인 JAR (~/.sonarlint-cli/analyzers)          │
 │      │                                                                             │
 │      ▼                                                                             │
 │  Issue filter (변경 라인) ── Reporter (text / json / sarif) ── exit code            │
 └────────────────────────────────────────────────────────────────────────────────────┘
```

### 3.1 구현 언어: Java 21
코어가 Java이고 RPC 클라이언트/DTO가 Java 라이브러리로 제공되므로 같은 JVM에서 다루는 게 가장 단순함. 빌드는 Gradle(Kotlin DSL) 또는 Maven — **Gradle 권장**(배포 스크립트·다운로드 태스크 작성이 편함). CLI 프레임워크는 코어와 같은 picocli.

### 3.2 백엔드 실행 방식 (스파이크로 결정)
| 옵션 | 장점 | 단점 |
|------|------|------|
| A. **인프로세스**: 코어 백엔드를 같은 JVM에서 piped stream으로 연결 | JVM 1개, 가장 빠름 | 내부 클래스(`BackendJsonRpcLauncher`, rpc-impl) 의존, 클래스패스 충돌 가능 |
| B. **서브프로세스**: `SloopLauncher`로 `sonarlint-backend-cli` 배포판 실행 | 공식 지원 경로, 격리 | JVM 2개, 기동 느림 |

→ MVP는 A를 먼저 시도하고 막히면 B. 어느 쪽이든 `BackendGateway` 인터페이스 뒤에 숨겨 교체 가능하게 함.

### 3.3 데몬 모드 (R5)
`sonarlint-cli daemon start`로 프로젝트별 백엔드를 띄워두고(Unix 소켓, `.sonarlint/daemon.sock`), 일반 명령은 소켓이 있으면 재사용, 없으면 단발 실행. 유휴 N분 후 자동 종료. MVP 이후 단계에서 도입.

## 4. CLI 설계

### 4.1 명령
```
sonarlint-cli analyze [PATHS...]          # 기본 명령
    --changed[=staged|working|all]        # git 변경 파일만 (기본: working = staged+unstaged+untracked)
    --base <ref>                          # 비교 기준 (예: origin/main). push 전 검사용
    --new-lines-only                      # 변경된 라인에 걸친 이슈만 보고 (--changed/--base와 함께 기본 on)
    --format text|json|sarif              # 기본: TTY면 text, 아니면 json
    --output <file>
    --fail-on info|low|medium|high|blocker  # 이 심각도 이상이면 exit 1 (기본: low 이상 전부)
    --rules +java:S1481,-java:S106        # 일시적 규칙 on/off
    -D key=value                          # 분석 속성 (sonar.java.binaries 등)
    --no-quick-fixes / --with-rule-docs
sonarlint-cli rules list [--language java] [--enabled]
sonarlint-cli rules show <ruleKey> [--format markdown|json]   # 에이전트용 규칙 설명
sonarlint-cli analyzers list|install [lang...]|update         # 분석기 JAR 관리
sonarlint-cli doctor                      # Java/Node/분석기/설정 점검
sonarlint-cli init                        # .sonarlint/config.yml + 에이전트 연동 스니펫 생성
sonarlint-cli daemon start|stop|status    # (Phase 3)
```

### 4.2 종료 코드
| 코드 | 의미 |
|------|------|
| 0 | 이슈 없음(또는 `--fail-on` 미만) |
| 1 | 기준 이상의 이슈 발견 |
| 2 | 사용법 오류 / 설정 오류 |
| 3 | 분석 실패 (분석기 없음, 파일 분석 실패 등) |

### 4.3 JSON 출력 스키마 (초안)
```json
{
  "version": 1,
  "summary": { "filesAnalyzed": 3, "issues": 2, "failedFiles": [], "exitCode": 1 },
  "issues": [
    {
      "file": "src/main/java/com/acme/Foo.java",
      "rule": "java:S1481",
      "message": "Remove this unused \"tmp\" local variable.",
      "severity": "MINOR",
      "impacts": [{ "quality": "MAINTAINABILITY", "severity": "LOW" }],
      "type": "CODE_SMELL",
      "range": { "startLine": 12, "startColumn": 8, "endLine": 12, "endColumn": 11 },
      "onChangedLines": true,
      "flows": [],
      "quickFixes": [
        { "message": "Remove \"tmp\"", "edits": [{ "file": "...", "range": { }, "newText": "" }] }
      ],
      "ruleDocUrl": "sonarlint-cli rules show java:S1481"
    }
  ]
}
```
텍스트 출력은 `path:line:col: [rule] message (severity)` 형식 — 에이전트·에디터가 모두 이해하는 컴파일러 스타일.

### 4.4 설정 파일 `.sonarlint/config.yml`
```yaml
languages: [java, javascript, typescript, python]
rules:
  java:S106: off                 # System.out 허용
  java:S107: { max: 10 }         # 파라미터
exclusions: ["**/generated/**", "**/*.min.js"]
properties:
  sonar.java.binaries: build/classes/java/main
  sonar.java.libraries: "~/.gradle/caches/**/*.jar"
failOn: medium
```
우선순위: CLI 옵션 > 프로젝트 설정 > 사용자 설정(`~/.sonarlint-cli/config.yml`) > 기본값.

## 5. 에이전트 연동 시나리오
1. **에이전트 자체 루프** — AGENTS.md / CLAUDE.md에 "커밋 전 `sonarlint-cli analyze --changed --format json` 실행, exit 1이면 issues를 고치고 재실행" 지시. `init`이 스니펫을 생성.
2. **Claude Code hook** — `PostToolUse`(Edit/Write) 또는 `Stop` hook에서 변경 파일만 검사하고 결과를 에이전트에 피드백.
3. **git pre-push hook** — `sonarlint-cli analyze --base @{upstream} --fail-on medium`. `init --git-hook`으로 설치.
4. (후보) **MCP 서버 모드** — `analyze`, `rules show`를 도구로 노출.

## 6. 로드맵

| 단계 | 내용 | 완료 기준 |
|------|------|-----------|
| **P0 스파이크** (1주) | 코어 12.5 의존성으로 Java 파일 1개 분석해 이슈 출력. 3.2의 A/B 결정. 기동 시간 측정 | 샘플 프로젝트에서 `java:S1481` 검출 |
| **P1 MVP** | `analyze`(경로·`--changed`·`--base`), 변경 라인 필터, text/json 출력, 종료 코드, `analyzers install`(Java/JS/TS/Python/XML/Text 고정 버전+SHA-256), 설정 파일 | 에이전트가 JSON 보고 수정→재실행으로 0을 받는 E2E 테스트 통과 |
| **P2 에이전트 편의** | `rules show`, quick fix 출력, SARIF, `init`(AGENTS.md 스니펫·git hook·Claude Code hook), `doctor` | 문서화된 3가지 연동 시나리오 동작 |
| **P3 성능** | 데몬 모드, 분석기 지연 로딩, 결과 캐시(파일 해시) | 재분석 p50 < 2s (데몬 사용 시) |
| **P4 Connected mode** | SonarQube Server/Cloud 연결, 품질 프로파일·서버 이슈 동기화(토큰은 env var) | 서버 프로파일과 동일한 규칙 세트로 분석 |
| **P5 배포** | jlink/JRE 포함 배포판, Homebrew/npm 래퍼, GitHub Releases, 버전 업그레이드 자동화 | `curl | sh` 또는 `npx`로 설치 가능 |

## 7. 테스트 전략
- 단위: 타깃 해석(git diff 파싱), 라인 필터, 리포터, 설정 병합.
- 통합: 실제 분석기로 언어별 fixture 프로젝트(`src/test/fixtures/<lang>`) 분석 결과 스냅샷 테스트.
- E2E: 임시 git 저장소에서 변경 → `analyze --changed` → 종료 코드/JSON 검증.
- CI: GitHub Actions(Linux/macOS), Node.js 설치 포함.

## 8. 결정이 필요한 사항 (Open Questions)
1. **우선 지원 언어** — 주력 언어(Java? TS? Python?)에 따라 P1 분석기 범위와 fixture가 정해짐.
2. **Connected mode 필요 여부/시기** — 회사 SonarQube 서버의 품질 프로파일과 맞춰야 하면 P4를 앞당겨야 함.
3. **배포 형태** — JRE 포함 단일 배포판 vs 시스템 Java 21 요구 vs npm 래퍼.
4. **기본 보고 범위** — `--changed` 시 "변경 라인 이슈만"(권장) vs "변경 파일 전체 이슈".
5. **빌드 도구** — Gradle(권장) vs Maven(코어와 동일).
