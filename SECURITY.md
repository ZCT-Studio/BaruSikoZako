# Security Policy / 安全政策

## Supported Versions / 支持版本

Security fixes are primarily provided for the latest stable release. Older versions may receive fixes depending on severity, technical feasibility and the current maintenance policy.

安全修复主要面向最新稳定版本。旧版本是否获得修复，取决于问题严重程度、技术可行性及当前维护策略。

## Security Scope / 安全问题范围

Security-related issues include, but are not limited to:

安全相关问题包括但不限于：

- Unauthorized access to backup repositories or snapshot data.  
  未经授权访问备份仓库或快照数据。
- Authorization bypass in backup, deletion, restoration or integration APIs.  
  备份、删除、恢复或集成 API 中的权限绕过。
- Path traversal, arbitrary file access, modification or deletion.  
  路径穿越、任意文件访问、修改或删除。
- Malicious archives or snapshot metadata affecting restoration safety.  
  恶意归档或快照元数据影响恢复安全。
- Backup consistency or integrity failures that may cause irreversible data loss.  
  可能导致不可逆数据丢失的备份一致性或完整性问题。
- Exposure of sensitive information.  
  敏感信息泄露。

## Reporting a Vulnerability / 报告安全漏洞

Please report suspected security vulnerabilities privately through GitHub Private Vulnerability Reporting:

请通过 GitHub 私密漏洞报告功能提交疑似安全漏洞：

https://github.com/ZCT-Studio/BaruSikoZako/security/advisories/new

Do not disclose unresolved vulnerabilities through public Issues, Discussions or other public channels.

请勿通过公开 Issue、Discussions 或其他公开渠道披露尚未修复的安全漏洞。

When reporting, please include:

提交报告时，请尽可能提供：

- Affected mod, API or backend versions.  
  受影响的模组、API 或后端版本。
- Minecraft version, mod loader and operating environment.  
  Minecraft 版本、模组加载器及运行环境。
- A description of the issue and its potential impact.  
  问题描述及潜在影响。
- Reproduction information and relevant sanitized logs.  
  复现信息及经过脱敏的相关日志。

Please do not include credentials, access tokens, private player data or other unnecessary sensitive information.

请勿提交凭据、访问令牌、玩家隐私数据或其他不必要的敏感信息。

## Response and Disclosure / 响应与披露

Maintainers will investigate reports according to their severity and potential impact. No fixed response or resolution time is guaranteed.

维护者将根据问题严重程度及潜在影响进行调查，但不承诺固定的响应或修复时限。

We encourage coordinated disclosure after a fix or appropriate mitigation becomes available.

我们鼓励在修复版本或适当缓解措施可用后进行协调披露。

## Data Safety / 数据安全

Never test suspected vulnerabilities against production worlds or irreplaceable backup repositories. Use isolated environments and disposable test data.

请勿在生产存档或不可替代的备份仓库上测试疑似漏洞。请使用隔离环境及可丢弃的测试数据。

Regularly verify backups and maintain independent copies of important data.

请定期校验备份，并为重要数据保留独立副本。

## General Issues / 普通问题

For ordinary bugs, compatibility issues, feature requests or non-security-related data recovery assistance, please use the appropriate public issue template:

对于普通缺陷、兼容性问题、功能建议或非安全性质的数据恢复求助，请使用相应的公开 Issue 模板：

https://github.com/ZCT-Studio/BaruSikoZako/issues/new/choose
