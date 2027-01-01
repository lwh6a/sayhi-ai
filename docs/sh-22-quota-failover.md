# SH-22　当前阶段遇到套餐限额时接续

当 MiniMax Code 在改代码时用尽 M4 额度，Hub 可以把同一份隔离副本交给 Antigravity 的 Carbon High。反过来，Carbon High 复核时遇到额度限制，可改用本机 Claude Code 已配置的 MiniMax-M4 重新独立复核。每次切换都可能产生新的用量。

## 启用方式

此选项默认关闭。先按 [混合模式指南](sh-16-mixed-stage-routing.md) 配好本机项目、可执行文件、数据目录和 CLI，再给同版本的 Hub 设置下列启动参数。路径为示例，请换成本机绝对路径。

```bash
--sayhi.hub.autonomy.mixed-enabled=true \
--sayhi.hub.autonomy.stage-design-client=mcode \
--sayhi.hub.autonomy.stage-design-model=minimax/MiniMax-M4 \
--sayhi.hub.autonomy.stage-develop-client=mcode \
--sayhi.hub.autonomy.stage-develop-model=minimax/MiniMax-M4 \
--sayhi.hub.autonomy.stage-review-client=agy \
--sayhi.hub.autonomy.stage-review-model=gemini-4-carbon-high \
--sayhi.hub.autonomy.claude-bin=/usr/local/bin/claude \
--sayhi.hub.autonomy.split-review=true \
--sayhi.hub.autonomy.quota-failover=true
```

修订默认继承开发。显式配置时也须使用同一 M4 组合。全 Neon、其他主模型组合、缺失客户端等配置无法启用这条策略。就绪查询仅检查本机配置和程序。请提前确认 Claude Code 在受限单轮模式下能使用已配置的 MiniMax-M4。Hub 不自动搬运 MiniMax Code 的登录信息，不要在工单、命令行参数或 Git 中放密钥。

## 哪些情况会切换

| 原阶段 | 首选 | 唯一备用 | 怎样接续 |
| --- | --- | --- | --- |
| 设计 | MiniMax Code M4 | Antigravity Carbon High | 仅根据需求重新设计，新会话禁用工具 |
| 开发或退回修订 | MiniMax Code M4 | Antigravity Carbon High | 延续本单的工作副本和已有编辑，修订还要核对轮次、基线和上一版补丁 |
| 独立复核 | Antigravity Carbon High | Claude Code MiniMax-M4 | 新会话只读，核对实际模型，禁止工具和 MCP，覆盖整个补丁 |

- 仅由 Hub 的自主派发触发。需有当前尝试对应的原生失败终态，原因码为 `QUOTA_5H` 或 `QUOTA_EXHAUSTED`。工单正文、导入事件、裸 HTTP 429、预算暂停、普通断流和鉴权错误都不能单独触发切换。无可信回执时先核对原会话。
- 切换前重新检查预算、配置、原尝试和补丁。Hub 在启动客户端前同时保存切换和发起记录。重启时按原记录核对，进程或回执无法核实时暂停，不盲目重发。
- 同一工单每个阶段最多自动切换一次。修订与开发共享额度切换次数。后续阶段仍优先采用自己的原配置。切换不会恢复原有模型的隐式上下文。
- 如果原补丁已按片复核，备用模型从第一片重新覆盖，禁止两种模型共用旧结论。原尝试的实际用量仍保留。复核通过后仍需本人同意，工单不会自动合入或推送。
- 若备用路线也返回可核对的额度耗尽，记录 `PENDING_CODEX` 和接续位置。此时由有权限的 Codex 会话接手。Hub 不会在本机自行启动未配置的第三方客户端，待接管标记不构成正式复核凭证。

关闭时取消 `quota-failover` 或将其设为 `false` 后重启。对执行中的工单，路线变更需重新确认。已经中断或已完成的旧记录不会因启用而重发。
