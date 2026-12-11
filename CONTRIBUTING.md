# Contributing / 贡献指南

Thank you for contributing to BaruSikoZako.
感谢你为 BaruSikoZako 作出贡献。

## Before Contributing / 贡献前须知

- Search existing Issues and Pull Requests to avoid duplicate work.  
  检查已有 Issue 和 Pull Request，避免重复工作。
- Discuss major architectural changes and new features in an Issue before implementation.  
  重大架构调整及新功能应在实现前通过 Issue 讨论。
- Report security vulnerabilities privately according to [SECURITY.md](SECURITY.md).  
  安全漏洞须按照 [SECURITY.md](SECURITY.md) 私密报告。

## Development Guidelines / 开发规范

- Follow existing architecture, coding conventions and module boundaries.  
  遵循现有架构、代码风格及模块边界。
- Avoid unrelated changes, unnecessary dependencies and excessive abstractions.  
  避免无关修改、不必要的依赖及过度抽象。
- Consider supported Minecraft versions, mod loaders and operating environments.  
  考虑受支持的 Minecraft 版本、模组加载器及运行环境。
- Update relevant documentation and configuration descriptions when behavior changes.  
  行为发生变化时，同步更新相关文档及配置说明。

## Data Safety / 数据安全

Backup integrity, consistency and restoration safety are core requirements. Performance improvements must not compromise these guarantees.

备份完整性、一致性及恢复安全是核心要求。性能优化不得牺牲这些保证。

Changes involving backup capture, snapshot storage, deduplication, repository cleanup, restoration or migration must include appropriate validation and regression tests.

涉及备份捕获、快照存储、去重、仓库清理、恢复或迁移的修改，必须提供适当的验证及回归测试。

Potentially incompatible storage format changes must be documented and discussed before merging.

可能导致存储格式不兼容的修改，必须在合并前明确说明并讨论。

## AI-Assisted Contributions / AI 辅助贡献

AI-assisted development is permitted. Contributors remain responsible for all submitted changes.

允许使用 AI 辅助开发，但贡献者须对所有提交内容负责。

- AI-generated or substantially AI-assisted commits must include corresponding `Co-authored-by` trailers identifying the AI tools involved.  
  由 AI 生成或实质性参与开发的提交，必须包含对应的 `Co-authored-by` 提交尾注。
- Use the official co-author identity provided by the tool or provider where available. Do not fabricate identities or impersonate others.  
  若工具或提供方提供官方共同作者身份，应使用该身份。不得伪造身份或冒充他人。
- Include separate trailers for each AI tool that substantially contributes to a commit.  
  多个 AI 工具实质性参与同一提交时，应分别添加共同作者尾注。
- If no official co-author identity is available, disclose the tool, its involvement and the reason a trailer cannot be provided in the PR description.  
  若无可用官方共同作者身份，须在 PR 描述中披露工具、参与范围及无法提供尾注的原因。
- Consultation or review alone does not require co-author attribution.  
  仅提供咨询或审查意见不强制要求共同作者署名。
- Review and understand AI-generated changes before submission.  
  提交前必须审查并理解 AI 生成的修改。
- Fabricated test results, nonexistent references and unverified compatibility claims are prohibited.  
  禁止伪造测试结果、引用不存在的资料或作出未经验证的兼容性声明。
- Do not expose credentials, private data or confidential information to AI services without authorization.  
  未经授权，不得向 AI 服务提供凭据、隐私数据或机密信息。

Commit trailer format / 提交尾注格式：

```text
Co-authored-by: AI Tool Name <provider-designated-email>
```

## Testing / 测试要求

- Run relevant builds and tests before submitting a PR.  
  提交 PR 前应运行相关构建及测试。
- Clearly distinguish completed tests from untested scenarios.  
  明确区分已完成测试与尚未验证的场景。
- Provide reproduction steps and regression tests for bug fixes where practical.  
  在可行情况下，为缺陷修复提供复现步骤及回归测试。
- Never use irreplaceable production data for destructive testing.  
  禁止使用不可替代的生产数据进行破坏性测试。

## Pull Requests / 合并请求

Describe the purpose, actual changes, related Issues (if applicable), compatibility and data safety impacts, validation results, known limitations and substantial AI involvement (if applicable).

说明修改目的、实际变更、相关 Issue（如有）、兼容性及数据安全影响、验证结果、已知限制和 AI 实质性参与情况（如有）。

### Clarity and Conciseness / 清晰与精炼

- PR titles and descriptions must be concise, clear, human-readable and focused on actual changes.  
  PR 标题及描述必须简洁、清晰、易于阅读，并聚焦实际修改。
- Excessively verbose AI-generated PR descriptions are prohibited. Avoid redundant summaries, generic statements, unnecessary background and repetitive explanations.  
  禁止冗长、堆砌式的 AI 生成 PR 描述。避免重复总结、空泛表述、不必要的背景及反复解释。
- Contributors must review and edit AI-generated descriptions before submission.  
  贡献者必须在提交前审阅并精简 AI 生成的描述。
- Include necessary technical details, risks and validation results. Conciseness must not come at the expense of important information.  
  保留必要的技术细节、风险及验证结果。精炼不意味着省略重要信息。

Maintainers are not obligated to extract meaningful information from excessively verbose AI-generated text and may require unclear or excessively verbose PRs to be rewritten before review.

维护者没有义务从冗长的 AI 生成文本中提取有效信息，并有权要求表述不清或过于冗长的 PR 在审查前重写。

Maintainers may request additional changes, documentation or tests before merging.

维护者有权在合并前要求补充修改、文档或测试。

## Licensing / 许可证

By contributing, you confirm that you have the necessary rights to submit the content under the Mozilla Public License 2.0 (MPL-2.0), unless otherwise specified for the affected files. AI-assisted contributions are subject to the same requirements.

提交贡献即表示你确认拥有必要的权利，可按照 Mozilla Public License 2.0（MPL-2.0）许可提交相关内容，受影响文件另有明确规定的除外。AI 辅助贡献遵循相同的许可要求。
