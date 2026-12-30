# PartsERP 助手的工具分级与联调记录

## 哪些操作经过网关

分级只描述采购动作，与 AgentGate 的 L1/L2 响应缓存无关。以下为 PartsERP 模式，其他 ERP 适配器的工具数量不适用于这里。

|级别|工具或动作|默认岗位|
|---|---|---|
|L1 基础查询|part_search、part_query、part_page、inventory_warning、inventory_page、inventory_get、replenishment_suggest|仓管、采购员、主管|
|L1 个人记录|pr_submissions、pr_receipt|仓管，仅本人|
|L1 待办|approval_inbox|主管，排除自己申请的单据|
|L1 比价|quote_compare|采购员、主管|
|L2 有效期 10 分钟的快照|pr_preview、po_preview|分别为仓管、采购员|
|L3 正式操作|提交 PR、批准 PR、创建 PO，不注册 MCP 工具|依次为仓管、主管、采购员|

Python Agent 使用网关分配的工具。两个聊天页面共用 Next.js 同源代理 POST /erp-api/mcp，只允许表内新增的六个流程工具。代理携本人会话访问 AgentGate /mcp。网关按租户和角色过滤目录、调用时再次验权。FastMCP 带服务凭证和单次委托请求 Java。Java 按实际路由兑换对应工具的委托，再查岗位和数据范围。委托调用在网关审计中隐藏参数和结果预览，工具返回给模型的数据仍需按岗位控制。

L2 会写入临时快照，重复调用可能产生多份预览。有效期只限制确认，不表示记录会自动清理。旧的 POST /erp-api/v1/previews 入口关闭。工作台原生业务操作不依赖聊天工具。

L3 需要用户核对并点击。Next.js 用当前个人会话请求 /erp-api/v1/previews/{id}/confirm 或 /erp-api/v1/requisitions/{id}/assistant-approve。两者均带幂等键和 confirmed=true。Java 再验权，首次执行时核对快照归属、时效和重算结果，或检查审批人、待审状态与版本。响应超时用原幂等键重试。确认字段表达客户端意图，无法单独证明真人点击，不能代替会话校验。高风险场景可另加二次认证。

## 升级与复测

一起更新 Java、ERP-Agent 前后端和 FastMCP、AgentGate。工具服务启用委托，IAM_ORIGIN 指向网关。对照 deploy/gateway.yaml 更新租户白名单，按 dev/demo_accounts.py 的 role_tools 在管理台同步现有角色，保留原有限制，不要重建账号。全新演示环境默认仓管 10、采购员 9、主管 9、系统管理员 0。角色工具权限与 ERP 业务权限都要满足。更新后刷新工具目录再测试。

仅在隔离租户运行。验证会改权限、创建测试数据并吊销测试凭证。配置 PARTS_WEB_URL、PARTS_GATE_URL、本地管理凭证及 PARTS_TEST_ACCOUNTS 演示账号文件。浏览器测试依赖 Playwright 和 Chrome。

    python dev/verify.py --permissions --skip-model
    TEST_CARD_FLOW=1 python dev/verify_browser.py

|本次验证|结果|
|---|---|
|工具范围与委托|角色目录、禁止直接调用未授权工具、24 次交错请求通过。吊销后原会话首次访问 Java 和 MCP 均为 401|
|预览与确认|预览后本人申请列表不变。缺确认标记返回 422，预览后撤权和跨人确认返回 403，旧审批版本返回 409，重复确认返回原申请|
|Chrome 双入口|仓管提交、主管审批、跨页查询回执和审批意见、采购员比价及确认建单通过，登录态共享、撤权恢复和退出通过|
|履约|库存 45 → 30 → 60 → 100，采购 70 件，分两次收货。并发出库和超量保护通过|
|构建与回归|Go 全包测试、Java Maven 打包、前端 lint 和生产构建通过，助手 151 项单元测试和 34 项记忆测试通过|

本轮使用隔离的 MySQL、Redis、PostgreSQL 和真实网关、FastMCP、Java、Next.js。以下补充真实模型验证。

## DeepSeek 真实端到端联调

使用隔离测试数据，模型通过 AgentGate 的 deepseek-flash 路由访问 DeepSeek。接口验证与 Chrome 分别执行，使用不同的单据。以下为通过的样本，不能换算成通用选工具准确率。

|验证层次|输入与观察|通过条件和实际结果|
|---|---|---|
|L1 读取|新建随机编码物料，要求查询名称和编码|工具返回与最终流式回答均命中新建物料|
|L1 → L2 申请|仓管要求查库存、补货建议并预览 70 件采购申请，单价 35 元|SSE 工具结果包含 inventory_get、replenishment_suggest、pr_preview。返回预览编号和 2450 元，提交记录未增加|
|L1 → L2 订单|采购员要求比价并按指定供应商、交期和单价 32 元预览 70 件订单|选中 quote_compare、po_preview。预览关联正确申请，金额 2240 元，申请仍为已批准|
|L3 确认|真实模型生成业务卡片，Playwright 操作 Chrome，模拟三个岗位点击|仓管确认前申请列表未增加，确认后待审批。主管确认前仍待审批，确认后跨页回执显示已批准和审批意见。采购员确认前未生成关联订单，确认后生成待下单订单|

两个预览任务没有在用户提示里指定工具名。脚本读取模型实际调用的 tool_result 事件并校验业务结果。工具返回可能是字符串或文本块列表，首次断言只处理字符串导致误判，兼容两种格式后复跑通过。浏览器另行验证交互，页面在编辑后主动调预览、查询待办等行为不计作模型自主选工具。自动点击覆盖确认路径，不代表验证了真人身份或供应商实际履约。

权限复核也通过。原体验环境保留账号，更新租户白名单和角色授权，原凭证登录后仓管可见 10 个工具，采购员和主管各 9 个。系统管理员保留零工具授权。隔离环境中，缺少确认标记返回 422，撤权或跨人确认返回 403，旧版审批返回 409，重复确认没有重复建单。未向外部供应商下单。

完整复测在 PartsERP 仓库运行。仅使用隔离租户，脚本会修改权限、写测试数据并消耗模型额度。先按项目说明启动三个服务和依赖，配置本地管理凭证、网关及工作台地址、私有测试账号文件。不要设置 TEST_CARD_FLOW 或 ERP_ONLY。

    python dev/verify.py --permissions --model-tiers
    TEST_REAL_CHAT=1 python dev/verify_browser.py

这里仅保留脱敏结果，原始对话、数据库记录、账号文件、浏览器会话和认证信息不随报告发布。
