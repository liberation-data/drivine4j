// apoc.export.cypher.all of a small graph, in cypher-shell format, as APOC 5.26 (Neo4j 5.26.32) writes it:
// {format: 'cypher-shell', batchSize: 3, useOptimizations: {type: 'UNWIND_BATCH', unwindBatchSize: 2}}.
// ApocReplay.kt says what it holds and what a replay must give. Don't edit it by hand: regenerate it.
:begin
CREATE RANGE INDEX FOR (n:CliApocMovie) ON (n.title);
CREATE CONSTRAINT cli_apoc_person_name FOR (node:CliApocPerson) REQUIRE (node.name) IS UNIQUE;
CREATE CONSTRAINT UNIQUE_IMPORT_NAME FOR (node:`UNIQUE IMPORT LABEL`) REQUIRE (node.`UNIQUE IMPORT ID`) IS UNIQUE;
:commit
CALL db.awaitIndexes(300);
:begin
UNWIND [{name:"Bob O'Brien", properties:{note:"says \"hi\"\nand leaves", born:1970}}, {name:"Cy", properties:{}}] AS row
CREATE (n:CliApocPerson{name: row.name}) SET n += row.properties;
UNWIND [{name:"Ada", properties:{score:4.5, born:1964, active:true, tags:["lead", "voice"]}}] AS row
CREATE (n:CliApocPerson{name: row.name}) SET n += row.properties SET n:CliApocActor;
:commit
:begin
UNWIND [{_id:5, properties:{}}] AS row
CREATE (n:`UNIQUE IMPORT LABEL`{`UNIQUE IMPORT ID`: row._id}) SET n += row.properties SET n:CliApocTag;
UNWIND [{_id:3, properties:{opened:date('1999-03-31'), title:"The Matrix", released:1999}}, {_id:4, properties:{title:"Speed", released:1994}}] AS row
CREATE (n:`UNIQUE IMPORT LABEL`{`UNIQUE IMPORT ID`: row._id}) SET n += row.properties SET n:CliApocMovie;
:commit
:begin
UNWIND [{start: {name:"Ada"}, end: {_id:3}, properties:{roles:["Neo", "Thomas"]}}, {start: {name:"Ada"}, end: {_id:4}, properties:{roles:["Jack"]}}] AS row
MATCH (start:CliApocPerson{name: row.start.name})
MATCH (end:`UNIQUE IMPORT LABEL`{`UNIQUE IMPORT ID`: row.end._id})
CREATE (start)-[r:ACTED_IN]->(end) SET r += row.properties;
UNWIND [{start: {name:"Bob O'Brien"}, end: {_id:3}, properties:{roles:["Agent"]}}] AS row
MATCH (start:CliApocPerson{name: row.start.name})
MATCH (end:`UNIQUE IMPORT LABEL`{`UNIQUE IMPORT ID`: row.end._id})
CREATE (start)-[r:ACTED_IN]->(end) SET r += row.properties;
:commit
:begin
UNWIND [{start: {name:"Bob O'Brien"}, end: {name:"Cy"}, properties:{}}, {start: {name:"Cy"}, end: {name:"Cy"}, properties:{}}] AS row
MATCH (start:CliApocPerson{name: row.start.name})
MATCH (end:CliApocPerson{name: row.end.name})
CREATE (start)-[r:KNOWS]->(end) SET r += row.properties;
UNWIND [{start: {name:"Ada"}, end: {name:"Bob O'Brien"}, properties:{since:2020}}] AS row
MATCH (start:CliApocPerson{name: row.start.name})
MATCH (end:CliApocPerson{name: row.end.name})
CREATE (start)-[r:KNOWS]->(end) SET r += row.properties;
:commit
:begin
MATCH (n:`UNIQUE IMPORT LABEL`)  WITH n LIMIT 3 REMOVE n:`UNIQUE IMPORT LABEL` REMOVE n.`UNIQUE IMPORT ID`;
:commit
:begin
DROP CONSTRAINT UNIQUE_IMPORT_NAME;
:commit
