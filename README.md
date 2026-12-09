# sonarlint-headless

IDE 없이 sonarlint-core를 띄워서, **SonarQube MCP Server의 `analyze_file_list`** 가 로컬 파일을 분석할 수 있게 해 주는 개인용 도구입니다.
MCP 서버 입장에서는 "실행 중인 SonarQube for IDE"처럼 보입니다. 터미널이나 Orca 같은 에이전트 환경에서 쓰기 위한 것입니다.

```
AI 에이전트 ──MCP──▶ SonarQube MCP Server ──HTTP(127.0.0.1:6412x)──▶ sonarlint-headless (sonarlint-core)
```

설계와 배경은 [docs/PLAN.md](docs/PLAN.md)를 보세요.

## Docker Compose로 실행 (권장)

준비물은 Docker(Compose v2), 사내 SonarQube Community Build **25.1 이상**과 사용자 토큰입니다. Java와 Node.js는 이미지에 들어 있습니다.

### 1) 설정하고 띄운다

```bash
cp .env.example .env        # WORKSPACE, SONARLINT_PROJECTS, SONARQUBE_URL, SONARQUBE_TOKEN 채우기
docker compose up -d --build
docker compose ps           # STATUS가 (healthy)면 준비 완료
docker compose logs -f      # 로그 보기
```

- `WORKSPACE` 디렉터리는 컨테이너 안에 **같은 절대 경로로, 읽기 전용으로** 마운트됩니다. `SONARLINT_PROJECTS`의 경로는 모두 그 아래여야 합니다.
- `restart: unless-stopped`라서 Docker가 다시 켜지면 컨테이너도 자동으로 뜹니다. 서버에서 받은 분석기와 동기화 데이터는 `data` 볼륨에 남습니다.
- SELinux가 켜진 배포판(Fedora, RHEL 등)에서 컨테이너가 프로젝트 파일을 읽지 못하면, `docker-compose.yml`의 작업 디렉터리 마운트 옵션을 `:ro,z`로 바꾸세요.
- 프로젝트 목록을 바꾸면 `.env`를 고친 뒤 `docker compose up -d`를 다시 실행합니다.

### 2) MCP 서버를 같은 네트워크에 붙인다

Claude Code 예시:

```bash
claude mcp add sonarqube \
  -e SONARQUBE_URL=https://sonarqube.example.corp \
  -e SONARQUBE_TOKEN=$SONARQUBE_TOKEN \
  -e SONARQUBE_IDE_PORT=64120 \
  -- docker run --init -i --rm --network container:sonarlint-headless \
     -e SONARQUBE_URL -e SONARQUBE_TOKEN -e SONARQUBE_IDE_PORT \
     sonarsource/sonarqube-mcp
```

- 내장 서버는 컨테이너 안의 127.0.0.1에만 열리므로 포트를 공개하지 않습니다. MCP 서버 컨테이너가 `--network container:sonarlint-headless`로 같은 네트워크 네임스페이스에 들어와 `localhost:64120`으로 접속합니다.
- 에이전트가 `docker run`을 직접 실행하므로, 쓰는 계정이 sudo 없이 docker를 쓸 수 있어야 합니다(`docker` 그룹 또는 rootless Docker).
- 호스트 컨테이너가 떠 있어야 MCP 서버가 시작됩니다. 호스트 컨테이너를 재시작했다면 에이전트 세션도 다시 시작하세요. MCP 서버는 IDE 연결을 시작할 때 한 번만 확인하고, 붙어 있던 네트워크도 함께 사라집니다.

### 추가 설정

같은 디렉터리에 `docker-compose.override.yml`을 두면 compose가 자동으로 합칩니다(git에서 제외됨).

```yaml
services:
  sonarlint-headless:
    environment:
      # SonarQube 인증서가 사내 CA로 서명된 경우
      SONARLINT_TRUST_STORE: /certs/company.p12
      SONARLINT_TRUST_STORE_PASSWORD: changeit
    volumes:
      - ${HOME}/certs/company.p12:/certs/company.p12:ro
    # 그 밖의 옵션은 command로 넘깁니다 (아래 옵션 표 참고)
    command: ["-D", "sonar.java.binaries=build/classes/java/main"]
```

Docker Hub에서 베이스 이미지를 받지 못하면 같은 파일에서 `build.args`로 `JDK_IMAGE`, `JRE_IMAGE`, `NODE_IMAGE`를 미러 주소로 바꿀 수 있습니다.

## 직접 실행 (Docker 없이)

### 준비물

- Java 21 이상 (또는 아래의 JRE 포함 빌드)
- JS/TS/CSS 분석: Node.js (`PATH`에 있거나 `--node`로 지정)
- 사내 SonarQube Community Build **25.1 이상** (MCP 서버 요구사항)과 사용자 토큰
- SonarQube MCP Server (Docker 이미지 `sonarsource/sonarqube-mcp`)

### 빌드

```bash
./gradlew installDist                        # 시스템 Java 21 사용
./gradlew installDist -PjrePlatform=auto     # SonarSource 배포판의 JRE를 함께 넣음 (Java 설치 불필요)
```

결과물: `build/install/sonarlint-headless/bin/sonarlint-headless`

### 실행

#### 1) 호스트를 먼저 띄운다

