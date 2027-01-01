# SH-16 · 单项目 Hub 按阶段选择执行客户端

适用于已有的 standalone Hub 和外部工单。部署者可以指定设计、开发、退回修订和独立复核使用的客户端。工单、附件、网页、HTTP 请求都不能改客户端路径、启动参数或模型。

## 配置示例

本例用 MiniMax Code 的 M4 设计、开发和修订，用 Antigravity 的 Carbon Low 独立复核。需先在本机完成两个客户端的登录，注册项目 P，并把下方的示例路径换成真实绝对路径。Hub 和 CLI 要使用同一版本和数据目录。Node、Git 和用到的客户端须具备可执行权限，CLI 脚本须可读。请勿把密钥写入参数或工单。

```bash
export SAYHI_EXTERNAL_DIR=/srv/sayhi/external
java -jar /srv/sayhi/sayhi-agent-hub.jar \
  --sayhi.hub.mode=standalone \
  --sayhi.hub.project-id=P \
  --sayhi.hub.autonomy.project-id=P \
  --sayhi.hub.autonomy.enabled=true \
  --sayhi.hub.autonomy.node-bin=/usr/local/bin/node \
  --sayhi.hub.autonomy.cli=/srv/sayhi/sayhi-agent-cli/cli.mts \
  --sayhi.hub.autonomy.git-bin=/usr/bin/git \
  --sayhi.hub.autonomy.agy-bin=/usr/local/bin/agy \
  --sayhi.hub.autonomy.mcode-bin=/usr/local/bin/mcode \
  --sayhi.hub.autonomy.mixed-enabled=true \
  --sayhi.hub.autonomy.stage-design-client=mcode \
  --sayhi.hub.autonomy.stage-design-model=minimax/MiniMax-M4 \
  --sayhi.hub.autonomy.stage-develop-client=mcode \
  --sayhi.hub.autonomy.stage-develop-model=minimax/MiniMax-M4 \
  --sayhi.hub.autonomy.stage-review-client=agy \
  --sayhi.hub.autonomy.stage-review-model=gemini-4-carbon-low \
  --sayhi.hub.autonomy.split-review=true
```

使用原有的 `autonomy submit` 或受信任的项目队列提交。默认混合模式不需要 Claude Code。启用 [SH-22 额度接续](sh-22-quota-failover.md) 时，Claude Code 负责备用复核。每个阶段的 `client` 和 `model` 必须成对配置。修订两项均省略时沿用开发，单独配置可让不同模型处理退回意见。例如只把修订改为 Neon 时，启动命令中再加入以下两项。

```bash
--sayhi.hub.autonomy.stage-revision-client=agy \
--sayhi.hub.autonomy.stage-revision-model=gemini-4-neon-high
```

| 阶段 | 允许的客户端和模型 | 权限及交接 |
| --- | --- | --- |
| design | `mcode` 配 `minimax/MiniMax-M4` 或 `agy` 配 `gemini-4-neon-high` | 只依据公开需求作纯文本设计。新会话，零工具。 |
| develop | 同 design | 必须先取得设计产物，再在本单独立工作副本内开发。 |
| revision | 同 design | 绑定当前补丁、基线、退回理由和修订轮次，重新采集后再独立复核。 |
| review | `agy` 配 `gemini-4-carbon-low`、`gemini-4-carbon-high` 或 `gemini-4-neon-high` | 独立只读新会话，单轮、零工具、零拒绝。按完整补丁摘要核验真实回执，大补丁逐片核对。 |

## Carbon High 独立复核

作为主模型，Carbon High（`gemini-4-carbon-high`）只在混合模式的独立复核中可用，且必须同时满足三项：客户端为 `agy`、模型为 `gemini-4-carbon-high`、阶段为 `review`。它没有默认值，必须显式配置；把复核阶段改为 Carbon High 时，把启动命令中的两项换成下面两行，其余参数不变。

```bash
--sayhi.hub.autonomy.stage-review-client=agy \
--sayhi.hub.autonomy.stage-review-model=gemini-4-carbon-high
```

不能将 Carbon High 直接配置为设计、开发或退回修订的主模型，也不能由其他客户端发起。仅当显式启用 SH-22 的额度接续，且原生 M4 额度失败已核实时，允许 Antigravity 以此模型接续当前阶段。Hub 在启动时读取并校验配置，Hub 派发前与自主 CLI 发送前都按同一规则核对阶段、客户端和模型，不符时不发起调用，也不生成回执。

通过检查后仍走原有严格流程：重启核对、超额、分片覆盖与分片复用、终态与会话核验、真实模型校验、用量、补丁绑定和人工审批均不另设分支。Carbon High 复核只接受真实模型为 `gemini-4-carbon-high` 的回执，不能用 Carbon Low 或其他模型的回执满足本次复核，两者回执也不得混用。

旧的混合配置、手动执行的 `run start` 和其他模型保持不变，无需为本次新增组合修改任何已有设置。

## 权限和回执

- M4 设计使用支持 `mcode exec --mode lightweight --max-steps 1` 的版本。本机先读取 `exec --help`，无法确认支持时在发送任务前暂停。轻量模式不传工具，不接续旧会话。客户端返回任何工具调用都不能成为设计交接。
- M4 开发与修订沿用 `--permission smart --advisor off --no-ptc`。工作副本隔离 Git 修改，客户端仍按本机权限策略运行。若要限制文件系统、命令或网络能力，请先通过独立系统账户或沙箱限制执行环境。不要把开发权限授予设计或复核。
- M4 发起参数固定为 `minimax/MiniMax-M4`。允许终态返回 `MiniMax-M4` 短名。模型被替换、会话冲突、终态缺失或重复时停止推进。已知用量按原回执记录，缺失项保留未知。
- 复核仅接受对应模型的原生回执，原有审批条件不变。换补丁后必须重新复核，复核通过仍由本人审批。配置不触发合并、推送或部署。

## 断线、恢复与关闭

每次派发前沿用原预算检查，设计的只读拒权接续仅限原有 Antigravity 证据规则。默认设置下遇到额度耗尽、鉴权失败、调用中断或缺少可信终态时，混合模式暂停，不跨渠道自动补发。先用工作台或 `autonomy probe` 核对原记录。只有确认需重发失败阶段时才绑定当前暂停记录，按原流程显式确认重试。重试可能额外计费。

配置在 Hub 启动时加载。配置不完整的新工单直接暂停。已暂停的任务在配置依旧错误时保留原暂停标识和调用记录，错误期间提交的确认不会在修好配置后自动生效。重启后按原发起记录核对结果，已完成的阶段不重跑。若在工单进行中更改混合路线，下一次调度前暂停核对。对已经暂停的工单，重启本身不会代替确认。

默认 `mixed-enabled=false`，原默认路线和 `neon-only=true` 继续有效。两种开关不可同时为真。退出混合模式前先让在途调用结束，恢复原来的客户端路径和模型设置，再关闭混合开关并重启。历史项目保持只读。
