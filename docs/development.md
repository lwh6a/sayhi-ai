# 候选分支与本地合并

希望用同一份作业单发起需求、检查预算、审查补丁并推送候选分支时，请从[自动开发指南](automation.md)开始。下文也可独立用于手动交接。

这条路径适用于 SayHi AI 自评。先将要开发的版本提交到本地 Git，启动 `./start.command --self`，按[阶段交接指南](collaboration.md#开发者按阶段交接)完成三方讨论、设计、复核和实施。保留当时的源码、角色资料及客户端回执。

## 准备工作树

在原仓库根目录执行。下文假设当前检出的分支就是要接收改动的目标分支，数据目录采用默认值。

```sh
RUN_ID='替换为本轮编号'
node scripts/handoff-git.mjs "$RUN_ID" prepare
WORK=".local/self/git/$RUN_ID/worktree"
git -C "$WORK" status --short
```

一轮对应一条本地 `handoff/<runId>` 分支。命令核对三方发言、三份客户端回执、输入和正文，再复算 `planning` 的源码与角色指纹，逐项比对目标分支当前提交。快照可以包含未提交的内容，若与 Git 基线不同就会拒绝导入。请先整理基线，必要时重新发起评审。

只有[允许的公开源码](../scripts/handoff-snapshot.mjs)可以从 `implementation` 导入。工具拒绝角色定义、POM、配置文件、测试、隐藏路径、链接、路径冲突和非文本文件。工作树放在 Git 忽略的本机数据目录，包含完整 Git 提交。不要在里面存放凭据。工作树隔离文件改动，客户端和构建命令的系统权限仍取决于本机环境。

## 审查和编译

在候选工作树补充修改，原 `planning` 和 `implementation` 保持不动。复核人可以同步调整 `docs` 下的说明和 `deploy/README.md`。`review` 会把候选工作树中允许的文件整体暂存，并写出 JSON 摘要和补丁，尚未创建提交。

```sh
node scripts/handoff-git.mjs "$RUN_ID" review
git -C "$WORK" diff --cached --stat
git -C "$WORK" diff --cached
(cd "$WORK" && mvn -DskipTests clean package)
```

核对全部文件，尤其是新增文件、删除项、凭据、权限变更和外部写入。确定构建内容可信后再编译。变更后再次执行 `review` 并重新核对。报告包含交接摘要、目标分支、基线、候选文件树、路径和补丁指纹。审查时以本次输出的完整 `reviewId` 为准。

## 批准与合并

```sh
REVIEW_ID='替换为已核对的 64 位审查摘要'
node scripts/handoff-git.mjs "$RUN_ID" approve "$REVIEW_ID" "填写公开提交标题"
node scripts/handoff-git.mjs "$RUN_ID" status
node scripts/handoff-git.mjs "$RUN_ID" merge "$REVIEW_ID"
```

批准只在候选分支创建一个提交。合并另需显式调用，核对批准、父提交、文件树、实际补丁和目标分支后执行本地快进。两处都要求目标工作区没有暂存、未暂存或未跟踪改动。目标分支前移、候选被改写或校验不一致时会停止，不自动变基、清理、暂存主工作区或推送。

## 冲突和中断

- 先运行 `status`，核对返回的分支、提交、审查摘要和锁。目录中的 JSON 文件、补丁及工作树保留在本机。准备中断时可能只留下工作树，请先核对文件和基线。
- 目标前移时检查报告给出的变更路径。可用 `git diff <base> HEAD -- <路径>` 核对人工修改。需要解决冲突时，基于最新版本重新准备变更，旧审批不得用于新版本。
- 候选已提交但未写完批准记录时，核对原提交和批准意图。重新传入相同摘要和原提交标题可以核对已有提交，不会再提交一次。快进已完成但记录缺失时，核对 HEAD 后用原摘要再执行合并命令。
- 工作树操作锁独立于模型交接锁。确认原进程已退出且没有其他电脑在操作同一目录后，可执行 `node scripts/handoff-git.mjs "$RUN_ID" --unlock "$LOCK_ID"`。锁仅协调本工具，同一时间请避免用其他进程写入目标分支。
- 数据目录通过 `SAYHI_DATA_DIR` 指定时，工作树路径以 `prepare` 输出为准。保留审查和批准记录，避免删除仍有编辑内容的工作树。
