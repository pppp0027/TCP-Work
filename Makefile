.PHONY: help build test run package docker-build up down smoke

help:
	@echo "make build         - compile and run all tests"
	@echo "make test          - run the test suite"
	@echo "make run           - start the service on :8080 (spring-boot:run)"
	@echo "make package       - build the executable jar"
	@echo "make docker-build  - build the Docker image"
	@echo "make up            - docker compose up --build -d"
	@echo "make down          - docker compose down"
	@echo "make smoke         - curl the running service (requires python3)"

build:
	./mvnw -B verify

test:
	./mvnw -B test

run:
	./mvnw spring-boot:run

package:
	./mvnw -B -DskipTests package

docker-build:
	docker build -t tcp-probe-service:local .

up:
	docker compose up --build -d

down:
	docker compose down

smoke:
	./scripts/smoke-test.sh
