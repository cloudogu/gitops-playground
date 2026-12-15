#!/usr/bin/env bash
# Dependencies: Bash 3.2+, Helm 3/4, Mike Farah yq v4. No cluster or Docker required.
set -euo pipefail

usage() {
    cat <<'HELP'
Usage: list-images.sh [--output FILE]

Reads GOP chart versions and produces a sorted image list, including optional
chart and build images. Without --output, the list is written to stdout.
With --output, the target file is replaced atomically only after full success.

Requires Helm 3/4, Mike Farah yq v4, and network access to the Helm repositories.
Custom GOP values, additional content charts, and operator mode are not covered.
HELP
}

fail() { printf 'Could not generate image list: %s\n' "$*" >&2; exit 1; }
output=''
while [[ $# -gt 0 ]]; do
    case "$1" in
        --output)
            [[ $# -ge 2 && -n "$2" ]] || fail '--output requires a file path'
            output=$2
            shift 2
            ;;
        -h|--help) usage; exit 0 ;;
        *) fail "Unknown argument: $1" ;;
    esac
done

for tool in helm yq; do
    command -v "$tool" >/dev/null 2>&1 || fail "$tool is missing"
done
yq_version=$(yq --version)
[[ "$yq_version" == *github.com/mikefarah/yq/* && "$yq_version" == *'version v4.'* ]] ||
    fail 'Requires Mike Farah yq v4: https://github.com/mikefarah/yq'

script_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
repo=$(cd -- "$script_dir/.." && pwd)
work=$(mktemp -d "${TMPDIR:-/tmp}/gop-images.XXXXXX")
staging=''
cleanup() {
    rm -rf -- "$work"
    [[ -z "$staging" ]] || rm -f -- "$staging"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
# Keep the user's Helm configuration and cache untouched.
export HELM_CACHE_HOME="$work/cache" HELM_CONFIG_HOME="$work/config" HELM_DATA_HOME="$work/data"

normalize() {
    local image=${1#docker://} first rest
    [[ -n "$image" && "$image" != *[[:space:]\{\}\$\<\>\"\']* ]] ||
        fail "Unresolved image reference: $1"
    first=${image%%/*}
    if [[ "$image" != */* || ( "$first" != *.* && "$first" != *:* && "$first" != localhost ) ]]; then
        image="docker.io/$image"
    fi
    rest=${image#docker.io/}
    if [[ "$image" == docker.io/* && "$rest" != */* ]]; then
        image="docker.io/library/$rest"
    fi
    if [[ "${image##*/}" != *:* && "$image" != *@* ]]; then
        image="$image:latest"
    fi
    printf '%s\n' "$image"
}

image_repository() {
    local image=${1%%@*}
    if [[ "${image##*/}" == *:* ]]; then image=${image%:*}; fi
    printf '%s\n' "$image"
}

# Read each contiguous helm initialization. Fail on incomplete or duplicate definitions.
find "$repo/src/main/java/com/cloudogu/gitops/config" -type f -name '*.java' -exec awk '
    function error(message) { print message > "/dev/stderr"; failed=1; exit 1 }
    FNR == 1 { if (chart != "") error("Incomplete chart definition: " chart) }
    /helm[.]setChart\("/ {
        if (chart != "") error("Incomplete chart definition: " chart)
        split($0, parts, "\""); chart=parts[2]; url=""
    }
    chart != "" && /helm[.]setRepoURL\("/ { split($0, parts, "\""); url=parts[2] }
    chart != "" && /helm[.]setVersion\("/ {
        split($0, parts, "\"")
        if (url == "" || parts[2] == "") error("Incomplete chart definition: " chart)
        print chart "\t" url "\t" parts[2]; chart=""
    }
    END { if (!failed && chart != "") error("Incomplete chart definition: " chart) }
' {} + > "$work/java-charts.tsv"
[[ -s "$work/java-charts.tsv" ]] || fail 'No Java chart definitions found'
cat "$work/java-charts.tsv" > "$work/charts.tsv"
yq -r -N '.dependencies[] | [.name, .repository, (.version | to_string)] | @tsv' \
    "$repo/argocd/cluster-resources/apps/argocd/argocd/Chart.yaml" >> "$work/charts.tsv"
awk -F '\t' '
    NF != 3 || $1 !~ /^[A-Za-z0-9][A-Za-z0-9._-]*$/ || $2 == "" || $3 == "" || seen[$1]++ {
        print "Invalid or duplicate chart definition: " $0 > "/dev/stderr"; exit 1
    }
' "$work/charts.tsv"
LC_ALL=C sort "$work/charts.tsv" > "$work/sorted-charts.tsv"
: > "$work/images.raw"

