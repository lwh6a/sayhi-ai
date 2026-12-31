# 只读发布记录多源核验配置与运维指南

本文说明如何在保持工作台隔离副本无远端、零副作用的前提下，按已登记项目配置**权威只读主线核验来源**与**独立远端发布目标仓库/分支**，以及如何只读核验典型样本与安全回退。

> **安全边界**：所有核验来源仅由服务端部署配置提供；工作台与接口拒绝任何请求参数或工单正文传入路径、仓库、分支、URL 或凭据；所有只读检查不添加 remote、不建分支、不改动任何仓库/引用/索引/原始工单/审批/会话/用量，也不执行发布。

---

## 一、部署时安全配置

### 1. 配置文件路径与权限

在受控的本机部署目录（**不加入 Git 仓库**，亦不放在工单上传目录中）创建只读 JSON 配置文件，权限设为 `0600` 或仅运维可写、Hub 运行账号只读：

- 方式 A（推荐）：通过环境变量或 Spring 属性指定绝对路径：
  - 环境变量：`SAYHI_RELEASE_SOURCES_FILE=/path/to/controlled/release-sources.json`
  - Spring 属性：`sayhi.hub.release.sources-file`
- 方式 B：直接放置在外部工作台受控私有目录 `<SAYHI_EXTERNAL_DIR>/release-sources.json`（禁止符号链接，大小不超过 256 KB）。

### 2. 配置结构（按已登记 `projectId` 索引）

以下为通用配置示例（请替换为实际受控的已登记项目标识、只读镜像路径及目标仓库/分支；**严禁在配置文件中写入任何 Token、密码或含认证信息的 URL**）：

```json
{
  "version": 1,
  "projects": {
    "<registered-project-id>": {
      "authoritativeMainline": {
        "displayName": "authoritative-mainline",
        "sourceType": "readonly_git_mirror",
        "locationRef": "/srv/readonly-mirrors/project.git",
        "targetRef": "refs/heads/main",
        "maxStaleSeconds": 3600
      },
      "remoteReleaseTarget": {
        "displayName": "github-release",
        "repository": "owner/repo",
        "targetBranch": "main",
        "evidenceMode": "github_api",
        "maxStaleSeconds": 3600
      }
    }
  }
}
```

### 3. 三种远端只读证据模式（`remoteReleaseTarget.evidenceMode`）

| 模式 | 适用场景 | 额外配置字段 | 说明 |
| :--- | :--- | :--- | :--- |
| `github_api`（默认） | Hub 允许向 GitHub REST API 发只读 GET | `repository`、`targetBranch` | 私有库仅通过进程环境 `SAYHI_GITHUB_TOKEN` 授权，不写入配置文件；受 `sayhi.hub.release.remote-check-enabled` 控制，且必须通过下述「在线路径前置门禁」 |
| `readonly_tracking_ref` | **完全离线、零凭据**的隔离环境 | `trackingRef`（如 `refs/remotes/origin/main`），可选 `mirrorPath`（缺省复用 `authoritativeMainline.locationRef`）、`maxStaleSeconds` | 由部署层外部只读同步作业刷新裸库追踪引用，Hub 进程只读检验 `C <= R_HEAD` 与新鲜度 |
| `readonly_snapshot_file` | **完全离线、零凭据**且由外部受控任务签发远端 HEAD 快照 | `snapshotFile`（受控只读 JSON 文件绝对路径）、`maxStaleSeconds` | 快照文件格式：`{"repository":"owner/repo","targetBranch":"main","headSha":"<40位SHA>","observedAt":"<ISO-8601>"}`；Hub 在权威只读对象库中核验 `C <= R_HEAD` |

### 3.1 离线证据模式对所有发布路线生效（零外网请求）

`readonly_tracking_ref` 与 `readonly_snapshot_file` 属于**完全离线**证据模式：对**直推主线路线与 PR 路线一律生效**。
当工单路线为 PR 时，系统**不会**绕过离线配置改走 GitHub REST API，PR 信息仅取本机内部回执 / 显式关联提示（`待远端核实`），不产生任何外网请求、不使用任何凭据。

### 3.2 在线路径（`github_api`）前置门禁

发起任何 GitHub API 只读 GET 之前，必须同时满足：

1. 受控配置已登记远端发布目标仓库（非空）；
2. 目标仓库标识符合 `owner/repo` 规范；
3. 待核查目标仓库与受控配置登记的远端发布目标**完全一致**（登记目标白名单）。

任一条件不满足时**绝不发起外网请求**，远端状态如实保持 `未核实`（原因码 `NOT_CONFIGURED` / `INVALID_CONFIG` / `SOURCE_CONFLICT`）。

### 3.3 观测时间与新鲜度（缺失即未核实）

离线远端只读证据必须具备**真实观测时间**（配置 `observedAt`、受控元数据文件、快照 `observedAt` 或快照文件自身时间戳、只读镜像引用文件时间戳）。
**缺失真实观测时间时，系统绝不回退为当前核对时间**：既不会绕过新鲜度过期校验，也不会在「三源只读核验来源与观测时间」中展示失实的观测时间；
此时远端发布状态一律保持 `未核实`（原因码 `EVIDENCE_OBSERVED_AT_UNKNOWN`，观测时间如实显示为 `—`）。

同一原则适用于所有**未取得数据的路径**：

- 远端发布目标处于未配置、来源冲突、权限不足、目标缺失/非法、在线核查停用、只读镜像不可访问、追踪引用未解析、快照不可读等状态时，
  三源表、报告与工作台中的「观测时间」一律为空（显示 `—` / `未观测`），只保留标注为「核对时间」的检查时刻；
