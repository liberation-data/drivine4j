## Building from Source

The Cypher compiler is [drivine-cypher-spec](https://github.com/liberation-data/drivine-cypher-spec)'s, at the version
`gradle/cypher-compiler.properties` pins. A release is fetched from Maven Central into the checkout; a commit between
releases (`0.0.0-<commit>`) is built and published there. Run the script once, and again after the pin moves.

The build reads its dependencies and plugins from Google's mirror of Maven Central
(`https://maven-central.storage-download.googleapis.com/maven2/`) first, then from Maven Central and the Gradle Plugin
Portal: Central refuses a CI runner now and then (429 Too Many Requests), which fails a build that asks it first.

```bash
# The pinned Cypher compiler, where it is a commit's build, into .compiler-repo (a clone of drivine-cypher-spec is made in build/, or pass a checkout)
scripts/compiler-local.sh

# Run tests
./gradlew test

# Build library
./gradlew build

# Publish to local Maven (~/.m2/repository)
./gradlew publishToMavenLocal
```

Releases are published to Maven Central by CI from a `vX.Y.Z` tag: see [RELEASING.md](../RELEASING.md).

