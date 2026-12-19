# 从一个需求到 GitHub PR

使用图形界面时请先读[工作台指南](workbench.md)。工作台直接绑定原有 Hub 会话并在本机调度，勿用终端为同一需求再执行一次 `start`。

`scripts/develop.mjs` 是维护者在本机使用的自评开发入口。它把已有的 Hub、自评快照、外部客户端和候选工作树连成一次作业。脚本退出后，Hub 仍处理已提交的讨论。继续、停止和发布都使用同一个 `requestId`。

## 运行前

1. 使用本仓库的 Git 工作区，选好干净的目标分支并提交当前版本。确保可以离线执行 `mvn -o -B -ntp -DskipTests clean package`。首次下载依赖可先省略 `-o`。
2. 按[交接指南](collaboration.md)准备 Pi、Kun 和 Claude Code。确认模型渠道可以接收本项目的源码、角色材料和需求，检查实际模型与额度。客户端在本机运行。独立文件副本不能限制进程的系统权限，请使用可信代码和权限受限的开发环境。
3. 在仓库根目录执行 `./start.command --self`。源代码有变更时先重启自评 Hub 以刷新快照。另开一个终端执行后续命令。若已运行同版本自评服务可直接使用。

默认直连本机 Hub 的 8098 端口。可通过 `SAYHI_MODE`、`SAYHI_HUB_PORT`、`SAYHI_PLATFORM_PORT`、`SAYHI_PROJECT_ID`、`SAYHI_ENVIRONMENT` 和 `SAYHI_DATA_DIR` 与启动配置对齐。托管模式 `managed` 先从本机 Platform 取短期授权并核对项目、端口，再直连 Hub。独立模式和托管模式分别从进程环境取 `SAYHI_HUB_TOKEN` 和 `SAYHI_PLATFORM_TOKEN`。账户令牌不写入作业单或交接资料。

## 填写作业单

示例只允许实施方修改自评项目的根 README。更换需求时使用新编号。作业单、输出文件和记录放在 Git 忽略的目录内。

```sh
mkdir -p .local
cat > .local/brief.json <<'JSON'
{
  "requestId": "docs-start-01",
  "message": "请产品、后端、QA 各给出建议，结合 README.md 核对首次使用者怎么区分笔记示例与源码自评并找到对话记录。只读讨论，给出可验收的简短结论。",
  "sources": ["README.md"],
  "files": ["README.md"],
  "implementation": "只改 README.md，在第一次运行部分补充两种启动方式和对话记录入口的小表格，不改其他段落。",
  "runTokenLimit": 300000,
  "externalTokenLimit": 1000000,
  "requireCodeReview": true
}
JSON
JOB=docs-start-01
node scripts/develop.mjs start .local/brief.json
node scripts/develop.mjs "$JOB" status
```

- `message` 用于发起一个新的 COLLAB 话题。已有相同作业时先核对内容，沿用原任务。提交超时先在工作页核对，再用原文件执行 `start`。已有作业不能改写成另一项需求。
- `sources` 选自本轮快照。Kun 收到每份文件开头的片段，Claude Code 按完整文件复核设计。`files` 列出允许导入及批准的源码路径，可以包含新文件。两者均使用[源码白名单](../scripts/handoff-snapshot.mjs)。实施副本包含其余可读源码。文件清单约束候选导入，无法代替系统沙箱。
- `runTokenLimit` 限制 Pi，`externalTokenLimit` 限制后续三个阶段以及补丁复核。都是可选的阶段间软上限，含客户端报告的缓存用量。已开始的步骤可能超出预算。设置 Pi 预算时角色按顺序运行。需要并行时省略该字段，并在 Hub 上配置 `SAYHI_COLLAB_PARALLELISM`，项目或平台已有预算仍生效。
- `requireCodeReview` 为 true 或实际差异涉及 `scripts/` 时，批准前必须取得与该版补丁对应的 Claude Code 回执和完整用量。复核人仍须阅读意见并决定是否批准。模型成功返回只说明复核已完成。

## 继续到候选

```sh
node scripts/develop.mjs "$JOB" resume --to-review
```

命令等待 Hub 的产品、后端、QA 协作成功，逐阶段校验三方发言、Kun 设计、Claude Code 设计复核和独立实施记录，然后把获准的差异导入单独的 Git 工作树，输出 `reviewId`、候选路径和补丁路径。到这里还没有批准提交或推送。遇到待审批或待答复，请在工作页处理，再用同一编号继续。若希望逐段查看结果，去掉 `--to-review`，每次最多发起一个新的客户端阶段。

```sh
RUN_ID='替换为 start 返回的 runId'
node scripts/handoff-report.mjs "$RUN_ID" --dialogue
WORK=".local/self/git/$RUN_ID/worktree"
git -C "$WORK" diff --cached
node scripts/develop.mjs "$JOB" review
REVIEW='替换为刚核对过的完整 reviewId'
node scripts/develop.mjs "$JOB" critique "$REVIEW"
```

`critique` 只把指定补丁交给禁用工具的 Claude Code 复核，返回本机正文路径和 Token 数量。检查完整差异中有无内部信息、凭据以及未经授权的改动，再决定是否发送。可直接在候选工作树完善获准的文件，或由维护者补充 `docs` 内的说明。改动后重新执行 `review`，更新摘要并按需重新复核。旧回执留在本机。

