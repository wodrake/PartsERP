# PartsERP

PartsERP 是面向摩托车零部件经销商的单仓采购和库存工作台。仓管能从缺货提醒发起采购申请，主管批准数量和预算，采购员比价建单，仓管按实际到货分批入库。后台和内嵌助手共用登录身份，业务数据保存在 MySQL。

![PartsERP 库存与补货工作台](docs/workspace-preview.png)

## 最近更新

### 2026-12-29 · 统一登录、岗位授权与 MCP 委托

- 工作台和助手在同一站点共享 HttpOnly 登录会话。实测停止 Python 助手后，仓管仍能登录工作台、查看库存。
- 系统管理员可以在岗位职责范围内收回或恢复业务权限。收回仓管的库存查询权限后，页面和助手都无法再查库存；仅关闭 AI 库存工具时，仓管仍可在工作台查询。
- 助手开放 11 个查询工具、2 个临时预览工具。正式提交、批准和建单必须由用户确认，Java 重新校验。升级时同步三个服务、租户白名单与已有角色授权，保留原数据库并运行 Flyway V2 迁移。详见[工具清单和验证结果](docs/MCP_TIERS.md)。
- Chrome 和真实 DeepSeek 跑通了申请、主管批准、跨页查回执。24 次双角色并发调用均符合授权预期。[联调报告与 P99 对照](docs/IDENTITY_E2E.md)

### 2026-12-27 · 独立聊天与工作台共用采购申请审批

- **仓管提交与跟进**。在独立聊天页或工作台侧栏生成采购申请（PR），编辑预览并确认提交。回执从 ERP 按申请人读取，同一账号换到另一入口也能找到。点击「查看最新状态」可查看当前状态和主管意见。
- **主管在聊天中批准**。询问「我现在有哪些需要批准的 PR？」即可查到有权审批的待办。主管选中申请，核对物料、数量和预算，填写意见并确认。ERP 再校验用户身份、岗位和单据版本，保存审批结果与审计。批准后，采购员可在待采购列表继续建单。
- **跨页面实测**。Chrome 中，仓管在独立页用真实模型生成并提交 PR，主管以独立会话在聊天中批准。仓管在新的浏览器会话登录工作台，从侧栏找到同一张回执，查到了「已批准」和主管意见。仓管访问待审批队列或直接提交批准均返回 403，旧版本重复批准返回 409。原有采购、库存与吊销回归也通过。

### 2026-12-27 · PartsERP 首次开源发布

- 上线单仓采购和库存工作台，支持销售出库、补货建议、采购申请审批、比价建单、分批收货和库存流水。
- 接入 ERP 智能采购助手和 AgentGate。员工共用登录态，助手通过 MCP 查询物料和库存，经用户确认后提交采购申请或创建待下单订单。
- 增加 Docker Compose 启动配置和本地账号初始化脚本。在独立环境复跑了真实 DeepSeek 查询、分批收货、并发出库和凭证吊销。演示数据下，库存从 45 件出库到 30 件，再分两批收货至 100 件。[联调报告](docs/VERIFICATION.md)

