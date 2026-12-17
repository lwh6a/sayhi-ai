# 运行配置

下面介绍独立 Hub 的启动与存储。多项目登记、审批、账号、模型单价和平台部署见[平台配置](../docs/platform.md)。

## 手动启动

在项目根目录执行。以下命令适用于已配置 Pi 默认模型的环境。首次登录可在安装依赖后执行 `./node_modules/.bin/pi --no-session`，在 Pi 中选择 `/login` 和 `/model`，退出后继续构建。

```bash
npm ci --ignore-scripts --no-audit --no-fund
mvn -B -ntp -DskipTests package
java -jar sayhi-agent-hub/target/sayhi-agent-hub.jar
```

服务监听 `127.0.0.1:8098`。请从同一台电脑的 [工作页](http://127.0.0.1:8098/) 或 HTTP 客户端访问。当前没有多用户身份验证，请勿将端口转发到公网。

只构建 Hub 及其依赖时，在根目录执行 `mvn -B -ntp -DskipTests -pl sayhi-agent-hub -am package`。Worker、Tools、Bot 和 Web 的 JAR 都会打入可执行包。Web 由同一个端口提供，Pi 仍按角色步骤启动。运行 Java 客户端示例时请用上面的全量构建命令同时编译 Starter。

## 在 IntelliJ IDEA 中启动

用 IDEA 打开根目录的 `pom.xml`，选择 JDK 21。已有项目可在 Maven 面板重新加载所有项目，让 IDEA 识别新模块。确认根目录已安装 Pi，运行 [AgentHubApplication](../sayhi-agent-hub/src/main/java/dev/sayhi/agent/hub/AgentHubApplication.java)，使用 `sayhi-agent-hub` 的类路径，工作目录设为 `$PROJECT_DIR$`。示例资料、Pi 和默认数据目录都从项目根目录定位。

## 接入自己的项目

准备两个已提交的 Git 仓库，分别存放 Java 源码和角色资料。使用 [sayhi-agents](../sayhi-agents/) 作为资料结构参考。源码仓库根目录需要提供 `AGENTS.md`，供后端角色阅读。资料仓库应有以下文件。

```text
PROJECT.md
KNOWLEDGE.md
CONVENTIONS.md
agents/
  product-manager/AGENTS.md
  backend-engineer/AGENTS.md
  qa-engineer/AGENTS.md
```

替换示例中的目录和项目标识，再从 `sayhi-ai` 根目录启动。

```bash
export SAYHI_PROJECT_ID=my-notes
export SAYHI_SOURCE_DIR="$HOME/projects/my-notes"
export SAYHI_DEFINITIONS_DIR="$HOME/projects/my-notes-agents"
export SAYHI_DATA_DIR="$HOME/.sayhi/my-notes"
./start.command
```

两个仓库路径同时留空时，Hub 只读取随项目提供的笔记源码和角色文件。指定两个路径时，Hub 在启动时取各自的 Git HEAD，忽略未提交的改动。源码快照包含 Java 文件和根目录说明，角色快照包含必读文档、角色入口、角色的 `rules/` 和 `shared/` 下的 Markdown。切换版本需要重启服务。

建议为每个项目使用独立的标识和数据目录，将真实资料保存在 `sayhi-ai` 源码目录之外。切换项目时先停止原实例。

## 选择模型

默认使用 Pi 的模型设置。若需固定模型，请将 `SAYHI_MODEL` 设置成 Pi 可用的 `provider/model` 标识。也可以分别设置 `SAYHI_PM_MODEL`、`SAYHI_BACKEND_MODEL` 和 `SAYHI_QA_MODEL`。单个角色的配置优先。若使用自备的 Pi，请把 `SAYHI_PI_EXECUTABLE` 设为可执行文件的绝对路径。

配置入口是 [application.yml](../sayhi-agent-hub/src/main/resources/application.yml)。修改设置后重启服务。登录凭据留在 Pi 的用户目录。

## 本机记录

默认使用文件型 H2。数据库、Pi 会话、工作快照和导出文件都在 `.local/`，可用 `SAYHI_DATA_DIR` 改到项目外。备份前先停止服务，再整体复制数据目录。

| 位置 | 数据 |
| --- | --- |
| `db/hub.mv.db` | 话题、任务、会话、步骤及附件元数据 |
| `sessions/` | 各角色的 Pi 原始会话 |
| `workspaces/` | 固定版本的源码与角色资料 |
| `runs/<runId>/attachments/<fileNo>.txt` | 编号保存的附件正文。Hub 不归档原始上传文件 |
| `runs/<runId>/report.html` | 可按角色或关键词查阅的离线报告 |
| `runs/<runId>/dialogue.md` | 各角色的实际输入、结论和用量表 |
| `runs/<runId>/trace.jsonl` | 模型可见输出、工具参数、结果和用量事件 |
| `runs/<runId>/run.json`、`usage.json` | 任务详情及分角色统计 |

首次启动会自动创建 `agent_attachment` 表，原话题和会话继续保留。关闭话题后仍能查看已上传的正文。运行记录可能包含代码原文、文件路径、附件和对话内容。请将整个数据目录视为私有资料。发布项目时只取源码，避免直接压缩运行过的目录。

## 可选的 MySQL 存储

准备一个独立空库，设置 `SPRING_PROFILES_ACTIVE=mysql`，通过运行环境提供 `SAYHI_DB_URL`、`SAYHI_DB_USER` 和 `SAYHI_DB_PASSWORD`。参阅 [连接配置](../sayhi-agent-hub/src/main/resources/application-mysql.yml) 与 [建表脚本](../sayhi-agent-hub/src/main/resources/schema.sql)。

每个项目和环境只启动一个 Hub。数据库切换时，使用新的数据目录。会话和报告仍存储在文件系统中，已有历史不会自动迁移。

## 从旧版升级到 Hub

首次安装可跳过本节。已有部署请等待任务完成，停止平台和项目服务，备份数据库与数据目录，再按实际情况更新。

- **本地 H2**　在每个项目的数据目录下，将 `db/runner.mv.db` 复制为 `db/hub.mv.db`，保留原文件。如果目标库已存在，请先确认使用哪一份，避免覆盖新数据。项目标识、环境和数据目录保持不变。
- **平台数据库**　仅当已有 `platform_project` 表且端口列仍为 `runner_port` 时，在平台库执行 `ALTER TABLE platform_project RENAME COLUMN runner_port TO hub_port`。项目业务库无需改表。
- **私有配置**　将 `sayhi.runner` 改为 `sayhi.hub`，将 `sayhi.platform.runner-tokens` 改为 `sayhi.platform.hub-tokens`。环境变量改用 `SAYHI_HUB_PORT` 和 `SAYHI_HUB_TOKEN`。启用了服务令牌的部署，请在启动前确认 Hub 和平台都已使用新名称，旧变量不会生效。
- **调用方**　原项目接口仍使用 `/api/v1`。如自行读取平台项目概览，响应中的 `runner` 字段已改为 `hub`。联合启动命令为 `./start-platform.command --with-hub`。
