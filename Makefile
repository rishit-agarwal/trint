# Nostro -- Transaction Integrity Platform
#
# Requires GNU Make. On Windows run these from Git Bash.
#
# The stack is deliberately staged rather than started all at once. Twelve
# containers plus four JVMs need roughly 8 GB of Docker memory; on a machine
# where other applications hold most of the RAM, starting everything at once
# wedges the Docker engine. `make up` brings up what you need to run the
# pipeline; `make observability` adds the metrics stack when you want it.

COMPOSE_CORE  := infra/docker-compose.yml
COMPOSE_OBS   := infra/docker-compose.observability.yml
COMPOSE_LOAD  := infra/docker-compose.load.yml
ENV           := --env-file .env
DC            := docker compose -f $(COMPOSE_CORE) $(ENV)
DC_OBS        := docker compose -f $(COMPOSE_CORE) -f $(COMPOSE_OBS) $(ENV)
DC_ALL        := docker compose -f $(COMPOSE_CORE) -f $(COMPOSE_OBS) -f $(COMPOSE_LOAD) $(ENV)

PY            := ml/.venv/Scripts/python
SCENARIO      ?= lt-01-smoke
EXPERIMENT    ?= ce-08-network-partition

.PHONY: help
help:
	@echo "Setup"
	@echo "  make venv              Create the Python venv and install dependencies"
	@echo "  make model             Train on IEEE-CIS and emit the serving contract"
	@echo "  make model-synthetic   Same contract from generated data, no Kaggle needed"
	@echo "  make fixtures          Build the k6 payload fixture from held-out rows"
	@echo ""
	@echo "Build and test"
	@echo "  make build             Compile all services"
	@echo "  make test              Full suite: Python + Java (includes the parity gate)"
	@echo "  make test-py / test-java"
	@echo ""
	@echo "Run (staged -- see the note at the top of this file)"
	@echo "  make infra             Kafka, Schema Registry, Postgres, topics"
	@echo "  make up                Infra + the four services"
	@echo "  make observability     Add Prometheus, Grafana, exporters"
	@echo "  make down              Stop everything"
	@echo "  make clean             Stop and delete volumes (destroys the ledger)"
	@echo ""
	@echo "Verify and measure"
	@echo "  make verify            Assert the running topology matches infra/"
	@echo "  make reconcile         Ledger integrity report"
	@echo "  make load SCENARIO=lt-02-steady"
	@echo "  make chaos EXPERIMENT=ce-08-network-partition"
	@echo "  make chaos-all"

# --- setup -----------------------------------------------------------------

.PHONY: venv
venv:
	cd ml && py -3.12 -m venv .venv && .venv/Scripts/python -m pip install -q -e ".[dev]"

.PHONY: model
model:
	cd ml && ../$(PY) -m tip_ml.check_kaggle
	cd ml && ../$(PY) -m tip_ml.pipeline

.PHONY: model-synthetic
model-synthetic:
	cd ml && ../$(PY) -m tip_ml.pipeline --synthetic

.PHONY: fixtures
fixtures:
	cd ml && ../$(PY) -m tip_ml.load_fixture --rows 5000

.PHONY: dashboards
dashboards:
	$(PY) infra/grafana/build_dashboards.py

# --- build and test --------------------------------------------------------

.PHONY: build
build:
	./gradlew build -x test

.PHONY: test
test: test-py test-java

.PHONY: test-py
test-py:
	cd ml && .venv/Scripts/python -m pytest tests/ -q

.PHONY: test-java
test-java:
	./gradlew test

# --- run -------------------------------------------------------------------

.PHONY: infra
infra:
	$(DC) up -d kafka schema-registry postgres kafka-init

.PHONY: up
up:
	$(DC) up -d

.PHONY: observability
observability:
	$(DC_OBS) up -d prometheus grafana kafka-exporter postgres-exporter cadvisor node-exporter

.PHONY: down
down:
	$(DC_ALL) down

.PHONY: clean
clean:
	$(DC_ALL) down -v

.PHONY: logs
logs:
	$(DC) logs -f --tail=100

.PHONY: ps
ps:
	$(DC_OBS) ps -a

# --- verify and measure ----------------------------------------------------

.PHONY: verify
verify:
	./scripts/verify-stack.sh

.PHONY: reconcile
reconcile:
	@curl -sf http://localhost:8084/reconcile | $(PY) -m json.tool

.PHONY: wait-healthy
wait-healthy:
	./scripts/wait-healthy.sh

.PHONY: load
load:
	$(DC_ALL) --profile load run --rm k6 run /scripts/$(SCENARIO).js

.PHONY: chaos
chaos:
	./scripts/chaos/$(EXPERIMENT).sh

.PHONY: chaos-all
chaos-all:
	./scripts/chaos/run-all.sh
