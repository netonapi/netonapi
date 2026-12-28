# 网关计价与定价管理规范

> 标识：NETONAPI-GATEWAY-PRICING
> 版本 1.0.1，补充验收见 S97–S101 和 [发行说明](releases/1.0.1.md)
> 状态：已在服务端 `module-gateway` 与管理后台 `packages/front-gateway` 实现；harness S20–S22、S72、S88–S92 覆盖。
> §4.3 定价规则与用户价目表、§4.1 计费组按 Key 决定均已于 2026-10-28 实现（harness S93）。
> 归属：NetonAPI。实现在服务端 `module-gateway`（计价、结算、定价管理接口）与管理后台 `packages/front-gateway`（模型定价、概览、计价分组、令牌页面）。

## 1. 目标与原则

对标国际中转平台的定价能力，但**管理操作要简单**：运营日常只需要在一页「模型定价」里看清每个模型赚不赚钱、改一个数就能修正。

1. **双轨计价，两轨分开**：收入轨（向用户收多少）与成本轨（我们付上游多少）各自计算、各自落库，毛利可逐笔解释。
2. **宁可拒绝，不可猜价**：未定价、定价非法、计费组配置悬空的请求一律在入口拒绝，绝不按 0 或默认倍率放行。
3. **默认跟随，例外最少**：大多数模型只设官方价、跟随全站加价率；单模型例外只在确有需要时设。
4. **看得见亏损**：保存价格时的闸门挡不住的亏法（分组折扣、渠道加价、模型映射）由定价体检逐组合核算并标出。
5. **价源只建议，不自动写**：官方价校准先给差异，运营勾选后才写入。

## 2. 术语与单位

| 术语 | 含义 | 单位 / 存储 |
| --- | --- | --- |
| 官方价 | 模型厂商公布的价格，也是成本基准 | `gateway_model_prices.{input,output,cache_read,cache_write}_price`，USD / 1M tokens，十进制字符串，非负，整数部分 ≤ 7 位 |
| 按次价 | 按请求计价的模型（图像等），设了它 token 价格不生效 | `per_request_price`，μUSD / 次 |
| 售价设置 | 单个模型的售价例外 | `sale_override`，JSON 文本，见 §3.2 |
| 全站加价率 | 售价 = 官方价 × 它 | 配置 `gateway.pricing.markup`，取值 (0, 100] |
| 最低毛利 | 实收不得低于成本 × 它 | 配置 `gateway.pricing.min_margin`，取值 (0, 100] |
| 平台价 | 对外标准价 = 上面的售价（官方价 × 加价率，或本模型固定价） | 公开价格页展示 |
| 分组倍率 | 平台对一个用户组的整体让利，对该组所有模型生效：实付 = 平台价 × 它 | `gateway_groups.ratio`，(0, 100] |
| 官方价折扣 | 定价规则的一种方式：实付 = 官方价 × 它（逐项、逐档），对客户表述为「官方价 N 折」 | 万分位整数，(0, 100] |
| 定价规则 | 「分组或用户 × 模型」的一条约定：平台价 / 官方价折扣 / 固定价（§4.3） | `gateway_price_rules` |
| 分组价格表 / 用户覆盖 | 分组能用的模型与价格（平台价 × 分组倍率，被分组规则覆盖）/ 用户规则价；查价 = 用户覆盖 ?: 分组价格表（§4.3） | 内存缓存，读库建表 |
| 上游模型成本倍率 | 指定渠道上的实际模型成本 ÷ 官方价 | `gateway_channel_model_discounts`，按渠道与上游模型唯一，(0, 100] |
| 实收 / 成本 | 一笔请求的收入 / 支出 | `charged` / `cost`，μUSD，整数 |

内部运算一律用整数：价格解析为 μUSD / 1M（×10⁶），倍率解析为万分位（×10⁴），乘法做溢出检查，计费路径不得静默回绕。

## 3. 计价规则

### 3.1 公式

