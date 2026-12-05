# floci-oci repo tasks.

.PHONY: build run test package

build: ## Compile and package (skip tests)
	./mvnw clean package -DskipTests

test: ## Run the unit/integration test suite
	./mvnw test

run: ## Start in dev mode on port 4599
	./mvnw quarkus:dev

package: build

# ── OCI reference sources ────────────────────────────────────────────────────
#
# Shallow clones of the official OCI SDKs / CLI / Terraform provider under the
# gitignored local/oracle/. These are the wire-contract reference: see
# "OCI Source as Reference" in AGENTS.md. Idempotent: clones if missing,
# otherwise moves to the upstream default-branch tip. `git pull --ff-only`
# cannot do that on a depth-1 clone (the new tip shares no history with the
# old one), so existing checkouts are fetched at depth 1 and hard-reset to
# FETCH_HEAD. A checkout with local changes is skipped, never reset; so is one
# holding ignored files at paths the new upstream commit tracks, because
# `git status` does not report ignored files and the reset would overwrite them.

REF_REPOS = oci-go-sdk oci-java-sdk oci-python-sdk oci-typescript-sdk oci-cli terraform-provider-oci

.PHONY: refs

refs: ## Download/refresh the OCI reference checkouts into local/oracle/
	@mkdir -p local/oracle
	@failed=""; \
	for repo in $(REF_REPOS) fn; do \
		case $$repo in \
			fn) url="https://github.com/fnproject/fn.git" ;; \
			*)  url="https://github.com/oracle/$$repo.git" ;; \
		esac; \
		dir="local/oracle/$$repo"; \
		if [ -d "$$dir/.git" ]; then \
			if [ -n "$$(git -C "$$dir" status --porcelain)" ]; then \
				echo "skipping $$repo: local changes in $$dir"; \
				continue; \
			fi; \
			echo "updating $$repo"; \
			if ! git -C "$$dir" fetch --quiet --depth 1 origin HEAD; then \
				failed="$$failed $$repo"; \
				continue; \
			fi; \
			ignored="$$(git -C "$$dir" ls-files --others --ignored --exclude-standard)"; \
			if [ -n "$$ignored" ] && git -C "$$dir" ls-tree -r --name-only FETCH_HEAD | grep -Fxq -- "$$ignored"; then \
				echo "skipping $$repo: upstream now tracks ignored local files in $$dir"; \
				continue; \
			fi; \
			git -C "$$dir" reset --quiet --hard FETCH_HEAD || failed="$$failed $$repo"; \
		else \
			echo "cloning $$repo"; \
			git clone --quiet --depth 1 "$$url" "$$dir" || failed="$$failed $$repo"; \
		fi; \
	done; \
	if [ -n "$$failed" ]; then echo "refs failed for:$$failed"; exit 1; fi

# ── Compatibility suites ─────────────────────────────────────────────────────
#
# Each suite is a Docker image whose entrypoint runs the tests and writes JUnit
# XML to /results. `make compat-docker` runs every suite against a compose-built
# emulator; the test-*-compat targets run a single suite against an emulator
# already listening on localhost:4599 (e.g. `make run`).

COMPAT_NETWORK ?= floci_oci_default
COMPAT_SUITES  ?= sdk-test-java sdk-test-python sdk-test-cli compat-terraform compat-opentofu sdk-test-go
LOCAL_ENDPOINT ?= http://localhost:4599
HOST_OVERRIDES = oci_identity.IdentityClient=$(LOCAL_ENDPOINT);oci_object_storage.ObjectStorageClient=$(LOCAL_ENDPOINT);oci_containerengine.ContainerEngineClient=$(LOCAL_ENDPOINT)

.PHONY: compat-docker test-java-compat test-python-compat test-cli-compat test-terraform-compat test-opentofu-compat

test-java-compat: ## Run the oci-java-sdk suite against a locally running emulator
	cd compatibility-tests/sdk-test-java && FLOCI_OCI_ENDPOINT=$(LOCAL_ENDPOINT) mvn test

test-python-compat: ## Run the oci Python SDK suite against a locally running emulator (needs `pip install -r requirements.txt`)
	cd compatibility-tests/sdk-test-python && FLOCI_OCI_ENDPOINT=$(LOCAL_ENDPOINT) python3 -m pytest --junitxml=/tmp/floci-oci-py-junit.xml

test-go-compat: ## Run the oci-go-sdk suite against a locally running emulator (go.sum is gitignored, so tidy first)
	cd compatibility-tests/sdk-test-go && go mod tidy && FLOCI_OCI_ENDPOINT=$(LOCAL_ENDPOINT) go test -v ./...

