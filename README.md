# 供应商报价解析 · 企业级长任务 Agent

> 字段抽取 · 原文溯源 · 合规校验 · 版本化入账
>
> Java 17 · Spring Boot 3.2.5 · 原生 HTML/CSS/JS（零 CDN，离线可跑） · DeepSeek 只读顾问

---

## 一、这个项目解决什么问题

企业里的「长任务」不是一次请求就能返回的工作：一张报价单要跨多个步骤、多个角色、多次系统交互，中间可能被驳回、被中断、进程被重启。
本项目的核心主张是：**把不确定的部分交给流程编排，把确定的部分交给硬约束**。

- 状态流转只能走白名单，非法流转直接抛异常（不靠 `if` 散落在各处）
- 每一步的上下文同步落盘为检查点，进程被强杀后能从最后一帧恢复
- 关键外部动作走幂等账本，重复点击不会重复执行
- 审批决策独立落盘，避免「单据卡在待审、审批记录却丢了」的死锁
- 全流程审计留痕，谁在什么时候做了什么、耗时多少、结果如何，可回溯
- **模型只读**：DeepSeek 只生成风险提示与处置建议，绝不参与金额、状态、审批决策

业务规则：报价金额 ≥ 100 万元需二级复核；字段必须绑定原文坐标，禁止模型自行改写数字。

## 二、快速开始

```bash
# 方式一：脚本
./run.sh            # macOS / Linux / Git Bash
run.bat             # Windows

# 方式二：Maven
mvn clean package
java -jar target/quote-parser-1.0.0.jar
```

打开 <http://localhost:8101> ，点右上角「**一键造演示单**」生成 4 张处于不同状态的演示单据。
左侧选单据，右侧可逐步推进、审批、执行、模拟失败、模拟崩溃并从检查点恢复。

## 三、接入 DeepSeek（可选，不配置也能完整运行）

模型能力是**可选增强**，不是运行前提：

```bash
cp .env.example .env
# 编辑 .env，填入 DEEPSEEK_API_KEY=你的密钥
```

或在启动前设置环境变量：

```bash
export DEEPSEEK_API_KEY=你的密钥
export DEEPSEEK_BASE_URL=https://api.deepseek.com
export DEEPSEEK_MODEL=deepseek-flash
java -jar target/quote-parser-1.0.0.jar
```

| 变量 | 默认值 | 说明 |
|---|---|---|
| `DEEPSEEK_API_KEY` | 空 | 不填则自动降级为本地规则文本 |
| `DEEPSEEK_BASE_URL` | `https://api.deepseek.com` | 兼容 OpenAI Chat Completions 协议 |
| `DEEPSEEK_MODEL` | `deepseek-flash` | 可选 `deepseek-v4-pro` |

**安全约定**：`.env` 已写入 `.gitignore`，仓库内只有 `.env.example`（仅变量名，无真实值）。
任何情况下都不要把密钥硬编码进源码或提交到公开仓库。

工作台的「AI 只读顾问」卡片会显示建议文本，并标注来源（`deepseek` 或 `local-fallback`）。
未配置密钥、网络超时、限流、响应异常时，自动降级为本地确定性规则文本，**主流程完全不受影响**。

## 四、架构与确定性边界

```
浏览器 (index.html / style.css / app.js)
        │  REST /api/*
        ▼
QuoteDocController  ──►  QuoteDocEngine  ──►  状态机白名单
                              │
                              ├─ CheckpointStore   JSONL 检查点（同步落盘 / 抗半行损坏）
                              ├─ IdempotencyService 幂等账本（RUNNING → DONE，崩溃对账）
                              ├─ ApprovalJournal   审批决策独立流水
                              ├─ AuditService      JSONL 审计日志
                              └─ LlmAdvisor        DeepSeek 只读顾问（失败降级）
```

| 环节 | 由谁决定 | 模型能否介入 |
|---|---|---|
| 状态流转 | `enum` 白名单 `requireTransitionTo` | 否 |
| 金额 / 分值 | 整数运算，确定性代码 | 否 |
| 审批放行 | 人工决策 + 门禁校验 | 否 |
| 幂等判定 | 业务键 + 内容摘要 | 否 |
| 检查点恢复 | 反序列化磁盘快照 | 否 |
| 风险提示 / 建议 | `LlmAdvisor`（只读） | **是，但输出不写回状态** |

这是长任务 Agent 防幻觉的关键设计：模型**可读不可写**。即使模型输出错误内容，也不会改变任何金额、状态或审批结果。

## 五、验证

```bash
mvn test
```

`QuoteDocFlowTest` 覆盖 15 项：状态机白名单与非法流转拦截、检查点连续性与崩溃恢复、
审批门禁、执行幂等与失败重试、审计留痕、模型降级、演示数据与看板统计。
测试为纯单元测试，不启动 Spring 上下文、不访问网络、不需要密钥。

## 六、运行过程与截图

**工作台总览**：顶栏显示 AI 顾问来源与检查点数量，下方 4 个 KPI 实时统计，左侧单据列表、右侧详情。

![工作台](screenshots/01-workbench.png)

**流程演示**：推进状态 → 审批 → 执行 → 模拟崩溃并从检查点恢复；AI 只读顾问给出建议（未配置密钥时显示本地降级文本）。

![流程与恢复](screenshots/02-flow.png)

主要接口：

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/dashboard` | KPI 与运行态统计 |
| GET | `/api/entities` | 单据列表 |
| GET | `/api/entities/{no}` | 详情（含检查点/审批/审计） |
| POST | `/api/entities` | 新建单据 |
| POST | `/api/entities/{no}/advance` | 按白名单推进一步 |
| POST | `/api/entities/{no}/approve` | 审批（通过/驳回） |
| POST | `/api/entities/{no}/execute?fail=true` | 执行 / 模拟失败 |
| GET | `/api/entities/{no}/advise` | DeepSeek 只读建议 |
| POST | `/api/entities/{no}/crash` | 模拟强杀进程 |
| POST | `/api/entities/{no}/resume` | 从检查点恢复 |
| POST | `/api/seed` · `/api/reset` | 造演示数据 / 重置 |

---

实现说明：本项目参考企业级长任务 Agent 的工程化思路独立重写，状态机、检查点、幂等、审批门禁与审计均为确定性实现；
DeepSeek 仅作为只读顾问接入，密钥通过环境变量注入，仓库不含任何真实凭据。