```
售价(模型)  = 售价设置里的固定价  ?: 官方价 × (本模型加价率 ?: 全站加价率)      // 逐项
实收(请求)  = Σ 各项 tokens × 价目表里该模型的价格 / 10⁶（逐项向上取整）
价目表价格  = 用户规则(用户, 模型) ?: 分组规则(Key 的计费分组, 模型) ?: 平台价 × 分组倍率      // 逐项、逐档，§4.3
成本(请求)  = Σ 各项 tokens × 渠道成本价 / 10⁶（逐项向上取整）              // 渠道成本表有这个模型时（§12）
           = Σ 各项 tokens × 截断到 μUSD 精度的（上游模型官方价 × 上游模型成本倍率）/ 10⁶（逐项向上取整）  // 否则
```

- **分档价格**：价格行可带 `tiers`（按上下文长度分档，JSON `[{maxPromptTokens, input, output, cacheRead, cacheWrite}]`，最后一档 `maxPromptTokens = null`）。按本次请求的**总输入 token**（已含缓存读时为 `prompt + 缓存写`，否则为 `prompt + 缓存读 + 缓存写`）选第一个 `maxPromptTokens ≥ 总输入` 的档，恰好等于门槛落低档；售价轨、成本轨各自选档。预留分别取跨档最高输入、缓存和输出价格估算，计入拆项取整余量。有分档时四个单档价格列强制等于第一档。加价率作用于每一档；固定售价只覆盖第一档，长上下文档始终按加价率。命中档位记入 `relay tiered price applied` 日志。

- 分项计算新输入、缓存读、缓存写和输出。`promptIncludesCache=true` 时新输入为 prompt 减缓存读，缓存读超过 prompt 时转人工。分开上报时新输入就是 prompt。Gemini 的输出包括候选和思考 token。缓存读写单价为零时，先分别取同档输入价，再应用倍率。按次计价的模型直接取有效按次价。
- **成本按实际打给上游的模型算**：渠道 `model_mapping` 把请求模型映射成别的模型时，取映射目标的官方价；映射目标没有价格行（如 Azure 部署名）则用请求模型的官方价。
- 充值赠送、返利只进钱包台账，**不参与请求计价**。
- 价格以「售价轨 × 倍率」冻结进定价快照（平台价 = 平台价 × 分组倍率；官方价折扣 = 官方价 × 折扣；固定价 = 固定价 × 1），
  连同来源（`priceSource` = USER / GROUP / PLATFORM）、成本基准，结算只按快照算；
  重试换渠道时刷新上游模型成本倍率与成本基准。在途请求不受改价影响。
- 价目表按**请求模型**（用户调用的模型名）匹配，不按渠道映射后的上游模型名。
- 每次尝试前检查售价和采购价全部分档交界点。任一项倒挂或计量单位不兼容时跳过该渠道，无可用渠道时返回 `503 no_available_channel` 并释放预留。持平和 `THIN` 可用。概览保留历史亏损统计（§6）。

### 3.2 售价设置（`sale_override`）

每个模型的售价方式三选一（管理台「调整售价」抽屉）：

| 方式 | 存储 | 行为 |
| --- | --- | --- |
| 跟随全站加价率（默认） | 空 | 售价 = 官方价 × 全站加价率 |
| 本模型加价率 | `{"markup":"1.3"}` | 售价 = 官方价 × 1.3，官方价变化时按比例跟随 |
| 自定义固定售价 | `{"input":"3","output":"15",...}` | 填了的项用固定价，没填的项按加价率；`perRequest` 可设按次价，`null` 表示关闭按次计价 |

- 固定价字段优先于 `markup`；任一字段非法（不是合法 JSON、价格串非法、加价率越界）直接拒绝保存，运行时遇到则请求返回 `500 model_pricing_invalid`。
- **保留语义**：`PUT /admin/gateway/price/update` 请求体不带 `saleOverride` 字段时保留原值，传空串才清除。只改官方价的表单不得冲掉售价设置。

### 3.3 全站参数

- `gateway.pricing.markup`、`gateway.pricing.min_margin` 是后台「配置管理」里的配置项，默认值取环境变量 `NETONAPI_SALE_MARKUP` / `NETONAPI_MIN_MARGIN`，都没有则为 `1`。
- 运行时读取带 10 秒缓存（`PricingPolicy`），改完最多 10 秒生效；配置值越界时回退默认值并记日志。

### 3.4 必须拒绝的情形

