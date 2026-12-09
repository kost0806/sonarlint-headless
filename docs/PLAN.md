# sonarlint-headless 기획서 (v0.3)

> 상태: 방향 전환 반영 · 작성일 2026-12-09
> 참고: [SonarSource/sonarlint-core](https://github.com/SonarSource/sonarlint-core) 12.5.0.88532, [SonarSource/sonarqube-mcp-server](https://github.com/SonarSource/sonarqube-mcp-server) (master `815e0f4`)

## 1. 목표

IDE 없이 터미널이나 Orca 같은 에이전트 환경에서, AI 에이전트가 **SonarQube MCP Server의 `analyze_file_list`** 로 로컬 파일을 분석할 수 있게 한다.
이를 위해 SonarQube for IDE 역할을 하는 **headless 호스트**를 sonarlint-core로 만든다.

- **사용자:** 본인 1명 (사내 PC 1대). 사내 배포·멀티 OS 배포판·설치 프로그램은 범위 밖.
- **서버:** 사내 on-premise **SonarQube Community Build** (25.1 이상 필요: MCP 서버 요구사항)
- **언어:** 서버(또는 분석기 디렉터리)가 제공하는 분석기 전부. Java, JS/TS, Python 우선 확인.
- **빌드:** Gradle (Kotlin DSL), Java 21

## 2. 지난 결정에서 바뀐 점

| 항목 | v0.2 (CLI) | v0.3 (headless 호스트) |
|------|-----------|------------------------|
| 에이전트가 결과를 받는 방법 | CLI 출력(JSON) | **SonarQube MCP Server** 도구 호출 |
| 변경 라인 필터, 종료 코드, SARIF | 직접 구현 | 폐기 (MCP 서버가 파일 단위로 결과 반환) |
| 배포 | OS별 JRE 포함 배포판 | 본인 PC용 실행 스크립트 하나 |

## 3. 구조

```
 AI 에이전트 (Claude Code / Orca …)
        │ MCP (stdio)
        ▼
 SonarQube MCP Server (공식, 수정 없이 사용)
        │ HTTP  http://localhost:6412x/sonarlint/api/...
        ▼
 sonarlint-headless (이 프로젝트, JVM 1개)
   ├─ sonarlint-core 백엔드 (인프로세스) ── 내장 HTTP 서버 (EMBEDDED_SERVER)
   ├─ 프로젝트 파일 인덱스 (git ls-files + 변경 감시)
   └─ 사내 SonarQube Community Build 연결 (품질 프로파일 동기화, 분석기 다운로드)
```

### 3.1 MCP 서버 ↔ 호스트 계약 (MCP 서버 소스 기준)

| 호출 | 용도 | 코어 구현 |
|------|------|-----------|
| `GET /sonarlint/api/status` | MCP 서버 **기동 시** 1회 확인 (200이면 IDE 모드) | `StatusRequestHandler` |
| `POST /sonarlint/api/analysis/files` `{"fileAbsolutePaths":[…]}` → `{"findings":[{ruleKey,message,severity,filePath,textRange}]}` | `analyze_file_list` (제한시간 60초) | `AnalyzeFileListRequestHandler` |
| `POST /sonarlint/api/analysis/automatic/config?enabled=` | `toggle_automatic_analysis` | `ToggleAutomaticAnalysisRequestHandler` |

세 핸들러가 모두 sonarlint-core 안에 이미 있으므로, 호스트는 백엔드를 `EMBEDDED_SERVER` 기능으로 초기화하고 클라이언트 콜백만 구현하면 된다.

- 내장 서버는 **64120~64130 중 빈 포트**, **loopback(127.0.0.1)** 에만 바인딩된다.
- MCP 서버는 IDE 모드 여부를 **기동 시점에 한 번만** 판단한다 → **호스트를 먼저 띄우고 MCP 서버를 시작**해야 한다.
- MCP 서버를 Docker로 띄우면: Linux는 `--network=host`, macOS/Windows는 `host.docker.internal`로 자동 접속.
- 호스트도 Docker(compose)로 띄우면: 내장 서버가 컨테이너의 loopback에만 열리므로 포트 공개로는 닿지 않는다.
  MCP 서버 컨테이너를 `--network container:sonarlint-headless`로 같은 네트워크 네임스페이스에 붙인다.
  MCP 서버는 `host.docker.internal`이 풀리면 그쪽을 쓰므로(Docker Desktop), 호스트 컨테이너의 `/etc/hosts`에서 이 이름을 127.0.0.1로 고정한다.
  컨테이너 안에서도 프로젝트 경로가 호스트와 같아야 한다(MCP 서버는 에이전트가 준 절대 경로를 그대로 넘김).

### 3.2 호스트가 할 일

1. **백엔드 기동:** `BackendJsonRpcLauncher` + `ClientJsonRpcLauncher`를 piped stream으로 연결 (같은 JVM).
2. **초기화:** capabilities = `EMBEDDED_SERVER`, `FULL_SYNCHRONIZATION`, `PROJECT_SYNCHRONIZATION`, `SECURITY_HOTSPOTS`. 텔레메트리 없음.
3. **프로젝트 등록:** `--project <경로>[=<projectKey>]` 마다 configuration scope 1개. projectKey가 있으면 서버 연결에 바인딩.
4. **파일 인덱스:** `analyze_file_list`는 **이미 등록된 파일만** 분석한다 (`groupFilesByConfigScope`). 에이전트가 새 파일을 만들 수 있으므로
   - 시작 시 `git ls-files --cached --others --exclude-standard` (git 저장소가 아니면 디렉터리 순회 + 기본 제외 목록)
   - 변경 감시(WatchService) + 주기적 재스캔으로 추가/삭제를 `didUpdateFileSystem`으로 통지
   - 파일 내용은 넘기지 않음 → 코어가 분석 시점에 디스크에서 읽음 (수정 사항 자동 반영)
5. **서버 연결 (connected mode):** `--server-url` + 토큰은 환경변수(`SONAR_TOKEN`). 브랜치는 Community Build 특성상 메인 브랜치로 고정. 사내 CA는 trust store 옵션.
6. **standalone 모드 (서버 없이):** `--analyzers-dir`의 분석기 JAR 사용. 개발/점검용.
7. **포트 노출:** 실제 포트를 stdout에 출력하고 `~/.sonarlint-headless/port` 에 기록.

### 3.3 실행 예

```bash
export SONAR_TOKEN=...   # 사내 SonarQube 사용자 토큰
sonarlint-headless --server-url https://sonarqube.corp.example \
  --project ~/work/my-service=my-service-key \
  --project ~/work/other-repo=other-key
# → READY port=64120

# MCP 서버 (예: Claude Code 설정)
docker run --init -i --rm --network=host \
  -e SONARQUBE_URL -e SONARQUBE_TOKEN -e SONARQUBE_IDE_PORT=64120 \
  sonarsource/sonarqube-mcp
```

## 4. 로드맵

| 단계 | 내용 | 완료 기준 |
|------|------|-----------|
| **M1 standalone 호스트** | 백엔드 기동, 내장 서버, 파일 인덱스, standalone 분석기 | `POST /sonarlint/api/analysis/files`로 Java/Python 파일 이슈 반환 (통합 테스트) |
| **M2 Community Build 연결** | 서버 연결·바인딩·동기화, 토큰, trust store | 사내 서버 품질 프로파일 규칙으로 분석 (본인 환경에서 확인) |
| **M3 MCP 연동 확인** | 공식 MCP 서버를 IDE 모드로 붙여 `analyze_file_list` 호출 | 에이전트에서 실제 결과 수신 |
| **M4 편의 기능** | Docker 이미지 + compose(`.env` 설정, 헬스체크, 자동 재시작) | `docker compose up -d` 한 번으로 기동, 재부팅 후 자동 기동 |

## 5. 리스크 / 확인 사항

1. **라이선스 (회색지대):** 분석기는 SSALv1. MCP 서버 README의 허용 문구("문서대로 쓰면 비경쟁 목적")는 문서상 상대가 SonarSource의 SonarQube for IDE인 경우를 전제로 함. 직접 만든 headless 호스트가 포함되는지는 SonarSource 확인 전까지 불확실. 본인 1인 사내 사용, 재배포 없음.
2. **코어 내부 API 의존:** `BackendJsonRpcLauncher`(rpc-impl)와 내장 서버 계약은 공개 안정 API가 아님 → 코어 버전 고정, 업그레이드 시 MCP 서버와 함께 확인.
3. **MCP 서버 측 변경:** `analyze_file_list`/IDE 브리지 계약이 바뀌면 영향. MCP 서버 이미지 버전도 고정 권장.
4. **사내 서버 버전:** Community Build 25.1 미만이면 MCP 서버가 기동하지 않음.
