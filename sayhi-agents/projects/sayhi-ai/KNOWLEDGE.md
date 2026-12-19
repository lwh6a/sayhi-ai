# 源码导航

- 任务的 type、status、steps、discussion 和用量定义在 sayhi-agent-api。threadId 标识话题，runId 标识一轮任务，sessionId 标识单角色 Pi 会话。
- Hub 的 RunBusiness、RunManager、RunScheduler 和 DiscussionWorkflow 负责提交、持久化、领取和发言调度。观察事务边界、可恢复性和人工干预。
- Worker 负责 Pi 进程和用量差值。工具白名单和同伴提问位于 sayhi-agent-tools 的 read-scope.mjs。工作页在 sayhi-agent-web 的 static 目录中。
- 工作区是启动时的只读快照，包括未提交且符合白名单的源码。不能从未包含的文件推断结果。
- COLLAB 的任务、答复、状态和事件位于 collaboration。控制台发起的协作与开发者在本机手动执行的 Kun、Claude Code、MiniMax Code 交接相互独立。
