# 源码导航

- 任务的 type、status、steps、discussion 和用量定义在 sayhi-agent-api。threadId 标识话题，runId 标识一轮任务，sessionId 标识单角色 Pi 会话。
- Hub 的 RunBusiness、RunManager、RunScheduler 和 DiscussionWorkflow 负责提交、持久化、领取和发言调度。观察事务边界、可恢复性和人工干预。
- Worker 负责 Pi 进程和用量差值。工具白名单和同伴提问位于 sayhi-agent-tools 的 read-scope.mjs。工作页在 sayhi-agent-web 的 static 目录中。
- 工作区是启动时的只读快照，包括未提交且符合白名单的源码。不能从未包含的文件推断结果。
- COLLAB 的任务、答复、状态和事件位于 collaboration。普通会话只做讨论。显式开发需求可复用同一任务向 Kun 交接，Claude Code 以相互独立的会话进行设计复核、副本实施和补丁复核。
- 任务状态与计量依据分开记录。StepResult.usageState 表示用量来源，runTokenLimit 在同一轮内固定，发起新步骤前核对已记录值。
- scripts/handoff.mjs 在开发者本机发起各阶段。scripts/handoff-report.mjs 只读核对已有记录。评审快照只含脚本源码，无法从文件缺失推定客户端没有执行。
- RunPage 按提交序号分页列出当前项目环境的六类任务。mine 只筛选提交来源，独立模式共用 local 身份。任务详情按 threadId 和 runId 定位。
- UsageReport 按步骤开始时间汇总本项目 Pi 用量。仅 FINAL 计入最终确认，未发送只计步数，历史来源未知与暂计值单列。管理平台估价和外部交接用量不进入这份报告。
- executionId 标识运行中的一次领取。stopAt 有值时后续步骤不能再开始，已放行的步骤可收尾。停止、排队撤回和等待补答时终止共用 CANCELLED 终态，操作条件各不相同。
