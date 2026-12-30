#!/usr/bin/env bash
# Exercises release metadata without a signing key, Git writes, a real tag or the network.
set -euo pipefail
cd "$(dirname "$0")/../.."
root=$PWD
script="$root/.github/workflows/build-release-notes.py"
workflow="$root/.github/workflows/custom-release.yml"
version=$(python3 "$script" --default-version)
[[ -n "$version" ]]
grep -Fq 'body_path: dist/RELEASE_NOTES.md' "$workflow"

tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
# Run the actual workflow metadata block for an empty manual form and a tag push.
sed -n '/^      - name: Resolve version & tag metadata/,/^      - name: Run unit tests/p' "$workflow" |
    sed '1,/^        run: |$/d; /^      - name:/d; s/^          //' > "$tmp/resolve"
export GITHUB_OUTPUT="$tmp/meta" GITHUB_RUN_NUMBER=30 GITHUB_RUN_ATTEMPT=2
export INPUT_VER='' INPUT_TAG='' INPUT_PRE=''
GITHUB_EVENT_NAME=workflow_dispatch GITHUB_REF_TYPE=branch bash "$tmp/resolve"
grep -Fxq "version_name=$version" "$GITHUB_OUTPUT"
grep -Fq "tag_name=v$version-" "$GITHUB_OUTPUT"
grep -Fxq "version_code=30003002" "$GITHUB_OUTPUT"
GITHUB_EVENT_NAME=push GITHUB_REF_TYPE=tag GITHUB_REF_NAME=v7.8.9 bash "$tmp/resolve"
grep -Fxq 'version_name=7.8.9' "$GITHUB_OUTPUT"

mkdir "$tmp/dist"
database=core/src/main/java/org/ezbook/server/db/AppDatabase.kt
mkdir -p "$tmp/$(dirname "$database")"
cp "$database" "$tmp/$database"
cd "$tmp"
printf 'release-fixture' > dist/demo.apk
(cd dist && sha256sum demo.apk > SHA256SUMS.txt)
cat > badging <<'META'
package: name='org.example' versionCode='12345' versionName='7.8.9'
minSdkVersion:'35'
targetSdkVersion:'36'
native-code: 'arm64-v8a'
META
cat > CHANGELOG.md <<'LOG'
## v7.8.90
wrong prefix
## v7.8.9-beta
exact preview
## v7.8.9
release body
### 细节
- 保留子标题与中文
## v7.8.8
older version
LOG
notes=dist/RELEASE_NOTES.md
generate() {
    python3 "$script" --tag "$1" --version 7.8.9 --code 12345 --signing test-fixture \
        --apk dist/demo.apk --badging badging
}
generate v7.8.9
for expected in 'release body' '### 细节' '保留子标题与中文' 'GPL-3.0' 'Ankio' org.example 12345 test-fixture arm64-v8a \
    "$(cut -d' ' -f1 dist/SHA256SUMS.txt)"; do
    grep -Fq "$expected" "$notes"
done
if grep -Eq 'wrong prefix|exact preview|older version' "$notes"; then exit 1; fi
generate v7.8.9-beta
grep -Fxq 'exact preview' "$notes"
if grep -q 'release body' "$notes"; then exit 1; fi
generate snapshot
grep -Fxq 'release body' "$notes"

# Mock only read-only Git queries to verify annotated and missing tag fallbacks.
cat > git <<'GIT'
#!/usr/bin/env bash
case "$*" in
    'cat-file -t refs/tags/annotated') echo tag ;;
    'cat-file tag refs/tags/annotated') printf 'tag annotated\n\nannotated body\n-----BEGIN PGP SIGNATURE-----\nsignature\n' ;;
    'cat-file -t refs/tags/snapshot') exit 1 ;;
    'log -1 --format=%s HEAD') echo 'current commit' ;;
    *) exit 2 ;;
esac
GIT
chmod +x git
export PATH="$tmp:$PATH"
echo '## v7.8.90' > CHANGELOG.md
generate annotated
grep -Fxq 'annotated body' "$notes"
if grep -q 'signature' "$notes"; then exit 1; fi
generate snapshot
grep -Fxq 'current commit' "$notes"
printf 'tampered' >> dist/demo.apk
if generate snapshot 2>/dev/null; then exit 1; fi
echo 'PASS release metadata, exact sections, version and Git fallbacks, APK checksum'