## 批准与发布

下面三条命令分别产生本地提交、远端分支和 GitHub PR。每次都需要明确提供上一步的完整摘要。仓库只接受单个 GitHub origin，远端目标分支须仍指向原基线。

```sh
node scripts/develop.mjs "$JOB" approve "$REVIEW" "Clarify how to start and inspect a review"
BUILD='替换为 approve 返回的 buildId'
node scripts/develop.mjs "$JOB" publish "$BUILD" '替换为实际的 owner/repo'
PUSH='替换为 publish 返回的 publishId'
node scripts/develop.mjs "$JOB" pr "$PUSH"
```

`approve` 从核对过的 Git 文件树展开干净目录，离线编译主代码和测试源码并打包，跳过测试。确认成功后只提交到本地候选分支。`publish` 使用本机 Git 身份仅推送 `sayhi/dev-<短提交号>`，不强推。检查输出的目标、来源、标题及公开说明。

`pr` 先查询已有 PR。可以通过登录的 GitHub 界面或连接器建单，再运行本命令核对公开 PR 并保存链接。若希望脚本直接创建，仅在此命令的进程环境注入有目标仓库拉取请求写权限的 `SAYHI_GITHUB_TOKEN`。私有仓库查询也需要授权。参见 [GitHub PR 接口](https://docs.github.com/en/rest/pulls/pulls)。脚本不会合并、部署或绕过仓库规则。只需要本地合并时可直接按[候选分支指南](development.md)操作。

## 排查与停止

```sh
node scripts/develop.mjs "$JOB" status
node scripts/develop.mjs "$JOB" stop
```

- `status` 查看任务、锁、已知用量、复核和发布回执。等待中的任务会回查 Hub。作业存在 `.local/self/development/<requestId>/`，各客户端发言在 `.local/self/handoff/<runId>/history/`，差异与批准记录在 `.local/self/git/<runId>/`。这些资料只留本机。
- `stop` 先写入本地停止标记，再按任务状态请求撤回、停止或终止等待。不抢杀已经开始的客户端或 Git 操作，不撤销已完成的副作用。若 Hub 暂时不可达，先核对原任务再重复停止。已停止的作业不会自动恢复。
- 客户端启动结果不明时，按[交接恢复指南](collaboration.md#中断后恢复交接)核对，不删除发起记录。复核或远端写入已有发起记录时，只核对已有结果。原进程退出且确定没有其他主机在操作时，可用 `node scripts/develop.mjs "$JOB" unlock "$LOCK_ID"` 解除该作业锁。模型交接锁和 Git 工作树锁需分别核对。
- 原分支或提交变化时，先核对人工修改。脚本不会自动变基或丢弃文件。新的基线需要新的审查和批准。

## 导出本机交付报告

在作业执行中或结束后，随时按编号导出 Markdown。Hub 和 Platform 可以处于关闭状态。

```sh
node scripts/develop.mjs "$JOB" report > ".local/$JOB.md"
node scripts/handoff-report.mjs "$RUN_ID" --dialogue
```

第一条命令只读已有文件，不加锁、不启动子进程或模型、不连接网络。按角色列出 Pi 步骤与已确认用量，按客户端列出设计、复核及实施。每次实际补丁复核单独列出，未取得回执的审查版本不算一次模型消耗。Pi 使用每步已结算增量，外部小计只加已关联的数值，缺失项保留为未知。两种口径均不能直接换算账单金额。

报告按作业、任务、审查摘要、构建与发布记录核对关联，不重新执行 Git 或审批操作。历史推送与 PR 不代表当前远端仍然相同。摘要省略对话正文，按步骤号到第二条命令查看公开发言。补丁复核原文保存在作业目录下的 `critique-<完整审查摘要>.md`。这些材料留在本机使用。

## 核对已创建的 PR

在 `pr` 已核对过仓库、基线与候选提交后，可以随时获取后续结果。先在目标分支仍指向受审基线时完成 `pr`，之后即使已合入或目标分支继续前进，也使用原作业编号。

```sh
node scripts/develop.mjs "$JOB" sync-pr
node scripts/develop.mjs "$JOB" report > ".local/$JOB.md"
```

`sync-pr` 仅对已经绑定的 PR 发一次 [GitHub 查询请求](https://docs.github.com/en/rest/pulls/pulls#get-a-pull-request)，不启动模型、不建单、不推送、不合并、不部署。公开仓库可以匿名查询，私有仓库使用 `SAYHI_GITHUB_TOKEN`。命令从本机原始回执取得编号，核对仓库、目标分支、候选分支和候选提交。它不要求候选分支仍存在，但 GitHub 仍须返回可核对的来源信息。

核对成功后，命令在作业目录内原子更新 `pr-sync.json`。报告显示上次成功核对的 UTC 时间和当时的状态，区分进行中、已合入、已关闭但未合入。合入后另列合入提交。网络失败或候选被换成其他提交时，命令报错并保留旧回执。作业已停止时仅可查看已有报告。回执不含标题、正文、账户令牌或原始响应。