| 情形 | 响应 |
| --- | --- |
| 模型没有价格行 | `400 model_not_priced` |
| 按 token 计价、请求没带 `max_tokens`、模型也没配默认输出上限 | `400 output_cap_required` |
| 定价数据非法 | `500 model_pricing_invalid`（运营事故，ERROR 告警） |
| 计费组悬空（Key 绑定的分组已删、default 组缺失） | `500 billing_group_config_broken` |
| Key 上用户自选的分组已不再对该用户开放 | `403 billing_group_not_allowed` |

## 4. 用户等级与计费组

### 4.1 计费组由 API Key 决定

计费组同时决定**路由**（渠道 `groups` 里列了该组才可用）与**倍率**，两者必须是同一个组。
一次调用的计费组只取这把 Key 绑定的分组（`gateway_tokens.group_override`），没绑就是 `default`；不再从用户身上推导。
谁能把 Key 绑到哪个分组、调用时如何复核，见 [key-billing-group-design.md](key-billing-group-design.md)。

### 4.2 写入约束

- 计费组 `code` 是稳定身份，创建后不可改；被渠道、Key 引用时不可删。
- 运营指定 Key 的分组只能由管理端写，必须指向**存在的**组，否则拒绝（`GROUP_CODE_UNKNOWN`）；空值表示取消。
  用户自助只能在对他开放的范围里选（`TOKEN_GROUP_NOT_ALLOWED`），改不了运营指定的分组（`TOKEN_GROUP_LOCKED`）。
- 一个会员组最多映射一个计费组；管理台以下拉框选择会员组，拉不到会员组列表时退回数字输入。

### 4.3 定价规则与用户价目表

**客户的比价锚点是官方价**：「Claude 官方价 $3，在这里 7 折」。对客户的定制价格一律相对**官方价**表述；
「平台对一组用户整体打几折」是分组倍率的事，不在单个模型上重复表达。

#### 4.3.1 定价规则

一张表 `gateway_price_rules(subject_type, subject_id, model, mode, discount, prices, remark, created_at, updated_at)`，
`(subject_type, subject_id, model)` 唯一：

- **主体**：`GROUP`（计费分组 code）或 `USER`（用户 ID）。写入时校验主体存在、模型有价格行。
- **定价方式**三选一：
  - `PLATFORM`：按平台价（× 分组倍率）计，不改价——只用来**开放**限定模型（§4.3.2）；
  - `OFFICIAL_DISCOUNT`：实付 = 官方价 × `discount`，逐项、逐档；官方价变了跟着变，「官方价 N 折」的承诺一直成立；
  - `FIXED`：`prices` 逐项固定价（输入、输出必填，按次计价的模型填按次价；缓存读 / 写可不填，不填按平台价），与 §3.2 固定售价同结构。
    **只用于没有长上下文分档的模型**；有分档的模型用官方价折扣（天然逐档生效），保存 FIXED 直接拒绝。
- 命中 `OFFICIAL_DISCOUNT` / `FIXED` 时价格就是约定的数，**不再乘分组倍率**（否则「官方 7 折」再乘 0.9 就不是 7 折）。
- `default` 组同样可以设规则（相当于「所有人的这个模型按官方价 N 折」），与本模型加价率并存时以规则为准。
- 不做有效期：到期由运营删除规则。

#### 4.3.2 模型开放范围

上架模型多一个开关 `access`：
- `ALL`（默认）：所有用户可用；
- `RULES_ONLY`：只有**有规则**的主体可用——这个用户有规则，或他的 Key 所在分组有规则（任意方式，含 `PLATFORM`）。

「开放给谁」与「卖多少钱」用同一条规则表达，不另设授权表，不会出现「设了价却没开放」的状态。

#### 4.3.3 解析：分组价格表 + 用户覆盖

两层，后一层覆盖前一层：

1. **分组价格表**（每个计费分组一张）：这个分组能用的每个模型 → 价格。
   - 模型范围：已上架、且该分组有渠道承载（渠道未被手动停用——自动挂起的仍算，避免熔断时模型忽隐忽现——、列了该组、服务清单或映射键有该模型）；
     `access = RULES_ONLY` 的模型只有这个分组有规则时才在表里。
   - 价格：平台价 × 分组倍率；这个分组有分组规则的模型，用规则价覆盖（命中折扣 / 固定价时不再乘分组倍率）。