- 在线 `github_api` 路径只有在**真正成功读取到远端响应**时才记录观测时刻；
- 权威只读主线来源缺少可核验的真实观测时间时，同样不回退为核对时间：观测时间留空、状态为 `未核实（观测时间未知）`（`EVIDENCE_OBSERVED_AT_UNKNOWN`），
  历史合入与权威主线当前包含一律保持 `未核实`，绝不输出「主线未检出合入 / 不包含」等确凿否定结论；
- 隔离工作副本只有在本次确实只读到 HEAD 时才记录观测时刻。

### 3.4 历史未检出不等于远端尚未发布

当主线历史检索结论为「未检出」时，仅在**远端目标 HEAD 完全落在已检索主线 HEAD 的历史范围内**（远端 HEAD 为已检索主线 HEAD 的祖先或两者相同）时，才可判定远端「尚未发布」。
若远端目标 HEAD **领先于或分叉于**已检索主线 HEAD（主线检索范围未覆盖远端最新提交），或无法证明覆盖关系，
系统一律保持 `未核实`（原因码 `REMOTE_HEAD_NOT_IN_AUTHORITATIVE_HISTORY` / `INCOMPLETE_HISTORY`），绝不误报未发布。

### 4. 上线前安全核查清单

1. 确认工作台隔离工作副本保持无 `remote`、未新增分支、`git status` 无额外改动。
2. 确认配置文件中不含任何 `token` / `password` / `secret` / `authorization` 字段或 `user:pass@` URL（包含时系统会直接拒绝加载）。
3. 确认接口响应、工作台页面与导出的中文报告中不出现本机绝对路径、用户名或机器信息。
4. 确认向 `/api/external/projects/{projectId}/runs/{runId}/release` 附加 `?repo=...`、`?branch=...`、`?path=...`、`?token=...` 等覆盖参数时返回 HTTP `400`。

---

## 二、典型场景只读核实方法（审批上线后在受控环境执行）

仅通过以下只读入口核实，不触发任何写入、审批或发布操作：
- 工作台页面：打开工单详情页的「发布状态一览（只读）」与「发布记录与远端状态（只读）」抽屉；
- 同源纯文本报告：`GET /api/external/projects/{projectId}/runs/{runId}/release/report`（或点击工作台「复制/导出中文报告」）。

核对要点：
1. **后续提交改写共享文件的已合入工单**（如父子相继合入且后者改写共享文件）：
   - 「历史合入事实」应为 `已核实（精确单提交合入）` 并指向对应合入提交与父提交；
   - 「后续变化与当前包含」应为 `后续提交改写了共享文件` / `因后续改动部分偏移/冲突`，并列出后续触及提交；
   - 「远端实际发布」仅基于远端目标分支证据判断（包含则已合并，否则按实际远端状态/未核实展示，不再误报未合入/未发布）；
   - 「再次交付预检许可」仍保持严格拦截，绝不解锁旧补丁或降低交付门槛。
2. **位于主线最新位置的精确合入工单**：
   - 「历史合入事实」为 `已核实（精确单提交合入）`，「后续变化」为 `无后续改动`，「权威主线当前包含」为 `完整包含`，「再次交付预检许可」为 `禁止再次交付（已合入防重放）`。
3. **更早祖先链提交与单提交整合多份共享文件变更**：
   - 单提交精确合入给出 `VERIFIED_EXACT`；
   - 单提交整合多份共享文件变更通过 100% 实质 hunk 与差异核验后给出 `VERIFIED_COMBINED` 并列出共享文件；若某样本证据不足未达到 100% 内容覆盖，必须如实显示 `历史合入未核实`（`INSUFFICIENT_CONTENT_EVIDENCE`），绝不凭提交说明猜中。
4. **历史项目副本停留在更早版本**：
   - 「权威主线」维度显示历史已合入，「隔离工作副本」维度显示 `旧版本快照未包含（副本滞后）` 及落后提交数，并在「多源证据差异清单」明确解释。
5. **隔离无远端工作副本 vs 独立远端目标仓库/分支**：
   - 「三源只读核验来源与观测时间」表分别展示隔离副本本机分支、权威主线分支与远端发布目标仓库/分支及各自 HEAD 与观测时间；
   - 依次验证未配置（`NOT_CONFIGURED`）、来源冲突（`SOURCE_CONFLICT`）、权限不足（`PERMISSION_DENIED`）、离线/不可达（`OFFLINE_OR_UNREACHABLE`）与过期（`EVIDENCE_STALE`）时，均只报告可证明事实与原因码，不误报未发布。

---

## 三、安全回退方案

1. **配置级瞬时回退（零代码变更）**：
   - 移除 `SAYHI_RELEASE_SOURCES_FILE` 环境变量或清空受控配置文件中对应项目的 `authoritativeMainline` 与 `remoteReleaseTarget` 配置。
   - 系统立即退化为安全保守模式：未配置独立权威只读主线时，无远端隔离副本不会伪称为完整权威主线，未命中时保持 `未核实（NOT_CONFIGURED）` 且不输出权威主线确凿否定结论；未配置远端目标时明确显示 `未核实（NOT_CONFIGURED）`，不误报未发布；检索受限/超时/截断或达深度上限时保持 `未核实（INCOMPLETE_HISTORY）`，原有只读页面、交付预检、审批、历史会话与用量均不受影响。
2. **代码级无损回滚**：
   - 本次修正不改变任何持久化目录结构、审批记录、原始工单、会话或用量文件，也不向 Git 仓库写入任何引用或配置。直接撤销本修正单代码改动并恢复原构建包即可无损回退。