while IFS=$'\t' read -r chart repo_url version; do
    printf 'Reading %s %s ...\n' "$chart" "$version" >&2
    destination="$work/$chart"
    mkdir -p "$destination"
    helm pull "$chart" --repo "$repo_url" --version "$version" --untar --untardir "$destination" >&2
    [[ -f "$destination/$chart/Chart.yaml" ]] || fail "Chart missing after download: $chart"
    flags=()
    # Conservative inventory: render selected optional features locally, without deploying.
    # Versions remain owned by charts. Review these switches when chart interfaces change.
    case "$chart" in
        kube-prometheus-stack)
            flags=(--set kubeStateMetrics.enabled=false --set nodeExporter.enabled=false
                --set grafana.persistence.enabled=true --set grafana.initChownData.enabled=true
                --set-string grafana.dashboards.default.inventory.url=https://example.invalid/dashboard.json
                --set thanosRuler.enabled=true)
            ;;
        vault) flags=(--set injector.enabled=true --set csi.enabled=true) ;;
        argo-cd) flags=(--set redis.exporter.enabled=true --set server.extensions.enabled=true) ;;
        jenkins)
            # Read GOP's default controller override instead of inventing an upstream tag.
            awk -v version="$version" '
                /<#else>/ { alternate=1; next }
                /<\/#if>/ { if (inside) exit; alternate=0 }
                alternate && /^[[:space:]]*image:/ { inside=1; next }
                inside { gsub(/\$\{config[.]jenkins[.]helm[.]version\}/, version); print }
            ' "$repo/argocd/cluster-resources/apps/jenkins/templates/values.ftl.yaml" > "$destination/controller.yaml"
            yq -e '.registry != null and .repository != null and .tag != null' \
                "$destination/controller.yaml" >/dev/null || fail 'Jenkins image override not found'
            yq '{"controller": {"image": .}}' "$destination/controller.yaml" > "$destination/values.yaml"
            flags=(--values "$destination/values.yaml")
            ;;
    esac
    # ${flags[@]+...} also works for empty arrays with nounset on macOS Bash 3.2.
    helm template inventory "$destination/$chart" --namespace inventory \
        ${flags[@]+"${flags[@]}"} > "$destination/manifests.yaml"
    # Pods, init containers, custom resources and embedded Jenkins JCasC agent definitions.
    yq -r -N '.. | select(tag == "!!map") | .image | select(tag == "!!str" and . != "")' \
        "$destination/manifests.yaml" > "$destination/images"
    yq -r -N 'select(.kind == "ConfigMap") | .data // {} | to_entries | .[] |
        select(.key | test("\\.ya?ml$")) | .value | from_yaml |
        .. | select(tag == "!!map") | .image | select(tag == "!!str" and . != "")' \
        "$destination/manifests.yaml" >> "$destination/images"
    # Operators pass images for dynamically created pods through command-line arguments.
    yq -r -N '.. | select(tag == "!!str")' "$destination/manifests.yaml" > "$destination/scalars"
    awk '{
        while (match($0, /--([[:alnum:]_-]*image|prometheus-config-reloader)=[^[:space:]"\047]+/)) {
            value=substr($0, RSTART, RLENGTH); $0=substr($0, RSTART+RLENGTH)
            sub(/^[^=]*=/, "", value); print value
        }
    }' "$destination/scalars" >> "$destination/images"
    [[ -s "$destination/images" ]] || fail "No images found in chart $chart; check the chart interface"
    while IFS= read -r image; do normalize "$image"; done < "$destination/images" >> "$work/images.raw"
done < "$work/sorted-charts.tsv"

bash_image=$(sed -nE 's/.*private String internalBashImage[[:space:]]*=[[:space:]]*"([^"]+)".*/\1/p' \
    "$repo/src/main/java/com/cloudogu/gitops/config/Config.java")
normalize "$bash_image" >> "$work/images.raw"
while IFS= read -r image; do image_repository "$image"; done < "$work/images.raw" > "$work/chart-repositories"

# Read, never execute, mirror-script assignments. Expand only earlier literal ${VARIABLE}s.
awk '
    /^[A-Z][A-Z_0-9]*="/ {
        split($0, parts, "\""); name=parts[1]; sub(/=$/, "", name); value=parts[2]
        while (match(value, /\$\{[A-Z][A-Z_0-9]*\}/)) {
            key=substr(value, RSTART+2, RLENGTH-3)
            if (!(key in variables)) { print "Unknown image variable: " key > "/dev/stderr"; exit 1 }
            value=substr(value, 1, RSTART-1) variables[key] substr(value, RSTART+RLENGTH)
        }
        variables[name]=value
        if (value ~ /^docker:\/\//) print value
    }
' "$repo/scripts/dev/registries/mirror_images_to_registry.sh" > "$work/mirror-images"
while IFS= read -r image; do
    image=$(normalize "$image")
    image_repo=$(image_repository "$image")
    # Current chart references take precedence over stale mirror-script tags.
    if ! grep -Fxq -- "$image_repo" "$work/chart-repositories"; then
        printf '%s\n' "$image" >> "$work/images.raw"
    fi
done < "$work/mirror-images"
yq -r -N '.content.variables.images[] | select(tag == "!!str" and . != "")' \
    "$repo/src/main/resources/application-full.yaml" > "$work/profile-images"
while IFS= read -r image; do normalize "$image"; done < "$work/profile-images" >> "$work/images.raw"
LC_ALL=C sort -u "$work/images.raw" > "$work/images.txt"

if [[ -n "$output" ]]; then
    # Same-directory rename keeps an existing list intact on failure.
    output_dir=$(cd -- "$(dirname -- "$output")" && pwd)
    target="$output_dir/$(basename -- "$output")"
    [[ ! -d "$target" ]] || fail "Target is a directory: $output"
    staging=$(mktemp "$output_dir/.gop-images.XXXXXX")
    cat "$work/images.txt" > "$staging"
    mv -f -- "$staging" "$target"
    staging=''
else
    cat "$work/images.txt"
fi
printf '%s unique images found (including optional features).\n' \
    "$(wc -l < "$work/images.txt" | tr -d '[:space:]')" >&2