2. **用户覆盖**（只有设过用户规则的用户才有，可能为空，可能几条）：模型 → 规则价。
   - `access = RULES_ONLY` 的模型，用户有规则即可用（只要该分组有渠道承载它）。

```
查价(用户, 分组, 模型) = 用户覆盖[用户][模型] ?: 分组价格表[分组][模型] ?: 不可用
```

- **转发**：Key → 用户、计费分组（§4.1）→ 查价；不可用 → `404 model_not_found`（与「没有这个模型」同一个回答）；
  可用 → 最终单价与来源（USER / GROUP / PLATFORM）冻结进定价快照、预留、按分组内承载它的渠道路由，成本按实际渠道算。
  临时冷却 / 熔断仍在路由时处理。
- **列表**：`/v1/models`、控制台「模型与价格」、建 Key 时「可用模型」、管理台「用户价目表」= 分组价格表叠上用户覆盖。
  看得到的就是调得通的，显示的价格就是会扣的。
- 按**请求模型**（用户调用的模型名）匹配，不按渠道映射后的上游模型名。

#### 4.3.4 缓存与失效

- **分组价格表全站一次读取**：一次把所有分组的价格表读出来、算好、缓存，全站所有用户共用（分组数量少）。
- **用户的定价 = 他自己的自定义定价列表 合并 他 Key 所在分组的缓存价格表**，同一模型以用户自定义为准。用户自定义列表按用户缓存
  （只有设过规则的用户才有内容，没有规则的用户缓存一个空表）。
- 两者都在**建缓存时**读库，请求时只查内存，热路径不访问数据库。
- 失效：
  - 影响分组价格表的写入（价格行、上架、`access`、分组倍率、分组规则、渠道的启用 / 分组 / 服务清单）→ 整份重建全站分组价格表；
    全站加价率变化在下一次取缓存时发现并重建；
  - 用户规则的写入 → 只清这个用户的覆盖；
  - 本进程写入立即生效；多实例部署与直接改库由缓存有效期 `NETONAPI_PRICEBOOK_TTL_MILLIS`（缺省 5000 毫秒）兜底。
    harness 设 0（每次读库），S93 用长有效期验证管理端写入立即生效。
- 在途请求按冻结快照结算，不受改价影响。

#### 4.3.5 保护与留痕

- **保存校验**（按真实会发生的组合）：分组规则对该分组内承载这个模型的每条渠道、用户规则对该用户 Key 当前所在分组内承载这个模型的
  每条渠道，逐个算毛利（实收 = 最终单价，成本 = 该渠道成本）。任一组合亏本 → 拒绝（`MODEL_PRICE_BELOW_COST`，返回亏本的渠道与金额）；
  低于「成本 × 最低毛利」→ 保存并提示偏薄；暂无渠道承载 → 保存并提示。
- **体检**：定价体检（§5.2）按分组规则核算每个「分组 × 渠道」组合；用户规则的最差毛利在「协议定价」页逐条显示。
  官方价校准（§7）后主动标出「固定价高于新官方价 / 因成本上涨亏本」的规则**尚未实现**（见 §11）；在此之前靠「协议定价」页与体检查看。
- **调价记录**：规则的新增、修改、删除与 `access` 变更写入 `gateway_price_history`（action = `rule_set` / `rule_delete` / `access_set`），
  记主体、模型、前后值、操作人。
- 用户自助接口没有任何写规则与 `access` 的路由。

#### 4.3.6 管理台与用户侧

- **协议定价**（原「用户定价」，V029 改名）：给单个用户按模型打折的唯一入口（2026-11-03 起取代「用户计价例外 / 用户专属分组」，V028 下线）。
  - 列表：所有有约定价的用户（`GET /admin/gateway/price-rule/users`：用户 ID、约定了几个模型、最近修改），可按用户名 / ID 找任意用户。
  - 详情：一张表列出他能用的每个模型——官方价、他的价格、折扣、最差毛利；行内「设折扣 / 改折扣 / 恢复原价」，可批量勾选。
    折扣按官方价计（中文填「折」：7 = 7 折；英文填百分比），存为 `OFFICIAL_DISCOUNT`；亏本不能保存。
    「限定开放」的模型列在表尾，「开放」存为 `PLATFORM`（按标准价）。这一页不提供固定价（分组的「按模型定价」仍可用）。
  - 他的 Key 分在多个分组时按分组切换查看。
