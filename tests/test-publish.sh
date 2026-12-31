#!/usr/bin/env bash
# Exercise copies of the release scripts with a synthetic build and no real publisher on PATH.
set -euo pipefail
cd "$(dirname "$0")/.."
tmp=$(mktemp -d "$PWD/.publish-test.XXXXXXXX")
trap 'rm -rf "$tmp"' EXIT
mkdir -p "$tmp"/{scripts,bin,dist}
cp scripts/{publish,after-publish,release,verify-release}.sh "$tmp/scripts/"
cd "$tmp"
for cmd in awk bash basename cat date dirname env grep ls mkdir mv rm sed sort tail; do
  ln -s "$(command -v "$cmd")" "bin/$cmd"
done

v=1.2.3
echo "$v" > VERSION
echo built > dist/.built
touch dist/.native-checksums
for arch in amd64 arm64 arm; do
  mkdir -p "dist/$arch"
  echo mock > "dist/$arch/trackferry"
done
for file in ca-certificates.crt "trackferry-android-$v.apk" "trackferry-windows-$v-x64-setup.exe" \
    "trackferry-tv-$v-android-armeabi-v7a.apk" "trackferry-tv-$v-android-arm64-v8a.apk" \
    "trackferry-$v-fnos-x86.fpk" "trackferry-$v-fnos-arm.fpk"; do
  echo mock > "dist/$file"
done

