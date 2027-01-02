# SH-35 · 本机 Worker 与断线接续

每台 Mac 使用 Node 24+ 和各自的本机 Hub。先核对项目 sayhi-ai-zero 已登记、Git 目录干净、模型和只读验证程序可用。两台可以在各自回环地址上使用相同端口。不要从同步盘启动两台设备共同写入的仓库，也不要同步本机工单目录、身份文件和进程状态。

## 本机配置

```json
{
  "origin": "https://console.example.com",
  "device": "pro",
  "credentialsFile": "/private-directory/device.json",
  "stateDir": "/private-directory/worker-state",
  "repo": "/project/clean-replica",
  "cli": "/project/clean-replica/sayhi-agent-cli/cli.mts",
  "externalDir": "/private-directory/local-hub",
  "hubPort": 8206,
  "capabilities": ["probe", "develop"],
  "probeBin": "/private-directory/read-only-agent",
  "probeModel": "gemini-4-carbon-high"
}
```

用真实的本机绝对路径替换示例。Air 将 device 改为 air，使用本机独立凭据。先在仅启用 probe 的情况下核对授权，确认通过后才启用 develop。probeBin 由本机安装者限制到无工具的只读程序，probe 也会消耗额度。只启用 develop 时可以省略两个 probe 字段。

```sh
node deploy/fleet/worker.mjs --config "$CONFIG"
```

每台设备启动一个进程，独占本机状态目录。约每 15 秒发送心跳。空闲时才领取与基线匹配的工单。任务在本机 CLI 中沿用云端 UUID，开发交给已登记项目的本机 Hub 执行。模型路由、额度切换、工具权限及审批条件都在本地管理。

## 中断后怎么处理

1. start 前先把请求意图刷盘。收到首次许可后先写 executing 再调用 CLI。即使中途退出，恢复代码也没有再次启动模型的入口。
2. 原设备使用原状态目录重启。先回查本机清单和执行账本，再补传未确认的回执。复核分片按原生会话区分。缓存随总量单独展示，不重复相加。
3. 回执等待确认时保留同一个编号。明确完成后才归档状态。无法核实的运行停留在 reconcile，不允许新设备代跑。请勿手动删除 active.json 来解锁。
4. 断线保护只能限制客户端再次发起请求。供应商侧重试及最终扣费仍以其账单为准。

本机账本会在执行中产生待计量的占位记录。设备只上传已结束的调用、复核和分片回执。真正结束且客户端未给 Token 的调用保留为未知。旧版本的人工决定不能让新补丁结单，设备只承认当前补丁和当前复核摘要同时匹配的有效决定。

## 启动结果与短暂故障

配置文件和设备凭据分开存放，权限设为 0600。状态目录权限为 0700。由宿主调用 runOnce 时也要维持单进程串行调用。可在配置中增加 base 固定本机提交，未指定时按干净仓库的 HEAD 领取。

开发使用一次 autonomy submit 提交新工单及简报。只读演练先创建记录，再启动独立进程。短命令和标准输入均有时间上限。明确在模型启动前失败时记录未启动。投递结果不确定时保留原执行编号，仅回查，不重发。

本机 Hub 偶发超时会在下轮继续核对。连续读取失败达 90 秒才进入待核对，计时从首次失败开始。明确的执行失败可结单，人工暂停仍保留原记录。相同调用编号的回执只报一次，内容冲突时不覆盖。