- **计价分组**编辑抽屉增加「按模型定价」：同一套表格组件，主体换成分组。
- **模型与定价**：模型详情增加「开放范围」（所有用户 / 仅限有规则的）与「各分组价格」。
- **控制台「模型与价格」**：读自己的价目表，每个模型显示官方价、你的价格、相当于官方价几折；来源为用户 / 分组规则的标「协议价」。
  公开价格页只显示官方价与平台价。

## 5. 毛利保护

### 5.1 保存闸门

保存（新增、修改、导入、同步、校准）时，售价任一项低于「官方价 × 最低毛利」即拒绝（`SALE_PRICE_BELOW_COST_FLOOR`）。售价与成本计量单位必须一致。两边的缓存价为零时分别回退到同档输入价再比较。

导入、同步、校准对已存在的模型，**按「新官方价 + 已有售价设置」合并后的结果**再过一次闸门；不过的行不写入，结果的 `heldForLoss` 列出模型名。典型场景：固定售价的模型官方涨价，直接覆盖会变成亏本价，必须等运营调完售价。

闸门只看售价与官方价，看不到分组倍率 < 1、渠道折扣 > 1 和模型映射，这些由 §5.2 的体检负责。
定价规则在保存时按真实组合单独校验（§4.3.5）。

### 5.2 定价体检（`GET /admin/gateway/price/check`）

对每个已定价模型，枚举所有**实际会发生**的组合：启用中且承载该模型的渠道（`models` 列出或 `model_mapping` 键命中）× 该渠道 `groups` 里存在的计费组。每个组合逐项计算：

```
实收 = 分组价格表里这个模型的价格（分组规则 ?: 平台价 × 分组倍率）       成本 = 上游模型官方价 × 上游模型成本倍率（或模型实际成本价，§12）
另对每条用户规则，按该用户 Key 所在分组的承载渠道单独核算。
毛利率 = (实收 − 成本) / 实收（万分位）
```

- 只比较成本 > 0 的项；按次计价的模型只比较按次价。
- 组合状态：实收 < 成本 → `LOSS`；实收 < 成本 × 最低毛利 → `THIN`；否则 `OK`。
- 模型状态取最差组合；没有任何组合 → `UNSERVED`；定价数据非法 → `INVALID`。
- 返回最差组合（分组、倍率、渠道、折扣、成本模型、最差的项）与最多 20 条问题组合，以及全站 LOSS / THIN / OK / UNSERVED 计数。

管理台「模型定价」以体检结果为主表：每行显示官方价、售价方式、售价、最坏毛利与所在组合、状态；可只看有问题的模型，问题组合给出修复方向（提高售价、调高分组倍率、调整定价规则、换折扣更低的渠道）。

## 6. 利润看板

概览（`GET /admin/gateway/info/overview`）全部从用量日志现算：

- 按日、按模型、按用户的收入、成本、毛利；
- 按计费分组的收入、成本、毛利（看分组折扣让出了多少）；按价格来源（协议价 / 分组价 / 全站价）细分；
- 按渠道的收入、成本、毛利与测速；
- 统计期内 `cost > charged` 的请求笔数与亏损总额，不为 0 时页面顶部标红并链接到模型定价。

## 7. 官方价校准

### 7.1 价源

| 配置 | 默认 | 说明 |
| --- | --- | --- |
| `gateway.pricing.source_format` | `basellm` | `basellm`：GitHub basellm/llm-metadata 维护的官方价（new-api「官方倍率预设」同源）；`models_dev`：models.dev；`litellm`：LiteLLM 公开价目表；`openrouter`：OpenRouter `/api/v1/models`；`netonapi`：与批量导入同格式 |
| `gateway.pricing.source_url` | `https://basellm.github.io/llm-metadata/api/newapi/ratio_config-v1-base.json` | 可换为其它格式对应的地址 |

