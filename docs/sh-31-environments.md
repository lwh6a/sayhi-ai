# SH-31 · 执行环境与工单绑定

在本机外部工单详情展开「执行环境与工单绑定」。展开时只读核对调度配置、项目 Git 根与基线、隔离目录可用性和已登记的工作区。可收起再打开刷新。就绪只说明执行环境通过本机检查，模型额度、工具策略、复核和本人审批仍分别判断。

## 受信任的启动配置

未配置时保留本机隔离开发。仅指定选择项时仍显示默认目录。选 `local` 时核实本机，选 `air`、`server` 或 `sandbox` 时提示未接入并停止，不自动改选本机。当前每个 Hub 只允许一个自主派发项目。要自定义目录，可在受信任的本机 Spring Boot 配置中填写以下字段，项目标识换成已登记的自主派发项目。

```yaml
sayhi:
  hub:
    autonomy:
      environments:
        selections:
          - project: sample-project
            id: local
        profiles:
          - id: local
            type: local
            project: sample-project
            enabled: true
            capabilities: [design, worktree, develop, review]
          - id: air
            type: mac-air
            project: sample-project
            enabled: false
          - id: build
            type: server
            project: sample-project
            enabled: false
          - id: sandbox
            type: cloud-sandbox
            project: sample-project
            enabled: false
```

selections 按项目指定环境 ID，profiles 只替换对应项目的目录。未配置的项目保留默认本机目录。选择项留空时默认选择 local，显式选择的目标不存在或越权时直接阻断。环境 ID 使用小写英文字母开头，最多 32 位，只用小写字母、数字、下划线和短横线。不要填地址、路径、密钥或账号。列表只显示当前项目的配置。选定项缺失、重复、停用、能力不足，或项目与工作区无法确认时，派发前暂停。MacBook Air、远程服务器和云沙箱尚未接入运行器，即使启用也不能执行，不会回退到本机。

## 绑定和历史

首次派发前将环境 ID、类型、Git 提交、工作区标识和绑定时间与自主工单状态一同落盘。创建隔离目录前 CLI 再核对基线，创建后的下一阶段核验实际目录与工作区登记。每次重试、接续与额度切换沿用同一绑定。隔离副本创建后主线可以前进，本单继续核对隔离副本的锁定提交。隔离副本或环境本身发生变化需由本人核对，不能用修改配置的方式将旧任务转给另一台机器。历史记录不回填，旧任务下一次合法派发时按当时真实环境绑定。

只读查询使用 `GET /api/external/projects/{projectId}/runs/{runId}/environments`。返回该项目的目录、当前选择、阻断原因和原始绑定。接口不接收命令、目录或连接串，不启动模型，不发送任何远程请求。
