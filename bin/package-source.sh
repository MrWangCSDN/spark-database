#!/usr/bin/env bash
set -euo pipefail

project_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$project_dir"

if ! git diff --quiet || ! git diff --cached --quiet; then
  printf '源码工作区存在未提交修改，请先提交后再生成源码包。\n' >&2
  exit 1
fi

version="${SOURCE_VERSION:-1.0.0-SNAPSHOT}"
root_name="tss-compare-source-${version}"
output_dir="$project_dir/target"
mkdir -p "$output_dir"
staging_dir="$(mktemp -d "$output_dir/source-package.XXXXXX")"
trap 'rm -rf "$staging_dir"' EXIT

mkdir -p "$staging_dir/$root_name"
git archive HEAD pom.xml shared compare-service compare-spark bin config sql README.md docs start.sh stop.sh tests \
  | tar -x -C "$staging_dir/$root_name"
git rev-parse HEAD > "$staging_dir/$root_name/SOURCE-COMMIT.txt"

# Put the built frontend inside backend resources, so the source ZIP needs no UI project.
test -s compare-ui/dist/index.html || {
  printf '缺少已构建前端：请先在外网执行 mvn verify，再生成源码包。\n' >&2
  exit 1
}
static_dir="$staging_dir/$root_name/compare-service/src/main/resources/static"
mkdir -p "$static_dir"
cp -R compare-ui/dist/. "$static_dir/"

required=(
  pom.xml
  shared/src/main/java/cn/sunline/tss/compare/storage/FullSampleTables.java
  compare-service/pom.xml
  compare-spark/pom.xml
  compare-service/src/main/resources/static/index.html
  docs/migration/intranet-build.md
  sql/add_bcomp_duplicate_keys_new.sql
  sql/add_bcomp_duplicate_keys_gdb.sql
  sql/add_bcomp_max_partition_num_new.sql
  sql/add_bcomp_max_partition_num_gdb.sql
  sql/add_bcomp_full_archive_filters_new.sql
  sql/add_bcomp_full_archive_filters_gdb.sql
  docs/migration/full-archive-rules.md
)
for file in "${required[@]}"; do
  test -f "$staging_dir/$root_name/$file" || {
    printf '源码包缺少必要文件：%s\n' "$file" >&2
    exit 1
  }
done

# Curated parser supplement only; never copy an entire Maven cache or settings.
parser_repo="${SOURCE_JSQLPARSER_REPO:-$HOME/.m2/repository/com/github/jsqlparser/jsqlparser/4.9}"
offline_dir="$staging_dir/$root_name/offline-maven"
mkdir -p "$offline_dir/com/github/jsqlparser/jsqlparser/4.9"
for extension in jar pom; do
  parser_file="jsqlparser-4.9.$extension"
  test -s "$parser_repo/$parser_file" || {
    printf '缺少离线解析库：%s\n' "$parser_repo/$parser_file" >&2
    exit 1
  }
  cp "$parser_repo/$parser_file" "$offline_dir/com/github/jsqlparser/jsqlparser/4.9/"
done
# Exact build-plugin closure; no settings, credentials or unrelated cached artifacts.
maven_repo="${SOURCE_MAVEN_REPO:-$HOME/.m2/repository}"
while IFS=: read -r group artifact artifact_version artifact_type; do
  [[ -z "$group" || "$group" == \#* ]] && continue
  group_path="$(printf '%s' "$group" | tr '.' '/')"
  relative="$group_path/$artifact/$artifact_version"
  mkdir -p "$offline_dir/repository/$relative"
  extensions=(pom)
  [[ "$artifact_type" == jar ]] && extensions+=(jar)
  for extension in "${extensions[@]}"; do
    filename="$artifact-$artifact_version.$extension"
    test -s "$maven_repo/$relative/$filename" || { printf '缺少离线构建依赖：%s\n' "$relative/$filename" >&2; exit 1; }
    cp "$maven_repo/$relative/$filename" "$offline_dir/repository/$relative/"
    printf '%s>=\n' "$filename" >> "$offline_dir/repository/$relative/_remote.repositories"
  done
done < bin/offline-maven-artifacts.txt
cat > "$offline_dir/install.sh" <<'INSTALL'
#!/usr/bin/env bash
set -euo pipefail
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
repo="${1:-$HOME/.m2/repository}"
mkdir -p "$repo"
cp -R "$here/repository/." "$repo/"
parser="com/github/jsqlparser/jsqlparser/4.9"
mkdir -p "$repo/$parser"
cp "$here/$parser/"* "$repo/$parser/"
printf 'jsqlparser-4.9.jar>=\njsqlparser-4.9.pom>=\n' > "$repo/$parser/_remote.repositories"
printf '已安装新增解析库和构建插件至 %s\n' "$repo"
INSTALL
chmod +x "$offline_dir/install.sh"
cat > "$offline_dir/README.md" <<'OFFLINE'
# 新增解析库与构建插件离线补充

包含官方JSQLParser4.9，以及build-helper-maven-plugin3.4.0的完整运行依赖和父POM/BOM；不含完整项目依赖缓存。
在解压后的源码根目录执行（非默认本地仓库时，参数填写settings.xml中的localRepository路径）：

```bash
bash offline-maven/install.sh
# 或 bash offline-maven/install.sh /your/maven-repository
```

其余原有BES、Spark、JDBC等依赖仍由企业镜像提供。安装脚本不修改settings.xml，也不需要Node或Python。
OFFLINE
(cd "$offline_dir" && find . -type f ! -name SHA256SUMS -exec shasum -a 256 {} \; > SHA256SUMS)

archive="$output_dir/${root_name}.zip"
rm -f "$archive" "$archive.sha256"
(cd "$staging_dir" && zip -qr "$archive" "$root_name")
(cd "$output_dir" && shasum -a 256 "$(basename "$archive")" > "$(basename "$archive").sha256")

printf '源码包：%s\n' "$archive"
printf '校验文件：%s.sha256\n' "$archive"