解析规则：

- basellm：`data.billing_expr[model]` 计费表达式，只认 `tier("<name>", p * a + cr * b + cc * c + c * d)` 与 `len <= N ? <tier> : <同形状>`（可嵌套、可加括号）。`p` 输入、`c` 输出、`cr` 缓存读、`cc` 缓存写，系数为 USD / 1M；`cc1h`（1 小时缓存写）不计价；`len <= N` 生成分档。其它写法一律列为 `UNPARSABLE`、不写入。basellm 给出分档信息：单档时清除我们原有的分档。
- models.dev：`{provider:{models:{id:{cost:{input,output,cache_read,cache_write}}}}}`（USD / 1M）；同名模型优先取 `openai` / `anthropic` / `google` / `deepseek`，否则按厂商名字典序取第一条。
- LiteLLM、OpenRouter、models.dev 不提供分档信息：校准时保留我们原有的分档。

- LiteLLM：每 token 美元价（`input_cost_per_token`、`output_cost_per_token`、`cache_read_input_token_cost`、`cache_creation_input_token_cost`）×10⁶ 换算为每 1M，按 μUSD 精度取整；跳过 `sample_spec` 与没有价格的条目；`max_output_tokens` 只用于新增模型的默认输出上限。
- OpenRouter：`pricing.prompt / completion / input_cache_read / input_cache_write`，同样按每 token 换算；负数（`-1` 表示可变价）不当官方价。

### 7.2 匹配与比对（`GET /admin/gateway/price/calibrate/preview`）

- 模型名先精确匹配价源条目；匹配不到时按去掉厂商前缀（`openai/`、`anthropic/` 等）的名字匹配，同名多条取 key 最短的一条，保证结果确定。
- 价源只覆盖它给出的项，没给的（常见是缓存价）保留现值，不清零。
- 每个模型给出状态：`SAME` 一致 / `CHANGED` 有变化（附最大涨跌幅）/ `NOT_FOUND` 价源没有 / `UNPARSABLE` 价源里的计费写法认不出 / `NEW` 渠道已承载但还没定价、价源里有价（建议新增）；`CHANGED` 同时标出按新官方价是否会因写死的售价而亏本（`wouldLose`）。
- 预览不写库。

### 7.3 应用（`POST /admin/gateway/price/calibrate/apply`）

- 只写请求里列出的模型；**重新拉取价源**，不采信前端回传的价格。
- 走批量导入同一路径：整批校验、§5.1 的合并闸门、调价记录（`action=calibrate`）、`source=calibrate`。
- 管理台默认勾选「有变化且不会亏本」与「建议新增」，会亏本的不默认勾选。

### 7.4 定时检查

定时任务 `gateway-price-sync`（每天 03:10）与管理台「校准官方价」抽屉都调用 `POST /admin/gateway/price/sync`：按 §7.1 的价源做一次预览，**只记录结果、不写价格表**（表 `gateway_price_sync_runs`：时间、价源、changed、new_models、unparsable、error）。最近一次的「changed + new_models」出现在概览（`priceSync`）、`/metrics` 的 `netonapi_price_pending_changes`、告警脚本的 `prices` 检查项；运营确认后按 §7.3 写入。旧的 `NETONAPI_PRICE_SYNC_URL` / `NETONAPI_PRICE_SYNC_OVERWRITE` 已删除，设着则启动报错。

## 8. 调价记录

- 表 `gateway_price_history`（V018，V020 加 `channel_id`、`status`）：模型、动作（create / update / delete / import / sync / calibrate / channel_cost）、变化前后的价格快照（输入、输出、缓存读、缓存写、按次、售价设置、分档）、操作人、时间；渠道成本变动记渠道 id，`status` 为 applied / pending（待确认）/ ignored。
- 只在价格或售价设置**真的变化**时记录；同步时价源与库内一致不记。
- 记录写入失败不影响调价本身。
- `GET /admin/gateway/price/history?model=` 返回最近 50 条；管理台每行「调价记录」展示只变化的字段。

## 9. 接口与权限