相关提交：[PartsERP 首次发布](https://github.com/wodrake/PartsERP/commit/509dfaf) · [ERP 助手接入](https://github.com/wodrake/ERP-AGENT-open-source/commit/997cc0b)

## 采购流程

```mermaid
flowchart LR
  A["销售出库"] --> B["库存预警与补货建议"]
  B --> C["仓管提交采购申请 PR"]
  C --> D["主管审批数量与预算"]
  D --> E["采购员比价并创建订单 PO"]
  E --> F["复核最新缺口并登记对外下单"]
  F --> G["采购员登记供应商确认"]
  G --> H["仓管分批验收入库"]
  H --> A
```

- **采购申请和采购订单各有状态。** 申请必审，一张申请最多对应一张订单。批准范围内可直接建单，超量或超预算退回重审，获批后修订原单。成交价格不会随报价表更新。
- **库存只随实际入库和出库变动。** 供应商确认后才增加待到货量，实际收货增加库存并等量减少待到货。关闭未交余量保留已经入库的实物。
- **补货依据可查。** 实际库存低于预警线时展示提醒。建议量为目标库存减实际库存和确认待到货，最低为零。未完成的需求另外展示，采购员在下单前复核最新缺口。
- **助手能代办两步。** 用户确认后可提交采购申请，或从已批申请创建待下单订单。审批、对外下单和实际收货由相应岗位处理。

## 三个仓库怎么连接

| 组件 | 职责 |
|---|---|
| PartsERP | Java 21、Spring Boot、Spring JDBC、MySQL、Flyway。负责库存、审批、单据约束和幂等 |
| ERP 智能采购助手 | Next.js 工作台与 Python Agent。Next.js 直接代理 IAM 登录，FastMCP 带一次性用户委托访问 PartsERP 的查询和预览接口。[仓库](https://github.com/wodrake/ERP-AGENT-open-source) |
| AgentGate | Go 网关，使用 PostgreSQL 和 Redis 管理身份、模型路由、MCP 权限及对话预算。[仓库](https://github.com/wodrake/AgentGate) |

模型调用走 AgentGate。助手查询、比价和生成预览经 AgentGate 到 FastMCP，再由 Java 兑换一次性委托。确认提交时，Next.js 带个人会话直接调用 Java 业务接口。Java 向 IAM 核实身份，检查岗位、单据状态、版本和适用的预览快照。ERP 工作台原生操作保留独立入口。

## 用 Docker Compose 本地运行

需要 Git、Docker Compose v2、Python 3.10+ 和可调用 DeepSeek 的 API Key。将三个仓库放在同一父目录下。

```sh
git clone https://github.com/wodrake/PartsERP.git
git clone https://github.com/wodrake/AgentGate.git
git clone https://github.com/wodrake/ERP-AGENT-open-source.git ERP-Agent
cd PartsERP
python dev/init_env.py
```

在生成的本地 `.env` 中填写 `AG_UPSTREAM_DEEPSEEK`。脚本会随机生成管理令牌、工具服务凭证和数据库密码。然后启动并初始化账号。

```sh
docker compose up -d --build
docker compose ps
python dev/demo_accounts.py
```

- 打开 [采购工作台](http://localhost:3001/parts-erp)。本机生成的 `.local/demo-accounts.json` 中有 `demo_warehouse`、`demo_buyer`、`demo_supervisor`、`demo_sysadmin` 的用户 ID 与个人凭证，签发时效为七天。
- 用系统管理员登录工作台可调整岗位业务权限。已初始化的环境请在 AgentGate 中给现有 sysadmin 角色创建账号、签发凭证，不要覆盖旧的账号文件。岗位上限、审批人限制和预算校验仍由服务端执行。详见[身份与权限联调报告](docs/IDENTITY_E2E.md)。
- 打开 [AgentGate 控制台](http://localhost:18081/ui/#identity) 可管理角色、签发或吊销凭证。管理令牌取自自己的 `.env`。
- 首次体验可用仓管新增物料和期初库存，用采购员录供应商报价，再由仓管提交采购申请，切到主管批准。返回采购员建单、复核并登记供货，最后由仓管分批收货。
- 浏览器入口和网关管理端口绑定本机回环。端口占用时可在 `.env` 调整 `PARTS_WEB_PORT`、`PARTS_GATE_PORT`。各服务日志用 `docker compose logs` 查看，`docker compose down` 停止服务并保留业务卷。

### 接到已有服务

已有独立服务时可单独用 `mvn package` 构建 PartsERP，在 Java 设置 `PARTS_DB_URL`、`PARTS_DB_USER`、`PARTS_DB_PASSWORD`、`PARTS_GATE_URL`、`PARTS_TENANT` 与 `PARTS_TOOL_SECRET` 后运行 JAR。推荐给 PartsERP 单独的数据库和租户。

| 服务 | 所需设置 |
|---|---|
| AgentGate | 参照 [gateway.yaml](deploy/gateway.yaml) 配置 PartsERP 租户、模型路由和 MCP SSE 服务，设置 `AG_PARTS_SERVER=parts` 对已有配置强制启用一次性委托。使用 Redis 7 |
| ERP-Agent FastAPI | `AG_MANAGED=1`、`AG_URL` 指向网关。使用独立 MongoDB 库保留 PartsERP 对话 |
| ERP-Agent FastMCP | `ERP_SOURCE=parts`，`ERP_BASE_URL` 指向 Java 的 `/internal/parts`，工具服务凭证与 Java 一致 |
| ERP-Agent Next.js | `IAM_ORIGIN` 指向 AgentGate，`INTERNAL_API_ORIGIN` 指向 FastAPI，`PARTS_ERP_ORIGIN` 指向 Java。设置后启动或重新构建并访问 `/parts-erp` |

## 真实联调结果

| 验证 | 结果 |
|---|---|
| Docker Compose 复现 | 独立环境完成构建、启动和账号初始化，复跑真实模型查询、采购、并发和吊销用例通过 |
| 浏览器代办 | 仓管登录后，DeepSeek 生成申请卡片，实际编辑、预览、确认并获得 PR 编号 |
| 真实只读查询 | DeepSeek 经 AgentGate、FastMCP 查到 MySQL 新增物料，流式回答的名称、编码与工具返回一致 |
| 分批收货 | 期初 45 件，出库 15 件后剩 30 件。采购 70 件，分批收货 30 和 40 件后库存为 100 件 |
| 并发与幂等 | 103 件库存面对两笔各 80 件的并发出库，只成功一笔。重复确认和收货返回原结果 |
| 撤权与重审 | 吊销凭证后 Java 和 MCP 首次请求返回 401。重审修订同一订单，关闭未交余量保留已入库数量 |

联调使用真实模型、真实服务与隔离数据库。供应商和库存是演示数据，对外下单仅在系统内演示登记。复测可运行 `python -m pip install httpx` 后执行 `python dev/verify.py`，只测业务接口时加 `--skip-model`。复测会写入演示单据并可能消耗模型额度。[联调报告](docs/VERIFICATION.md)

初版用单个数据库事务串行处理单仓业务写入。库存和流水独立持久化，单据使用 JSON 存储。项目按 MIT 许可发布。[PRD](docs/PartsERP_PRD.md) · [技术设计](docs/PartsERP_TDD.md) · [许可证](LICENSE)
