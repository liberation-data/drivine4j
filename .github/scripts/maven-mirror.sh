#!/usr/bin/env bash
# Publishes a release's signed bundle, the same zip the release uploads to the Maven Central Portal, to Drivine's own
# Maven repository, https://maven.liberation-data.com: a commit to liberation-data/maven, whose main branch GitHub Pages
# serves. GitHub Pages takes no upload (no HTTP PUT), so no Gradle or Maven repository can publish there; this pushes
# the files instead.
#
#   maven-mirror.sh <signed bundle zip> <version>
#
# - The artifacts are the bundle's own bytes: each jar, POM, Gradle module file, signature (.asc) and checksum is copied
#   as the bundle holds it, so a version is the same bytes here as on Central. Each artifact's maven-metadata.xml, which
#   lists the versions this repository holds, is written here, as a repository writes it, and is in no bundle.
# - Only the artifacts MIRROR_KEEP names (an extended regular expression of artifactIds, matched whole) are published:
#   the ones a JVM build resolves. The repository's site is capped at 1 GB; the compiler's other targets go out on npm
#   and PyPI as well as Central.
# - A version is published once. Run again with the same bytes (a re-run of the release), it publishes nothing; with
#   other bytes under a version already there, it fails and changes nothing.
# - Only a release version, x.y.z, is published. Another, such as a pre-release (x.y.z-rc.1), is passed over, not failed,
#   so its release goes on to Central.
# - DRIVINE_MAVEN_TOKEN, a token that may write liberation-data/maven's contents and nothing else, is read from the
#   environment, and given to git alone, as a header, never in a URL or on a command line.
set -euo pipefail

bundle=${1:?usage: maven-mirror.sh <signed bundle zip> <version>}
version=${2:?usage: maven-mirror.sh <signed bundle zip> <version>}
if [[ ! "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
    echo "::warning::$version is no release version (x.y.z), so it isn't published to maven.liberation-data.com."
    exit 0
fi
[[ -n "${DRIVINE_MAVEN_TOKEN:-}" ]] || { echo "::error::DRIVINE_MAVEN_TOKEN isn't set, so nothing is published to maven.liberation-data.com."; exit 1; }
[[ -n "${MIRROR_KEEP:-}" ]] || { echo "::error::MIRROR_KEEP isn't set: name the artifactIds to publish."; exit 1; }
token=$DRIVINE_MAVEN_TOKEN
unset DRIVINE_MAVEN_TOKEN
repository=${MIRROR_REPOSITORY:-https://github.com/liberation-data/maven.git}

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

unzip -q "$bundle" -d "$work/bundle"
# Files and directories alone: a link would be published as one, or followed by diff into the runner's files.
[[ -z "$(find "$work/bundle" ! -type f ! -type d -print -quit)" ]] || { echo "::error::$bundle holds an entry that is neither a file nor a directory, such as a link."; exit 1; }
[[ -d "$work/bundle/org/drivine" ]] || { echo "::error::$bundle holds no org/drivine."; exit 1; }
kept=()
for dir in "$work"/bundle/org/drivine/*/; do
    artifact=$(basename "$dir")
    if [[ "$artifact" =~ ^(${MIRROR_KEEP})$ ]]; then
        [[ -d "$dir/$version" ]] || { echo "::error::$bundle holds no $artifact $version."; exit 1; }
        kept+=("$artifact")
    fi
done
(( ${#kept[@]} )) || { echo "::error::$bundle holds no artifact MIRROR_KEEP names ($MIRROR_KEEP)."; exit 1; }
echo "Publishing ${kept[*]} $version to maven.liberation-data.com."

# git is given the token as a header, from its environment, for this repository alone.
auth=$(printf 'x-access-token:%s' "$token" | base64 | tr -d '\n')
# GitHub masks the secret, not its base64: mask that too, in case git's answer quotes it.
[[ -z "${GITHUB_ACTIONS:-}" ]] || echo "::add-mask::$auth"
git_() { GIT_CONFIG_COUNT=1 GIT_CONFIG_KEY_0="http.$repository.extraheader" GIT_CONFIG_VALUE_0="Authorization: Basic $auth" git "$@"; }

# GNU's md5sum and sha*sum where there (Linux), else macOS's md5 and shasum.
digest() {
    if command -v "${1}sum" > /dev/null; then "${1}sum" "$2"
    elif [[ "$1" == md5 ]]; then md5 -r "$2"
    else shasum -a "${1#sha}" "$2"; fi | cut -d' ' -f1
}

# Each artifact's maven-metadata.xml, of every release version there, its latest the highest, and its checksums.
metadata() {
    local dest=$1 artifact=$2 versions latest
    versions=$(find "$dest" -mindepth 1 -maxdepth 1 -type d -exec basename {} \; | grep -E '^[0-9]+\.[0-9]+\.[0-9]+$' | sort -t. -k1,1n -k2,2n -k3,3n)
    latest=$(tail -n 1 <<< "$versions")
    {
        echo '<?xml version="1.0" encoding="UTF-8"?>'
        echo '<metadata>'
        echo '  <groupId>org.drivine</groupId>'
        echo "  <artifactId>$artifact</artifactId>"
        echo '  <versioning>'
        echo "    <latest>$latest</latest>"
        echo "    <release>$latest</release>"
        echo '    <versions>'
        sed 's|.*|      <version>&</version>|' <<< "$versions"
        echo '    </versions>'
        echo "    <lastUpdated>$(date -u +%Y%m%d%H%M%S)</lastUpdated>"
        echo '  </versioning>'
        echo '</metadata>'
    } > "$dest/maven-metadata.xml"
    for kind in md5 sha1 sha256 sha512; do digest "$kind" "$dest/maven-metadata.xml" > "$dest/maven-metadata.xml.$kind"; done
}

# Another release (the compiler's and drivine4j's run apart) may push between the clone and the push: then the whole of
# it is done again on the new head, metadata and all.
for attempt in 1 2 3; do
    rm -rf "$work/site"
    git_ clone -q --depth 1 --branch main "$repository" "$work/site"
    for artifact in "${kept[@]}"; do
        from="$work/bundle/org/drivine/$artifact/$version"
        dest="$work/site/org/drivine/$artifact"
        if [[ -e "$dest/$version" ]]; then
            # Byte for byte, every file either side: a file added, missing or changed is other bytes.
            if ! diff -r -q "$from" "$dest/$version" > /dev/null; then
                echo "::error::org.drivine:$artifact:$version is already on maven.liberation-data.com with other bytes. A version is published once."
                exit 1
            fi
            continue
        fi
        mkdir -p "$dest"
        cp -R "$from" "$dest/$version"
        metadata "$dest" "$artifact"
    done
    git -C "$work/site" add -A
    if git -C "$work/site" diff --cached --quiet; then
        echo "${kept[*]} $version: already on maven.liberation-data.com, the same bytes."
        exit 0
    fi
    git -C "$work/site" -c user.name="Drivine release" -c user.email="noreply@liberation-data.com" \
        commit -q -m "org.drivine ${kept[*]} $version" -m "From ${GITHUB_REPOSITORY:-a release}${GITHUB_RUN_ID:+, run $GITHUB_RUN_ID}."
    if git_ -C "$work/site" push -q origin HEAD:main; then
        echo "Published ${kept[*]} $version to maven.liberation-data.com."
        exit 0
    fi
    echo "liberation-data/maven moved on before the push (try $attempt of 3): publishing again on its new head."
    sleep $((attempt * 5))
done
echo "::error::Couldn't push to liberation-data/maven after 3 tries."
exit 1