```bash
export SONAR_TOKEN=<사내 SonarQube 사용자 토큰>
build/install/sonarlint-headless/bin/sonarlint-headless \
  --server-url https://sonarqube.example.corp \
  --project ~/work/my-service=my-service-key \
  --project ~/work/other-repo=other-repo-key
```

- 준비되면 stdout에 `READY port=64120` 이 출력되고, 포트는 `~/.sonarlint-headless/port` 에도 기록됩니다.
- 분석기는 SonarQube 서버에서 내려받고, 규칙은 해당 프로젝트의 **품질 프로파일**을 따릅니다.
- 종료: `Ctrl+C`

#### 2) MCP 서버를 연결한다 (호스트를 띄운 뒤에 시작)

MCP 서버는 IDE 연결 여부를 **시작할 때 한 번만** 확인합니다. 호스트를 재시작했다면 에이전트 세션(MCP 서버)도 다시 시작하세요.

Claude Code 예시:

```bash
claude mcp add sonarqube \
  -e SONARQUBE_URL=https://sonarqube.example.corp \
  -e SONARQUBE_TOKEN=$SONAR_TOKEN \
  -e SONARQUBE_IDE_PORT=64120 \
  -- docker run --init -i --rm --network=host \
     -e SONARQUBE_URL -e SONARQUBE_TOKEN -e SONARQUBE_IDE_PORT \
     sonarsource/sonarqube-mcp
```

- `--network=host`가 필요합니다. 호스트는 127.0.0.1에만 열려 있습니다.
- Orca 등 다른 에이전트도 같은 MCP 서버 설정을 쓰면 됩니다.

연결되면 에이전트에서 `analyze_file_list` 도구에 **절대 경로** 목록을 넘겨 분석합니다.

#### standalone 모드 (서버 없이 점검용)

```bash
build/install/sonarlint-headless/bin/sonarlint-headless \
  --project ~/work/my-service \
  --analyzers-dir ~/analyzers        # sonar-java-plugin-*.jar 등
```

## 옵션

| 옵션 | 설명 |
|------|------|
| `-p, --project <경로>[=<projectKey>]` | 인덱싱할 프로젝트 루트. `=<projectKey>`를 붙이면 서버 프로젝트에 연결. 여러 번 지정 가능 |
| `--server-url <url>` | SonarQube (Community Build) 주소. 없으면 standalone |
| `--token-env <이름>` | 토큰이 들어 있는 환경변수 이름 (기본 `SONAR_TOKEN`) |
| `--analyzers-dir <디렉터리>` | standalone 모드에서 쓸 분석기 JAR 디렉터리 |
| `--trust-store <파일>` | 사내 CA가 들어 있는 trust store (`--trust-store-password-env`, `--trust-store-type`) |
| `-D, --property <키>=<값>` | 모든 분석에 넘길 속성. 예: `sonar.java.binaries=build/classes/java/main` |
| `--languages <목록>` | 사용할 언어 (기본: Java/Kotlin/Go/Ruby/PHP/Python/JS/TS/CSS/HTML/XML/JSON/YAML/IaC/시크릿) |
| `--node <경로>` | Node.js 실행 파일 |
| `--rescan-interval <초>` | 파일 감시와 별도로 하는 주기적 재스캔 (기본 10, 0이면 끔) |
| `--home <디렉터리>` | 상태 디렉터리 (기본 `~/.sonarlint-headless`) |
| `--log-level <수준>` | `ERROR` `WARN` `INFO` `DEBUG` `TRACE` (기본 `INFO`) |

## 동작 메모

- **어떤 파일이 분석되나:** `--project` 아래 파일 중 git이 추적하거나 무시되지 않은 파일(`git ls-files --cached --others --exclude-standard`). git 저장소가 아니면 `node_modules`, `build` 등 흔한 디렉터리를 뺀 전체. 이 밖의 파일을 요청하면 `No files were found to be indexed` 오류가 납니다.
- **새 파일/수정:** 새 파일은 파일 감시로 보통 1초 안에 인덱싱됩니다. 수정 내용은 분석할 때 디스크에서 바로 읽습니다.
- **경로 표기:** 심볼릭 링크를 풀지 않습니다. 에이전트가 쓰는 경로와 같은 표기로 `--project`를 지정하세요 (예: `~/work`가 심볼릭 링크라면 에이전트가 쓰는 쪽 경로로).
- **속도:** 첫 분석은 분석기 로딩 때문에 수 초, 이후는 파일당 0.1~0.5초 정도입니다. MCP 서버의 요청 제한시간은 60초입니다.
- **Java 정확도:** 컴파일된 클래스가 있으면 `-D sonar.java.binaries=...` 로 넘기면 더 많은 규칙이 동작합니다.
- **로그의 `No workDir in SonarLint` 경고**는 sonarlint-core가 원래 내는 메시지로, 무시해도 됩니다.

## 라이선스 메모

sonarlint-core는 LGPL-3.0이지만 분석기는 SSALv1입니다. 이 도구는 개인 1인 사내 사용 목적이고 분석기를 포함하거나 재배포하지 않습니다. 자세한 내용은 [docs/PLAN.md](docs/PLAN.md#5-리스크--확인-사항)를 보세요.