cat > bin/mock <<'MOCK'
#!/usr/bin/env bash
set -eu
if [[ $scenario == invalid-version ]]; then echo upstream >> events; exit 2; fi
case "${0##*/}:${1:-}" in
  git:rev-parse)
    if [[ $2 == --abbrev-ref ]]; then echo main
    elif [[ $2 == --git-path ]]; then echo RELEASE_MSG
    elif [[ $scenario == prepare* ]]; then exit 1
    else echo built; fi ;;
  git:config)
    echo config >> events
    [[ $* == 'config --local --get-all trackferry.afterPublish' ]] || exit 2
    echo mock-private >&2
    [[ $scenario != config-error ]] || exit 3
    [[ -f setting ]] || exit 1
    cat setting ;;
  git:status|git:merge-base) ;;
  git:fetch|git:push|git:archive|gh:auth)
    if [[ $scenario == build* || $scenario == prepare* ]]; then echo unexpected >> events; fi ;;
  gh:release)
    echo "$2" >> events
    case "$2" in
      view)
        case "$scenario" in
          new*) exit 1 ;;
          draft) printf '%s\n' 'true false' compose.yaml ;;
          prerelease) printf '%s\n' 'false true' compose.yaml ;;
          unknown) echo 'null false' ;;
          complete)
            echo 'false false'
            printf '%s\n' compose.yaml trackferry-homeassistant.zip
            for asset in dist/trackferry-*; do echo "${asset##*/}"; done ;;
          *) echo 'false false' ;;
        esac ;;
      edit) cat >/dev/null ;;
      upload|create) ;;
      *) exit 2 ;;
    esac
    [[ $scenario != *"fail-$2" ]] || exit 1 ;;
  docker:buildx)
    if [[ $scenario == build* ]]; then
      [[ $2 == build && $* != *--push* ]] || exit 1
      echo image >> events
    fi
    echo built ;;
  verify.sh:--list)
    echo list >> events
    for name in go web page design native android tv windows ha; do
      if [[ $scenario == prepare-stale && $name == android ]]; then echo "  · $name"
      else echo "  ✓ $name"; fi
    done ;;
  verify.sh:*)
    echo "verify/${*:-all}" >> events
    [[ $scenario != prepare-fail || $1 != android ]] || exit 9 ;;
  check-release.sh:) echo "check/$(<VERSION)" >> events ;;
  release-notes.sh:*) echo notes ;;
  npm:version) echo "npm/$2" >> ../events ;;
  npm:ci|npm:run|fnpack:cert) ;;
  cp:/etc/*) ;;
  cp:dist/*) [[ -s $1 ]]; echo mock > "$2" ;;
  cp:android-*) [[ -s $2 ]] ;;
  apksigner:verify) printf '%s\n' 'CN=TrackFerry' 'CN=TrackFerry TV' ;;
  check-release.sh:--assets) [[ $scenario != fail-check ]] || exit 1 ;;
  release-body.sh:*) [[ $scenario != fail-body ]] || exit 1; echo notes ;;
  check-release.sh:v*|docker:compose|go:*|perl:*|python3:*|shasum:*|sleep:*) ;;
  *) exit 2 ;;
esac
MOCK
chmod +x bin/mock
for cmd in git gh docker go java perl python3 shasum sleep cp npm fnpack; do ln -s mock "bin/$cmd"; done
for cmd in check-release release-body release-notes verify; do ln -s ../bin/mock "scripts/$cmd.sh"; done

hook="$tmp/mock-private hook"
cat > "$hook" <<'HOOK'
#!/usr/bin/env bash
echo "hook/$#/$*" >> events
echo mock-private
echo mock-private >&2
[[ -z ${PUBLISH_ONLY:-} ]] || exit 99
exit "$(<hook-status)"
HOOK
chmod +x "$hook"
echo 0 > hook-status

count=0
check() {
  local scenario=$1 expected=$2 order=$3 status=0 output actual
  shift 3
  count=$((count+1))
  : > events
  output="$(env -i PATH="$tmp/bin" HOME="$tmp" ANDROID_HOME="$tmp" JAVA_HOME="$tmp" \
    PUBLISH_ONLY=mock-private scenario="$scenario" "$@" 2>&1)" || status=$?
  actual=$(<events)
  [[ $status == "$expected" && ${actual//$'\n'/ } == "$order" ]] ||
    { echo "case $count ($scenario) failed, status $status, events $actual" >&2; exit 1; }
  [[ $output != *mock-private* && $output != *"$tmp"* ]] || { echo "case $count leaked output" >&2; exit 1; }
  if [[ $order == *config* && $expected != 0 ]]; then
    [[ $output == *正式版已发布，下载镜像同步未完成* && $output == *"scripts/after-publish.sh $v"* ]] ||
      { echo "case $count missing recovery instructions" >&2; exit 1; }
  fi
}

publish=scripts/publish.sh
sync=scripts/after-publish.sh
check new 0 'view create config' "$publish"
check missing 0 'view upload edit config' "$publish"
printf '%s\n' "$hook" > setting
check new 0 "view create config hook/1/$v" "$publish"
check missing 0 "view upload edit config hook/1/$v" "$publish"
check complete 0 "view edit config hook/1/$v" "$publish"
check draft 1 'view' "$publish"
check prerelease 1 'view' "$publish"
check unknown 1 'view' "$publish"
check new-fail-create 1 'view create create create' "$publish"
check fail-upload 1 'view upload upload upload' "$publish"
check fail-edit 1 'view upload edit' "$publish"
check fail-body 1 'view upload edit' "$publish"
check fail-check 1 '' "$publish"
check build 0 'image image' "$publish" --build
check dry 2 '' "$publish" --dry-run
check verify 2 '' "$publish" --check
check extra 2 '' "$publish" --rebuild --dry-run
check config-error 1 'view upload edit config' "$publish"
printf '%s\n' "$tmp/missing" > setting
check new 1 'view create config' "$publish"
printf '%s\n' "$hook" > setting

for code in 7 75; do
  echo "$code" > hook-status
  check new "$code" "view create config hook/1/$v" "$publish"
done
check missing 75 "view upload edit config hook/1/$v" "$publish"
check retry 75 "config hook/1/$v" "$sync" "$v"
echo 0 > hook-status
check retry 0 'config hook/1/1.2.2' "$sync" 1.2.2
check trace 0 "config hook/1/$v" bash -x "$sync" "$v"
for bad in latest preview beta v1.2.3 1.2 01.2.3 1.2.3-beta 1.2.3-rc.1 1.2.3+build \
    "1. 2.3" $'1.2.\n3' $'1.2.3\n' --check --dry-run; do
  printf '%s\n' "$bad" > VERSION
  check invalid-version 2 '' "$publish"
  check invalid 2 '' "$sync" "$bad"
done
printf '1.2.3\0beta\n' > VERSION
check invalid-version 2 '' "$publish"
echo "$v" > VERSION
check invalid 2 '' "$sync"
check extra 2 '' "$sync" "$v" extra
for bad in '' "$tmp" "$tmp/VERSION" "./mock-private hook" "$hook --flag" "$hook"$'\n'"$hook" "$hook"$'\n'; do
  printf '%s\n' "$bad" > setting
  check invalid 1 'config' "$sync" "$v"
done

# Exercise the uncached paths using only empty fixtures and local stand-ins.
mkdir -p web android-native android-tv fnos-app .private build-tools/1
touch .private/trackferry-{app,tv}.properties
ln -s ../../bin/mock build-tools/1/apksigner
ln -s "$(command -v sleep)" bin/pause
cat > bin/package <<'MOCK'
#!/usr/bin/env bash
set -eu
[[ ${1:-} != --check ]] || exit 0
case "$0" in
  ./gradlew) name=${PWD##*/}; cd .. ;;
  scripts/build-windows-client.sh) name=windows ;;
  fnos-app/build.sh) name=fnos ;;
  *) exit 2 ;;
