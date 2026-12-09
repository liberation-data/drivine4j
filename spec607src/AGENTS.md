# Notes for coding agents

This repository is the Drivine Cypher spec: what each Cypher statement gives on each store, which the three Drivine
libraries copy by tag, and in `compiler/` the shared Cypher compiler they run. `compiler/README.md` describes the
compiler, its checks and its release.

## A change to the compiled SQL updates the corpus's digest

`compiler/corpus/` pins the compiled SQL of every statement in the corpus, a line for each (`compiler/README.md`, "The
corpus's digest"). A pull request that changes the SQL the compiler writes, or adds or edits spec statements, touches
`compiler/corpus/` too: run `./gradlew corpusDigest` in `compiler/` and commit what it writes. Its diff then names each
statement the change touches, for the reviewer. `./gradlew corpusDigestCheck`, which CI runs, fails where it wasn't run.

Don't edit the digest by hand, and don't merge it line by line. Where `compiler/corpus/` conflicts in a merge or a
rebase, take either side and write it again, in `compiler/`: `git checkout --theirs corpus && ./gradlew corpusDigest`.