| 接口 | 权限 |
| --- | --- |
| `GET /admin/gateway/price/list`、`get/{id}`、`check`、`calibrate/preview`、`history`、`sync/last`；`POST /admin/gateway/price/sync`（检查价源，不改价） | `gateway:price:query` |
| `POST /admin/gateway/price/create`、`import` | `gateway:price:create` |
| `PUT /admin/gateway/price/update`、`POST /admin/gateway/price/calibrate/apply` | `gateway:price:update` |
| `DELETE /admin/gateway/price/delete/{id}` | `gateway:price:delete` |
| `PUT /admin/gateway/token/update-group?id=&groupCode=` | `gateway:token:update` |
| `GET /admin/gateway/price-rule/list?subjectType=&subjectId=`、`POST /admin/gateway/price-rule/preview`（只算不存：最终价、相当于官方几折、最差毛利）、`GET /admin/gateway/price-rule/pricebook?userId=`（某用户各分组的价目表） | `gateway:price:query` |
| `PUT /admin/gateway/price-rule/save`、`DELETE /admin/gateway/price-rule/delete?subjectType=&subjectId=&model=`、`PUT /admin/gateway/price/access?id=&access=` | `gateway:price:update` |
| `GET /app/gateway/pricebook/mine`（自己的价目表） | 登录用户 |
| `GET /admin/gateway/channel-cost/list?channelId=` | `gateway:channel:query` |
| `POST /admin/gateway/channel-cost/sync?channelId=`、`PUT /channel-cost/manual`、`DELETE /channel-cost/delete?channelId=&model=`、`POST /channel-cost/pending/{id}/accept`、`/ignore` | `gateway:channel:update` |
| `GET /app/gateway/model/list`（公开价格，匿名） | 无；只列有启用渠道承载且已定价的模型，价格为售价（未乘分组倍率） |

## 10. 验收

| 场景 | 断言 |
| --- | --- |
| S20–S22 | 双轨计价、保存闸门、全站加价率与最低毛利 |
| S88 | VIP 倍率使实收低于成本时体检判 `LOSS`、最差组合为该分组；本模型加价率修复后转 `OK`；只改官方价保留售价设置；固定售价下同步更高官方价被扣下；渠道映射到便宜模型时体检与结算都按映射目标计成本 |
| S72 | 定时检查只记差异不改价；`/metrics` 给出待确认数；设了已删除的 `NETONAPI_PRICE_SYNC_URL` 拒绝启动 |
| S89 | basellm 价源识别 `CHANGED` / `SAME` / `UNPARSABLE` / `NEW`；应用只写勾选的模型并记 `calibrate` 记录；models.dev 同名取厂商自营；OpenRouter 厂商前缀匹配 |
| S90 | 实际倒挂的请求被拦截，历史亏损在概览可查；分组与渠道收入可见；运营指定 Key 分组拒绝不存在的组、可设置、可取消 |
| S91 | 总输入跨过门槛按高档收费与计成本，预留按各分项跨档最高价 |
| S93（§4.3） | 查价（用户覆盖 ?: 分组价格表）：不可用的模型 404，`/v1/models` 与控制台列表与之一致；用户规则 > 分组规则 > 平台价 × 分组倍率，命中折扣 / 固定价时不乘分组倍率；官方价折扣逐项逐档跟随官方价、固定价不跟随且有分档的模型拒绝 FIXED；`RULES_ONLY` 模型只对有规则的用户 / 分组可用、`PLATFORM` 规则只开放不改价；本进程改价立即生效、直接改库在缓存有效期内不生效；在途请求按冻结单价结算；保存时亏本拒绝、偏薄提示；调价记录留痕；用户自助接口无写路由；热路径不查价格表 |
| S92 | 渠道成本行优先且不乘折扣；上游价目格式必填；new-api `/api/pricing` 换算 × 上游分组倍率 × 额度单价；涨幅 > 50% 挂起、不重复挂起、接受后生效；上游下架标过期；上游报错保留旧值；对外模型视图（展示名、渠道按优先级、高优先级更贵提示） |

## 11. 未做与后续

- 官方价校准、渠道成本同步之后，主动提醒「固定价高于新官方价、或已亏本」的定价规则（§4.3.5）。

