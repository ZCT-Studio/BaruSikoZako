Root CHANGELOG file documents **player-facing** changes and is used directly for GitHub Releases and MOD platform release notes.
<br> 根更新日志文件记录**面向玩家**的改动，内容会直接用于 GitHub Release 与模组平台的更新说明。

Internal-only changes (such as refactoring, build configuration, and documentation maintenance) are not listed.
<br> 纯内部的调整（重构、构建配置、文档整理等）不在此列出。

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).
<br> 本更新日志格式基于 [Keep a Changelog](https://keepachangelog.com/zh-CN/1.1.0/)，
并遵循 [语义化版本](https://semver.org/lang/zh-CN/)。

Older changelogs are archived by major and minor versions in the [Changelog Archives](changelogs/README.md).
<br> 旧版本更新日志按主版本号和次版本号归档，详见[更新日志归档](changelogs/README.md)。

Changes to the `Main MOD` are tracked separately in [CHANGELOG.md](CHANGELOG.md).
<br> 模组本体的改动单独记录在 [CHANGELOG.md](CHANGELOG.md)。

Changes to the `Public API` are tracked separately in [CHANGELOG.API.md](CHANGELOG.API.md).
<br> 公共 API 的改动单独记录在 [CHANGELOG.API.md](CHANGELOG.API.md)。

Sections appear in this order when applicable: **Added / 新增**, **Changed / 变更**, **Deprecated / 弃用**, **Removed / 移除**, **Fixed / 修复**, **Security / 安全**. Performance improvements are listed under **Changed / 变更**.
<br> 各分类按以上顺序排列，空分类省略；性能优化归入 **Changed / 变更**。

## Unreleased fragments / 未发布片段

A pull request that changes Unreleased must add or update a fragment named after its own PR number. For PR #42, use `changelogs/unreleased/pr42.fixed.md` for fixes and `changelogs/unreleased/pr42.added.md` for additions. Use one file per category. Valid suffixes are `added`, `changed`, `deprecated`, `removed`, `fixed`, and `security`. Put public API fragments under `changelogs/unreleased/api/` with the same filenames.
<br> PR 修改未发布日志时，必须按本 PR 的编号写片段，每个分类一个文件。公共 API 片段放在 `changelogs/unreleased/api/`，文件名规则相同。

Use fragments for direct commits too when there is a PR number. Direct commits without one may edit the appropriate Unreleased section directly.
<br> 有 PR 编号时，直接提交也建议用片段。没有 PR 编号时，可直接更新对应的 Unreleased。

Write bilingual bullets without category headings or link definitions.
<br> 片段只写双语条目，省略分类标题和链接定义。

```markdown
- Fixed a backup progress display issue.
<br> 修复备份进度显示问题。
  - [Issue#1] [PR#2]
```

Before releasing, run `./gradlew mergeChangelogs` from the repository root and commit the results directly. It merges fragments into the corresponding Unreleased sections and removes the merged files. References such as `[Issue#1]` and `[PR#2]` receive one link definition each at the end of their Unreleased section.
<br> 发布前在仓库根目录执行上述命令，将结果直接提交。脚本会将片段合入对应的 Unreleased，移除已合并的片段，并在该节末尾为每个 Issue 或 PR 引用生成一条链接定义。

Use `./gradlew previewChangelogs` to preview both changelogs without modifying files. Run `./gradlew checkChangelogs -PbaseSha=<base> -PprNumber=<number>` to validate PR changes.
<br> 可使用 `./gradlew previewChangelogs` 预览本体与 API 日志，不修改文件；通过上述检查任务及参数验证 PR 改动。

The PR check rejects edits to Unreleased in the root changelogs and fragment filenames with a different PR number. The merge command appends Markdown definitions like these to Unreleased without duplicating them.
<br> PR 检查会拦截直接修改根 changelog 中的 Unreleased，以及编号不符的片段。合并命令会在 Unreleased 末尾生成去重后的 Markdown 链接定义，例如：

```markdown
[Issue#1]: https://github.com/ZCT-Studio/BaruSikoZako/issues/1
[PR#2]: https://github.com/ZCT-Studio/BaruSikoZako/pull/2
```
