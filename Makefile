.PHONY: run stop up down reset logs ps build test verify verify-env simulate replay-dlq keys e2e obs-up obs-down edge-up edge-down
	
up: ## start Postgres, Redis, Kafka, Kafka UI
	docker compose up -d --wait
	echo "Postgres localhost:5433 | Redis localhost:6379 | Kafka localhost:9092 | Kafka UI http://localhost:8090"
	
down: ## stop containers (keeps data)
	docker compose down
	
reset: ## stop containers AND wipe data
	docker compose down -v
	
logs:
	docker compose logs -f --tail=100
	
ps:
	docker compose ps
	
build:
	mvn -q -DskipTests package
	
test:
	mvn -q test
	
verify: ## full build + all tests (needs Docker running)
	mvn -q verify
	
verify-env:
	./scripts/verify-env.sh

simulate: ## publish card-txn events, e.g. make simulate ARGS="--count=500 --duplicate-pct=0.1 --seed=42" (needs make build)
	java -jar spend-simulator/target/spend-simulator-0.1.0-SNAPSHOT.jar $(ARGS)

replay-dlq: ## re-send records in card.transactions.dlq to their original topic, then exit (needs make build)
	java -jar rewards-service/target/rewards-service-0.1.0-SNAPSHOT.jar --rewards.dlq.replay=true --rewards.consumer.listeners-enabled=false --spring.main.web-application-type=none

keys: ## generate local RS256 JWT key pairs into ops/keys (gitignored)
	./scripts/gen-keys.sh ops/keys

e2e: build ## end-to-end failure-injection suite: the three service jars as processes on Testcontainers infra (needs Docker; ~5 min)
	rm -f e2e-tests/target/e2e-report.md
	mvn -B -Pe2e -pl e2e-tests test
	@echo "report: e2e-tests/target/e2e-report.md   service logs: e2e-tests/target/e2e/logs/"

obs-up: ## Prometheus :9090 + Grafana :3000 (dashboards in folder "Travel Rewards"), scraping services on the host
	docker compose --profile obs up -d prometheus grafana
	echo "Prometheus http://localhost:9090 | Grafana http://localhost:3000"

obs-down:
	docker compose --profile obs stop prometheus grafana

run: ## the 3 built jars in the background, default profile (needs make up, make keys, make build); logs in .run/
	SPRING_PROFILES_ACTIVE=$${SPRING_PROFILES_ACTIVE:-default} scripts/services.sh start

stop: ## stop the services started by make run
	scripts/services.sh stop

edge-up: ## Nginx edge on :8080 -> rewards :8081 / booking :8082 on the host (config checked with nginx -t first)
	docker run --rm --add-host host.docker.internal:host-gateway -v $(CURDIR)/ops/nginx/nginx.conf:/etc/nginx/nginx.conf:ro nginx:1.27-alpine nginx -t -q
	docker compose --profile edge up -d edge
	@echo "Edge http://localhost:8080 (start services with SERVER_FORWARD_HEADERS_STRATEGY=native)"

edge-down:
	docker compose --profile edge stop edge
