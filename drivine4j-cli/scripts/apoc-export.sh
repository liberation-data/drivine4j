#!/usr/bin/env bash
# Regenerates src/test/resources/cli/apoc-export.cypher, which ApocReplay.kt replays: apoc.export.cypher.all of a small
# graph, in cypher-shell format, from the tests' Neo4j image with APOC. Needs Docker; run it through the test lock.
#   drivine4j-cli/scripts/apoc-export.sh
set -euo pipefail
out="$(cd "$(dirname "$0")/.." && pwd)/src/test/resources/cli/apoc-export.cypher"
name=apoc-gen-cf-$$
cleanup() { docker rm -f "$name" >/dev/null 2>&1 || true; }
trap cleanup EXIT
docker run -d --name "$name" -e NEO4J_AUTH=neo4j/password123 -e 'NEO4J_PLUGINS=["apoc"]' \
  -e NEO4J_apoc_export_file_enabled=true neo4j:5.26-community >/dev/null
for i in $(seq 1 90); do
  docker exec "$name" cypher-shell -u neo4j -p password123 'RETURN 1' >/dev/null 2>&1 && break
  sleep 2
done
cs() { docker exec -i "$name" cypher-shell -u neo4j -p password123 "$@"; }
cs <<'CY'
CREATE CONSTRAINT cli_apoc_person_name FOR (p:CliApocPerson) REQUIRE p.name IS UNIQUE;
CREATE INDEX cli_apoc_movie_title FOR (m:CliApocMovie) ON (m.title);
CREATE (ada:CliApocPerson:CliApocActor {name: 'Ada', born: 1964, score: 4.5, tags: ['lead', 'voice'], active: true}),
       (bob:CliApocPerson {name: "Bob O'Brien", born: 1970, note: 'says "hi"\nand leaves'}),
       (cy:CliApocPerson {name: 'Cy'}),
       (m1:CliApocMovie {title: 'The Matrix', released: 1999, opened: date('1999-03-31')}),
       (m2:CliApocMovie {title: 'Speed', released: 1994}),
       (:CliApocTag),
       (ada)-[:ACTED_IN {roles: ['Neo', 'Thomas']}]->(m1),
       (bob)-[:ACTED_IN {roles: ['Agent']}]->(m1),
       (ada)-[:ACTED_IN {roles: ['Jack']}]->(m2),
       (ada)-[:KNOWS {since: 2020}]->(bob),
       (bob)-[:KNOWS]->(cy),
       (cy)-[:KNOWS]->(cy);
CALL apoc.export.cypher.all('all.cypher', {format: 'cypher-shell', batchSize: 3, useOptimizations: {type: 'UNWIND_BATCH', unwindBatchSize: 2}});
CY
# `neo4j --version` prints `neo4j 5.26.32`: the header names the version alone, as the fixture's does.
version=$(docker exec "$name" neo4j --version | tail -n 1)
version=${version##* }
{
  echo "// apoc.export.cypher.all of a small graph, in cypher-shell format, as APOC 5.26 (Neo4j $version) writes it:"
  echo "// {format: 'cypher-shell', batchSize: 3, useOptimizations: {type: 'UNWIND_BATCH', unwindBatchSize: 2}}."
  echo "// ApocReplay.kt says what it holds and what a replay must give. Don't edit it by hand: regenerate it."
  docker exec "$name" cat /var/lib/neo4j/import/all.cypher
} > "$out"
echo "wrote $out"
