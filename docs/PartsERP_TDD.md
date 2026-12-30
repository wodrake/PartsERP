# PartsERP 技术设计文档（TDD）

> 本文保留初版设计。当前助手按 L1 查询、L2 临时预览、L3 人工确认执行，身份、接口和授权以[分级说明](MCP_TIERS.md)为准。

版本 v0.1　｜　对应 [产品需求与验收 A01–A10](PartsERP_PRD.md)　｜　设计稿，未实施

## 1. 仓库基线与改动边界

编写时已从 GitHub 拉取并比对两个仓库的 origin/main。本地 HEAD 与远端一致。下表是现有能力，后续章节描述拟实施的方案。引用固定提交，避免以后 main 变化造成混淆。

| 仓库与证据 | 现状与设计影响 |
|---|---|
| [ERP 助手 5e181cf · 登录代理](https://github.com/wodrake/ERP-AGENT-open-source/blob/5e181cf/src/api_view/login.py)、[身份检查](https://github.com/wodrake/ERP-AGENT-open-source/blob/5e181cf/src/api_view/gateway_auth.py) | 已有托管登录、身份查询、退出及对话归属校验。复用登录流程，Java 独立校验当前身份 |
| [Agent 调用网关](https://github.com/wodrake/ERP-AGENT-open-source/blob/5e181cf/src/agent/gateway.py)、[Next.js 代理](https://github.com/wodrake/ERP-AGENT-open-source/blob/5e181cf/frontend/next.config.ts) | 模型请求带用户会话、对话预算编号，绕过回答缓存。MCP 走 SSE。现有 /api 路由统一转 FastAPI，Java 用独立前缀 |
| [写工具规则](https://github.com/wodrake/ERP-AGENT-open-source/blob/5e181cf/src/agent/mcp_tools_bean.py)、[订单工具](https://github.com/wodrake/ERP-AGENT-open-source/blob/5e181cf/src/mcp_server/tools/order_tools.py)、[HTTP 客户端](https://github.com/wodrake/ERP-AGENT-open-source/blob/5e181cf/src/mcp_server/http_base.py) | 原有工具允许直建订单、改状态和出入库。订单结构没有已批 PR 约束。原审批编号用于 MCP 端去重，不能替代 ERP 业务审批和数据库唯一约束 |
| [AgentGate 969066b · 身份](https://github.com/wodrake/AgentGate/blob/969066b/internal/gate/identity.go)、[身份缓存](https://github.com/wodrake/AgentGate/blob/969066b/internal/gate/identity_cache.go) | 可通过 /identity/me 获取 user、role、tenant、tools。用户当前绑定一个角色。Redis 缓存可选，无需给 ERP 新建账号密码库 |
| [MCP 转发](https://github.com/wodrake/AgentGate/blob/969066b/internal/gate/mcp.go)、[联调报告](https://github.com/wodrake/AgentGate/blob/969066b/reports/iam-cache.md) | 网关对发现和执行均检查权限。上游 MCP 连接按租户和服务复用。现有真实只读联调不能证明新 ERP 的写入链路已打通 |

**关键判断**：只改 ERP_BASE_URL 不够。原 MCP 工具向下游调用时没有逐请求传递可信的员工身份。也不能把用户令牌固定到租户共享连接上，或相信模型填写的 user_id。初版采用“通用查询走 MCP，个人业务提交走 ERP 登录态”的接法。

## 2. 服务划分与部署

| 位置 | 初版职责 |
|---|---|
| PartsERP 新项目 | Java 21、Spring Boot 3、MyBatis-Plus、Flyway、MySQL 8/InnoDB。单进程，按基础资料、库存、申请、订单、收货、应用权限分包。审批用明确状态转换，不建工作流引擎 |
| ERP-Agent 现有 frontend | 沿用 Next.js、React、TypeScript 和现有登录、聊天、流式响应。新增后台页面、内嵌聊天侧栏和共用确认卡片。初版只维护一个 Web 入口 |
| ERP-Agent 现有 FastAPI、FastMCP | FastAPI 负责 Agent 编排、会话和候选卡片。FastMCP 增加 PartsERP 只读工具配置。保留原外部 ERP 模式以便切回，禁止在同一会话混用两个数据源 |
| AgentGate | 沿用 Go 网关、PostgreSQL、Redis。配置业务租户、岗位、工具白名单和 MCP 服务地址。首版预计只需调整配置，不新增网关协议或修改核心代码 |

沿用 Agent 原有 MongoDB 等依赖。MySQL 独占 ERP 业务真相，禁止直接写网关的 IAM 表和 Agent 的会话库。不增加 ERP 专用 Redis、消息队列、分布式事务、定时同步库存或独立前端仓库。待办和预警按查询计算。

### 请求路径

1. 员工浏览器 → Next.js 的 /api/identity/* → FastAPI → AgentGate 身份服务。
2. 后台页面或已确认的卡片 → 同源 /erp-api/v1/* → Java → 网关验身份 → MySQL 本地事务。浏览器不持有管理令牌。
3. 聊天 → /api/chat/stream → Agent → 网关 /v1 → 模型。模型提出工具调用后由 Agent → 网关 /mcp/sse → FastMCP → Java 内部只读接口。结果回到 Agent，再由模型解释。
4. 报价明细、个人申请、待审记录和金额由 Java 在用户身份下直接返回给有权页面。比价排序由 Java 计算，在助手卡片中展示依据。初版不把整份供应商合同或私有价格库送入模型。

本机建议沿用前端 3000、FastAPI 8000、FastMCP 9000、AgentGate 18080，新增 Java 8081。容器间地址用服务名，不把容器自己的 localhost 当成宿主机。仅 Web 入口对业务用户开放，Java 内部路径、MCP 和数据库留在私网，管理台单独限制访问。远程部署使用 HTTPS。

## 3. 登录和权限

- 后端沿用 AG_MANAGED=1、AG_URL。前端继续用 INTERNAL_API_ORIGIN，并新增仅服务端可见的 PARTS_ERP_ORIGIN 处理 /erp-api/v1。不要将 /internal 映射到浏览器。员工一次登录，两个页面共用同一标签页的临时 Bearer 会话。退出、失效时同时清空业务页面和助手的私有状态。
- Java 对每个受保护请求调用 AgentGate /identity/me，复用连接池，每次单独设置认证头。验证可信租户和角色，操作人只取网关返回的 user。拒绝任意前端传入的审批人、已审状态和总金额。初版不在 Java 再缓存权限。网关不可达返回 503，未登录返回 401，角色不允许返回 403。
- 建议专用租户 parts，岗位代码 warehouse、buyer、supervisor、sysadmin。旧 reader、buyer 测试账号不自动迁移。Java 按“租户＋角色＋动作＋资源归属＋当前状态”检查，未知岗位默认拒绝。sysadmin 是业务岗位，不等于网关 AG_ADMIN。只有受授权管理员在网关控制台维护凭证。
- 网关工具白名单管助手能调哪些工具，ERP 岗位权限管业务操作。禁用一个 MCP 查询工具不会撤销人工页面的岗位权限。撤销人员业务权应用换岗、停用或吊销凭证。确认卡片不沿用生成时的权限，提交时重新检查。已通过鉴权的在途事务不承诺中途撤回。
- 若开启 AG_IAM_CACHE=1，所有网关实例须共同使用同一 PostgreSQL、可信 Redis 主库及相同模式。恢复旧 Redis 快照需按网关操作文档隔离旧缓存。配置更新的轮询和用户在线撤权分开处理。

| ERP 动作 | 仓管 | 采购员 | 主管 | 系统管理员 |
|---|---|---|---|---|
| 共用物料、库存、未结数量查询 | 允许 | 允许 | 允许 | 默认拒绝 |
| 物料、期初、出库、收货 | 允许 | 拒绝 | 拒绝 | 拒绝 |
| 提交或撤回申请 | 限本人 | 拒绝 | 拒绝 | 拒绝 |
| 审批 | 拒绝 | 拒绝 | 非本人 | 拒绝 |
| 查看报价和成交金额 | 拒绝 | 允许 | 允许 | 拒绝 |
| 供应商、报价、转单、下单、确认、关闭 | 拒绝 | 允许 | 拒绝 | 拒绝 |

仓管可查看本人申请的估算金额。收货页面采用去价格的订单视图。权限校验必须覆盖列表、详情、搜索、导出及错误返回，前端隐藏按钮仅改善操作体验。

## 4. 现有 MCP 工具的迁移

新增独立的 PartsERP 工具注册模式和专用 MCP 服务配置，沿用单服务扁平工具名。原工具总计 23 个，以下是迁移范围，未列入启用集的工具不能在新模式注册。初始化时清理旧角色授权，检查主 Agent 和子 Agent 的工具分组、提示词、审批策略及工具覆盖自检。

| 现有组 | 首版处理 |
|---|---|
| 物料 5 个 | 保留 part_query、part_search、part_page。按供应商筛选 part_by_supplier 先关闭，part_create 仅业务页面 |
| 库存 6 个 | 保留 inventory_warning、inventory_page、inventory_get。inventory_check 暂停，inventory_inbound、inventory_outbound 禁用，入出库必须有来源单据 |
| 供应商 5 个 | supplier_query、supplier_page、supplier_get 暂由采购页面承担。supplier_create、supplier_update_status 禁用 |
| 订单 7 个 | order_page、order_get、order_search_details、order_statistics 暂由业务页面承担。禁用 order_create、order_update、order_update_status，不映射旧数字状态到新状态机 |

新增只读工具 replenishment_suggest，返回物料、目标量、实际库存、确认待到货、建议量以及其他在办需求数量。业务人员可见的公共结果不含申请人、成本、联系方式。需要具体单据链接时由前端查个人授权接口。当前默认接入的旧 ERP 指令不能在新模式兜底执行。

### 只读适配契约

- 新模式将 ERP_BASE_URL 指向 Java 内网的 /internal/parts 前缀。HTTP 适配器拼接时保留前缀，明确测试最终 URL，禁止未命中时回退外部 ERP。仅此模式下使用独立只读服务凭证，Java 只允许访问下表中的 GET。该凭证不代表员工，不允许读个人数据、交易价格或调用任何写接口。凭证通过部署环境注入，不进工具参数、浏览器、提示词或日志。
- 保留现有业务响应外形 code、message、data，成功使用 HTTP 200 和业务码 200，分页数据含 records、current、size、total、pages。分页从 1 起，默认 10，最大 100。错误使用对应 HTTP 状态及结构化错误码，改造现有 HTTP 客户端，使其保留安全的业务错误信息，不把调用异常包装成空库存。

| 内部 GET 相对路径 | 请求与返回关键字段 |
|---|---|
| /api/parts/search、/api/parts/get/{id}、/api/parts/page | 搜索按 name 返回列表，详情返回对象。分页可带 name、category。字段至少包含 id、partCode、name、spec、unit。新模式移除旧 supplierId 过滤参数 |
| /api/inventory/warning、/api/inventory/page、/api/inventory/get/{id} | 返回 currentQuantity、safetyStock（预警线）、targetStock、warehouseLocation、partDetail。库存 ID 约定等于物料 ID。单仓模式不按多仓过滤 |
| /api/replenishment/suggest | 可按 partId 查询。返回 confirmedOpenQty、pendingDemandQty、suggestedQty 和采样时间。结果仅供预览，写入前重算 |

### 助手确认卡片

助手可以自动查公共数据。涉及价格时，助手发出比价意图和 PR 编号，前端用当前用户身份向 Java 请求比价结果，按返回结果在聊天侧栏直接呈现。排序、金额和交期说明由服务端提供，首版不向共享 MCP 通道开放敏感比价数据。

1. 在现有聊天流中增加结构化候选动作，限定为提交 PR、由已批 PR 建 PO 两种。模型只能提建议，前端只渲染白名单卡片，禁止从生成文本提取 URL 自动请求。采购员也可从待办页直接打开相同卡片。
2. 卡片向 Java 请求预览，服务端绑定当前用户、动作、业务版本、完整明细和有效期。用户改动参数必须重新预览。卡片拒绝或关闭不写业务单据。
3. 用户显式点击后，浏览器携带自身会话、预览 ID 和幂等键请求 Java 确认接口。Java 重新检查用户、授权和快照，再走与人工页面相同的应用服务。成功返回单号、状态和详情链接；失败展示原因。只给助手回传最少的结果摘要。
4. 现有 Agent 的中断恢复和 approval_id 仅代表助手交互确认。新模式不通过旧写工具执行第二遍，也不将助手确认等同于主管审批。主管在 ERP 处理业务待办，无需让聊天线程挂起数天。
5. 对话、缓存和检查点按数据源隔离。切换旧 ERP 与 PartsERP 时重新登录并开新线程，禁止恢复旧写动作。后续若要从 MCP 直接写入，必须先实现逐调用可信身份委托和业务授权，不能把个人会话塞进租户共用连接。

**防止把写操作开放给模型**：首版只允许业务页面向 Java 写入。MCP 服务凭证没有写权限。Agent 的执行沙箱不注入员工令牌或内部凭证，禁止通过任意 HTTP、脚本或文件工具访问 ERP 管理接口。Java 仍对每项业务操作执行完整校验，不能靠前端按钮限制权限。

## 5. MySQL 数据模型

只列首版必须表达的关系和约束，不提供建表代码。主键使用内部 ID，展示编号由 Java 生成并设唯一索引。外部用户标识存 AgentGate 的稳定 user 字符串，不跨库建外键。业务表保留创建人、创建时间、更新时间、整数 version。金额以 DECIMAL(18,2) 和 BigDecimal 计算，传输使用十进制字符串。日期按北京时间解释，时间戳统一存 UTC。

| 表 | 核心字段、约束与用途 |
|---|---|
| part | code 唯一、name、category、spec、unit、reference_price、warning_qty、target_qty、enabled。0 ≤ 预警线 ≤ 目标量 |
| supplier、supplier_quote | 供应商编码唯一、名称、联系方式、启停。报价以 supplier_id + part_id 唯一，记录 unit_price、lead_days、quoted_on、version |
| stock | part_id 主键，on_hand 非负。建档即有一行，作库存事务锁定点。待到货用 PO 明细汇总，不再持久化另一份在途余额 |
| stock_ledger | part_id、delta、before_qty、after_qty、source_type、source_id、source_line、actor、时间。来源类型和单据行组合唯一，按物料和时间索引。只追加 |
| pr、pr_line | 申请号、申请人、理由、需求日、状态、revision、预算。行含物料与申请数、参考单价，同一申请版本内物料唯一。重新送审递增 revision，旧版送审内容留痕 |
| approval_record | pr_id、revision、决定、决定人、时间、意见、送审内容快照。每版最多一个主管决定，通过时快照冻结逐行数量与整单金额 |
| po、po_line | 订单号、pr_id 唯一、批准 revision、供应商及快照、交期、总金额、状态、复核快照、订单版本、外部参考号。行绑定 pr_line_id，含物料快照、成交价、ordered_qty、received_qty、closed_qty。同一订单不可重复映射同一申请行 |
| receipt、receipt_line | 收货号、po_id、到货凭据号、仓管、时间。行含 po_line_id 与本批合格量。订单和到货凭据号组合唯一，防同一送货单换键重收 |
| sales_issue、sales_issue_line | 销售出库号、外部销售参考号、操作人、确认时间、物料和数量。填写参考号时去重。首版只持久化已确认出库单 |
| action_preview | 随机预览 ID、操作人、动作、目标、预览快照、来源、截止时间、结果单号。用于聊天确认和下单复核。建议十分钟有效，已成功的记录可查询结果 |
| business_event | 单据类型、ID、版本、动作、前后状态、必要快照、原因、操作者、来源、请求编号、时间。和业务改动同事务，留存重审前版本 |
| command_result | actor + action + idempotency_key 唯一，保存规范化参数摘要、结果类型和单号。用于人工和助手写请求重放，不保存明文令牌 |

常用索引为 PR 状态和创建时间、PO 状态和承诺到货日、PO 明细物料和订单 ID、报价物料和供应商、审计单据和时间。首版无通用工作流表，无库存锁定量，无单独的采购需求池复制表。

## 6. 状态机与业务计算

### 6.1 状态和合法动作

| 单据 | 转换 |
|---|---|
| PR | DRAFT、REJECTED、WITHDRAWN → PENDING。PENDING 可由申请人撤回，或主管决定 APPROVED、REJECTED。可编辑状态可取消为 CANCELLED |
| 转单 | APPROVED → CONVERTED，并新建一张 READY 的 PO。只有批准版本与当前申请版本一致才允许转单 |
| 重审 | 尚未转单的 APPROVED 可退回 WITHDRAWN。已转单但 PO 为 READY 时，退回令 PO 进入 FROZEN、PR 回到 WITHDRAWN。再次审批通过后，由采购员执行修订操作恢复同一张 PO 为 READY，PR 回到 CONVERTED。取消重审则同步关闭冻结订单 |
| PO | READY → PLACED → CONFIRMED → PARTIAL → COMPLETED。一次收齐可从 CONFIRMED 直接完成。READY、PLACED、CONFIRMED、PARTIAL 可按业务规则进入 CLOSED，已下单需记录外部取消依据 |
| 终态 | CLOSED、COMPLETED 不接受新收货或修改。普通关闭后保留 PR 转单关系，不恢复待采购额度 |

PR 与 PO 行按物料对应，已批准内容不能原地改写。重审引用新版本，旧申请行保留或按版本建新行，唯一约束采用 PR、revision、物料组合。PO 修订前保存完整旧快照。任何状态变化由命名业务动作触发，拒绝通用“传入目标状态”接口。

### 6.2 数量、金额和日期

- 每行未交量 = 订购数 − 累计合格收货数 − 已关闭数，三项均非负，未交量不得小于零。只有 CONFIRMED、PARTIAL 的未交量进入确认待到货。已批准 PR、READY、PLACED 只做提示，不能叠加计入同一笔需求。
- 建议量 = max(0，目标量 − on_hand − 确认待到货)。预警列表筛选 on_hand 小于预警线。复核时可单独计算任何物料的建议量，排除当前单据的重复提示。不能用模型生成的差额更新库存。
- 预计交付日按当前业务日加报价交期自然日估算。按覆盖全部申请行、满足需求日、合计含税价、最早交期、供应商编码排序。缺价或停用排除并展示原因。实际成交价由采购员确认，成交金额由 Java 重新计算。
- 复核记录保存最新库存、未结数量、报价版本、订单版本、缺口和保留原量理由。下单前发现变化则重新复核。采购员完成线下动作后按最后一次已确认的订单版本登记，禁止并发修改已复核成交条款。外部事实与系统冲突时保留证据并人工处理，不自动二次下单。
- 实际出库只减少 on_hand。合格收货增加 on_hand，同时减少等量的确认待到货。关闭余量只清理对应未交量，不冲回已验收入库的实物。

### 6.3 事务与并发

1. 身份查询、模型推理、外部供应商沟通全部在 MySQL 事务之外。写操作在同一事务内完成幂等占位、行锁、状态与参数校验、余额和单据更新、流水、业务事件和结果保存。建议 READ COMMITTED，按单头、明细、物料 ID 升序锁定，多行任一失败整单回滚。
2. 申请审批和撤回同时发生时，校验预期状态和 version，只有一个成功。转单同时检查批准 revision、申请状态和 PO 的 PR 唯一索引。冻结订单只能走修订路径。预算和逐行数量在建单、修订、下单前复核时重算，不能信任前端总额。
3. 处理确认供货、收货、关闭余量时锁同一个 PO，再按顺序锁物料库存行。所有影响待到货的操作共用库存锁。复核时锁定相关物料后再读已提交的汇总值，不将数据库锁持有到用户点击或外部沟通结束。
4. 收货要求每行本批数量大于零且不超过未交量，更新明细、库存和流水后，按全单剩余量决定部分或完成。出库做带余额条件的扣减，任一行不足回滚。两个不同请求同时收最后一批或扣最后一份库存，不允许越界。
5. 所有写操作需 Idempotency-Key。相同用户、动作、键和内容重放返回原单号，内容不同返回 409。鉴权先于重放，已撤权不能借旧键读取敏感信息。网络超时沿用原键。重复卡片确认额外锁定 previewId，成功后只能取回原结果。跨入口不同键由 PR 唯一约束、收货参考号和版本约束兜底。无法仅凭同名物料和相同数量判断两笔销售是否重复。
6. 预览过期、数据变化、重新审批或换岗时拒绝旧卡片。预览由 Java 根据受权数据生成，确认时只收预览 ID 和幂等键，禁止夹带替换后的金额、审批人或状态。审批、收货、外部下单等不在助手确认动作白名单内。

## 7. 首版业务 API 清单

以下均为拟新增的同源 /erp-api/v1 路径。读请求使用 GET，动作使用 POST，基础资料编辑使用 PUT。动作携带预期版本和幂等键。返回单号、当前状态、版本及必要的字段错误。内部只读兼容接口见第 4 节。

| 功能 | 路径及输入重点 |
|---|---|
| 工作台、物料和报价 | /dashboard、/parts、/suppliers、/suppliers/{id}/quotes。录入参考价、预警线、目标量、单价和交期 |
| 库存与出库 | /inventory、/inventory/warnings、/inventory/{partId}/ledger、/sales-issues。出库输入参考号、物料和数量 |
| 申请 | /requisitions、/requisitions/{id}。保存草稿、编辑；子路径 /submit、/withdraw、/approve、/reject、/return、/cancel 各自校验角色 |
| 比价与转单 | /requisitions/{id}/comparison、/requisitions/{id}/order。传批准版本、供应商、逐行数量及成交价、交期。待采购列表查询已批 PR，并区分新建或修订 |
| 订单履约 | /orders、/orders/{id}。子路径 /recheck、/return-for-approval、/revise、/place、/supplier-confirm、/close。复核不触发对外交易 |
| 收货 | /orders/{id}/receipts。输入送货凭据号和逐行实际合格量，返回收货号、订单状态与未交量 |
| 助手代办 | /previews 和 /previews/{id}/confirm。动作限 SUBMIT_PR、CREATE_PO；前者一次确认创建并提交申请，后者只生成 READY 订单 |
| 追溯 | /requisitions/{id}/history、/orders/{id}/history。按岗位过滤价格、人员信息和审批意见 |

建议错误约定：400 参数格式不合法，401 登录失效，403 无权，404 目标不存在，409 版本冲突、重复业务单或预览失效，422 超预算、超收或库存不足，503 身份服务不可用。错误体返回稳定业务错误码、可读提示和请求编号。前端不对结果不明的写入换键重试。

## 8. 开发和验证顺序

| 里程碑 | 验证重点 |
|---|---|
| M1 身份与库存 | 复用托管登录，四岗位正反权限。物料、报价、期初、销售出库、预警。A01、A02。加测两个并发出库各扣 80、初始 100，最终只成功一笔 |
| M2 手工采购 | PR 审批、比价、转单、复核、重审、供货确认、部分收货和关闭。A03–A07、A09。加测审批与撤回竞态、收货与关闭竞态、事务中途失败无孤立流水 |
| M3 只读联调 | 仅启用公共只读 MCP 工具。复用 ERP 助手 tests/live/gateway_readonly.py 的物料名称和编号核对方式。验证未授权工具不可发现、直接调用也拒绝，内部服务凭证不能访问写接口 |
| M4 助手代办和回归 | A07–A10。重复点击、并发建单、报价变更、确认前撤权、禁用账号、工具拒绝、模型断连。以真实网关和模型连接隔离测试库，不产生外部采购承诺 |

新环境上线前先用专用测试租户、虚构物料和受控供应商数据验证。将测试脚本依赖的旧角色名和工具名改成测试配置，不能照搬旧环境库存预警的权限前提。记录每次验收的单号、请求编号、状态迁移、库存与流水差额，不记录用户凭证、模型密钥、完整对话或供应商敏感数据。

## 9. 初版风险和后续选项

- 共用登录降低维护成本，也意味着网关身份服务不可用时不能放行业务写入。模型服务不可用时仍可人工办理。两个故障必须分开测试。
- 只读服务凭证仅适合当前单企业、公共目录范围。若引入门店、部门隔离或用户级敏感工具，先做可信逐调用委托并重新评估缓存隔离。
- 外部下单靠人，无法通过数据库事务证明供应商已经接受。初版靠订单版本、确认依据和人工核对避免重复。若以后对接供应商 API，再引入对外请求幂等和可靠投递。
- 首版同步计算预警和待办，先观察真实查询性能。按需增加索引或汇总，不提前引入微服务或消息中间件。