esac
echo "$name"
if [[ $scenario == build-parallel ]]; then
  # No job may finish until all four have started.
  : > "started-$name"
  for ((i=0; i<100; i++)); do
    [[ -f started-android-tv && -f started-android-native && -f started-windows && -f started-fnos ]] && exit 0
    pause 0.02
  done
  exit 1
fi
echo "start/$name" >> events
pause 0.02
echo "end/$name" >> events
[[ $scenario != build-fail || $name != android-native ]] || exit 8
MOCK
chmod +x bin/package
for cmd in android-{native,tv}/gradlew scripts/build-windows-client.sh fnos-app/build.sh; do
  ln -s ../bin/package "$cmd"
done
serial=(env TRACKFERRY_SERIAL_BUILDS=1)
verify=
forced=
for name in web design android tv windows ha go page native; do
  verify+="verify/$name "
  forced+="verify/--force $name "
done
packages='start/android-tv end/android-tv start/android-native end/android-native start/windows end/windows start/fnos end/fnos'
for mode in '' TRACKFERRY_SERIAL_BUILDS=0 TRACKFERRY_SERIAL_BUILDS=true; do
  rm -f dist/.built started-*
  check build-parallel 0 'verify/all image image' env ${mode:+"$mode"} "$publish" --build
done
rm -f dist/.built
check build-serial 0 "${verify}list $packages image image" "${serial[@]}" "$publish" --build
[[ -s dist/.built ]]
for log in 电视应用 安卓应用 'Windows 安装包' 飞牛应用包; do [[ -s dist/.logs/$log.log ]]; done
rm -f dist/.built
check build-fail 1 "${verify}list $packages" "${serial[@]}" "$publish" --build
[[ ! -e dist/.built ]]
printf '%s\n' "$hook" > setting
check complete 0 "${forced}list $packages view edit config hook/1/$v" "${serial[@]}" "$publish" --rebuild

prepare=scripts/release.sh
printf '%s\n' '## [未发布]' 'notes' > CHANGELOG.md
printf '%s\n' "version=$v" 'changelog=1.2.4：更新' > fnos-app/manifest
check prepare-fail 9 'verify/web verify/design verify/android' "${serial[@]}" "$prepare" 1.2.4
check prepare-stale 1 "${verify}list" "${serial[@]}" "$prepare" 1.2.4
[[ $(<VERSION) == "$v" && ! -e RELEASE_MSG ]]
check prepare 0 "${verify}list npm/1.2.4 check/1.2.4 ${verify}list" "${serial[@]}" "$prepare" 1.2.4
[[ -s RELEASE_MSG ]]
check prepare 0 'verify/all npm/1.2.4 check/1.2.4 verify/all' "$prepare" 1.2.4
echo "$count publish checks passed"