- 上游账单自动对账（拿上游账单或余额变化与我们记录的成本比对）。
- 包月套餐、按用量阶梯折扣等用户侧计价形态。
- 路由按成本自动排序（有意不做：通过毛利检查后仍按优先级和权重选路，见 §12.4）。

## 12. 渠道实际成本

设计见 [channel-cost-and-price-sync-design.md](./channel-cost-and-price-sync-design.md)。

### 12.1 成本来源

成本倍率按「渠道 × 实际上游模型名」配置，存在 `gateway_channel_model_discounts`。管理台渠道编辑表单只管理连接和路由策略。运营从「管理上游模型」或「模型定价 → 服务上游」配置倍率并启用。拉取接口只刷新支持列表，新发现的模型倍率为空且处于停用状态。重新拉取保留已有配置。

启用或改绑服务上游必须先为实际模型配置有效倍率，范围为 (0, 100]。同价须明确填写 `1`。在模型抽屉停用模型时，该渠道上指向它的服务路由一并停用。对外可用性还取决于目录上架、开放范围和分组。V032 把旧渠道倍率迁入存量服务路由对应的模型，已运行的路由继续服务。仅在候选清单里的模型保持空值和停用状态。

启用后的成本优先采用 `gateway_channel_model_costs` 中手填或有效的上游同步价（按渠道 × 请求模型唯一），按实付价计算。缺少实际成本价时，采用上游模型官方价 × 该模型倍率，映射目标没有官方价时沿用请求模型官方价。报价检查、实际路由和结算快照使用同一套模型配置。

优先级数值越大越先尝试。最高可用层内按权重加权随机，权重越大命中概率越高。权重 3 和 1 分别约为 75% 和 25%，小于 1 按 1 计。较高层没有可用候选后才向下尝试。

### 12.2 上游价目换算

- new-api / one-api：`/api/pricing`（或 `/api/ratio_config`），输入价 = `model_ratio × 2`、输出 = 输入 × `completion_ratio`、缓存读 / 写 = 输入 × `cache_ratio` / `create_cache_ratio`，按次 = `model_price` 美元。`success != true` 视为失败。
- OpenRouter：`/v1/models`（带渠道 Key），每 token 美元价 ×10⁶；`-1` 跳过。
- 最终成本 = 上游价 × `upstream_group_ratio` × `upstream_credit_rate`（1 美元上游额度实际花我们多少美元）。
- 上游模型名经渠道 `model_mapping` 反查对外模型名（值等于它的所有键）+ 渠道 `models` 里同名者。
- 官方价有分档而上游只报单档：按官方各档相对第一档的比例放大上游价。
- 地址留空时按格式推断：new-api 去掉末尾 `/v1` 再拼 `/api/pricing`；OpenRouter 以 `/v1` 结尾拼 `/models`，否则拼 `/v1/models`。

### 12.3 同步规则

定时任务 `gateway-channel-cost-sync`（每 6 小时）与渠道「成本」抽屉的「立即同步」：

- 正常变动直接写入，记调价记录（`action = channel_cost`）。
- 任一项单次涨跌超过 50%、或从非 0 变 0、或新价全为 0 → 不写入，记 `status = pending`；同一变动不重复挂起；挂起期间按旧值结算；接受后写入、忽略则丢弃。首次同步只有全 0 挂起。
- 上游不再报的模型保留旧值并标 `stale`，体检提示「成本过期」。
- 拉取失败：成本表不动，记 `cost_sync_error`。
- 手填（`source = manual`）的行同步时不覆盖。

### 12.4 对外模型视图与提示

- 价格行可设展示名 `display_name`（如「Opus 5.5」），管理台、控制台与公开价格页显示它，模型 ID 作为副标题。
- 体检每个模型列出承载渠道（按优先级从高到低）：优先级、权重、健康状态、实际成本（基础档，已乘折扣）、成本来源。
- 提示（不改路由）：`PRIORITY_COST_INVERSION` 有更高优先级渠道比健康的更低优先级渠道贵；`UPSTREAM_NOT_PRICED` 上游价目渠道没报这个模型；`COST_STALE` 成本已过期；`OFFICIAL_ONLY` 只有按官方原价计成本的渠道。健康 = 启用、不在冷却、最近测速未失败。