test-cli-compat: ## Run the oci-cli suite against a locally running emulator (needs: oci, bats, jq)
	cd compatibility-tests/sdk-test-cli && FLOCI_OCI_ENDPOINT=$(LOCAL_ENDPOINT) bats test/

test-terraform-compat: ## Run the Terraform IaC suite against a locally running emulator
	cd compatibility-tests/compat-terraform && FLOCI_OCI_ENDPOINT=$(LOCAL_ENDPOINT) TF_BIN=terraform bats test/

test-opentofu-compat: ## Run the OpenTofu IaC suite against a locally running emulator
	cd compatibility-tests/compat-opentofu && FLOCI_OCI_ENDPOINT=$(LOCAL_ENDPOINT) TF_BIN=tofu bats test/

compat-docker: ## Build the emulator + suite images and run every suite on a shared network
	FLOCI_OCI_SERVICES_OKE_ENDPOINT_MODE=network FLOCI_OCI_SERVICES_DATABASE_MOCK=true docker compose up -d --build
	@set -e; for suite in $(COMPAT_SUITES); do \
		echo "=== $$suite ==="; \
		docker build -t floci-oci-compat-$$suite compatibility-tests/$$suite; \
		mkdir -p test-results/$$suite; \
		docker run --rm --network $(COMPAT_NETWORK) \
			-e FLOCI_OCI_ENDPOINT=http://floci-oci:4599 \
			-v $(CURDIR)/test-results/$$suite:/results \
			floci-oci-compat-$$suite; \
	done
	docker compose down

# The strict leg: the same compose emulator with signature-verification=strict and
# require-signature=true. A throwaway key pair is generated per run; the emulator trusts its
# public half (trusted-public-keys), and each suite signs with it through FLOCI_OCI_KEY_FILE and
# FLOCI_OCI_KEY_FINGERPRINT. Set MAVEN_ARGS (Java), BATS_TESTS (CLI), PYTEST_ADDOPTS (Python) or
# GO_TEST_RUN (Go) to narrow a suite. Every
# suite runs, and an exit trap tears the emulator down on every path (a failing suite, a failed
# start or an interrupted run): a leftover emulator would still trust the previous run's key.

COMPAT_STRICT_SUITES ?= sdk-test-java sdk-test-cli sdk-test-python sdk-test-go
COMPAT_STRICT_KEYS   ?= $(CURDIR)/test-results/strict-keys
COMPOSE_STRICT        = COMPAT_STRICT_KEYS=$(COMPAT_STRICT_KEYS) docker compose -f docker-compose.yml -f compatibility-tests/docker-compose.strict.yml

compat-docker-strict: ## Run the SDK and CLI suites against an emulator in strict signature verification mode
	@mkdir -p $(COMPAT_STRICT_KEYS)
	openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out $(COMPAT_STRICT_KEYS)/compat_key.pem 2>/dev/null
	openssl pkey -in $(COMPAT_STRICT_KEYS)/compat_key.pem -pubout -out $(COMPAT_STRICT_KEYS)/compat_key.pub
	chmod 644 $(COMPAT_STRICT_KEYS)/compat_key.pem $(COMPAT_STRICT_KEYS)/compat_key.pub
	@trap '$(COMPOSE_STRICT) down' EXIT INT TERM; \
	FLOCI_OCI_SERVICES_OKE_ENDPOINT_MODE=network FLOCI_OCI_SERVICES_DATABASE_MOCK=true $(COMPOSE_STRICT) up -d --build --force-recreate || exit 1; \
	status=0; \
	fingerprint=$$(openssl pkey -in $(COMPAT_STRICT_KEYS)/compat_key.pem -pubout -outform DER | openssl md5 -c | awk '{print $$NF}'); \
	for suite in $(COMPAT_STRICT_SUITES); do \
		echo "=== $$suite (strict) ==="; \
		docker build -t floci-oci-compat-$$suite compatibility-tests/$$suite || status=1; \
		mkdir -p test-results/$$suite-strict; \
		docker run --rm --network $(COMPAT_NETWORK) \
			-e FLOCI_OCI_ENDPOINT=http://floci-oci:4599 \
			-e FLOCI_OCI_KEY_FILE=/keys/compat_key.pem \
			-e FLOCI_OCI_KEY_FINGERPRINT=$$fingerprint \
			-e MAVEN_ARGS -e BATS_TESTS -e PYTEST_ADDOPTS -e GO_TEST_RUN \
			-v $(COMPAT_STRICT_KEYS):/keys:ro \
			-v $(CURDIR)/test-results/$$suite-strict:/results \
			floci-oci-compat-$$suite || status=1; \
	done; \
	exit $$status
