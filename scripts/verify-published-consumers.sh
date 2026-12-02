#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
repository="$PWD/build/consumer-repo"
version="${1:?Expected publication version}"
consumer_args=("-Pmuyun.consumer.repository=$repository" "-Pmuyun.consumer.version=$version")

if ! command -v docker >/dev/null || ! docker info >/dev/null; then
  echo "Docker is required for the published Spring Boot consumer's PostgreSQL smoke test." >&2
  exit 1
fi

for sample in starter-minimal quarkus-minimal; do
  ./gradlew -p "samples/$sample" "${consumer_args[@]}" build
done

container=$(docker run --rm -d --publish 127.0.0.1::5432 \
  -e POSTGRES_DB=testdb -e POSTGRES_USER=testuser -e POSTGRES_PASSWORD=testpass postgres:17-alpine)
trap 'docker rm -f "$container" >/dev/null 2>&1 || true' EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

for ((attempt = 0; attempt < 30; attempt++)); do
  if docker exec "$container" pg_isready -h 127.0.0.1 -U testuser -d testdb >/dev/null 2>&1; then
    break
  fi
  sleep 1
done
if ! docker exec "$container" pg_isready -h 127.0.0.1 -U testuser -d testdb; then
  docker logs "$container" >&2
  exit 1
fi

address=$(docker port "$container" 5432/tcp)
./gradlew -p samples/starter-minimal "${consumer_args[@]}" bootRun \
  --args="--spring.datasource.url=jdbc:postgresql://$address/testdb --spring.datasource.username=testuser --spring.datasource.password=testpass"

counts=$(docker exec "$container" psql -X -At -v ON_ERROR_STOP=1 -U testuser -d testdb \
  -c 'SELECT (SELECT COUNT(*) FROM sample_tx_sql), (SELECT COUNT(*) FROM sample_tx_orm)')
if [[ "$counts" != '0|0' ]]; then
  printf 'Published Spring Boot consumer left rows after rollback: SQL|ORM = %s\n' "$counts" >&2
  exit 1
fi
echo 'Published Spring Boot consumer verified: both writes rolled back.'
