# Setup (macOS)

## 1. One-time toolchain
```bash
cd travel-rewards
./scripts/setup-mac.sh        # Homebrew, JDK 21, Maven, k6, jq, Docker Desktop, JAVA_HOME
```
Open a NEW terminal, launch Docker Desktop and wait until it says running, then:
```bash
make verify-env               # every line must say OK
```

## 2. Git
```bash
git init && git add -A && git commit -m "S1: skeleton" && git tag session-01
```

## 3. Run
```bash
make up                       # infra
make verify                   # build + 6 smoke tests
make keys && make build && make run   # the 3 services in the background; then: curl localhost:8081/actuator/health
# (mvn spring-boot:run inside a module needs `mvn -q install -DskipTests` first: the sibling modules are not in ~/.m2)
```
Kafka UI: http://localhost:8090

## Troubleshooting
| Symptom | Fix |
|---|---|
| `Could not find a valid Docker environment` in tests | Docker Desktop not running. Start it, retry. |
| `client version 1.xx is too old` | `~/.docker-java.properties` must contain `api.version=1.44` (setup script writes it). |
| Colima instead of Docker Desktop | `export DOCKER_HOST=unix://$HOME/.colima/default/docker.sock` and `export TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock` |
| `port is already allocated` | Something uses 6379/9092/5433/8090. Stop it or change the host port in docker-compose.yml. |
| Java shows wrong version | New terminal, or `source ~/.zshrc`; check `echo $JAVA_HOME`. |
| Apple Silicon image warnings | postgres, redis, kafka, kafka-ui images are multi-arch; warnings are harmless. |
