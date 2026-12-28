# 视频计费与账务复核（网关 V040）

先迁移数据库，再一同升级管理端和后端。旧版费率编辑器不能识别可灵规格，升级后需刷新页面。
配置前关停该试验渠道，使用独立模型别名，访问级别设为 RULES_ONLY，只给目标用户添加规则。
检查模型定价、渠道采购价、用户规则和分组倍率。媒体任务中心可查看收入、成本、毛利及终态计量。
所有金额按 μUSD 记账。账面采购成本来自提交时的配置，需要另行与供应商实扣核对。

## Seedance

- 渠道声明 videos,video_doubao。对不含视频输入的生成请求，在模型定价和渠道成本中填写每百万输出 Token 的美元单价，输入和缓存价设为 0，按次价格留空，不设阶梯。
- 在模型上配置默认输出 Token 上限，按允许的最高分辨率和时长估算。此值控制本平台预留，不是上游硬限制。媒体任务中心选择 TOKEN，尺寸倍率留空或设为 1，避免上游按分辨率计量后又重复放大。
- 终态成功取 usage 中的 completion_tokens、output_tokens 或 total_tokens。多个字段必须一致，且为正整数。如有输入 Token，必须为零。拒绝用时长或提示词估算结算量。计量缺失或冲突时进入人工复核并沿用超时裁决流程。计量已知且超出预留时按未交付处理。失败和取消释放。
- 例如上游回报 12345 个输出 Token，售价 5、采购价 3.64、倍率 1，分别向上取整得到 61725 和 44936，毛利 16789。不同供应分组单独配置，禁止把公开接口里的占位按次价当作 Token 单价。

## Kling

渠道声明 videos,video_kling。若中转站的接口带 /kling 前缀，根地址保留 /kling。
在模型定价和渠道成本分别配置基准按次价格。媒体任务中心选择 REQUEST，尺寸倍率填 {}。
每条规格独立配置售价和成本基点，10000 表示一倍。示例为测试数字，不代表厂商实价。

```json
{"model":"rc120-kling","unit":"REQUEST","sizes":{},"kling":[
  {"version":"kling-v2-5-turbo","seconds":5,"mode":"std","audio":"off","saleBps":10000,"costBps":10000},
  {"version":"kling-v2-5-turbo","seconds":10,"mode":"std","audio":"off","saleBps":20000,"costBps":20000}
]}
```

通过 POST /admin/gateway/settlement/media-rate 保存整张规格表。使用 /v1/videos 的调用示例为

```json
{"model":"rc120-kling","version":"kling-v2-5-turbo","seconds":5,"mode":"std","sound":"off","prompt":"A paper boat on a lake"}
```

原生入口使用 model_name 传平台别名、duration 传秒数。version 为上游实际 model_name。
显式传 mode 和 sound。音频关闭为 off，开启为 on，开启并附带 voice_list 时匹配 voice，
列表含一至两个仅含 voice_id 的对象。只添加上游已确认可用的组合。规格表非空时拒绝缺项、
未定价或重复组合。空表保留旧版按次与按秒行为，不接收新音频和版本字段。

两侧先按现有用户规则、分组和渠道成本得到基准金额，再分别乘以规格基点、除以 10000 向上取整。
提交前拦截低于成本的组合。以实付基准 20000、采购基准 10000、倍率 15000 和 12000 为例，
预留及扣费 30000，成本 12000，毛利 18000。按次定价始终使用提交时冻结的档位。

## 复核与回退

按 settlement_id 查询 gateway_settlements 的 pricing_snapshot、usage_json、charged 和 cost。
成功单只允许一条 ref 为 settlement: 加结算号的 Finance 消费流水，amount 等于负 charged。
按 token_id 和 user_id 核对用量与余额变化及剩余预留。失败释放不产生消费流水。
轮询、调度器重入及价格修改均不得再次扣费。回退前关闭新费率路由并排空在途任务，保留 V040 列与快照。

## Kling 成片时长与未交付成本

旧实现将成片时长与请求秒数直接比较。模拟 5 秒规格返回 5.04 秒时，旧路径把按次计量置为零，触发数量校验失败。历史异常单没有保留成片时长，无法还原当时的具体数值。

平台允许按次 Kling 的成片时长与申请值相差最多 0.1 秒（包含边界）。这是平台容差，非厂商承诺。未报告时长时沿用冻结规格。按秒模型仍须返回可核实的整秒数。usage_json.reportedSeconds 保存解析出的实际秒数。

若上游成功且可计算成本，但原生视频缺少输出、Kling 时长超出容差，或应收超过预留，则按冻结快照记录采购成本。订单进入 RELEASE_PENDING，释放时在同一事务写入一条 undelivered 用量日志并转为 RELEASED。收入为零，毛利为负采购成本。账户和 Key 预留归零，不产生消费流水。重复查询不得再记损失。用 scripts/settlement-audit.sql 的 provider 和 losses 核对。

无法核实用量的订单仍走原复核流程。账面成本不代表供应商已扣款。旧版已释放订单不自动改账。此规则只覆盖网关结算前已知的未交付，无法推断用户之后是否下载成功。
